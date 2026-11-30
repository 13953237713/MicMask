package com.taocrypt.micmask.link

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import com.taocrypt.micmask.L
import com.taocrypt.micmask.tr
import com.taocrypt.micmask.ts.TsInterfaces
import com.taocrypt.micmask.ts.TsLinkAdapter
import com.taocrypt.micmask.ts.TsNode
import com.taocrypt.micmask.ts.TsPeer
import com.taocrypt.micmask.ts.TsPlugin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 远程连接（Tailscale，实验）界面状态 */
data class TsUi(
    val enabled: Boolean = false,
    val phase: Int = LinkTailscale.OFF,
    val message: String = "",
    val progress: Float = -1f,
    val loginUrl: String? = null,
    val ips: List<String> = emptyList(),
    val selfName: String = "",
    val tailnet: String = "",
    val peers: List<TsPeer> = emptyList(),
    val pluginVersion: String = "",
    val health: List<String> = emptyList(),
)

/**
 * 手机端「远程连接（Tailscale，实验）」（第 5 轮，与电脑版 DeskTailscale 同一套做法）：
 *  - 插件**在线下载、不内置**：按 GitHub Release「[PLUGIN_TAG]」的 manifest.json 下载 android-arm64-v8a 的 .so 到 App 私有目录
 *    （filesDir/plugins/tailscale/<版本>/），下载顺序与应用内更新相同（用户镜像 / 直连与候选镜像测速），按清单里的 SHA-256 与大小校验，
 *    加载前再校验一次；清单优先直连 GitHub，直连不通时要求至少两个镜像返回完全相同的清单。Release 未发布（404）时提示「插件尚未发布」。
 *  - 登录：节点给出 login.tailscale.com 网址，用系统浏览器打开；也支持自建 Headscale（控制服务器地址）。遥测上传关（插件默认）。
 *  - Android 不能在 Go 里枚举网卡：启动后与每次网络变化时把 java.net 网卡列表交给插件（setInterfaces）。
 *  - 接入共享协议：在线后把插件侧共用的 [TsLinkAdapter] 设为 [TsBridge.current] → 本机 tailnet 地址并入「本机地址」与二维码，
 *    接收端口经 expose 暴露到 tailnet，发送连 tailnet 地址时经插件 dial 的本机端口；发送卡列出 tailnet 里的设备（tailnet 没有组播，搜不到 mDNS）。
 *  - 节点跑在 App 进程里，靠传音的前台服务保活；App 被冻结 / 杀掉时 tailnet 连接会断（见 plugins/tailscale/README.md「Android 注意事项」）。
 */
@SuppressLint("StaticFieldLeak")
object LinkTailscale {
    /** 插件 Release 标签（发插件时改这里，与电脑版 DeskTailscale.PLUGIN_TAG 一致；暂无该 Release 时界面显示「插件尚未发布」） */
    const val PLUGIN_TAG = "ts-plugin-v0.1.0"
    const val MANIFEST_GH = "https://github.com/Taocrypt/MicMask/releases/download/$PLUGIN_TAG/manifest.json"
    const val TERMS = "https://tailscale.com/terms"
    const val PRIVACY = "https://tailscale.com/privacy-policy"

    const val OFF = 0; const val CHECKING = 1; const val NOT_PUBLISHED = 2; const val DOWNLOADING = 3; const val STARTING = 4
    const val NEEDS_LOGIN = 5; const val RUNNING = 6; const val ERROR = 7

    private val _state = MutableStateFlow(TsUi())
    val state: StateFlow<TsUi> = _state
    private fun upd(f: (TsUi) -> TsUi) { synchronized(this) { _state.value = f(_state.value) } }

    @Volatile private var app: Context? = null
    @Volatile private var node: TsNode? = null
    @Volatile private var adapter: TsLinkAdapter? = null
    @Volatile private var gen = 0
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private fun log(m: String) = L.i("传音：Tailscale：$m")
    private fun prefs() = app?.let { com.taocrypt.micmask.Prefs.main(it) }

