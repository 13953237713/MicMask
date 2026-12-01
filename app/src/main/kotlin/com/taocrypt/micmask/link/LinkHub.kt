package com.taocrypt.micmask.link

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.taocrypt.micmask.L
import com.taocrypt.micmask.inject.FxChain
import com.taocrypt.micmask.inject.MicInjector
import com.taocrypt.micmask.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.NetworkInterface

/** 局域网里发现的 MicYou 协议接收端：MicYou 电脑端，或开着「接收」的 MicMask 手机 */
data class LinkDevice(val name: String, val host: String, val port: Int, val phone: Boolean, val proto: Int = LinkHub.PROTO_MICYOU,
    /** mDNS TXT 里的设备 ID 前缀（8 位十六进制，MicMask 自有协议才有） */
    val id: String = "",
    /** round7：mDNS TXT「caps」里的能力位（MmLink.CAP_*，只是发现用的元数据，线格式不变）；−1 = 对方没广播（旧版 / 电脑版） */
    val caps: Int = -1)

/**
 * 已保存设备：发送时连过的接收端（ROLE_TARGET），或连到本机「接收」的发送端（ROLE_SENDER）。
 * 自有协议按握手里的设备 ID（[id]，32 位十六进制）认设备，地址变了也能认出；MicYou 兼容协议没有 ID，按地址记。
 */
data class SavedDevice(
    val key: String, val id: String, val name: String, val alias: String, val host: String, val port: Int,
    val code: String, val proto: Int, val role: Int, val lastOk: Long, val phone: Boolean,
) {
    val label get() = alias.ifEmpty { name.ifEmpty { host } }
    val isTarget get() = role and LinkHub.ROLE_TARGET != 0
}

data class LinkState(
    // 发送
    val txOn: Boolean = false,
    val txConnected: Boolean = false,
    val txTarget: String = "",
    val txStatus: String = "",
    val txSource: String = "",
    val txPackets: Long = 0,
    val txKbps: Int = 0,
    val txRtt: Int = -1,
    val txPeerLoss: Float = -1f,
    val txPeerLatency: Int = -1,
    // 接收
    val rxOn: Boolean = false,
    val rxPeer: String? = null,
    val rxStatus: String = "",
    val rxPackets: Long = 0,
    val rxLost: Long = 0,
    val rxBufMs: Int = 0,
    val rxLatency: Int = -1,
    val rxInjecting: Boolean = false,
    val rxPlayback: Boolean = false,
    // 协议：0 = MicMask 自有（MicMask Link v1，加密），1 = 兼容 MicYou（明文）
    val proto: Int = 0,
    /** MicMask 自有协议：本机当接收端时显示的 6 位配对码 */
    val code: String = "",
    val txCodec: String = "",
    /** 发送阶段：0 空闲，1 连接中，2 已连接，3 等待自动重连 */
    val txPhase: Int = 0,
    /** 最近一次结束是出错（红色提示）而不是用户停止 */
    val txError: Boolean = false,
    val txTransport: String = "",
    val saved: List<SavedDevice> = emptyList(),
    val auto: Boolean = true,
    /** 本机全部网卡地址（含 VPN / 虚拟网卡） */
    val addrs: List<MmNet.LocalAddr> = emptyList(),
    /** 上一次搜索结束时一个设备也没找到（提示跨网段请手填） */
    val searchEmpty: Boolean = false,
    /** 双向：接收注入 + 发送取真麦（会开本机麦，部分 App 可能被系统并发录音仲裁静音） */
    val biDir: Boolean = false,
    // 推理节点（第 5 轮）
    /** 弱机：正在请对方代为变声（alpha.25 起自动：本机「接收」开着、对方开着「为对方变声」时才请求；本机发原声，对方变声后回传注入） */
    val vcRemote: Boolean = false,
    /** 弱机：对方节点状态（一行：音色、负载、温度、推理耗时）；空 = 对方没开 / 没连上 */
    val vcPeer: String = "",
    /** 弱机：对方没开「为对方变声」或版本过旧，暂不发原声 */
    val vcPeerMissing: Boolean = false,
    /** 代为变声自动停止请求时的一句原因（alpha.25：对方关了「为对方变声」/ 忙 → 改为普通发送）；空 = 没有 */
    val modeNote: String = "",
    /** 强机：为对方变声开关 */
    val vcNode: Boolean = false,
    /** 强机：正在为谁变声（空 = 没有请求方） */
    val vcServing: String = "",
    /** 强机：节点状态（加载中 / 推理耗时 / 出错） */
    val vcNodeLine: String = "",
    // 第 6 轮
    /** 端到端延迟（ms，−1 = 未知）与来源说明：代为变声 = 打点实测；传音发送 = 监听流往返或对端估计；接收 = 本机估计 */
    val e2eMs: Int = -1,
    val e2eSrc: String = "",
    /** 代为变声：各段耗时一行（上行 / 凑块 / 推理 / 回传缓冲 / 下行） */
    val vcSegLine: String = "",
    /** 发送 / 接收连接的加密状态（空 = 没连接）："已加密" / "未加密（Tailscale 隧道内）" */
    val txCrypto: String = "",
    val rxCrypto: String = "",
    /** 连接经隧道但仍加密、用户没开「隧道内不加密」时的提示 */
    val tunnelHint: String = "",
    val plainOn: Boolean = false,
    /** 耳返：模式（LinkMonitor.MODE_*）、来源说明、延迟 */
    val monMode: Int = 0,
    val monSrc: String = "",
    val monMs: Int = -1,
    val jitterMs: Float = 0f,
    val overlay: Boolean = false,
    /** 强机：降噪（0 跟随本机 1 开 2 关）、静音不推理、用对方声纹 */
    val vcNodeDn: Int = 0,
    val vcNodeGate: Boolean = true,
    val vcNodeVp: Boolean = true,
    // 本机
    val name: String = "",
    val ips: List<String> = emptyList(),
    val devices: List<LinkDevice> = emptyList(),
    val discovering: Boolean = false,
    /** alpha.25：「接收」开关（收到的声音注入 / 外放）。监听端（[rxOn]）在「接收」或「为对方变声」开着时运行 */
    val rxWant: Boolean = false,
    /** alpha.25：高级「自动请对方变声」（默认开） */
    val vcAuto: Boolean = true,
)

/** 发送连接的统一外观：MicYou 兼容（MicYouClient）与 MicMask 自有（MmSession）各一个适配器 */
internal interface LinkTx {
    val closed: Boolean
    val closeReason: String
    val sentPackets: Long
    val sentBytes: Long
    val rttMs: Int
    val peerLoss: Float?
    val peerJitter: Float?
    val peerLatency: Int?
    val transport: String
    val codec: String
    fun send(s: ShortArray, off: Int = 0, len: Int = s.size)
    fun close(reason: String)
}

private class MicYouTx(val c: MicYouClient) : LinkTx {
    override val closed get() = c.closed
    override val closeReason get() = c.closeReason
    override val sentPackets get() = c.sentPackets
    override val sentBytes get() = c.sentBytes
    override val rttMs get() = c.rttMs
    override val peerLoss get() = c.peerStats?.packetLoss
    override val peerJitter get() = c.peerStats?.jitterMs
    override val peerLatency get() = c.peerStats?.latencyMs
    override val transport get() = if (c.tcpOnly) "TCP" else "UDP"
    override val codec get() = "PCM"
    override fun send(s: ShortArray, off: Int, len: Int) = c.send(s, off, len)
    override fun close(reason: String) = c.close(reason)
}

private class MmTx(val s: MmSession) : LinkTx {
    override val closed get() = s.closed
    override val closeReason get() = s.closeReason
    override val sentPackets get() = s.txPackets
    override val sentBytes get() = s.txBytes
    override val rttMs get() = s.rttMs
    override val peerLoss get() = s.peerStats?.loss
    override val peerJitter get() = s.peerStats?.jitterMs
    override val peerLatency get() = s.peerStats?.latencyMs
    override val transport get() = if (s.udpTx) "UDP" else "TCP"
    override val codec get() = when (s.txCodec) { MmLink.CODEC_OPUS -> "Opus"; MmLink.CODEC_PCM16 -> "PCM"; else -> "?" }
    override fun send(s: ShortArray, off: Int, len: Int) = this.s.sendPcm(s, off, len)
    override fun close(reason: String) = s.close(reason)
}

/** 接收端的统一外观 */
internal interface LinkRx {
    val packets: Long
    val lost: Long
    val reordered: Long
    val late: Long
    val jitterMs: Float
    val rttMs: Int
    val peer: String?
    val transport: String
    val rejected: Long
    /** MicYou 兼容：收到但解不了的 Opus 包数；自有协议恒 0 */
    val opusPackets: Long
    /** 自有协议：编码与 FEC/PLC 统计 */
    val extra: String
    fun stop()
}

private class MicYouRx(val s: MicYouServer) : LinkRx {
    override val packets get() = s.packets
    override val lost get() = s.lost
    override val reordered get() = s.reordered
    override val late get() = s.late
    override val jitterMs get() = s.jitterMs
    override val rttMs get() = s.rttMs
    override val peer get() = s.peer
    override val transport get() = if (s.transport == "tcp") "TCP" else "UDP"
    override val rejected get() = s.rejected
    override val opusPackets get() = s.opusPackets
    override val extra get() = ""
    override fun stop() = s.stop()
}

/** 自有协议接收统计：[srv] 监听端当前会话；[fixed] = 同一条会话双向时，发送连接上收到的音频（本机是客户端） */
private class MmRx(val srv: MmLinkServer?, val fixed: MmSession? = null) : LinkRx {
    val c get() = fixed ?: srv?.current
    override val packets get() = c?.rxPackets ?: 0L
    override val lost get() = c?.rxLost ?: 0L
    override val reordered get() = c?.rxReordered ?: 0L
    override val late get() = c?.rxLate ?: 0L
    override val jitterMs get() = c?.jitterMs ?: 0f
    override val rttMs get() = c?.rttMs ?: -1
    override val peer get() = c?.let { "${it.peerName}（${it.peerIp.hostAddress}）" }
    override val transport get() = c?.let { if (it.lastAudioMs > 0 && it.rxCodec >= 0) (if (it.rxViaUdp) "UDP" else "TCP") else "" } ?: ""
    val tcp get() = c?.let { it.lastAudioMs > 0 && !it.rxViaUdp } ?: false
    override val rejected get() = c?.rxRejected ?: 0L
    override val opusPackets get() = 0L
    override val extra get() = c?.let { " 编码=${when (it.rxCodec) { MmLink.CODEC_OPUS -> "Opus"; MmLink.CODEC_PCM16 -> "PCM"; else -> "?" }}" + (if (it.rxCodec == MmLink.CODEC_OPUS) " FEC补 ${it.fecFrames} PLC补 ${it.plcFrames}" else "") +
        (if (fixed != null) " 同一连接双向" else "") + " 心跳超时 ${it.heartbeatMs / 1000.0}s" + (if (it.tcpAudioDropped > 0) " TCP积压丢 ${it.tcpAudioDropped}" else "") } ?: ""
    override fun stop() { srv?.stop() }
}

/**
 * 传音（2.1.1-alpha.11，MVP）：兼容 MicYou 协议的局域网音频收发。全部默认关，用户在「传音」页主动开启才运行。
 *  - 发送：把「对方实际听到的声音」发到 MicYou 电脑端或另一台 MicMask。变声运行中取 shell 注入前的 tapBuf（TX_LINK），没开变声时 App 自己录原始麦克风。
 *  - 接收：本机当 MicYou「电脑端」（TCP 8554 / UDP 8555 + mDNS 广播 _micyou._tcp），收到的 PCM 经实时变声的外部通道（TX_LIVE_PUSH）注入目标 App；
 *    没有 Shizuku/ROOT/系统权限时只能外放播放。只在有音频时接管麦克风，断线或 3 s 没音频就停止注入、还原真麦。
 * 网络都在 App 进程里做（前台服务 [LinkService] 保活）；不做加密，只适合局域网。
 */
@SuppressLint("StaticFieldLeak")
object LinkHub {
    private val _state = MutableStateFlow(LinkState())
    val state: StateFlow<LinkState> = _state
    private fun upd(f: (LinkState) -> LinkState) { synchronized(this) { _state.value = f(_state.value) } }

    @Volatile private var app: Context? = null
    /** 注入目标与录音源（由 MainViewModel 提供，与实时变声一致） */
    @Volatile var targetProvider: (() -> Pair<String, Int>)? = null

    const val PRIME_MS = 80
    const val SR = MicYou.SR
    const val PROTO_MM = 0
    const val PROTO_MICYOU = 1

    /** 当前协议（prefs link_proto，默认 MicMask 自有）；收发进行中不能切换 */
    @Volatile var proto = PROTO_MM; private set

    fun init(ctx: Context) {
        if (app != null) return
        app = ctx.applicationContext
        migrateLayout()
        rxInj = rxWanted()
        proto = prefs()?.getInt("link_proto", PROTO_MM)?.takeIf { it == PROTO_MM || it == PROTO_MICYOU } ?: PROTO_MM
        upd { it.copy(name = deviceName(), proto = proto, code = if (proto == PROTO_MM) pairCode() else "", saved = loadSaved(), auto = autoOn(),
            vcRemote = false, vcNode = prefs()?.getBoolean("link_vc_node", false) ?: false, rxWant = rxInj, vcAuto = vcAutoOn(),
            plainOn = plainOn(), monMode = monMode(), overlay = prefs()?.getBoolean("link_overlay", false) ?: false,
            vcNodeDn = prefs()?.getInt("link_vc_dn", 0) ?: 0, vcNodeGate = prefs()?.getBoolean("link_vc_gate", true) ?: true, vcNodeVp = prefs()?.getBoolean("link_vc_vp", true) ?: true) }
        LinkMonitor.mode = monMode()
        // 远程连接（Tailscale，实验，第 5 轮）：上次开着且插件已下载 → 后台启动节点
        runCatching { LinkTailscale.init(ctx) }.onFailure { L.w("传音：Tailscale 初始化失败：${it.message}") }
    }

    // ================================================================= 设备名称