    val consented: Boolean get() = prefs()?.getBoolean("ts_consent", false) ?: false
    fun setConsented(v: Boolean) { prefs()?.edit()?.putBoolean("ts_consent", v)?.apply() }
    val controlUrl: String get() = prefs()?.getString("ts_control", "") ?: ""
    fun setControlUrl(v: String) { prefs()?.edit()?.putString("ts_control", v.trim())?.apply() }
    private val dir: File get() = File(app!!.filesDir, "plugins/tailscale").apply { mkdirs() }
    private val stateDir get() = File(dir, "state")

    /** 本机能不能用（只有 arm64 手机有插件版本） */
    fun supported(): Boolean = TsPlugin.platformId() != null

    /** App 启动（LinkHub.init）：上次开着且插件已下载过 → 后台启动节点（不联网下载） */
    fun init(ctx: Context) {
        if (app != null) return
        app = ctx.applicationContext
        val on = prefs()?.getBoolean("ts_on", false) ?: false
        upd { it.copy(enabled = on) }
        if (on && TsPlugin.installed(dir) != null) { val g = ++gen; Thread({ runCatching { bringUp(g, false) }.onFailure { fail(g, it) } }, "mm-ts").apply { isDaemon = true; start() } }
    }

    /** tailnet 地址或名字（规则在共享适配层） */
    fun isTailnet(host: String): Boolean = TsLinkAdapter.isTailnet(host, _state.value.peers)

    /** 用户打开开关（已同意说明）：没装插件就下载，然后启动节点 */
    fun enable() {
        if (app == null) return
        prefs()?.edit()?.putBoolean("ts_on", true)?.apply()
        upd { it.copy(enabled = true, phase = CHECKING, message = tr("正在检查插件…")) }
        val g = ++gen
        Thread({ runCatching { bringUp(g, true) }.onFailure { fail(g, it) } }, "mm-ts").apply { isDaemon = true; start() }
    }

    /** 关掉：停节点（保留登录状态与插件，下次打开不用重新下载 / 登录） */
    fun disable() {
        prefs()?.edit()?.putBoolean("ts_on", false)?.apply(); gen++
        val b = node
        dropAdapter(); unwatchNet()
        upd { TsUi(enabled = false, pluginVersion = it.pluginVersion) }
        LinkHub.refreshIps()
        if (b != null) Thread({ runCatching { b.stop() }.onFailure { log("停止出错：${it.message}") }; log("已停止（登录状态保留）") }, "mm-ts-stop").apply { isDaemon = true; start() }
    }

    /** 登出 tailnet 并删除插件与状态文件（已加载的 .so 要重启 App 后才从磁盘删掉） */
    fun logoutAndRemove() {
        val b = node
        disable()
        setConsented(false)
        Thread({
            runCatching { b?.logout(true) }.onFailure { log("登出出错：${it.message}") }
            runCatching { TsPlugin.uninstall(dir, keepState = false) }
            log("已登出并删除插件文件")
        }, "mm-ts-logout").apply { isDaemon = true; start() }
    }

    private fun fail(g: Int, t: Throwable) {
        if (g != gen) return
        upd { it.copy(phase = ERROR, progress = -1f, message = t.message ?: t.javaClass.simpleName) }
        L.w("传音：Tailscale：出错：${t.javaClass.simpleName}: ${t.message}")
    }

    private fun dropAdapter() {
        TsBridge.current = TsBridge.None
        adapter?.clear(); adapter = null
    }

    class NotPublished : Exception("not published")

    private fun bringUp(g: Int, allowDownload: Boolean) {
        val ctx = app ?: return
        var b = TsPlugin.loadedOrNull()
        if (b == null) {
            val have = TsPlugin.installed(dir)
            if (have != null && !allowDownload) b = TsPlugin.load(have)
            else {
                upd { it.copy(phase = CHECKING, message = tr("正在检查插件…")) }
                val m = try { fetchManifest() } catch (e: NotPublished) {
                    if (have != null) null else {
                        if (g == gen) upd { it.copy(phase = NOT_PUBLISHED, message = tr("插件尚未发布（{0}）。发布后再打开这个开关即可下载。", PLUGIN_TAG)) }
                        log("清单 404：插件尚未发布"); return
                    }
                }
                if (g != gen) return
                b = if (m == null) TsPlugin.load(have!!) else {
                    val a = m.forThisDevice() ?: throw IllegalStateException(tr("插件没有这台手机的版本（{0}，只支持 64 位 arm64）", System.getProperty("os.arch") ?: "?"))
                    if (have != null && have.version == m.version && have.sha256 == a.sha256) TsPlugin.load(have) else {
                        upd { it.copy(phase = DOWNLOADING, progress = 0f, message = tr("正在测速…")) }
                        val order = runCatching { kotlinx.coroutines.runBlocking { com.taocrypt.micmask.update.Updater.plan(ctx, a.urls.first()) } }.getOrDefault(listOf(null))
                        val urls = (order.map { com.taocrypt.micmask.update.Updater.mirrorUrl(it, a.urls.first()) } + a.urls).distinct()
                        log("下载插件 ${a.file}（${a.size} 字节，sha256 ${a.sha256.take(12)}…），来源 ${urls.size} 个")
                        upd { it.copy(message = tr("正在下载插件（约 {0} MB）…", "%.1f".format(a.size / 1048576.0))) }
                        val inst = TsPlugin.install(dir, m, a.copy(urls = urls), { done, total -> upd { it.copy(progress = if (total > 0) done.toFloat() / total else -1f) } }, { g == gen })
                        log("插件已下载并校验 SHA-256：${inst.file.name}（${inst.version}）")
                        TsPlugin.load(inst)
                    }
                }
            }
        }
        if (g != gen) return
        node = b
        val ver = runCatching { b.pluginVersion }.getOrDefault("?")
        runCatching { b.setLogFile(File(ctx.filesDir, "logs/tailscale-plugin.log").also { it.parentFile?.mkdirs() }.path) }
        upd { it.copy(phase = STARTING, progress = -1f, pluginVersion = ver, message = tr("正在启动节点…")) }
        val host = TsLinkAdapter.hostName(LinkHub.deviceName(), "micmask-phone")
        val url = b.start(stateDir.path, host, null, controlUrl.ifBlank { null }, ephemeral = false, waitMs = 15_000)
        runCatching { b.setInterfaces(TsInterfaces.currentJson()) }
        watchNet(b)
        log("节点启动（插件 $ver，主机名 $host${if (controlUrl.isNotBlank()) "，控制服务器 $controlUrl" else ""}，遥测上传 关）" + (if (url != null) "，需要登录" else ""))
        poll(g, b)
    }

    /** 网络变化时把网卡列表交给插件（Android 上 Go 自己枚举不了） */
    private fun watchNet(b: TsNode) {
        val cm = app?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        unwatchNet()
        val cb = object : ConnectivityManager.NetworkCallback() {
            private fun push() { runCatching { b.setInterfaces(TsInterfaces.currentJson()) }; LinkHub.refreshIps() }
            override fun onAvailable(network: Network) = push()
            override fun onLost(network: Network) = push()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = push()
        }
        runCatching { cm.registerDefaultNetworkCallback(cb); netCb = cb }.onFailure { log("网络监听注册失败：${it.message}") }
    }