    fun defaultDeviceName(): String = "MicMask-" + (Build.MODEL ?: "Android").replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "Android" }.take(24)

    /** 只留字母（含中日韩）、数字、空格、_ . -；最多 24 个字符且 UTF-8 不超过 60 字节（mDNS 实例名上限 63） */
    fun sanitizeName(raw: String): String {
        var n = raw.replace(Regex("[^\\p{L}\\p{N} _.-]"), "").replace(Regex("\\s+"), " ").trim().take(24)
        while (n.toByteArray(Charsets.UTF_8).size > 60) n = n.dropLast(1)
        return n.trim()
    }

    /** 自定义设备名（空 = 恢复默认）。接收开着且没人连时立即重开接收，让 mDNS 广播和握手用新名字 */
    fun setDeviceName(raw: String): String {
        val n = sanitizeName(raw)
        prefs()?.edit()?.apply { if (n.isEmpty() || n == defaultDeviceName()) remove("link_dev_name") else putString("link_dev_name", n) }?.apply()
        val shown = deviceName()
        upd { it.copy(name = shown) }
        L.i("传音：设备名称 → $shown")
        if (rxRun && server?.peer == null) { stopReceive(user = false); startReceive(user = false) }
        return shown
    }

    // ================================================================= 已保存设备

    const val ROLE_TARGET = 1
    const val ROLE_SENDER = 2

    private fun loadSaved(): List<SavedDevice> = runCatching {
        val a = org.json.JSONArray(prefs()?.getString("link_saved", "[]") ?: "[]")
        (0 until a.length()).map { i -> a.getJSONObject(i).let { o ->
            SavedDevice(o.optString("key"), o.optString("id"), o.optString("name"), o.optString("alias"), o.optString("host"), o.optInt("port"),
                o.optString("code"), o.optInt("proto"), o.optInt("role"), o.optLong("last"), o.optBoolean("phone"))
        } }.filter { it.key.isNotEmpty() }
    }.getOrDefault(emptyList())

    private fun storeSaved(l: List<SavedDevice>) {
        val a = org.json.JSONArray()
        l.forEach { d -> a.put(org.json.JSONObject().put("key", d.key).put("id", d.id).put("name", d.name).put("alias", d.alias).put("host", d.host).put("port", d.port)
            .put("code", d.code).put("proto", d.proto).put("role", d.role).put("last", d.lastOk).put("phone", d.phone)) }
        prefs()?.edit()?.putString("link_saved", a.toString())?.apply()
        upd { it.copy(saved = l) }
    }

    private val savedLock = Any()

    /** 记住 / 更新一台设备：有 ID 按 ID 合并（同时并掉同地址的无 ID 记录），没有按地址 */
    private fun upsertSaved(id: String, name: String, host: String, port: Int, code: String, p: Int, role: Int, phone: Boolean): SavedDevice = synchronized(savedLock) {
        val l = _state.value.saved.toMutableList()
        val addrKey = "addr:$p:$host:$port"
        val i = l.indexOfFirst { if (id.isNotEmpty()) it.id == id else it.key == addrKey }
        val old = if (i >= 0) l.removeAt(i) else null
        if (id.isNotEmpty() && role == ROLE_TARGET) l.removeAll { it.id.isEmpty() && it.key == addrKey }
        if (old != null && id.isNotEmpty() && (old.host != host || old.port != port) && host.isNotEmpty()) L.i("传音：自动连接 已保存设备「${old.label}」（ID ${id.take(8)}）地址 ${old.host}:${old.port} → $host:$port")
        val d = SavedDevice(old?.key ?: (if (id.isNotEmpty()) id else addrKey), id, name.ifEmpty { old?.name ?: "" }, old?.alias ?: "",
            if (role == ROLE_TARGET || old == null || !old.isTarget) host else old.host, if (role == ROLE_TARGET || old == null || !old.isTarget) port else old.port,
            code.ifEmpty { old?.code ?: "" }, p, (old?.role ?: 0) or role, System.currentTimeMillis(), phone)
        l.add(0, d)
        storeSaved(l.take(30))
        d
    }

    fun renameSaved(key: String, alias: String) = synchronized(savedLock) {
        val a = sanitizeName(alias)
        storeSaved(_state.value.saved.map { if (it.key == key) it.copy(alias = if (a == it.name) "" else a) else it })
        L.i("传音：已保存设备重命名 → ${a.ifEmpty { "（默认）" }}")
    }

    fun deleteSaved(key: String) = synchronized(savedLock) {
        val d = _state.value.saved.firstOrNull { it.key == key }
        storeSaved(_state.value.saved.filterNot { it.key == key })
        d?.let { L.i("传音：已删除保存的设备「${it.label}」") }
    }

    /** 搜到的设备对应哪台已保存设备：自有协议按 ID 前缀，否则按名字 + 协议 */
    fun savedFor(d: LinkDevice): SavedDevice? = _state.value.saved.firstOrNull { d.id.isNotEmpty() && it.id.startsWith(d.id) }
        ?: _state.value.saved.firstOrNull { it.name == d.name && it.proto == d.proto }

    /** 这台设备记住的配对码（已保存设备 → 旧版按名字记的） */
    fun codeFor(d: LinkDevice): String = savedFor(d)?.code?.takeIf { it.length == 6 } ?: savedCode(d.name)

    // ================================================================= 自动连接

    fun autoOn(): Boolean = prefs()?.getBoolean("link_auto", true) ?: true
    fun setAuto(on: Boolean) {
        prefs()?.edit()?.putBoolean("link_auto", on)?.apply()
        upd { it.copy(auto = on) }
        L.i("传音：自动连接 ${if (on) "开" else "关"}")
    }
    private fun rxWanted(): Boolean = prefs()?.getBoolean("link_rx_want", false) ?: false
    private fun setRxWanted(v: Boolean) { prefs()?.edit()?.putBoolean("link_rx_want", v)?.apply(); rxInj = v; upd { it.copy(rxWant = v) }; writeLegacy() }
    /** alpha.25：「接收」开着（缓存，网络线程每包读）：收到的声音才注入 / 外放；只开「为对方变声」时监听端也在跑，但不注入别人的声音 */
    @Volatile private var rxInj = false
    /** 监听端要不要开：「接收」或「为对方变声」任一开着 */
    private fun listenWanted() = rxWanted() || vcNodeOn()
    /** alpha.25：自动连接时要不要发起发送（用户手动连过 = 要；手动点了停止 = 不要）。替代 alpha.19 模式层里的「发送类模式」 */
    private fun txWanted(): Boolean = prefs()?.getBoolean("link_tx_want", true) ?: true
    private fun setTxWanted(v: Boolean) { if (txWanted() != v) { prefs()?.edit()?.putBoolean("link_tx_want", v)?.apply(); writeLegacy() } }

    /** 用户手动点了「停止发送」：本次进程里不再自动发起，直到用户再手动开始 */
    @Volatile private var userStoppedTx = false
    /** 在这之前 mDNS 搜到已配对设备会自动连上（打开 App / 传音页后 20 秒） */
    @Volatile private var autoWindowUntil = 0L
    @Volatile private var lastKickMs = 0L

    /** App 回到前台（MainActivity.onResume）：30 秒内只触发一次 */
    fun onForeground() {
        if (app == null) return
        val now = System.currentTimeMillis()
        if (now - lastKickMs < 30_000) return
        lastKickMs = now
        autoKick("打开 App")
    }

    /**
     * 自动连接入口：
     *  - 接收：上次开着「接收」（用户没手动关）→ 重新打开监听；
     *  - 发送：有已配对的接收端 → 依次试上次地址（最近成功的优先，最多 3 台），同时 mDNS 搜 20 秒，按设备 ID 认出地址变了的设备。
     * 只在 App 在前台时调用（Android 不允许后台新开麦克风前台服务）。
     */
    fun autoKick(reason: String) {
        if (app == null || !autoOn()) return
        if (listenWanted() && !rxRun) { L.i("传音：自动连接 恢复${if (rxWanted()) "接收" else "监听（为对方变声）"}（$reason）"); startReceive(user = false) }
        if (txRun || userStoppedTx || !txWanted()) return
        // alpha.25：恢复 alpha.17 的「发送」「接收」两张卡同时可开：接收注入时也自动连已保存设备发送（发真麦，防回环），不再跳过正在发来音频的同一台设备
        val cands = savedTargets()
        if (cands.isEmpty()) return
        if (!hasMic() && !MicInjector.liveOn) { L.i("传音：自动连接 跳过发送：没有录音权限"); return }
        autoWindowUntil = System.currentTimeMillis() + 20_000
        if (proto == PROTO_MM && cands.any { it.id.isNotEmpty() }) discoverFor(20_000)
        L.i("传音：自动连接（$reason）尝试 ${cands.size} 台已保存设备：${cands.joinToString { "${it.label}@${it.host}:${it.port}" }}")
        launchTx(cands, auto = true)
    }

    private fun savedTargets(): List<TxTarget> = _state.value.saved
        .filter { it.isTarget && it.proto == proto && it.host.isNotEmpty() && (proto != PROTO_MM || it.code.length == 6) }
        .sortedByDescending { it.lastOk }.take(3)
        .map { TxTarget(it.host, it.port, it.label, it.code, it.id) }

    /** mDNS 搜到设备：已保存的更新地址；自动连接窗口内、没在发送时自动连上 */
    private fun onDiscovered(d: LinkDevice) {
        val sv = savedFor(d) ?: return
        if (sv.id.isNotEmpty() && d.id.isNotEmpty() && (sv.host != d.host || sv.port != d.port) && sv.isTarget) synchronized(savedLock) {
            L.i("传音：自动连接 mDNS 认出已保存设备「${sv.label}」（ID ${sv.id.take(8)}）新地址 ${d.host}:${d.port}（原 ${sv.host}:${sv.port}）")
            storeSaved(_state.value.saved.map { if (it.key == sv.key) it.copy(host = d.host, port = d.port) else it })
        }
        if (autoOn() && !txRun && !userStoppedTx && txWanted() && deviceFits(d) && System.currentTimeMillis() < autoWindowUntil && sv.isTarget && sv.proto == proto && (proto != PROTO_MM || sv.code.length == 6)) {
            L.i("传音：自动连接 mDNS 发现已配对设备「${sv.label}」→ 连接 ${d.host}:${d.port}")
            launchTx(listOf(TxTarget(d.host, d.port, sv.label, sv.code, sv.id)), auto = true)
        }
    }

    private fun prefs() = app?.let { com.taocrypt.micmask.Prefs.main(it) }

    /** 切换协议：收发都停着才允许 */
    fun setProto(p: Int): Boolean {
        if (busy || (p != PROTO_MM && p != PROTO_MICYOU)) return false
        stopDiscovery()
        proto = p
        prefs()?.edit()?.putInt("link_proto", p)?.apply()
        upd { it.copy(proto = p, devices = emptyList(), txStatus = "", rxStatus = "", code = if (p == PROTO_MM) pairCode() else "") }
        L.i("传音：协议 → ${if (p == PROTO_MM) "MicMask 自有" else "兼容 MicYou"}")
        return true
    }

    /** 本机设备 ID（16 字节，首次随机生成并保存） */
    fun deviceId(): ByteArray {
        val sp = prefs() ?: return MmCrypto.random(16)
        val h = sp.getString("link_dev_id", null)
        if (h != null && h.length == 32) return P256.hex(h)
        val id = MmCrypto.random(16)
        sp.edit().putString("link_dev_id", id.joinToString("") { "%02x".format(it) }).apply()
        return id
    }

    /** 本机当接收端时的配对码（6 位，保存；用户可在页面上换一个） */
    fun pairCode(): String {
        val sp = prefs() ?: return "000000"
        sp.getString("link_code", null)?.takeIf { it.length == 6 && it.all(Char::isDigit) }?.let { return it }
        return MmCrypto.newPairingCode().also { sp.edit().putString("link_code", it).apply() }
    }

    fun regenCode() {
        val c = MmCrypto.newPairingCode()
        prefs()?.edit()?.putString("link_code", c)?.apply()
        upd { it.copy(code = c) }
        L.i("传音：已更换配对码")
    }

    /** 发送端记住每台接收端的配对码（按设备名），下次自动填 */
    fun savedCode(key: String): String = prefs()?.getString("link_peer_code_$key", "") ?: ""
    fun saveCode(key: String, code: String) { prefs()?.edit()?.putString("link_peer_code_$key", code)?.apply() }

    /**
     * MicMask 自有协议的编码偏好：0 = Opus（默认，省流量、抗丢包），1 = PCM（USB/热点，少一次编解码）。
     * 2.1.1-alpha.13 起「接收方偏好优先」：本机接收时告诉对方按这个编码发；本机发送时跟随接收方的偏好（对方是旧版才用这里的设置）。
     */
    fun codecPref(): Int = prefs()?.getInt("link_codec", 0) ?: 0
    fun setCodecPref(v: Int) { prefs()?.edit()?.putInt("link_codec", v)?.apply() }

    private fun mmCfg(intent: Int) = MmLinkConfig(deviceId(), deviceName(), "android", intent,
        if (codecPref() == 1) MmLink.CODEC_PCM16 else MmLink.CODEC_OPUS, followPeerCodec = true, plainInTunnel = plainOn(), extraCaps = MmLink.CAP_MON)

    /** 发送连接的意图：发；「接收」也开着（自有协议）时同时声明收——对端若也在发，可以直接在这条连接上回传（同一条会话双向） */
    private fun txIntent() = MmLink.CAP_SEND or (if ((rxRun && rxInj && rxProto == PROTO_MM) || vcReqNow) MmLink.CAP_RECV else 0) or (if (vcReqNow) MmLink.CAP_VC_REQ else 0) or
        (if (monWanted()) MmLink.CAP_MON_REQ else 0)
    /**
     * 第 6 轮：本机发的不是变声输出（没在本机变声）、也不是代为变声（那个本来就回传）时，请对方回传监听流当耳返。
     * alpha.25：接收注入中（发送取真麦 tapmic）不请求：送进目标应用的是收到的那路，耳返直接放它（[onRxPcmFrom]），不要对方再回传一路
     */
    private fun monWanted() = LinkMonitor.mode != LinkMonitor.MODE_OFF && !vcReqNow && txSrcNow != "tap" && txSrcNow != "tapmic"
    @Volatile private var txSrcNow = ""

    /** 「接收」开关变化时同步到正在发送的连接（重发 CAPS） */
    private fun syncTxIntent() { ((client as? MmTx)?.s)?.takeIf { !it.closed }?.updateIntent(txIntent()) }

    /** 接收页二维码内容：本机全部地址 + 端口 + 配对码 + 设备 ID + 名称 */
    /** 接收端二维码内容：精简写法（只 h + c，见 [MmPairUri.encodeQr]），旧版扫码端照样解析 */
    fun pairUri(): String = MmPairUri(_state.value.addrs.map { it.ip }.ifEmpty { localIps() }, MmLink.DEFAULT_PORT, pairCode(), MmNet.hex(deviceId()), deviceName()).encodeQr()

    /** 扫码连接：按「同网段 > 局域网 > 隧道 > IPv6」依次尝试二维码里的地址，连上后记住设备（含配对码与设备 ID） */
    fun connectScanned(text: String): Boolean {
        val u = MmPairUri.parse(text) ?: return false
        if (proto != PROTO_MM && !setProto(PROTO_MM)) { upd { it.copy(txStatus = tr("收发进行中不能切换协议，先停止"), txError = true) }; return true }
        val order = MmNet.orderHosts(u.hosts, MmNet.localAddrs().map { it.ip })
        L.i("传音：扫码连接" + (if (u.name.isNotEmpty()) "「${u.name}」" else "") + (if (u.id.isNotEmpty()) "（ID ${u.id.take(8)}）" else "") + " 地址 ${order.joinToString()} 端口 ${u.port}")
        userStoppedTx = false
        launchTx(order.map { TxTarget(it, u.port, u.name, u.code, u.id) }, auto = false)
        return true
    }

    /** 本机设备名：设置里自定义的，否则「MicMask-机型」。用于 mDNS 广播与握手显示 */
    fun deviceName(): String = prefs()?.getString("link_dev_name", null)?.let { sanitizeName(it) }?.takeIf { it.isNotEmpty() } ?: defaultDeviceName()

    /** 本机全部 IPv4（Wi-Fi/热点/USB 优先，含 VPN 虚拟网卡如 EasyTier/Tailscale/ZeroTier，蜂窝最后） */
    fun localIps(): List<String> = MmNet.localAddrs(includeV6 = false).map { it.ip }

    fun refreshIps() { val a = MmNet.localAddrs(); upd { it.copy(ips = a.filter { x -> !x.v6 }.map { x -> x.ip }, addrs = a) } }

    val rxInjecting get() = _state.value.rxInjecting
    val busy get() = _state.value.txOn || _state.value.rxOn

    // ================================================================= 发现（NsdManager）

    private var nsd: NsdManager? = null
    private var discL: NsdManager.DiscoveryListener? = null
    private val resolveQ = ArrayDeque<NsdServiceInfo>()
    @Volatile private var resolving = false
    @Volatile private var myServiceName: String? = null

    fun startDiscovery() {
        val c = app ?: return
        if (discL != null) return
        val m = c.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsd = m
        upd { it.copy(discovering = true, devices = emptyList(), searchEmpty = false) }
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) { L.i("传音：开始发现 $t") }
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { L.w("传音：发现失败 err=$e"); upd { it.copy(discovering = false) }; discL = null }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceFound(si: NsdServiceInfo) {
                if (si.serviceName == myServiceName) return
                synchronized(resolveQ) { resolveQ.addLast(si) }
                pumpResolve()
            }
            override fun onServiceLost(si: NsdServiceInfo) {
                upd { s -> s.copy(devices = s.devices.filterNot { it.name == si.serviceName }) }
            }
        }
        discL = l
        val p = proto
        runCatching { m.discoverServices(if (p == PROTO_MM) MmLink.MDNS_TYPE else MicYou.MDNS_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { L.w("传音：discoverServices 失败 ${it.message}"); discL = null; upd { s -> s.copy(discovering = false) } }
    }

    /** 老版本 Android 同时只能解析一个服务，排队逐个解析 */
    private fun pumpResolve() {
        val m = nsd ?: return
        val si = synchronized(resolveQ) { if (resolving) return; resolveQ.removeFirstOrNull()?.also { resolving = true } } ?: return
        @Suppress("DEPRECATION")
        runCatching {
            m.resolveService(si, object : NsdManager.ResolveListener {
                override fun onResolveFailed(s: NsdServiceInfo, e: Int) { resolving = false; pumpResolve() }
                override fun onServiceResolved(s: NsdServiceInfo) {
                    resolving = false
                    val host = s.host?.hostAddress
                    if (host != null && host.contains('.')) {
                        val attr = { k: String -> runCatching { s.attributes[k]?.let { String(it) } }.getOrNull() }
                        val mm = s.serviceType?.contains("micmask") == true || attr("v") != null && attr("app") == "micmask" && attr("plat") != null
                        val phone = if (mm) attr("plat") != "windows" else (s.serviceName.startsWith("MicMask") || attr("app") == "micmask")
                        val d = LinkDevice(s.serviceName, host, s.port, phone, if (mm) PROTO_MM else PROTO_MICYOU, if (mm) attr("id")?.lowercase()?.filter { it in "0123456789abcdef" } ?: "" else "",
                            if (mm) attr("caps")?.trim()?.toIntOrNull() ?: -1 else -1)
                        if (host !in localIps()) {
                            upd { st -> st.copy(devices = (st.devices.filterNot { it.name == d.name } + d).sortedBy { it.name }) }
                            runCatching { onDiscovered(d) }
                        }
                    }
                    pumpResolve()
                }
            })
        }.onFailure { resolving = false }
    }

    fun stopDiscovery() {
        val m = nsd; val l = discL
        discL = null
        if (m != null && l != null) runCatching { m.stopServiceDiscovery(l) }
        synchronized(resolveQ) { resolveQ.clear() }
        val was = _state.value.discovering
        upd { it.copy(discovering = false, searchEmpty = was && it.devices.isEmpty()) }
        if (was && _state.value.devices.isEmpty()) L.i("传音：局域网搜索结束，没有发现设备（跨网段 / VPN 组网时 mDNS 不可达，请手填对方 IP）")
    }

    @Volatile private var discGen = 0
    /** 搜索 [ms] 毫秒后自动停止（页面「搜索」按钮与自动连接共用） */
    fun discoverFor(ms: Long) {
        val g = ++discGen
        startDiscovery()
        main.postDelayed({ if (g == discGen) stopDiscovery() }, ms)
    }

    // ================================================================= Wi-Fi 低延迟锁

    private var wifiLock: WifiManager.WifiLock? = null
    private fun holdWifi(on: Boolean) {
        val c = app ?: return
        if (on) {
            if (wifiLock?.isHeld == true) return
            runCatching {
                val wm = c.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "MicMask:link").apply { setReferenceCounted(false); acquire() }
            }.onFailure { L.w("传音：Wi-Fi 低延迟锁失败 ${it.message}") }
        } else { runCatching { wifiLock?.release() }; wifiLock = null }
    }

    /**
     * phone15：传音收发进行中再持有 CPU 唤醒锁（PARTIAL）。前台服务只保证进程优先级，息屏后 CPU 仍可能被深度休眠/厂商省电挂起，
     * 网络收发线程停下来就会心跳超时断开（Wi-Fi 低延迟锁只管网卡）。收发都停时释放。
     */
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private fun holdWake(on: Boolean) {
        val c = app ?: return
        if (on) {
            if (wakeLock?.isHeld == true) return
            runCatching {
                val pm = c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "MicMask:link").apply { setReferenceCounted(false); acquire() }
                L.i("传音：已持有 CPU 唤醒锁 + Wi-Fi 低延迟锁（收发进行中）")
            }.onFailure { L.w("传音：CPU 唤醒锁失败 ${it.message}") }
        } else if (wakeLock != null) { runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }; wakeLock = null; L.i("传音：已释放 CPU 唤醒锁") }
    }

    private fun serviceSync() {
        val c = app ?: return
        val on = _state.value.txOn || _state.value.rxOn
        holdWifi(on); holdWake(on)
        if (on) LinkService.start(c) else LinkService.stop(c)
        LinkOverlayService.sync(c)
    }

    // ================================================================= 发送

    @Volatile private var txThread: Thread? = null
    @Volatile private var txRun = false
    @Volatile private var client: LinkTx? = null
    /** 变声即将开始：先放掉 App 自己的录音，避免和 shell 抢麦（由 MainViewModel 调用） */
    @Volatile private var micYield = false

    fun onLiveStarting() { micYield = true }

    fun hasMic(): Boolean = app?.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 一个连接目标：地址、显示名、配对码、设备 ID（自有协议，32 位十六进制；用来在地址变化后认出设备） */
    internal data class TxTarget(val host: String, val port: Int, val label: String, val code: String, val id: String = "")

    /** 一次连接（含连上后的整段发送）的结果 */
    private class TxEnd(val msg: String, val connected: Boolean, val retry: Boolean, val log: String, val durMs: Long = 0)

    private val BACKOFF = intArrayOf(1, 2, 4, 8, 15, 30)

    /** 用户手动开始发送（点设备、点已保存设备或手填地址） */
    fun startSend(host: String, port: Int, label: String, code: String = "", devId: String = "") {
        userStoppedTx = false
        launchTx(listOf(TxTarget(host.trim(), port, label, code.filter(Char::isDigit), devId)), auto = false)
    }

    private val txLock = Any()

    private fun launchTx(cands: List<TxTarget>, auto: Boolean) {
        val c = app ?: return
        val first = cands.firstOrNull() ?: return
        synchronized(txLock) {
            if (txRun) return
            if (first.host.isEmpty()) { upd { it.copy(txStatus = tr("请先选择设备或输入对方 IP"), txError = true) }; return }
            val p = proto
            if (p == PROTO_MM && first.code.length != 6) { upd { it.copy(txStatus = tr("请输入接收端显示的 6 位配对码"), txError = true) }; return }
            txRun = true; micYield = false
            if (!auto) setTxWanted(true)
            upd { it.copy(biDir = false, txOn = true, txConnected = false, txPhase = 1, txError = false, txTarget = first.label.ifEmpty { "${first.host}:${first.port}" },
                txStatus = tr("正在连接 {0}…", first.label.ifEmpty { "${first.host}:${first.port}" }), txPackets = 0, txKbps = 0, txRtt = -1, txPeerLoss = -1f, txPeerLatency = -1, txTransport = "") }
            serviceSync()
            txThread = Thread({ txSupervisor(c, cands, p, auto) }, "link-tx").apply { start() }
        }
    }

    /** 当前「接收」会话对端的设备 ID（自有协议握手后才有；没有接收会话为空） */
    @Volatile private var rxPeerId = ""

    fun stopSend() {
        userStoppedTx = true
        setTxWanted(false)
        txRun = false
        client?.close(tr("已停止"))
        txThread?.interrupt()
    }

    private fun sleepWhileRun(ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (txRun && System.currentTimeMillis() < end) Thread.sleep(100)
        return txRun
    }

    /** 重连前刷新地址：mDNS 刚搜到的（按设备 ID）> 已保存设备里更新过的 > 原地址 */
    private fun refreshTarget(t: TxTarget): TxTarget {
        if (t.id.isEmpty()) return t
        _state.value.devices.firstOrNull { it.id.isNotEmpty() && t.id.startsWith(it.id) }?.let { return t.copy(host = it.host, port = it.port) }
        _state.value.saved.firstOrNull { it.id == t.id && it.host.isNotEmpty() }?.let { return t.copy(host = it.host, port = it.port) }
        return t
    }

    /**
     * 发送主线程：先依次试候选（手动 = 1 个；自动 = 最多 3 台已保存设备），连上后发送；
     * 断线后（自动连接开着、不是配对码/版本这类重试也没用的错误）按 1、2、4、8、15、30 秒退避重连，连接维持 30 秒以上才重置退避。
     */
    private fun txSupervisor(c: Context, cands: List<TxTarget>, p: Int, auto: Boolean) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var endMsg = tr("已停止"); var err = false
        try {
            var r: TxEnd? = null
            var cur: TxTarget? = null
            for (t in cands) {
                if (!txRun) break
                if (auto) L.i("传音：自动连接 尝试「${t.label}」${t.host}:${t.port}")
                upd { it.copy(txPhase = 1, txTarget = t.label.ifEmpty { "${t.host}:${t.port}" }, txStatus = if (auto) tr("自动连接 {0}…", t.label.ifEmpty { t.host }) else tr("正在连接 {0}…", t.label.ifEmpty { "${t.host}:${t.port}" })) }
                r = txOnce(c, t, p, auto)
                cur = t
                if (r.connected) break
                if (auto) L.i("传音：自动连接「${t.label}」不可用：${r.log}")
            }
            var tries = 0
            while (txRun && r != null) {
                if (!r.connected && tries == 0) { endMsg = if (auto) tr("自动连接：已保存的设备暂时都连不上（点设备可手动重试）") else r.msg; err = !auto; break }
                if (!autoOn() || !r.retry) { endMsg = r.msg; err = true; break }
                if (r.connected && r.durMs >= 30_000) tries = 0
                val t0 = cur ?: break
                val wait = BACKOFF[minOf(tries, BACKOFF.size - 1)]; tries++
                val rm = r.msg
                upd { it.copy(txConnected = false, txPhase = 3, txStatus = tr("{0}；{1} 秒后自动重连（第 {2} 次）", rm, wait, tries)) }
                L.i("传音：自动连接 ${wait}s 后重连「${t0.label}」${t0.host}:${t0.port}（第 $tries 次）原因：${r.log}")
                if (p == PROTO_MM && t0.id.isNotEmpty() && tries >= 2) discoverFor(15_000)
                if (!sleepWhileRun(wait * 1000L)) break
                val t = refreshTarget(t0)
                if (t.host != t0.host || t.port != t0.port) L.i("传音：自动连接「${t.label}」地址变为 ${t.host}:${t.port}")
                cur = t
                upd { it.copy(txPhase = 1, txStatus = tr("正在重连 {0}…（第 {1} 次）", t.label.ifEmpty { t.host }, tries)) }
                r = txOnce(c, t, p, true)
                if (r.connected) L.i("传音：自动连接 重连成功后又结束：${r.log}")
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            endMsg = tr("发送出错：{0}", t.message ?: t.javaClass.simpleName); err = true
            L.e("传音：发送", t)
        } finally {
            client?.close(endMsg); client = null
            txRun = false; micYield = false
            vcReqNow = false; vcReqBlocked = null
            L.i("传音：发送结束（$endMsg）")
            upd { it.copy(vcRemote = false, biDir = false, txOn = false, txConnected = false, txPhase = 0, txError = err, txStatus = endMsg, vcPeer = "", vcPeerMissing = false) }
            serviceSync()
        }
    }

    /** 把连接异常翻成人话；第二项 = 值不值得自动重试 */
    private fun describeFail(t: Throwable, host: String, port: Int): Pair<String, Boolean> {
        if (t is MmLinkException) return when (t.code) {
            MmLink.E_BAD_CODE -> tr("配对码不对：请核对接收端页面上的 6 位数字") to false
            MmLink.E_BUSY -> tr("配对码错误次数过多，对方已锁定 1 分钟，请稍后再试") to false
            MmLink.E_VERSION -> tr("双方版本不兼容：请把两端都更新到最新版") to false
            else -> tr("对方不是 MicMask 自有协议的接收端（连 MicYou 请在「高级」里切换协议）") to false
        }
        val kind = if (t is MmConnectFail) t.kind else MmLinkClient.classify(t, if ((t.message ?: "").startsWith("握手失败")) 1 else 0)
        if (t !is MmConnectFail && (t.message ?: "").startsWith("握手失败")) return tr("对方不是 MicYou 协议的接收端") to false
        return when (kind) {
            MmNet.F_TIMEOUT -> tr("连接超时：对方没有响应。确认对方已打开「接收」；用 EasyTier、Tailscale 等组网时，还要检查对方防火墙是否放行端口 {0}", port) to true
            MmNet.F_REFUSED -> tr("对方拒绝连接：设备在线，但没有打开「接收」（或两边协议不一致）") to true
            MmNet.F_UNREACHABLE -> tr("找不到对方 {0}：地址写错，或不在同一网络 / VPN 没连上", host) to true
            MmNet.F_HS_TIMEOUT -> tr("已连上对方，但它没有回应：这个端口上可能不是 MicMask，或协议选错") to true
            MmNet.F_CLOSED -> tr("连接时被对方断开：对方可能不是 MicMask 自有协议，或被防火墙拦截") to true
            else -> tr("连接失败：{0}", t.message ?: t.javaClass.simpleName) to true
        }
    }

    /** 记住连上的设备（自有协议带设备 ID 与配对码） */
    private fun onTxConnected(t: TxTarget, ses: MmSession?, p: Int) {
        val sv = if (ses != null) upsertSaved(ses.peerId, ses.peerName, t.host, t.port, t.code, p, ROLE_TARGET, ses.peerPlatform != "windows")
                 else upsertSaved("", t.label.takeIf { it.isNotEmpty() && !it.contains(':') } ?: "", t.host, t.port, "", p, ROLE_TARGET, false)
        if (ses != null) saveCode(t.label.ifEmpty { t.host }, t.code)
        upd { it.copy(txTarget = sv.label) }
    }

    /** 连接一次并发送到结束 */
    private fun txOnce(c: Context, t: TxTarget, p: Int, auto: Boolean): TxEnd {
        val host = t.host; val port = t.port; val code = t.code
        // 127.0.0.1 = USB（电脑端执行 adb reverse）：adb reverse 只转 TCP，音频走 TCP 帧
        val tcpOnly = host == "127.0.0.1" || host == "localhost"
        val remote = MmNet.looksRemote(host)
        val cto = if (auto) (if (remote) 4000 else 1500) else (if (remote) 6000 else 3000)
        var rec: AudioRecord? = null
        var tapOn = false
        var endMsg = tr("已停止")
        var connectedAt = 0L
        var retry = false
        var why = ""
        try {
            // alpha.25：代为变声自动请求——本机「接收」开着、mDNS 里对方广播了「为对方变声」时连接一开始就带上 CAP_VC_REQ；握手后按对方 CAPS 再定（见发送循环）
            vcReqBlocked = null
            vcReqNow = p == PROTO_MM && rxInj && vcAutoOn() && targetCaps(t) and MmLink.CAP_VC_NODE != 0
            if (vcReqNow) L.i("传音：代为变声 「${t.label}」在 mDNS 里广播了「为对方变声」，本机「接收」开着 → 连接时请求代为变声")
            val cl: LinkTx = try {
                if (p == PROTO_MM) {
                    val ses = MmLinkClient.connect(host, port, mmCfg(txIntent()), code, tcpOnly, object : MmSessionListener {
                        // 同一条会话双向：本机「接收」开着时，对端在这条连接上发来的音频按接收处理
                        override fun onPcm(s: MmSession, pcm: ShortArray) {
                            // 代为变声：回传的是本机说话的变声结果 → 打点记「收到」、当耳返（以前只注入不耳返，远程时听不到自己）
                            if (s.peerCaps?.vcNode == true && vcReqNow) {
                                val now = System.currentTimeMillis()
                                vcTiming.onRx(s.rxPos, now)
                                LinkMonitor.remote(pcm, LinkMonitor.SRC_VC, vcTiming.currentMs(now), s.jitterMs, !s.rxViaUdp)
                            }
                            onRxPcmFrom(pcm, s)
                        }
                        override fun onVcMark(s: MmSession, m: MmVcMark) { if (m.kind == 1) vcTiming.onReply(m, System.currentTimeMillis()) }
                        override fun onMonitor(s: MmSession, pcm: ShortArray, originTs: Int) = LinkMonitor.remote(pcm, LinkMonitor.SRC_MON, s.monLatencyMs, s.jitterMs, !s.udpTx)
                    }, { L.i("传音：发送 $it") }, cto, if (remote) 8000 else 5000)
                    ses.localBufMs = { _state.value.rxBufMs }
                    onTxConnected(t, ses, p)
                    MmTx(ses)
                } else {
                    val mc = MicYouClient(host, port, tcpOnly) { L.i("传音：发送 $it") }
                    mc.open(cto); onTxConnected(t, null, p); MicYouTx(mc)
                }
            } catch (e: Throwable) {
                if (e is InterruptedException) throw e
                val (msg, rt) = describeFail(e, host, port)
                L.w("传音：发送连接 $host:$port 失败（${if (auto) "自动" else "手动"}，${if (remote) "跨网段/隧道地址" else "局域网地址"}，超时 ${cto}ms）：${e.message ?: e.javaClass.simpleName} → $msg")
                return TxEnd(msg, false, rt, e.message ?: e.javaClass.simpleName)
            }
            client = cl
            connectedAt = System.currentTimeMillis()
            upd { it.copy(txConnected = true, txPhase = 2, txError = false, txStatus = tr("已连接"), txCodec = if (p == PROTO_MM) "" else "PCM", txTransport = cl.transport) }
            L.i("传音：发送开始 → $host:$port 协议=${if (p == PROTO_MM) "MicMask 自有（加密）" else "兼容 MicYou"} ${if (tcpOnly) "纯 TCP（USB）" else "TCP+UDP"}")
            val buf = ShortArray(MicYou.FRAME)
            var src = ""          // "tap" / "mic"
            var lastStat = System.currentTimeMillis(); var lastPk = 0L; var lastBytes = 0L
            var firstLog = true
            var tapMiss = 0
            var lastWant = ""
            var shortReads = 0L
            var txDropped = 0L
            var lastUiTick = 0L
            while (txRun && !cl.closed) {
                // 音源（2.1.1-alpha.13 明确）：
                //  - 传音接收正在注入（shell 的输出是对方的声音）→ 取 shell 录到的真麦（tapmic），绝不取注入前输出，否则会把收到的声音发回去形成回环；
                //  - 自己的变声在运行 → 取注入前输出（tap，对方听到的就是变声后的声音）；
                //  - 都没开 → App 自己录原始麦克风（mic）。
                val rxLive = linkRxActive
                // 第 5 轮：请对方代为变声 → 发的必须是原声（真麦），回传的变声结果走接收注入。
                // alpha.25：不再是用户选的模式，而是自动：本机「接收」开着 + 对方开着「为对方变声」（握手后看 CAPS，之前看 mDNS）才请求；
                // 对方撤掉「为对方变声」（关了 / 忙 / 推理失败）→ 这条连接不再请求，改为普通发送（原 round8 的「3 秒后切回发送变声」）
                val mses = (cl as? MmTx)?.s
                if (p == PROTO_MM && mses != null) {
                    val pc = mses.peerCaps
                    val v = mses.peerVc?.takeIf { System.currentTimeMillis() - mses.peerVcMs < 6000 }
                    // 握手后 3 s 宽限：节点的 CAPS 可能先不带「为对方变声」、随后补发（onSession → updateIntent），宽限内不判定
                    val grace = System.currentTimeMillis() - connectedAt < 3000
                    if (vcReqNow && vcReqBlocked !== mses && pc != null && ((!pc.vcNode && !grace) || v?.state == MmVcStat.BUSY || v?.state == MmVcStat.FAILED)) {
                        vcReqBlocked = mses
                        val nm = mses.peerName.ifEmpty { t.label }
                        val note = if (v?.state == MmVcStat.FAILED) tr("「{0}」推理启动失败，已改为普通发送（不再请求代为变声）", nm)
                            else tr("「{0}」没开「为对方变声」或正忙，已改为普通发送（不再请求代为变声）", nm)
                        L.w("传音：代为变声 对方不再提供（平台=${mses.peerPlatform} caps=${pc.flags} 状态=${v?.state}）→ 这条连接不再请求：$note")
                        upd { it.copy(modeNote = note) }
                    }
                    val want = rxInj && vcAutoOn() && vcReqBlocked !== mses && when {
                        pc == null -> targetCaps(t) and MmLink.CAP_VC_NODE != 0
                        !pc.vcNode && grace && vcReqNow -> true
                        else -> pc.vcNode
                    }
                    if (want != vcReqNow) {
                        vcReqNow = want
                        if (want) upd { it.copy(modeNote = "") }
                        L.i(if (want) "传音：代为变声 「${mses.peerName}」开着「为对方变声」，本机「接收」开着 → 请求代为变声（发原声，回传注入）" else "传音：代为变声 停止请求（${if (!rxInj) "本机关了接收" else if (!vcAutoOn()) "关了「自动请对方变声」" else "对方不提供"}），改为普通发送")
                        syncTxIntent()
                    }
                }
                val vcReq = p == PROTO_MM && vcReqNow
                if (vcReq != _state.value.vcRemote) upd { it.copy(vcRemote = vcReq, vcPeer = if (vcReq) it.vcPeer else "", vcPeerMissing = false) }
                if (vcReq) {
                    if (mses != null && mses.txHook == null) {
                        // 第 6 轮：端到端打点（约每 200 ms 一个）+ 把本机的声纹门限参数交给节点（节点在推理前用它过滤旁人）
                        vcTiming.reset()
                        mses.txHook = { pos, t -> vcTiming.onSend(pos, t)?.let { mk -> mses.sendVcMark(mk) } }
                        val vp = runCatching { vcVoiceprint?.invoke() }.getOrNull()
                        mses.sendVcVp(vp ?: MmVcVp(false, 0f, FloatArray(0)))
                        L.i("传音：代为变声 开始打点；声纹门限参数${if (vp?.on == true) "已发给对方（阈值 ${"%.2f".format(vp.thr)}）" else "：本机没开声纹门限，不发"}")
                    }
                    vcStatTick(mses, System.currentTimeMillis())
                } else {
                    if (mses?.txHook != null) mses.txHook = null
                }
                if (src != txSrcNow) { txSrcNow = src; LinkMonitor.shellActive(src == "tap"); syncTxIntent() }
                // 音源：接收注入中 / 请对方代为变声 → 注入服务录到的真麦（tapmic，防回环）；本机在变声 → 变声后（tap）；都没有 → App 录原麦。
                // alpha.25：去掉 phone15 的「自动连接的发送在接收注入时暂停」（hold），与 alpha.17 一样直接双向
                val want = when { vcReq && MicInjector.liveOn -> "tapmic"; rxLive && MicInjector.liveOn -> "tapmic"; MicInjector.liveOn && !rxLive -> "tap"; else -> "" }
                val bi = rxLive && src == "tapmic"
                if (bi != _state.value.biDir) upd { it.copy(biDir = bi) }
                if (want != lastWant) { lastWant = want; tapMiss = 0 }
                if (want.isNotEmpty() && src != want && tapMiss == 0) {
                    rec?.let { runCatching { it.stop() }; it.release(); micBtRestore() }; rec = null
                    val okSrc = MicInjector.linkTapMic(want == "tapmic")
                    tapOn = (okSrc || want == "tap") && MicInjector.linkTap(true)
                    if (tapOn) {
                        src = want; micYield = false
                        if (want == "tap") { upd { it.copy(txSource = tr("变声输出（对方听到的声音）")) }; L.i("传音：音源 → 变声输出（shell 注入前取点）") }
                        else if (vcReq) { upd { it.copy(txSource = tr("原声（请对方代为变声）")) }; L.i("传音：音源 → 真麦（请对方代为变声，经注入服务取）") }
                        else { upd { it.copy(txSource = tr("原始麦克风（接收注入中，不会把收到的声音发回去）")) }; L.i("传音：音源 → 真麦（接收注入中，经注入服务取，防回环）") }
                    } else if (++tapMiss == 1) L.w("传音：注入服务不支持取点（版本不一致？），改用原始麦克风")
                }
                if (want != src && (src == "tap" || src == "tapmic")) { MicInjector.linkTap(false); MicInjector.linkTapMic(false); tapOn = false; src = "" }
                if (src == "tap" || src == "tapmic") {
                    val p = MicInjector.linkPull(SR / 2)
                    if (p == null) { src = ""; tapOn = false; continue }
                    // App 被系统卡住后会一次拉到一大段：超过 120 ms 只发最新的 40 ms，不把积压变成延迟
                    val keep = SR * 40 / 1000
                    if (p.size > SR * 120 / 1000) { txDropped += p.size - keep; cl.send(p, p.size - keep, keep) }
                    else if (p.isNotEmpty()) cl.send(p) else cl.send(p, 0, 0)
                    if (src == "tapmic" && p.isNotEmpty()) LinkMonitor.local(p, maxOf(0, p.size - keep), minOf(p.size, keep))
                    Thread.sleep(10)
                } else if (micYield) {
                    // 变声马上开始：先不录，等 liveOn 再切到取点（最多 5 s）
                    rec?.let { runCatching { it.stop() }; it.release(); micBtRestore() }; rec = null
                    Thread.sleep(20)
                    if (!MicInjector.liveOn) { if (++shortReads > 250) { micYield = false; shortReads = 0 } }
                    cl.send(buf, 0, 0)
                } else {
                    if (rec == null) {
                        if (!hasMic()) { return TxEnd(tr("需要录音权限：请在系统设置里允许 MicMask 使用麦克风"), true, false, "no mic permission") }
                        rec = openMic()
                        if (rec == null) { return TxEnd(tr("打开麦克风失败：可能被其他应用占用"), true, false, "openMic failed") }
                        src = "mic"
                        upd { it.copy(txSource = if (vcReq) tr("原声（请对方代为变声）") else tr("原始麦克风（未开变声）")) }
                        L.i("传音：音源 → 原始麦克风（App 录音，未开变声）")
                    }
                    val k = rec.read(buf, 0, buf.size)
                    if (k > 0) { cl.send(buf, 0, k); LinkMonitor.local(buf, 0, k) } else Thread.sleep(5)
                }
                val now = System.currentTimeMillis()
                if (now - lastStat >= (if (firstLog) 5000 else 10000)) {
                    val dt = (now - lastStat).coerceAtLeast(1)
                    val kbps = ((cl.sentBytes - lastBytes) * 8 / dt).toInt()
                    upd { it.copy(txPackets = cl.sentPackets, txKbps = kbps, txRtt = cl.rttMs, txPeerLoss = cl.peerLoss ?: -1f, txPeerLatency = cl.peerLatency ?: -1, txCodec = cl.codec, txTransport = cl.transport) }
                    mses?.let { m -> if (m.plainAllowed || m.plain) L.i("传音：发送 加密状态：${cryptoText(m)}") }
                    L.i("传音：发送 → $host:$port（${cl.transport}，${if (p == PROTO_MM) "自有协议 ${cl.codec}" else "MicYou PCM"}）音源=${when (src) { "tap" -> "变声输出"; "tapmic" -> "真麦（注入服务取，接收注入中）"; else -> "原始麦克风" }} 包 ${cl.sentPackets}（+${cl.sentPackets - lastPk}）" +
                        " 码率 $kbps kbps RTT ${cl.rttMs}ms 本端丢弃积压 ${txDropped * 1000 / SR}ms" + (if (cl.peerLoss != null) " | 对端统计 丢包 ${"%.1f".format(cl.peerLoss!! * 100)}% 抖动 ${"%.1f".format(cl.peerJitter ?: 0f)}ms 延迟估计 ${cl.peerLatency}ms" else " | 对端未回统计"))
                    lastStat = now; lastPk = cl.sentPackets; lastBytes = cl.sentBytes; firstLog = false
                } else if (now - lastStat >= 1000 && cl.sentPackets - lastPk > 0) {
                    upd { it.copy(txPackets = cl.sentPackets, txRtt = cl.rttMs, txPeerLoss = cl.peerLoss ?: -1f, txPeerLatency = cl.peerLatency ?: -1, txCodec = cl.codec, txTransport = cl.transport,
                        txKbps = if (it.txKbps == 0) ((cl.sentBytes - lastBytes) * 8 / (now - lastStat)).toInt() else it.txKbps) }
                }
                if (now - lastUiTick >= 1000) { lastUiTick = now; txUiTick(mses, now) }
            }
            if (cl.closed && txRun) {
                why = cl.closeReason
                endMsg = when {
                    why.startsWith("心跳超时") -> tr("连接已断开：对方超过 5 秒没有回应（网络中断或对方被系统冻结）")
                    why.startsWith("对方已断开") -> tr("对方已停止接收")
                    why.startsWith("被新连接接管") -> tr("对方被另一台设备连上了")
                    else -> tr("连接已断开")
                }
                // 对方主动停止 / 被别的设备接管时不自动抢回
                retry = !why.startsWith("对方已断开") && !why.startsWith("被新连接接管")
            }
        } finally {
            val c0 = client
            if (c0 != null && !c0.closed) c0.close(endMsg)
            // 同一连接双向：这条发送连接断了，接收显示也要复位（监听端另有会话时不动）
            val ms0 = (c0 as? MmTx)?.s
            if (ms0 != null && rxSrc === ms0) { rxSrc = null; if (server?.peer == null) onRxPeer(null, endMsg) }
            client = null
            rec?.let { runCatching { it.stop() }; it.release(); micBtRestore() }
            if (tapOn) { MicInjector.linkTap(false); MicInjector.linkTapMic(false) }
            txSrcNow = ""; LinkMonitor.shellActive(false); LinkMonitor.stop()
            upd { it.copy(txCrypto = "", e2eMs = if (it.rxOn) it.e2eMs else -1, e2eSrc = if (it.rxOn) it.e2eSrc else "", vcSegLine = "", monSrc = "", monMs = -1, tunnelHint = "") }
        }
        return TxEnd(endMsg, true, retry, why.ifEmpty { endMsg }, System.currentTimeMillis() - connectedAt)
    }

    @SuppressLint("MissingPermission")
    private fun openMic(): AudioRecord? = runCatching {
        val min = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // round7 N9：按设置「输入麦克风」选设备（0 自动 1 机身麦 2 耳机麦 3 蓝牙耳机），与注入进程 pickMic 同规则
        val sel = prefs()?.getInt("ai_mic", 0)?.coerceIn(0, 3) ?: 0
        val am = app?.getSystemService(android.media.AudioManager::class.java)
        val mics = runCatching { am?.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)?.toList() }.getOrNull().orEmpty()
        val head = mics.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET || it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET }
        val builtin = mics.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val bt = if (sel == 3) mics.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == 26 } else null
        val dev = when (sel) { 1 -> builtin ?: head; 2 -> head ?: builtin; 3 -> bt ?: head ?: builtin; else -> null }
        if (sel == 3 && bt == null) L.w("传音：输入麦克风选了蓝牙耳机，但没找到蓝牙耳机麦（SCO/LE）→ 回退自动")
        // 蓝牙 SCO 要先把通信设备切到蓝牙耳机（Android 12+），否则系统只给机身麦
        if (bt != null && Build.VERSION.SDK_INT >= 31 && am != null) runCatching {
            val out = am.availableCommunicationDevices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == 26 }
            if (out != null && am.setCommunicationDevice(out)) { micBtComm = true; L.i("传音：已把通信设备切到蓝牙耳机 ${out.productName}") }
        }
        val src = if (bt != null) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.MIC
        val r = AudioRecord(src, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, SR / 25 * 2))
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); micBtRestore(); null } else {
            if (dev != null) runCatching { r.setPreferredDevice(dev) }
            r.startRecording()
            L.i("传音：开麦 输入麦克风=${listOf("自动", "机身麦", "耳机麦", "蓝牙耳机")[sel]} 指定=${dev?.let { "${it.type}/${it.productName}" } ?: "无"} 实际=${runCatching { r.routedDevice?.let { "${it.type}/${it.productName}" } }.getOrNull() ?: "?"}")
            r
        }
    }.getOrNull()
    @Volatile private var micBtComm = false
    private fun micBtRestore() {
        if (!micBtComm) return
        micBtComm = false
        if (Build.VERSION.SDK_INT >= 31) runCatching { app?.getSystemService(android.media.AudioManager::class.java)?.clearCommunicationDevice() }
        L.i("传音：已还原通信设备")
    }

    // ================================================================= 接收

    @Volatile private var server: LinkRx? = null
    @Volatile private var rxStatThread: Thread? = null
    @Volatile private var rxRun = false
    private var nsdRegL: NsdManager.RegistrationListener? = null
    @Volatile private var rxProto = PROTO_MM
    /** 外放播放（普通模式，或变声占着注入通道时）：自适应抖动缓冲（漂移裁剪 + PLC）+ AudioTrack 线程 */
    private val playBuf = MmPlayout(PRIME_MS)
    /** 接收缓冲目标水位：随抖动、传输方式（TCP 时更高）、断流自适应（2.1.1-alpha.13） */
    private val rxTarget = MmBufTarget(udpMin = 60, udpMax = 140, tcpMin = 100, tcpMax = 200)
    /** 注入路径的漂移裁剪（推给 shell 前丢 / 补：低能量帧整帧，有声段平滑拼接，第 5 轮） */
    private val rxDrift = MmDriftCtl(PRIME_MS)
    private val rxPush = MmDriftPush(rxDrift)
    @Volatile private var rxTargetMs = PRIME_MS
    @Volatile private var shellPrimeMs = PRIME_MS
    /** 传音接收的注入从开始接管到停止期间为 true（发送端据此改取真麦，防回环） */
    @Volatile private var linkRxActive = false
    /** 当前接收音源（监听端会话 / 同一连接双向的发送会话 / MicYou）：两路同时来音频时只用正在出声的那一路 */
    @Volatile private var rxSrc: Any? = null
    @Volatile private var rxSrcMs = 0L
    @Volatile private var rxFadeIn = false
    /** 变声占着注入通道时改外放（提示一次） */
    @Volatile private var rxSpeakerFallback = false
    @Volatile private var playThread: Thread? = null
    @Volatile private var injectStarting = false
    @Volatile private var injected = false
    @Volatile private var lastPushMs = 0L
    /** 注入启动失败后 5 s 内不重试（否则每个包都会重试一次） */
    @Volatile private var injectFailMs = 0L
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var shizukuMode = false

    @Volatile private var rxRetryGen = 0

    /** [user] = 用户手动打开（记住「想接收」，下次打开 App 自动恢复）；自动连接调用时为 false */
    fun startReceive(user: Boolean = true) {
        val c = app ?: return
        if (user) { setRxWanted(true); rxRetryGen++ }
        if (rxRun) { if (user) { reAdvertise(); syncTxIntent(); upd { it.copy(rxStatus = if (it.rxPeer != null) tr("已连接 {0}，等待音频…", it.rxPeer) else tr("等待发送端连接…")) } }; return }
        val p = proto
        val port = if (p == PROTO_MM) MmLink.DEFAULT_PORT else MicYou.DEFAULT_PORT
        val srv: LinkRx = try {
            if (p == PROTO_MM) {
                val code = pairCode()
                val ms = MmLinkServer(port, mmCfg(MmLink.CAP_RECV), { pairCode() },
                    listenerFor = { object : MmSessionListener {
                        override fun onPcm(s: MmSession, pcm: ShortArray) = onRxPcmFrom(pcm, s)
                        override fun onCaps(s: MmSession, peer: MmCaps) = onRxCaps(s, peer)
                        override fun onClosed(s: MmSession, reason: String) { if (vcNode?.ses === s) stopVcNode(tr("对方已断开")); onRxPeer(null, reason) }
                        override fun onVcMark(s: MmSession, m: MmVcMark) { if (m.kind == 0) vcNode?.takeIf { it.ses === s }?.timing?.onReq(m, System.currentTimeMillis()) }
                        override fun onVcVp(s: MmSession, vp: MmVcVp) { peerVp = vp; vcNode?.takeIf { it.ses === s }?.let { applyNodeCfg(it) } }
                    } },
                    onSession = { ses -> ses.localBufMs = { _state.value.rxBufMs }; if (vcNodeOn()) ses.updateIntent(nodeIntent(ses)); onRxPeer("${rememberSender(ses)}（${ses.peerIp.hostAddress}）", "") },
                    log = { L.i("传音：接收 $it") })
                ms.start(); upd { it.copy(code = code) }; MmRx(ms)
            } else {
                val mc = MicYouServer(port, onPcm = ::onRxPcm, onPeer = ::onRxPeer, log = { L.i("传音：接收 $it") }, bufMs = { _state.value.rxBufMs })
                mc.start(); MicYouRx(mc)
            }
        } catch (t: Throwable) {
            L.w("传音：接收端口 $port 打开失败：${t.message}")
            upd { it.copy(rxOn = false, rxStatus = tr("端口 {0} 被占用，无法开始接收（关掉占用它的程序或另一个 MicMask 后再试）", port)) }
            scheduleRxRetry()
            return
        }
        if (!rxInj) L.i("传音：只开监听（为对方变声），收到的普通音频不注入")
        server = srv; rxRun = true; rxProto = p
        shizukuMode = MicInjector.shizukuGranted()
        val addrs = MmNet.localAddrs()
        upd { it.copy(rxOn = true, rxPeer = null, rxPackets = 0, rxLost = 0, rxBufMs = 0, rxLatency = -1, rxInjecting = false, rxPlayback = false, ips = addrs.filter { a -> !a.v6 }.map { a -> a.ip }, addrs = addrs,
            rxStatus = if (shizukuMode) tr("等待发送端连接…") else tr("等待发送端连接…（普通模式：只能外放播放，不能注入）")) }
        registerNsd(c)
        serviceSync()
        L.i("传音：接收开启（${if (shizukuMode) "注入模式" else "普通模式，外放播放"}）协议=${if (p == PROTO_MM) "MicMask 自有（加密，配对码）" else "兼容 MicYou"} 本机 ${addrs.joinToString { a -> "${a.ip}（${a.iface}${if (a.vpn.isNotEmpty()) " " + a.vpn else ""}）" }} 监听 0.0.0.0 端口 " +
            if (p == PROTO_MM) "$port（TCP/UDP）" else "$port/${port + 1}")
        rxStatThread = Thread({ rxMonitor() }, "link-rx-stat").apply { isDaemon = true; start() }
        syncTxIntent()
    }

    /** 端口打开失败且「想接收」+ 自动连接开着：5、10、20、30 秒退避重试 */
    private fun scheduleRxRetry() {
        if (!autoOn() || !listenWanted()) return
        val g = ++rxRetryGen
        Thread({
            var i = 0
            while (g == rxRetryGen && !rxRun && autoOn() && listenWanted() && i < 20) {
                val w = intArrayOf(5, 10, 20, 30)[minOf(i, 3)]; i++
                L.i("传音：自动连接 接收端口打开失败，${w}s 后重试（第 $i 次）")
                try { Thread.sleep(w * 1000L) } catch (_: InterruptedException) { return@Thread }
                if (g != rxRetryGen || rxRun) return@Thread
                main.post { if (g == rxRetryGen && !rxRun) startReceive(user = false) }
                try { Thread.sleep(1500) } catch (_: InterruptedException) { return@Thread }
            }
        }, "link-rx-retry").apply { isDaemon = true; start() }
    }

    /** 记住连到本机的发送端（按设备 ID），返回显示名（已重命名的用别名）；日志记录已知设备重新连入 */
    private fun rememberSender(ses: MmSession): String {
        val old = _state.value.saved.firstOrNull { it.id == ses.peerId }
        val ip = ses.peerIp.hostAddress ?: ""
        val d = upsertSaved(ses.peerId, ses.peerName, ip, MmLink.DEFAULT_PORT, "", PROTO_MM, ROLE_SENDER, ses.peerPlatform != "windows")
        rxPeerId = ses.peerId
        if (old != null) L.i("传音：自动连接 已知设备「${d.label}」（ID ${ses.peerId.take(8)}）连入本机，地址 $ip${if (old.host != ip && old.host.isNotEmpty()) "（上次 ${old.host}）" else ""}")
        return d.label
    }

    /** [user] = 用户手动关闭（不再自动恢复接收） */
    fun stopReceive(user: Boolean = true) {
        if (user) { setRxWanted(false); rxRetryGen++ }
        if (!rxRun) return
        rxRun = false; rxPeerId = ""; rxIgnoreLogged = false
        stopVcNode(tr("接收已关闭"))
        unregisterNsd()
        server?.stop(); server = null
        stopInject(tr("接收已关闭"))
        stopPlayback()
        upd { it.copy(rxOn = false, rxPeer = null, rxInjecting = false, rxPlayback = false, rxStatus = tr("已关闭")) }
        L.i("传音：接收关闭")
        rxSrc = null; rxSpeakerFallback = false
        syncTxIntent()
        serviceSync()
    }

    private fun registerNsd(c: Context) {
        val m = c.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val mm = rxProto == PROTO_MM
        val si = NsdServiceInfo().apply {
            serviceName = deviceName(); serviceType = if (mm) MmLink.MDNS_TYPE else MicYou.MDNS_TYPE; port = if (mm) MmLink.DEFAULT_PORT else MicYou.DEFAULT_PORT
            runCatching { setAttribute("app", "micmask") }
            if (mm) runCatching {
                setAttribute("v", MmLink.VERSION.toString()); setAttribute("plat", "android")
                setAttribute("id", deviceId().copyOf(4).joinToString("") { "%02x".format(it) })
                // round7：广播能力位（接收 + 是否开着「为对方变声」），发送端按模式过滤设备列表；旧版发送端忽略这个键
                // alpha.25：「接收」关、只开「为对方变声」时不广播 CAP_RECV（发送端据此知道这台只帮变声、不注入）
                setAttribute("caps", ((if (rxInj) MmLink.CAP_RECV else 0) or (if (vcNodeOn()) MmLink.CAP_VC_NODE else 0)).toString())
            }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(s: NsdServiceInfo) { myServiceName = s.serviceName; L.i("传音：mDNS 已广播「${s.serviceName}」") }
            override fun onRegistrationFailed(s: NsdServiceInfo, e: Int) { L.w("传音：mDNS 广播失败 err=$e（对方可手动输入 IP）") }
            override fun onServiceUnregistered(s: NsdServiceInfo) {}
            override fun onUnregistrationFailed(s: NsdServiceInfo, e: Int) {}
        }
        nsdRegL = l
        runCatching { m.registerService(si, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { L.w("传音：registerService 失败 ${it.message}"); nsdRegL = null }
    }

    private fun unregisterNsd() {
        val c = app ?: return; val l = nsdRegL ?: return
        nsdRegL = null; myServiceName = null
        runCatching { (c.getSystemService(Context.NSD_SERVICE) as NsdManager).unregisterService(l) }
    }

    private fun onRxPeer(peer: String?, why: String) {
        if (peer == null) rxPeerId = ""
        if (peer != null) {
            upd { it.copy(rxPeer = peer, rxStatus = tr("已连接 {0}，等待音频…", peer)) }
        } else {
            stopInject(tr("发送端断开，已恢复真麦"))
            stopPlayback()
            upd { it.copy(rxPeer = null, rxInjecting = false, rxPlayback = false, rxStatus = if (rxRun) tr("发送端已断开，等待重新连接…") else tr("已关闭")) }
        }
    }

    /** MicYou 兼容接收（只有一路） */
    private fun onRxPcm(pcm: ShortArray) = onRxPcmFrom(pcm, "micyou")

    /** 当前接收音源的统计视图：同一连接双向时是发送会话，否则是监听端 */
    private fun rxView(): LinkRx? {
        val src = rxSrc
        val srv = server
        if (src is MmSession && !src.closed && (srv as? MmRx)?.c !== src && System.currentTimeMillis() - rxSrcMs < 3000) return MmRx(null, src)
        return srv
    }

    /**
     * 网络线程回调：每包 10 ms PCM，[src] = 来源会话。两路同时有音频（对端既连了本机「接收」，又在本机的发送连接上回传）时，
     * 只用正在出声的那一路（300 ms 内没新包才切到另一路），避免同一个声音叠两遍。
     */
    private fun onRxPcmFrom(pcm: ShortArray, src: Any) {
        // 推理节点：请求方发来的是原声，交给本机推理后在同一会话回传，不注入 / 不外放
        vcNode?.let { n -> if (src === n.ses) { val t = System.currentTimeMillis(); n.eng.feed(pcm, n.ses.rxPos); n.timing.onIn(n.ses.rxPos, t); n.lastInMs = t; n.inFrames++; return } }
        // alpha.25：只开「为对方变声」（接收关）时，帮别人变声但不注入 / 外放别人的声音
        if (!rxInj) { if (src is MmSession && !rxIgnoreLogged) { rxIgnoreLogged = true; L.i("传音：收到「${src.peerName}」的音频，但本机「接收」关着（只开了为对方变声），不注入") }; return }
        // 第 6 轮：发送方请求了监听流（它本机没有变声结果可听）→ 把收到的声音低码率回传给它当耳返
        if (src is MmSession && src.peerWantsMonitor && pcm.size == MmLink.FRAME) src.sendMonitor(pcm, src.rxPos - MmLink.FRAME)
        // 对方请求的是「代为变声」（发来的是原声）但本机节点没在跑（加载失败 / 关了）：原声不注入、不外放
        if (src is MmSession && src.peerCaps?.vcReq == true) return
        if (!rxRun) return
        val now = System.currentTimeMillis()
        val cur = rxSrc
        if (cur != null && cur !== src && now - rxSrcMs < 300) return
        if (cur !== src) {
            rxSrc = src
            if (src is MmSession && src !== (server as? MmRx)?.c) {
                L.i("传音：接收 ← 同一连接双向（${src.peerName}，本机发送连接上回传的音频）")
                upd { it.copy(rxPeer = tr("{0}（同一连接）", src.peerName), rxStatus = tr("已连接 {0}，等待音频…", src.peerName)) }
            }
        }
        if (now - lastPushMs > 60) rxFadeIn = true
        rxSrcMs = now
        lastPushMs = now
        // 变声正在运行（占着注入通道）：不能注入远端声音，改外放，免得「什么都听不到」
        val voiceChangerBusy = shizukuMode && MicInjector.liveOn && !injected && !injectStarting && !linkRxActive
        if (shizukuMode && !voiceChangerBusy) {
            if (rxSpeakerFallback) { rxSpeakerFallback = false; stopPlayback() }
            if (injected && MicInjector.liveOn) { pushInject(pcm); earback(pcm, src); return }
            if (!injected && !injectStarting && now - injectFailMs > 5000) {
                injectStarting = true
                main.post { injectStarting = false; startInject() }   // 绑定 Shizuku 服务等要在主线程
            }
        } else {
            if (voiceChangerBusy && !rxSpeakerFallback) {
                rxSpeakerFallback = true
                L.i("传音：变声正在运行，接收的声音不能注入，改为外放")
                upd { it.copy(rxStatus = tr("变声正在运行：接收的声音改为外放（停止变声后自动改回注入）")) }
            }
            if (playThread == null) startPlayback()
            playBuf.write(pcm)
        }
    }

    @Volatile private var rxIgnoreLogged = false

    /**
     * alpha.25 耳返规则：耳返 = 最终送进目标应用的那路。接收注入时放收到并注入的这路（例如电脑上第三方变声软件处理后传回的声音），
     * 而不是本机的变声 / 原声。代为变声回传的那路已在发送连接的 onPcm 里按 SRC_VC（带打点延迟）喂过，这里不重复。
     */
    private fun earback(pcm: ShortArray, src: Any) {
        if (LinkMonitor.mode == LinkMonitor.MODE_OFF) return
        val ms = src as? MmSession
        if (ms != null && vcReqNow && ms.peerCaps?.vcNode == true && (client as? MmTx)?.s === ms) return
        LinkMonitor.remote(pcm, LinkMonitor.SRC_RX, ms?.rttMs?.takeIf { it >= 0 }?.let { it / 2 + 10 } ?: -1, ms?.jitterMs ?: 0f, ms?.let { !it.rxViaUdp } ?: false)
    }

    /**
     * 注入路径：漂移裁剪 + 断流恢复淡入，然后推给 shell。第 5 轮：一直有声（音乐、连续说话）时不再等 1.5 s 才硬丢 10 ms，
     * 而是按偏差缩短等待、在有声段用 WSOLA 式拼接平滑丢 / 补 5–15 ms（MmDriftPush），连续音乐下 shell 缓冲不再越积越多。
     */
    private fun pushInject(pcm: ShortArray) {
        if (pcm.size != MmLink.FRAME) { MicInjector.livePush(pcm); return }
        rxPush.process(pcm) { o ->
            val f = if (rxFadeIn) o.copyOf().also { MmDsp.fadeIn(it, 0, minOf(it.size, SR * 5 / 1000)); rxFadeIn = false } else o
            MicInjector.livePush(f)
        }
    }

    private fun startInject() {
        val c = app ?: return
        if (!rxRun || (server?.peer == null && rxSrc !is MmSession)) return
        if (MicInjector.liveOn) {
            injectFailMs = System.currentTimeMillis()
            upd { it.copy(rxStatus = tr("变声正在运行：先停止变声，接收的声音才能注入")) }
            return
        }
        val (target, source) = targetProvider?.invoke() ?: (MicInjector.DEFAULT_TARGET to MediaRecorder.AudioSource.MIC)
        injectStarting = true
        MicInjector.modeLabel = tr("传音接收")
        val prime = rxTargetMs
        L.i("传音：开始注入远端音频 目标=${if (MicInjector.scopeAuto) "自动识别" else target} 预缓冲 ${prime}ms（随链路自适应）")
        upd { it.copy(rxStatus = tr("正在接管麦克风…")) }
        linkRxActive = true; shellPrimeMs = prime; rxPush.reset(); rxDrift.targetMs = prime
        MicInjector.startLive(c, target, 0f, source, external = true, primeMs = prime, rvcInShell = false, linkRx = true) { msg ->
            if (MicInjector.liveOn && !injected) {
                injected = true; injectStarting = false
                // 远端音频已经是对方处理好的：效果链旁路、耳返关
                Thread { runCatching { MicInjector.setFx(FxChain.neutral()); MicInjector.setMonitor(false) } }.start()
                upd { it.copy(rxInjecting = true, rxStatus = tr("正在注入：对方说话会替代你的麦克风")) }
            }
            if (!MicInjector.liveOn) {
                val was = injected
                if (!was) injectFailMs = System.currentTimeMillis()
                injected = false; injectStarting = false; linkRxActive = false
                if (was || msg.isNotEmpty()) upd { it.copy(rxInjecting = false, rxStatus = if (rxRun) msg else it.rxStatus) }
            }
        }
    }

    private fun stopInject(why: String) {
        if (!injected && !injectStarting) { linkRxActive = false; return }
        injected = false; injectStarting = false; linkRxActive = false
        if (MicInjector.liveOn) MicInjector.stopLive()
        MicInjector.modeLabel = null
        L.i("传音：停止注入（$why）")
        upd { it.copy(rxInjecting = false) }
    }

    private fun startPlayback() {
        playBuf.clear()
        val t = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val min = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val at = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(min, SR / 25 * 2)).setTransferMode(AudioTrack.MODE_STREAM).build()
            }.getOrNull() ?: return@Thread
            at.play()
            upd { it.copy(rxPlayback = true, rxStatus = if (rxSpeakerFallback) tr("变声正在运行：接收的声音改为外放（停止变声后自动改回注入）") else tr("正在外放播放（普通模式不能注入）")) }
            val b = ShortArray(MicYou.FRAME)
            try {
                while (rxRun && playThread === Thread.currentThread()) {
                    playBuf.read(b, b.size)
                    at.write(b, 0, b.size)
                }
            } finally { runCatching { at.stop() }; at.release() }
        }, "link-rx-play")
        playThread = t; t.start()
    }

    private fun stopPlayback() { playThread = null; playBuf.clear(); upd { it.copy(rxPlayback = false) } }

    /** 每秒刷新界面统计，每 5–10 s 写一行日志；3 s 没音频就停止注入、还原真麦 */
    private fun rxMonitor() {
        var lastLog = System.currentTimeMillis(); var firstLog = true; var lastPk = 0L; var lastLost = 0L
        var tick = 0
        var lastTargetLog = 0
        while (rxRun) {
            // 250 ms 一次：采样注入缓冲水位喂漂移裁剪、更新自适应目标；每秒刷新界面，每 5–10 s 写日志
            try { Thread.sleep(250) } catch (_: InterruptedException) { break }
            tick++
            if (server == null) break
            val s = rxView() ?: break
            val now = System.currentTimeMillis()
            val level = when {
                injected -> MicInjector.outState()?.second ?: -1
                playThread != null -> playBuf.sizeMs()
                else -> -1
            }
            if (injected && level >= 0) rxDrift.report(level, now)
            // 自适应目标：TCP（UDP 不通 / 隧道）时更高
            val tcp = (s as? MmRx)?.tcp ?: (s.transport == "TCP")
            val under = if (injected) MicInjector.underNow.coerceAtLeast(0) else playBuf.underruns
            val target = rxTarget.update(s.jitterMs, tcp, s.rttMs.coerceAtLeast(0), under, now)
            rxTargetMs = target
            playBuf.targetMs = target
            rxDrift.targetMs = target
            if (injected && kotlin.math.abs(target - shellPrimeMs) >= 10) {
                if (MicInjector.linkPrime(target)) shellPrimeMs = target
                else shellPrimeMs = target   // 旧 shell 不支持：不再反复尝试（目标仍用于 App 侧裁剪）
            }
            if (kotlin.math.abs(target - lastTargetLog) >= 20) {
                L.i("传音：接收缓冲目标 → ${target}ms（${if (tcp) "TCP" else "UDP"}，抖动 ${"%.1f".format(s.jitterMs)}ms，RTT ${s.rttMs}ms，断流补偿 ${rxTarget.boostMs}ms）")
                lastTargetLog = target
            }
            if (tick % 4 != 0) continue
            if ((injected || injectStarting) && now - lastPushMs > 3000) {
                stopInject(tr("3 秒没有收到音频，已恢复真麦"))
                upd { it.copy(rxStatus = tr("音频中断，已恢复真麦；恢复后自动重新接管")) }
            }
            if (playThread != null && now - lastPushMs > 3000) stopPlayback()
            // STATS.bufMs = 最近 1 s 待播放队列的谷底（注入：shell 输出缓冲；外放：播放缓冲）
            val bufMs = when {
                injected -> rxDrift.lowWaterMs.takeIf { it >= 0 } ?: level.coerceAtLeast(0)
                playThread != null -> playBuf.lowWaterMs()
                else -> 0
            }
            val rtt = s.rttMs
            val lat = if (s.packets > 0) bufMs + (if (rtt >= 0) rtt / 2 else 0) + 10 else -1
            if (rxProto == PROTO_MICYOU && s.opusPackets > 0 && s.opusPackets == s.packets && s.packets % 50 == 0L)
                upd { it.copy(rxStatus = tr("对方发送的是 Opus 编码，当前版本只支持 PCM（请用 MicMask 发送）")) }
            val rxSes = (s as? MmRx)?.c
            upd { it.copy(rxPackets = s.packets, rxLost = s.lost, rxBufMs = bufMs, rxLatency = lat, rxCrypto = rxSes?.let { m -> cryptoText(m) } ?: "",
                e2eMs = if (it.txOn) it.e2eMs else lat, e2eSrc = if (it.txOn) it.e2eSrc else tr("本机估计"), jitterMs = if (it.txOn) it.jitterMs else s.jitterMs) }
            if (s.peer != null && now - lastLog >= (if (firstLog) 5000 else 10000)) {
                val total = s.packets + s.lost
                L.i("传音：接收 ← ${s.peer}（${s.transport.ifEmpty { "?" }}，${if (rxProto == PROTO_MM) "自有协议" else "MicYou"}${s.extra}）包 ${s.packets}（+${s.packets - lastPk}）丢包 ${s.lost}（+${s.lost - lastLost}，" +
                    "${if (total > 0) "%.1f".format(s.lost * 100.0 / total) else "0.0"}%）乱序 ${s.reordered} 迟到 ${s.late} 抖动 ${"%.1f".format(s.jitterMs)}ms " +
                    "缓冲 ${bufMs}ms（目标 $target）RTT ${rtt}ms 延迟估计 ${lat}ms " +
                    (if (injected) "注入=是 断流 ${MicInjector.underNow} 漂移丢 ${rxPush.droppedSamples / 48}ms 补 ${rxPush.insertedSamples / 48}ms（有声段平滑 ${rxDrift.forced} 次）" else if (playThread != null) "外放${if (rxSpeakerFallback) "（变声占用注入）" else ""} 断流 ${playBuf.underruns} 裁剪 ${playBuf.trimmedMs}ms 补 ${playBuf.insertedMs}ms（平滑 ${playBuf.smoothOps} 次）PLC ${playBuf.plcFrames}" else "注入=否") +
                    (if (s.opusPackets > 0) " Opus包(未解) ${s.opusPackets}" else "") + (if (s.rejected > 0) " 拒收 ${s.rejected}" else ""))
                lastLog = now; firstLog = false; lastPk = s.packets; lastLost = s.lost
            }
        }
    }

    // ================================================================= 推理节点（第 5 轮：强机替弱机变声）

    /**
     * App 进程里的实时变声引擎（由 MainViewModel 按当前音色与 AI 设置提供；LinkHub 不依赖模型代码）。
     * 输入是请求方发来的原声（48 kHz 单声道），输出一块一块回调（块长 = 当前档位，约 250–500 ms）。
     */
    interface VcEngine {
        /** 加载模型并开始；阻塞到开始（或抛异常）。[out] 在合成线程回调变声结果 */
        fun start(onStage: (String) -> Unit, out: (ShortArray) -> Unit)
        /** [endPos] = 这帧结束处在请求方发送流里的样本位置（打点对齐用） */
        fun feed(pcm: ShortArray, endPos: Int)
        fun stop()
        /**
         * 推理前门限（第 6 轮）：[denoise] 输入降噪（本机 TorchGate）；[gateOn] 静音不推理（本机静音门限，静音块直接回静音）；
         * [vp] 请求方的声纹门限（null / 关 = 不用）。返回生效说明（日志 / 界面）
         */
        fun configure(denoise: Boolean, gateOn: Boolean, vp: MmVcVp?): String
        /** 每块推理完成回调：请求方位置 [inStart, inEnd)、开始 / 结束时刻（毫秒）、是否静音块、这块输出的写入起点（引擎输出计数） */
        var onBlock: ((inStart: Long, inEnd: Long, t0: Long, t1: Long, gated: Boolean, outW: Long) -> Unit)?
        /** 最近一块从输入到输出的推理延迟（ms） */
        val lagMs: Int
        /** 每块时长（ms） */
        val blockMs: Int
        val voice: String
    }
    @Volatile var vcEngineFactory: (() -> VcEngine?)? = null

    private class VcNode(val ses: MmSession, val eng: VcEngine) {
        @Volatile var run = true
        @Volatile var state = MmVcStat.LOADING
        /** 推理输出一块一块到（突发），按 10 ms 节拍匀速回传；水位 = 块长 + 80 ms（与本机变声的预缓冲同一规则），时钟漂移由共享漂移裁剪处理 */
        val out = MmPlayout(targetMs = 380, hardMs = 900)
        @Volatile var inFrames = 0L
        @Volatile var outFrames = 0L
        val t0 = System.currentTimeMillis()
        /** 第 6 轮：延迟打点、已写入回传缓冲的样本数、最近收到原声的时刻（空闲超时） */
        val timing = MmVcNodeTiming()
        @Volatile var written = 0L
        @Volatile var lastInMs = System.currentTimeMillis()
        @Volatile var cfgLine = ""
    }
    /** 请求方最近发来的声纹门限参数（第 6 轮） */
    @Volatile private var peerVp: MmVcVp? = null
    /** 弱机：本机的声纹门限参数（MainViewModel 提供；没开 / 没录入返回 null） */
    @Volatile var vcVoiceprint: (() -> MmVcVp?)? = null
    /** 弱机：端到端打点（第 6 轮） */
    private val vcTiming = MmVcTiming()
    /** 强机：对方超过这么久没发原声就结束节点、释放锁与模型 */
    const val NODE_IDLE_MS = 60_000L
    @Volatile private var vcNode: VcNode? = null

    fun vcNodeOn() = prefs()?.getBoolean("link_vc_node", false) ?: false
    /** alpha.25：「自动请对方变声」（高级，默认开）：本机「接收」开着时，连上开着「为对方变声」的设备就自动请它代为变声 */
    fun vcAutoOn() = prefs()?.getBoolean("link_vc_auto", true) ?: true
    fun setVcAuto(on: Boolean) {
        prefs()?.edit()?.putBoolean("link_vc_auto", on)?.apply()
        upd { it.copy(vcAuto = on) }
        L.i("传音：自动请对方变声 ${if (on) "开" else "关"}")
    }
    /** 当前发送连接是否在请求代为变声（发送线程维护；txIntent 用） */
    @Volatile private var vcReqNow = false
    /** 这条会话上对方撤掉过「为对方变声」（忙 / 失败 / 关了）：本会话不再请求，免得来回切 */
    @Volatile private var vcReqBlocked: MmSession? = null
    /** 发送目标在 mDNS 里广播的能力位（按设备 ID 前缀认；没搜到 = 0） */
    private fun targetCaps(t: TxTarget): Int = _state.value.devices.firstOrNull { it.proto == PROTO_MM && it.id.isNotEmpty() && t.id.isNotEmpty() && t.id.startsWith(it.id) }?.caps?.takeIf { it >= 0 }
        ?: _state.value.devices.firstOrNull { it.proto == PROTO_MM && it.host == t.host && it.port == t.port }?.caps?.takeIf { it >= 0 } ?: 0
    private fun nodeIntent(s: MmSession) = MmLink.CAP_RECV or MmLink.CAP_VC_NODE or (if (s.peerCaps?.vcReq == true) MmLink.CAP_SEND else 0)

    // ================================================================= 传音开关（alpha.25：恢复 alpha.17 的「发送」「接收」两张卡，去掉 round7 的四选一模式层）

    /** alpha.19–24 的模式编号，只用于迁移旧设置与回写（降级到旧版时有合理模式） */
    private const val MODE_SEND = 0
    private const val MODE_RECV = 1
    private const val MODE_VC_REQ = 2
    private const val MODE_VC_NODE = 3
    private const val LAYOUT = 25

    /**
     * 迁移一次旧设置（prefs link_layout < 25）：
     *  - alpha.19–24（有 link_mode）：发送变声 → 发送；接收注入 → 接收；请对方代为变声 → 发送 + 接收（代为变声改为自动请求）；为对方变声 → 只开「为对方变声」、接收关；
     *  - alpha.18 及更早（没有 link_mode）：保留 link_rx_want / link_vc_node，旧的「请对方代为变声」开关 → 接收也开。
     */
    private fun migrateLayout() {
        val sp = prefs() ?: return
        if (sp.getInt("link_layout", 0) >= LAYOUT) return
        var tx = true; var rx = sp.getBoolean("link_rx_want", false); var node = sp.getBoolean("link_vc_node", false)
        val from: String
        if (sp.contains("link_mode")) {
            val m = sp.getInt("link_mode", MODE_SEND).coerceIn(0, 3)
            from = listOf("发送变声", "接收注入", "请对方代为变声", "为对方变声")[m]
            when (m) {
                MODE_SEND -> { tx = true; rx = false; node = false }
                MODE_RECV -> { tx = false; rx = true; node = false }
                MODE_VC_REQ -> { tx = true; rx = true; node = false }
                else -> { tx = false; rx = false; node = true }
            }
        } else {
            from = "旧开关（rx=$rx node=$node req=${sp.getBoolean("link_vc_req", false)}）"
            if (sp.getBoolean("link_vc_req", false)) rx = true
        }
        sp.edit().putBoolean("link_tx_want", tx).putBoolean("link_rx_want", rx).putBoolean("link_vc_node", node).putInt("link_layout", LAYOUT).apply()
        L.i("传音：设置迁移 $from → 发送${if (tx) "开" else "关"} · 接收${if (rx) "开" else "关"} · 为对方变声${if (node) "开" else "关"}")
        writeLegacy()
    }

    /** 回写 alpha.19–24 认识的 link_mode / link_vc_req / link_vc_node，降级到旧版时有合理模式（新版自己不再读 link_mode） */
    private fun writeLegacy() {
        val sp = prefs() ?: return
        val rx = sp.getBoolean("link_rx_want", false); val node = sp.getBoolean("link_vc_node", false); val tx = sp.getBoolean("link_tx_want", true)
        val m = when { node && !rx -> MODE_VC_NODE; rx -> MODE_RECV; else -> MODE_SEND }
        if (sp.getInt("link_mode", -1) != m || sp.getBoolean("link_vc_req", true)) sp.edit().putInt("link_mode", m).putBoolean("link_vc_req", false).apply()
        if (tx && rx) { /* 旧版没有「同时收发」：回写为接收注入（旧版打开后只接收） */ }
    }

    /** 「接收」开关（界面）：开 = 打开监听并把收到的声音注入 / 外放；关 = 不再注入（「为对方变声」开着时监听端继续运行） */
    fun setReceive(on: Boolean) {
        if (on) { startReceive(user = true); return }
        setRxWanted(false); rxRetryGen++
        if (!rxRun) return
        if (vcNodeOn()) {
            stopInject(tr("接收已关闭")); stopPlayback()
            upd { it.copy(rxInjecting = false, rxPlayback = false, rxStatus = "") }
            L.i("传音：接收关（「为对方变声」开着，监听端继续运行，只是不再注入收到的声音）")
            reAdvertise(); syncTxIntent()
        } else stopReceive(user = true)
    }

    /** 发送页设备列表：能接收或能「为对方变声」的设备（mDNS 能力位；没广播的旧版 / 电脑版都列） */
    fun deviceFits(d: LinkDevice): Boolean = d.caps < 0 || d.caps and (MmLink.CAP_RECV or MmLink.CAP_VC_NODE) != 0

    /** 「为对方变声」开关变了而接收开着：重新广播 mDNS，让发送端看到最新能力位 */
    private fun reAdvertise() {
        val c = app ?: return
        if (!rxRun || rxProto != PROTO_MM) return
        unregisterNsd(); registerNsd(c)
    }

    /** 强机：「为对方变声」开关。开着时连到本机「接收」的设备若请求代为变声，就用本机当前音色推理后回传 */
    fun setVcNode(on: Boolean) {
        prefs()?.edit()?.putBoolean("link_vc_node", on)?.apply()
        writeLegacy()
        upd { it.copy(vcNode = on, vcNodeLine = if (on) it.vcNodeLine else "", vcServing = if (on) it.vcServing else "") }
        L.i("传音：为对方变声 ${if (on) "开" else "关"}${if (on && MicInjector.liveOn) "（本机也在变声：两路推理会抢算力）" else ""}")
        // alpha.25：「为对方变声」移到高级区、与「接收」独立：开它只打开监听端（不注入别人的声音）
        if (on && !rxRun) { startReceive(user = false); return }
        val s = (server as? MmRx)?.c
        if (on) { if (s != null && !s.closed) { s.updateIntent(nodeIntent(s)); if (s.peerCaps?.vcReq == true) startVcNode(s) } }
        else {
            stopVcNode(tr("已关闭为对方变声")); if (s != null && !s.closed) s.updateIntent(MmLink.CAP_RECV)
            if (!rxWanted() && rxRun) { stopReceive(user = false); return }
        }
        reAdvertise()
    }

    private fun onRxCaps(s: MmSession, c: MmCaps) {
        if (!vcNodeOn()) { if (c.vcReq) L.i("传音：「${s.peerName}」请求代为变声，但本机没开「为对方变声」"); return }
        s.updateIntent(nodeIntent(s))
        if (c.vcReq) startVcNode(s) else if (vcNode?.ses === s) stopVcNode(tr("对方取消了代为变声"))
    }

    private fun startVcNode(s: MmSession) {
        if (vcNode?.ses === s) return
        stopVcNode(tr("换了请求方"))
        val (cpu, temp, th) = sysLoad()
        // alpha.25：本机也在变声时不再拒绝（用户决定「提示、不禁止」）：两路推理同时跑会抢算力，界面高级区有提示
        if (MicInjector.liveOn && !linkRxActive) L.w("传音：为对方变声 本机实时变声也在运行：两路推理同时跑，可能卡顿（只提示，不拒绝）")
        val eng = runCatching { vcEngineFactory?.invoke() }.getOrNull()
        if (eng == null) {
            s.sendVc(MmVcStat(MmVcStat.FAILED, cpu, temp, 0, 0, "", th))
            upd { it.copy(vcServing = s.peerName, vcNodeLine = tr("本机还没有可用的音色：先在变声页下载或导入")) }
            s.updateIntent(MmLink.CAP_RECV)
            L.w("传音：为对方变声 失败：没有可用音色")
            return
        }
        val n = VcNode(s, eng); vcNode = n
        n.timing.reset()
        holdNode(true, s.peerName)
        Thread({ vcNodeLoop(n) }, "link-vc-node").apply { start() }
    }

    private fun stopVcNode(why: String) {
        val n = vcNode ?: return
        vcNode = null; n.run = false
        holdNode(false, "")
        runCatching { n.ses.sendVc(MmVcStat(MmVcStat.OFF, 0, -1000, 0, 0, n.eng.voice)) }
        upd { it.copy(vcServing = "", vcNodeLine = why) }
        L.i("传音：为对方变声 结束（$why），共收原声 ${n.inFrames * 10 / 1000}s、回传 ${n.outFrames * 10 / 1000}s")
    }

    private fun vcNodeLoop(n: VcNode) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val peer = n.ses.peerName
        L.i("传音：为对方变声 开始：「$peer」，音色 ${n.eng.voice}")
        upd { it.copy(vcServing = peer, vcNodeLine = tr("正在加载模型…")) }
        Thread({
            var lastLog = 0L
            while (n.run && !n.ses.closed) {
                val (cpu, temp, th) = sysLoad()
                val st = MmVcStat(n.state, cpu, temp, n.eng.lagMs, n.out.sizeMs(), n.eng.voice, th)
                n.ses.sendVc(st)
                if (n.state == MmVcStat.RUNNING) upd { it.copy(vcNodeLine = tr("推理 {0} ms · 回传缓冲 {1} ms · CPU {2}% · {3}", st.inferMs, st.bufMs, cpu, tempText(temp, th))) }
                val now = System.currentTimeMillis()
                if (n.state == MmVcStat.RUNNING && now - n.lastInMs > NODE_IDLE_MS) {
                    L.i("传音：为对方变声 空闲超时（「$peer」${NODE_IDLE_MS / 1000}s 没发来原声），结束并释放唤醒锁 / 模型")
                    stopVcNode(tr("空闲超时：对方 {0} 秒没有发来声音", NODE_IDLE_MS / 1000)); break
                }
                if (now - lastLog >= 10_000) {
                    lastLog = now
                    L.i("传音：为对方变声 → 「$peer」状态=${n.state} 音色 ${n.eng.voice} 块 ${n.eng.blockMs}ms 推理延迟 ${st.inferMs}ms 回传缓冲 ${st.bufMs}ms（目标 ${n.out.targetMs}，断流 ${n.out.underruns} 裁剪 ${n.out.trimmedMs}ms 补 ${n.out.insertedMs}ms）" +
                        " 收 ${n.inFrames} 帧 发 ${n.outFrames} 帧 RTT ${n.ses.rttMs}ms CPU ${cpu}% ${tempText(temp, th)}")
                }
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            }
        }, "link-vc-stat").apply { isDaemon = true; start() }
        try {
            n.eng.onBlock = { a, b, t0, t1, g, w -> n.timing.onBlock(a, b, t0, t1, g, w) }
            applyNodeCfg(n)
            n.eng.start({ stage -> upd { it.copy(vcNodeLine = stage) } }) { pcm -> n.out.write(pcm); n.written += pcm.size }
            n.out.targetMs = n.eng.blockMs + 80
            n.lastInMs = System.currentTimeMillis()
            n.state = MmVcStat.RUNNING
            L.i("传音：为对方变声 模型就绪（${(System.currentTimeMillis() - n.t0) / 1000.0}s），块 ${n.eng.blockMs}ms，回传缓冲目标 ${n.out.targetMs}ms")
            val f = ShortArray(MmLink.FRAME)
            var next = System.nanoTime()
            while (n.run && !n.ses.closed) {
                n.out.read(f, f.size)
                n.ses.sendPcm(f); n.outFrames++
                for (mk in n.timing.onSent(n.written - n.out.size(), n.ses.txPos)) n.ses.sendVcMark(mk)
                next += 10_000_000L
                val w = next - System.nanoTime()
                if (w > 0) Thread.sleep(w / 1_000_000, (w % 1_000_000).toInt()) else if (w < -200_000_000L) next = System.nanoTime()
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            n.state = MmVcStat.FAILED
            val (cpu, temp, th) = sysLoad()
            runCatching { n.ses.sendVc(MmVcStat(MmVcStat.FAILED, cpu, temp, 0, 0, n.eng.voice, th)) }
            upd { it.copy(vcNodeLine = tr("推理启动失败：{0}", t.message ?: t.javaClass.simpleName)) }
            runCatching { if (!n.ses.closed) n.ses.updateIntent(MmLink.CAP_RECV) }
            L.e("传音：为对方变声 推理失败", t)
        } finally {
            runCatching { n.eng.stop() }
            if (vcNode === n) { vcNode = null; upd { it.copy(vcServing = "") } }
        }
    }

    /** 弱机：每秒刷新对方节点状态，每 10 s 写一行延迟统计 */
    private var vcLastUi = 0L
    private var vcLastLog = 0L
    private fun vcStatTick(s: MmSession?, now0: Long) {
        if (s == null || now0 - vcLastUi < 1000) return
        vcLastUi = now0
        val v = s.peerVc?.takeIf { now0 - s.peerVcMs < 6000 }
        val line = when {
            v == null -> if (s.peerCaps?.vcNode == true) tr("对方已开「为对方变声」，等待状态…") else ""
            v.state == MmVcStat.LOADING -> tr("对方正在加载音色…")
            v.state == MmVcStat.BUSY -> tr("对方正在自己变声，暂时不能代为变声")
            v.state == MmVcStat.FAILED -> tr("对方推理启动失败（没有音色或模型出错）")
            v.state == MmVcStat.OFF -> tr("对方已停止代为变声")
            else -> tr("{0} · 推理 {1} ms · 对方 CPU {2}% · {3}", v.voice.ifEmpty { "?" }, v.inferMs, v.cpuPct, tempText(v.tempDeci, v.thermal))
        }
        if (line != _state.value.vcPeer) upd { it.copy(vcPeer = line) }
        if (now0 - vcLastLog >= 10_000 && v != null) {
            vcLastLog = now0
            val rtt = s.rttMs.coerceAtLeast(0)
            val rxBuf = _state.value.rxBufMs
            // 端到端估计：本机采集 10 + 上行 RTT/2 + 对方推理延迟（含块长）+ 对方回传缓冲 + 下行 RTT/2 + 本机接收 / 注入缓冲
            val e2e = 10 + rtt + v.inferMs + v.bufMs + rxBuf
            L.i("传音：代为变声 延迟 估计端到端 ${e2e}ms = 采集 10 + RTT $rtt + 对方推理 ${v.inferMs} + 对方回传缓冲 ${v.bufMs} + 本机接收缓冲 $rxBuf；" +
                "对方状态=${v.state} 音色 ${v.voice} CPU ${v.cpuPct}% ${tempText(v.tempDeci, v.thermal)}；本机发 ${s.txPackets} 帧 收 ${s.rxPackets} 帧 丢 ${s.rxLost}")
            // 第 6 轮：打点实测（请求方发出 → 请求方收到回传；不含本机采集 10 ms 与接收 / 注入缓冲）
            L.i("传音：代为变声 实测 ${vcTiming.summary()}；到目标应用 ≈ 实测 + 采集 10 + 本机接收缓冲 $rxBuf；耳返 ${LinkMonitor.label()} ${LinkMonitor.latencyMs}ms")
        }
    }

    // ================================================================= 第 6 轮：加密状态、端到端、耳返、节点门限与保活

    /** 隧道内不加密（prefs link_plain，默认关） */
    fun plainOn() = prefs()?.getBoolean("link_plain", false) ?: false
    fun setPlain(on: Boolean) {
        prefs()?.edit()?.putBoolean("link_plain", on)?.apply()
        upd { it.copy(plainOn = on) }
        L.i("传音：隧道内不加密 ${if (on) "开（只对经 VPN / tailnet 隧道的连接生效，双方都开才明文）" else "关"}（下次连接生效）")
    }
    /** 耳返模式（prefs link_mon；没设过时跟随「实时耳返」开关：开 → 自动，关 → 关） */
    fun monMode(): Int = prefs()?.let { p -> if (p.contains("link_mon")) p.getInt("link_mon", 0).coerceIn(0, 2) else if (p.getBoolean("monitor", false)) LinkMonitor.MODE_AUTO else LinkMonitor.MODE_OFF } ?: 0
    fun setMonMode(m: Int) {
        prefs()?.edit()?.putInt("link_mon", m)?.apply()
        LinkMonitor.mode = m; if (m == LinkMonitor.MODE_OFF) LinkMonitor.stop()
        upd { it.copy(monMode = m) }
        L.i("传音：耳返 → ${when (m) { 1 -> "自动（远端回传优先，没有时本地原声）"; 2 -> "只听远端回传"; else -> "关" }}")
        syncTxIntent()
    }
    fun setOverlay(on: Boolean) { prefs()?.edit()?.putBoolean("link_overlay", on)?.apply(); upd { it.copy(overlay = on) } }
    fun setVcNodeCfg(dn: Int = _state.value.vcNodeDn, gate: Boolean = _state.value.vcNodeGate, vp: Boolean = _state.value.vcNodeVp) {
        prefs()?.edit()?.putInt("link_vc_dn", dn)?.putBoolean("link_vc_gate", gate)?.putBoolean("link_vc_vp", vp)?.apply()
        upd { it.copy(vcNodeDn = dn, vcNodeGate = gate, vcNodeVp = vp) }
        vcNode?.let { applyNodeCfg(it) }
    }
    /** 本机输入降噪设置（MainViewModel 提供，「跟随本机」用） */
    @Volatile var localDenoise: (() -> Boolean)? = null

    private fun applyNodeCfg(n: VcNode) {
        val st = _state.value
        val dn = when (st.vcNodeDn) { 1 -> true; 2 -> false; else -> localDenoise?.invoke() ?: false }
        val vp = peerVp?.takeIf { st.vcNodeVp && it.on && it.emb.isNotEmpty() }
        val line = runCatching { n.eng.configure(dn, st.vcNodeGate, vp) }.getOrElse { "配置失败：${it.message}" }
        n.cfgLine = line
        L.i("传音：为对方变声 推理前处理：$line")
    }

    /** 加密状态说明 */
    fun cryptoText(s: MmSession): String = if (s.plain) tr("未加密（{0} 隧道内）", s.tunnel) else tr("已加密")

    /** 发送侧每秒：加密状态、端到端、耳返 */
    private fun txUiTick(m: MmSession?, now: Long) {
        if (m == null) return
        val vc = vcReqNow && m.peerCaps?.vcNode == true
        val (e2e, src) = when {
            vc -> vcTiming.currentMs(now).let { if (it >= 0) (it + 10 + _state.value.rxBufMs) to tr("代为变声实测") else -1 to "" }
            m.monLatencyMs >= 0 && now - m.lastAudioMs < 3000 -> m.monLatencyMs / 2 + 10 to tr("监听流往返 / 2")
            else -> (m.peerStats?.latencyMs ?: -1).let { if (it >= 0) (it + 10) to tr("对方估计") else -1 to "" }
        }
        val seg = if (vc) vcTiming.window().filter { now - it.atMs < 3000 }.let { w -> if (w.isEmpty()) "" else
            tr("上行 {0} · 凑块 {1} · 推理 {2} · 回传缓冲 {3} · 下行 {4} ms", mmPct(w.map { it.up }, .5), mmPct(w.map { it.wait }, .5), mmPct(w.map { it.infer }, .5), mmPct(w.map { it.outBuf }, .5), mmPct(w.map { it.down }, .5)) } else ""
        val hint = if (m.tunnel.isNotEmpty() && !m.plain && !plainOn()) tr("这条连接经 {0} 隧道：可在「高级」打开「隧道内不加密」，省去音频加解密", m.tunnel)
            else if (plainOn() && m.tunnel.isEmpty()) tr("这条连接不经 VPN 隧道（局域网 / 公网直连），已保持加密") else ""
        upd { it.copy(txCrypto = cryptoText(m), e2eMs = e2e, e2eSrc = src, vcSegLine = seg, monSrc = if (LinkMonitor.src != LinkMonitor.SRC_NONE) LinkMonitor.label() else "",
            monMs = LinkMonitor.latencyMs, jitterMs = m.jitterMs, tunnelHint = hint) }
    }

    @Volatile private var nodeWake: android.os.PowerManager.WakeLock? = null
    @Volatile private var nodeWifi: WifiManager.WifiLock? = null
    /**
     * 强机保活（第 6 轮）：作为节点时另持一把 CPU 唤醒锁 + Wi-Fi 高性能锁（推理与回传不能被休眠打断），并刷新前台服务通知
     * 「正在为 X 变声」；节点结束（断开、空闲超时、关开关）立即释放。
     */
    private fun holdNode(on: Boolean, peer: String) {
        val c = app ?: return
        if (on) {
            runCatching {
                if (nodeWake == null) nodeWake = (c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "MicMask:vcnode").apply { setReferenceCounted(false); acquire(4 * 3600_000L) }
                if (nodeWifi == null) nodeWifi = (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                    .createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MicMask:vcnode").apply { setReferenceCounted(false); acquire() }
                L.i("传音：为对方变声 保活：已持有唤醒锁 + Wi-Fi 锁（为「$peer」变声）")
            }.onFailure { L.w("传音：为对方变声 保活锁失败：${it.message}") }
        } else {
            nodeWake?.let { w -> runCatching { if (w.isHeld) w.release() } }; nodeWake = null
            nodeWifi?.let { w -> runCatching { if (w.isHeld) w.release() } }; nodeWifi = null
            L.i("传音：为对方变声 保活锁已释放")
        }
        LinkService.start(c)   // 刷新通知（正在为 X 变声 / 恢复普通）
    }

    private fun tempText(tempDeci: Int, thermal: Int): String =
        (if (tempDeci > -1000) tr("电池 {0}°C", "%.1f".format(tempDeci / 10f)) else tr("温度未知")) +
            (if (thermal >= 0) " · " + when (thermal) { 0 -> tr("温控正常"); 1 -> tr("轻微发热"); 2 -> tr("温控中等"); 3 -> tr("温控严重"); else -> tr("温控紧急") } else "")

    private var cpuT0 = 0L; private var wallT0 = 0L; private var cpuLast = 0
    /** 本机负载：App 进程 CPU 占用（单核 = 100%）、电池温度 ×10、系统温控状态（API 29+，否则 −1） */
    @Synchronized fun sysLoad(): Triple<Int, Int, Int> {
        val c = app ?: return Triple(0, -1000, -1)
        val cpu = android.os.Process.getElapsedCpuTime(); val wall = android.os.SystemClock.elapsedRealtime()
        if (wallT0 > 0 && wall - wallT0 >= 500) { cpuLast = ((cpu - cpuT0) * 100 / (wall - wallT0)).toInt(); cpuT0 = cpu; wallT0 = wall }
        else if (wallT0 == 0L) { cpuT0 = cpu; wallT0 = wall }
        val temp = runCatching { c.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) }.getOrNull()
            ?.takeIf { it != Int.MIN_VALUE } ?: -1000
        val th = if (Build.VERSION.SDK_INT >= 29) runCatching { (c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).currentThermalStatus }.getOrDefault(-1) else -1
        return Triple(cpuLast, temp, th)
    }
    /** 强机界面：本机负载一行 */
    fun loadText(): String { val (cpu, t, th) = sysLoad(); return tr("本机 CPU {0}% · {1}", cpu, tempText(t, th)) }

    /** 全部停止（App 退出、通知栏「停止」） */
    fun stopAll() { stopSend(); stopReceive(); stopDiscovery() }

    /** 剪贴板文字里找 6 位配对码（允许「123 456」「123-456」写法）；找不到返回空 */
    fun findCode(text: CharSequence?): String {
        if (text.isNullOrEmpty() || text.length > 200) return ""
        return Regex("(?<!\\d)(\\d{3})[ -]?(\\d{3})(?!\\d)").find(text)?.let { it.groupValues[1] + it.groupValues[2] } ?: ""
    }
}