    private fun unwatchNet() {
        val cb = netCb ?: return; netCb = null
        runCatching { (app?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.unregisterNetworkCallback(cb) }
    }

    /** 状态轮询：登录前 2 秒一次，在线后 5 秒一次（含 peers） */
    private fun poll(g: Int, b: TsNode) {
        var wasRunning = false
        while (g == gen) {
            val st = runCatching { b.status(withPeers = true) }.getOrElse { fail(g, it); return }
            if (g != gen) return
            val peers = st.peers.sortedWith(compareByDescending<TsPeer> { it.online }.thenBy { it.name })
            upd { it.copy(ips = st.ips, selfName = st.self ?: "", tailnet = st.tailnet ?: "", health = st.health, peers = peers) }
            when {
                st.running -> {
                    upd { it.copy(phase = RUNNING, loginUrl = null, message = "") }
                    if (!wasRunning) { wasRunning = true; onRunning(b) }
                }
                st.loginUrl != null -> upd { it.copy(phase = NEEDS_LOGIN, loginUrl = st.loginUrl, message = tr("需要登录 Tailscale：点「在浏览器中登录」")) }
                else -> upd { it.copy(phase = STARTING, message = st.error ?: tr("正在连接控制服务器（{0}）…", st.state)) }
            }
            if (wasRunning && !st.running) { wasRunning = false; dropAdapter(); LinkHub.refreshIps(); log("掉线（${st.state}）") }
            try { Thread.sleep(if (!st.running) 2000 else 5000) } catch (_: InterruptedException) { return }
        }
    }

    private fun onRunning(b: TsNode) {
        dropAdapter()
        val a = TsLinkAdapter(b, running = { _state.value.phase == RUNNING }, ips = { _state.value.ips }, peers = { _state.value.peers }, log = { log(it) })
        adapter = a
        TsBridge.current = a
        val s = _state.value
        log("在线：tailnet ${s.tailnet.ifEmpty { "?" }}，本机 ${s.ips.joinToString()}（${s.selfName}），peers ${s.peers.size}")
        LinkHub.refreshIps()
        // 接收已开着（端口先于插件监听）：补一次暴露；之后开接收时由共享协议的 MmLinkServer.start 调 expose
        if (LinkHub.state.value.rxOn && LinkHub.proto == LinkHub.PROTO_MM)
            runCatching { if (a.expose(MmLink.DEFAULT_PORT)) log("端口 ${MmLink.DEFAULT_PORT} 已暴露到 tailnet（TCP + UDP）") }.onFailure { log("暴露端口失败：${it.message}") }
    }

    // ------------------------------------------------------------ 清单

    private fun get(url: String, timeoutMs: Int): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs; c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "MicMask-Android/${com.taocrypt.micmask.BuildConfig.VERSION_NAME}")
        try {
            val code = c.responseCode
            if (code != 200) return code to ""
            if (c.contentType?.startsWith("text/html") == true) return -2 to ""
            return code to c.inputStream.use { ins -> val o = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); while (o.size() < (1 shl 20)) { val n = ins.read(buf); if (n < 0) break; o.write(buf, 0, n) }; String(o.toByteArray(), Charsets.UTF_8) }
        } finally { c.disconnect() }
    }

    /** 直连 GitHub 取清单；404 = 未发布。直连不通时要两个不同镜像给出相同内容（防止单个镜像篡改 sha256） */
    private fun fetchManifest(gh: String = MANIFEST_GH): TsPlugin.Manifest {
        val ctx = app!!
        val direct = runCatching { get(gh, 8000) }
        direct.getOrNull()?.let { (code, body) ->
            if (code == 200) return TsPlugin.parseManifest(body)
            if (code == 404) throw NotPublished()
        }
        log("直连取清单失败（${direct.exceptionOrNull()?.message ?: "HTTP " + direct.getOrNull()?.first}），改用镜像（需两个镜像一致）")
        val got = ConcurrentHashMap<String, String>()
        val mirrors = (com.taocrypt.micmask.update.Updater.userMirrors(ctx) +
            runCatching { kotlinx.coroutines.runBlocking { com.taocrypt.micmask.update.Updater.mirrorCandidates(ctx) } }.getOrDefault(com.taocrypt.micmask.update.Updater.BUILTIN_MIRRORS)).distinct()
        val ts = mirrors.map { m -> Thread({ runCatching { get(com.taocrypt.micmask.update.Updater.mirrorUrl(m, gh), 8000) }.getOrNull()?.let { (c, b) -> if (c == 200 && b.isNotBlank()) got[m] = b else if (c == 404) got[m] = "404" } }, "mm-ts-mf").apply { isDaemon = true; start() } }
        ts.forEach { it.join(10_000) }
        val best = got.values.groupingBy { it }.eachCount().maxByOrNull { it.value }
        if (best != null && best.value >= 2) { if (best.key == "404") throw NotPublished(); return TsPlugin.parseManifest(best.key) }
        throw IllegalStateException(tr("取不到插件清单：GitHub 直连不通，镜像结果不足以确认（{0} 个镜像有响应）", got.size))
    }
}
