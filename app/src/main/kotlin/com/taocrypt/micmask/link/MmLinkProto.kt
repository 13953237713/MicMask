package com.taocrypt.micmask.link

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException

/*
 * MicMask Link v1 线上格式（纯 Kotlin，不依赖 Android；手机端与电脑端共用，规范见 docs/link-protocol.md）。
 *
 * TCP（默认 47310）：每帧 = u16 BE 长度（含类型字节，≤ 65535）| u8 类型 | 内容
 *   握手前（明文）：HELLO(0x01) → HELLO(0x01) → PAKE(0x02, A→B) → PAKE(0x02, B→A) → CONFIRM(0x03, A→B) → CONFIRM(0x03, B→A)
 *   握手后：SEALED(0x10) = u64 BE 计数 | AES-GCM(内层消息)；内层 = u8 消息类型 | 内容（CAPS/PING/PONG/STATS/BYE/AUDIO/UDP_OK）
 *   任一时刻：ERROR(0x7F) = u8 错误码 | UTF-8 说明（明文，只在握手失败时发）
 * UDP（与 TCP 同端口号）：数据报 = 明文头（AAD）| AES-GCM(内容)‖tag
 *   头 = "MA"(2) | ver(1) | 类型(1) | connId(4) | 包号 pn(4, 每方向递增，作 nonce)
 *   音频（类型 1）头后追加：seq(4) | ts(4, 发送端 48 kHz 样本计数) | codec(1) | flags(1) | 样本数(2)，加密内容 = 编码后的音频
 *   探测（类型 2）/ 探测回应（类型 3）：加密内容 = u64 发送时刻毫秒
 */
object MmLink {
    const val VERSION = 1
    const val MIN_VERSION = 1
    const val DEFAULT_PORT = 47310
    const val MDNS_TYPE = "_micmask._tcp"
    val MAGIC = "MMLK".toByteArray(Charsets.US_ASCII)
    const val SR = 48000
    const val FRAME = 480            // 10 ms
    const val MAX_FRAME = 65535

    // TCP 帧类型
    const val T_HELLO = 0x01
    const val T_PAKE = 0x02
    const val T_CONFIRM = 0x03
    const val T_SEALED = 0x10
    /** 不加密模式（第 6 轮）：TCP 上的明文音频 = 内层 M_AUDIO 原样（不进 SEALED、不占控制计数）。只在双方都声明 [CAP_PLAIN] 时出现 */
    const val T_PLAIN_AUDIO = 0x11
    const val T_ERROR = 0x7F

    // 内层消息类型
    const val M_CAPS = 0x20
    const val M_PING = 0x21
    const val M_PONG = 0x22
    const val M_STATS = 0x23
    const val M_BYE = 0x24
    const val M_AUDIO = 0x25         // 音频走 TCP（USB/adb reverse 或 UDP 不通时）
    const val M_UDP_OK = 0x26
    const val M_VC = 0x27            // 推理节点状态（第 5 轮）：u8 状态 | u16 CPU% | u16 温度×10+1000 | u16 推理耗时 ms | u16 节点侧缓冲 ms | str8 音色
    const val M_VC_MARK = 0x28       // 推理节点延迟打点（第 6 轮）：见 [MmVcMark]
    const val M_VC_VP = 0x29         // 请求方的声纹门限参数（第 6 轮）：见 [MmVcVp]

    // 错误码
    const val E_VERSION = 1
    const val E_BAD_CODE = 2
    const val E_BUSY = 3
    const val E_PROTOCOL = 4

    // codec
    const val CODEC_PCM16 = 0
    const val CODEC_OPUS = 1

    // 能力位
    const val CAP_SEND = 1           // 本端会发音频
    const val CAP_RECV = 2           // 本端想收音频
    const val CAP_OPUS = 4           // 支持 Opus
    const val CAP_PCM = 8            // 支持 PCM16
    /**
     * 本端 CAPS 里的 preferCodec 同时是「接收偏好」，请发送方照它选编码（2.1.1-alpha.13 起新版恒置位）。
     * 旧版不认识这一位（忽略未知位），照旧按发送方自己的偏好发，所以线格式与互通性不变。
     */
    const val CAP_PREF_RX = 16
    /**
     * 推理节点（第 5 轮，强机替弱机变声）：本端开着「为对方变声」，对方声明了 [CAP_VC_REQ] 时，把它发来的原声做 RVC 推理，
     * 结果在同一条会话回传（本端意图里同时带 CAP_SEND），并每 2 s 发一次 [M_VC] 状态（负载 / 温度 / 推理耗时）。
     */
    const val CAP_VC_NODE = 32
    /**
     * 请对方代为变声：本端发的是原声，请对方把变声结果在同一条会话回传（本端意图里同时带 CAP_RECV）。
     * 对方没声明 [CAP_VC_NODE]（旧版或没开「为对方变声」）时本端不发音频，避免原声被对方当成普通传音注入。
     * 旧版忽略不认识的能力位与消息类型（v1 起就是），所以线格式与互通性不变。
     */
    const val CAP_VC_REQ = 64
    /**
     * 不加密（第 6 轮）：本端允许本条会话的音频走明文（用户开了「隧道内不加密」且这条连接确实经 VPN / tailnet 隧道）。
     * 双方都声明时音频改用 [U_AUDIO_PLAIN] / [T_PLAIN_AUDIO]；握手（配对码认证）与控制消息仍加密。任一方没声明 → 照旧加密。
     */
    const val CAP_PLAIN = 128
    /** 请对方回传监听流（第 6 轮，耳返）：本端在发音频、本机没有变声结果可听，请接收方把它实际收到 / 处理后的声音低码率回传 */
    const val CAP_MON_REQ = 256
    /** 本端支持回传监听流（收到对方 [CAP_MON_REQ] 时按 [AF_MON] 帧回传） */
    const val CAP_MON = 512

    /** 音频帧 flags：监听流（独立 seq，ts = 原始发送端的样本位置），不进注入 / 外放，只给发送方当耳返 */
    const val AF_MON = 1
    /** 监听流 Opus 码率（低码率，只给自己听） */
    const val MON_BITRATE = 24000

    // UDP
    val UDP_MAGIC = byteArrayOf('M'.code.toByte(), 'A'.code.toByte())
    const val U_AUDIO = 1
    const val U_PROBE = 2
    const val U_PROBE_ACK = 3
    /** 明文音频数据报（第 6 轮，仅双方都声明 CAP_PLAIN 时）：头同 U_AUDIO，内容 = 编码后的音频原样，无 GCM tag */
    const val U_AUDIO_PLAIN = 4
    const val UDP_HDR = 12
    const val UDP_AUDIO_HDR = 24
    const val TAG = 16
    /**
     * UDP 数据报总长上限（含明文头、加密内容与 GCM tag），按隧道 MTU 留余量：Tailscale 1280、EasyTier/ZeroTier 约 1380–2800，
     * IPv6 + UDP 头 48 字节 → 1200 + 48 ≤ 1280。v1 的帧本来就满足（PCM 10 ms = 1000 字节，Opus 约 55–150 字节），超出时这一帧改走 TCP。
     */
    const val MAX_UDP_DATAGRAM = 1200
    /** 客户端握手后这么久没收到 UDP 探测回应就认定「UDP 暂不通」：日志提示、探测放慢（音频从一开始就走 TCP，不中断） */
    const val UDP_FALLBACK_MS = 1500L
    /** UDP 已通后，连续这么久收不到探测回应（客户端）/ 探测（服务端）就把音频切回 TCP，回应恢复后再切回 UDP */
    const val UDP_DEAD_MS = 3500L
}

class MmLinkException(val code: Int, msg: String) : IOException(msg)

/** 简单的大端写入器 */
class BOut {
    private val o = ByteArrayOutputStream()
    fun u8(v: Int) = apply { o.write(v and 0xff) }
    fun u16(v: Int) = apply { o.write((v ushr 8) and 0xff); o.write(v and 0xff) }
    fun u32(v: Int) = apply { for (i in 3 downTo 0) o.write((v ushr (8 * i)) and 0xff) }
    fun u64(v: Long) = apply { for (i in 7 downTo 0) o.write(((v ushr (8 * i)) and 0xff).toInt()) }
    fun f32(v: Float) = u32(java.lang.Float.floatToIntBits(v))
    fun raw(b: ByteArray, off: Int = 0, len: Int = b.size) = apply { o.write(b, off, len) }
    fun bytes8(b: ByteArray) = apply { require(b.size <= 255); u8(b.size); raw(b) }
    fun str8(s: String) = bytes8(s.toByteArray(Charsets.UTF_8).let { if (it.size > 255) it.copyOf(255) else it })
    fun toBytes(): ByteArray = o.toByteArray()
}

/** 简单的大端读取器；越界抛 MmLinkException(E_PROTOCOL) */
class BIn(private val b: ByteArray, var p: Int = 0, private val end: Int = b.size) {
    private fun need(n: Int) { if (p + n > end) throw MmLinkException(MmLink.E_PROTOCOL, "消息截断") }
    fun left() = end - p
    fun u8(): Int { need(1); return b[p++].toInt() and 0xff }
    fun u16(): Int { need(2); return ((b[p++].toInt() and 0xff) shl 8) or (b[p++].toInt() and 0xff) }
    fun u32(): Int { need(4); var v = 0; repeat(4) { v = (v shl 8) or (b[p++].toInt() and 0xff) }; return v }
    fun u64(): Long { need(8); var v = 0L; repeat(8) { v = (v shl 8) or (b[p++].toLong() and 0xff) }; return v }
    fun f32(): Float = java.lang.Float.intBitsToFloat(u32())
    fun raw(n: Int): ByteArray { need(n); val r = b.copyOfRange(p, p + n); p += n; return r }
    fun bytes8(): ByteArray = raw(u8())
    fun str8(): String = String(bytes8(), Charsets.UTF_8)
    fun rest(): ByteArray = raw(left())
}

/** HELLO：双方各发一次。connId 只有服务端填（客户端发 0） */
data class MmHello(
    val minVer: Int, val maxVer: Int,
    val deviceId: ByteArray,      // 16 字节，本机安装时随机生成并保存
    val name: String,             // 设备名（显示用）
    val platform: String,         // android / windows
    val nonce: ByteArray,         // 16 字节随机数，进 HKDF salt
    val connId: Int = 0,
    val needCode: Boolean = true, // 服务端：本次是否需要配对码（v1 恒为 true）
) {
    fun encode(): ByteArray = BOut().raw(MmLink.MAGIC).u8(minVer).u8(maxVer).raw(deviceId).str8(name).str8(platform).raw(nonce).u32(connId).u8(if (needCode) 1 else 0).toBytes()
    companion object {
        fun decode(b: ByteArray): MmHello {
            val i = BIn(b)
            if (!i.raw(4).contentEquals(MmLink.MAGIC)) throw MmLinkException(MmLink.E_PROTOCOL, "对方不是 MicMask Link 协议")
            val mn = i.u8(); val mx = i.u8()
            return MmHello(mn, mx, i.raw(16), i.str8(), i.str8(), i.raw(16), i.u32(), i.u8() != 0)
        }
        /** 版本协商：取双方共同支持的最高版本；没有交集返回 -1 */
        fun negotiate(a: MmHello, b: MmHello): Int { val v = minOf(a.maxVer, b.maxVer); return if (v >= maxOf(a.minVer, b.minVer)) v else -1 }
    }
}

/** CAPS：握手后双方各发一次，声明能力与本次会话意图 */
data class MmCaps(val flags: Int, val preferCodec: Int, val opusBitrate: Int, val frameSamples: Int = MmLink.FRAME) {
    val sends get() = flags and MmLink.CAP_SEND != 0
    val wantsRecv get() = flags and MmLink.CAP_RECV != 0
    val opus get() = flags and MmLink.CAP_OPUS != 0
    /** 对方声明 preferCodec 也是它的接收偏好（新版恒置位） */
    val prefRx get() = flags and MmLink.CAP_PREF_RX != 0
    /** 对方开着「为对方变声」（推理节点） */
    val vcNode get() = flags and MmLink.CAP_VC_NODE != 0
    /** 对方请求本端代为变声 */
    val vcReq get() = flags and MmLink.CAP_VC_REQ != 0
    fun encode(): ByteArray = BOut().u8(MmLink.M_CAPS).u32(flags).u8(preferCodec).u32(opusBitrate).u16(frameSamples).toBytes()
    companion object {
        fun decode(i: BIn) = MmCaps(i.u32(), i.u8(), i.u32(), i.u16())
        /**
         * 发送方实际用的编码（双方必支持 PCM；Opus 要双方都支持）：
         *  - [followReceiver] = true（默认，「接收方偏好优先」）且接收方声明了 CAP_PREF_RX → 用接收方的 preferCodec；
         *  - 否则（发送方选了「固定编码」，或接收方是旧版没有这一位）→ 用发送方自己的 preferCodec（v1 原规则）。
         */
        fun pickCodec(sender: MmCaps, receiver: MmCaps, followReceiver: Boolean = true): Int {
            if (!(sender.opus && receiver.opus)) return MmLink.CODEC_PCM16
            val want = if (followReceiver && receiver.prefRx) receiver.preferCodec else sender.preferCodec
            return if (want == MmLink.CODEC_OPUS) MmLink.CODEC_OPUS else MmLink.CODEC_PCM16
        }
    }
}

data class MmStats(val rttMs: Int, val jitterMs: Float, val loss: Float, val bufMs: Int, val latencyMs: Int) {
    fun encode(): ByteArray = BOut().u8(MmLink.M_STATS).u16(rttMs.coerceIn(0, 65535)).f32(jitterMs).f32(loss).u16(bufMs.coerceIn(0, 65535)).u16(latencyMs.coerceIn(0, 65535)).toBytes()
    companion object { fun decode(i: BIn) = MmStats(i.u16(), i.f32(), i.f32(), i.u16(), i.u16()) }
}

/**
 * 推理节点状态（第 5 轮，[MmLink.M_VC]，节点 → 请求方，约 2 s 一次）：
 * [state] 见 [MmVcStat.OFF] 等；[cpuPct] 节点进程 CPU 占用（单核 = 100，可超过 100）；[tempDeci] 电池温度 ×10（°C，未知 = −1000 以下）；
 * [inferMs] 最近推理一块的耗时（特征 + 合成，节点内部）；[bufMs] 节点回传缓冲水位；[voice] 当前音色名。
 */
data class MmVcStat(val state: Int, val cpuPct: Int, val tempDeci: Int, val inferMs: Int, val bufMs: Int, val voice: String, val thermal: Int = -1) {
    fun encode(): ByteArray = BOut().u8(MmLink.M_VC).u8(state).u16(cpuPct.coerceIn(0, 65535)).u16((tempDeci + 1000).coerceIn(0, 65535)).u16(inferMs.coerceIn(0, 65535))
        .u16(bufMs.coerceIn(0, 65535)).str8(voice).u8((thermal + 1).coerceIn(0, 255)).toBytes()
    val tempC: Float? get() = if (tempDeci <= -1000) null else tempDeci / 10f
    companion object {
        const val OFF = 0; const val LOADING = 1; const val RUNNING = 2; const val FAILED = 3; const val BUSY = 4
        fun decode(i: BIn): MmVcStat {
            val st = i.u8(); val cpu = i.u16(); val t = i.u16() - 1000; val inf = i.u16(); val buf = i.u16(); val v = i.str8()
            val th = if (i.left() > 0) i.u8() - 1 else -1
            return MmVcStat(st, cpu, t, inf, buf, v, th)
        }
    }
}

/**
 * 推理节点延迟打点（第 6 轮，[MmLink.M_VC_MARK]）。请求方约每 200 ms 发一个 [kind] = 0：[pos] 是那一刻刚发出的音频帧的样本位置（发送端 ts），
 * [t1] 是请求方发出时刻（本机毫秒）。节点在这段原声回传出去后回一个 [kind] = 1，带上节点时钟下的各时刻：
 * [t2] 收到打点消息、[tRecv] 这段原声到达、[tInfer0]/[tInfer1] 所在推理块开始 / 结束、[tSend] 变声结果回传出去、[t3] 发出回应；
 * [outPos] = 它在节点回传流里的样本位置（节点发送端 ts），请求方据此查到「收到」的时刻。[flags]：1 = 静音块（门限判静音没推理），2 = 节点没对上块。
 * 时钟差 θ = ((t2 − t1) + (t3 − t4)) / 2（NTP 式，t4 = 请求方收到回应），取最近 30 s 往返最短的一次。
 */
data class MmVcMark(val kind: Int, val id: Int, val t1: Long, val pos: Int,
                    val t2: Long = 0, val tRecv: Long = 0, val tInfer0: Long = 0, val tInfer1: Long = 0, val tSend: Long = 0, val t3: Long = 0,
                    val outPos: Int = 0, val flags: Int = 0) {
    fun encode(): ByteArray {
        val o = BOut().u8(MmLink.M_VC_MARK).u8(kind).u32(id).u64(t1).u32(pos)
        if (kind == 1) o.u64(t2).u64(tRecv).u64(tInfer0).u64(tInfer1).u64(tSend).u64(t3).u32(outPos).u8(flags)
        return o.toBytes()
    }
    companion object {
        const val F_GATED = 1; const val F_NOBLOCK = 2
        fun decode(i: BIn): MmVcMark {
            val k = i.u8(); val id = i.u32(); val t1 = i.u64(); val pos = i.u32()
            return if (k == 1) MmVcMark(k, id, t1, pos, i.u64(), i.u64(), i.u64(), i.u64(), i.u64(), i.u64(), i.u32(), i.u8()) else MmVcMark(k, id, t1, pos)
        }
    }
}

/** 请求方声纹门限（第 6 轮，[MmLink.M_VC_VP]，请求方 → 节点）：[on] 关时节点不用声纹；[emb] 为 L2 归一化的 CAM++ 嵌入 */
class MmVcVp(val on: Boolean, val thr: Float, val emb: FloatArray) {
    fun encode(): ByteArray { val o = BOut().u8(MmLink.M_VC_VP).u8(if (on) 1 else 0).f32(thr).u16(emb.size); for (v in emb) o.f32(v); return o.toBytes() }
    companion object {
        fun decode(i: BIn): MmVcVp { val on = i.u8() != 0; val thr = i.f32(); val n = i.u16(); return MmVcVp(on, thr, FloatArray(n) { i.f32() }) }
    }
}

/** 一帧音频（解密后） */
class MmAudio(val seq: Int, val ts: Int, val codec: Int, val flags: Int, val samples: Int, val data: ByteArray)

object MmWire {
    /** TCP 帧：u16 长度（类型 + 内容）| 类型 | 内容 */
    fun frame(type: Int, body: ByteArray): ByteArray {
        val n = body.size + 1
        if (n > MmLink.MAX_FRAME) throw MmLinkException(MmLink.E_PROTOCOL, "帧过长 $n")
        return ByteArray(2 + n).also { it[0] = (n ushr 8).toByte(); it[1] = n.toByte(); it[2] = type.toByte(); System.arraycopy(body, 0, it, 3, body.size) }
    }

    /** 读一帧，返回 (类型, 内容) */
    fun readFrame(inp: DataInputStream): Pair<Int, ByteArray> {
        val n = inp.readUnsignedShort()
        if (n < 1) throw MmLinkException(MmLink.E_PROTOCOL, "空帧")
        val t = inp.readUnsignedByte()
        val b = ByteArray(n - 1); inp.readFully(b)
        return t to b
    }

    fun error(code: Int, msg: String) = frame(MmLink.T_ERROR, BOut().u8(code).str8(msg).toBytes())

    /** SEALED 帧内容：u64 计数 | GCM(内层)。AAD = 帧类型字节 */
    fun seal(box: GcmBox, ctr: Long, inner: ByteArray): ByteArray {
        val ct = box.seal(ctr, AAD_SEALED, 0, 1, inner, 0, inner.size)
        return frame(MmLink.T_SEALED, BOut().u64(ctr).raw(ct).toBytes())
    }

    fun open(box: GcmBox, body: ByteArray, replay: ReplayWindow): ByteArray {
        if (body.size < 8 + MmLink.TAG) throw MmLinkException(MmLink.E_PROTOCOL, "SEALED 太短")
        val ctr = BIn(body).u64()
        val pt = box.open(ctr, AAD_SEALED, 0, 1, body, 8, body.size - 8) ?: throw MmLinkException(MmLink.E_PROTOCOL, "控制消息认证失败")
        if (!replay.accept(ctr)) throw MmLinkException(MmLink.E_PROTOCOL, "控制消息重放")
        return pt
    }
    private val AAD_SEALED = byteArrayOf(MmLink.T_SEALED.toByte())

    // ------------------------------------------------------------------ UDP

    private fun udpHdr(type: Int, connId: Int, pn: Int) = BOut().raw(MmLink.UDP_MAGIC).u8(MmLink.VERSION).u8(type).u32(connId).u32(pn)

    fun udpAudio(box: GcmBox, connId: Int, pn: Int, a: MmAudio): ByteArray {
        val h = udpHdr(MmLink.U_AUDIO, connId, pn).u32(a.seq).u32(a.ts).u8(a.codec).u8(a.flags).u16(a.samples).toBytes()
        return h + box.seal(pn.toLong() and 0xffffffffL, h, 0, h.size, a.data, 0, a.data.size)
    }

    fun udpProbe(box: GcmBox, connId: Int, pn: Int, ack: Boolean, timeMs: Long): ByteArray {
        val h = udpHdr(if (ack) MmLink.U_PROBE_ACK else MmLink.U_PROBE, connId, pn).toBytes()
        val body = BOut().u64(timeMs).toBytes()
        return h + box.seal(pn.toLong() and 0xffffffffL, h, 0, h.size, body, 0, body.size)
    }

    /** 只解明文头：返回 (类型, connId, pn)；不是本协议返回 null（明文音频没有 GCM tag，最短 = 音频头） */
    fun udpPeek(d: ByteArray, len: Int): Triple<Int, Int, Int>? {
        if (len < MmLink.UDP_HDR || d[0] != MmLink.UDP_MAGIC[0] || d[1] != MmLink.UDP_MAGIC[1] || d[2].toInt() != MmLink.VERSION) return null
        val t = d[3].toInt() and 0xff
        if (len < (if (t == MmLink.U_AUDIO_PLAIN) MmLink.UDP_AUDIO_HDR else MmLink.UDP_HDR + MmLink.TAG)) return null
        val i = BIn(d, 3, len)
        return Triple(i.u8(), i.u32(), i.u32())
    }

    /** 明文音频数据报（第 6 轮，CAP_PLAIN 协商后）：头同 [udpAudio]，内容不加密 */
    fun udpAudioPlain(connId: Int, pn: Int, a: MmAudio): ByteArray =
        udpHdr(MmLink.U_AUDIO_PLAIN, connId, pn).u32(a.seq).u32(a.ts).u8(a.codec).u8(a.flags).u16(a.samples).raw(a.data).toBytes()

    fun udpOpenAudioPlain(d: ByteArray, len: Int): MmAudio? {
        if (len < MmLink.UDP_AUDIO_HDR) return null
        val i = BIn(d, MmLink.UDP_HDR, len)
        val seq = i.u32(); val ts = i.u32(); val codec = i.u8(); val fl = i.u8(); val ns = i.u16()
        return MmAudio(seq, ts, codec, fl, ns, d.copyOfRange(MmLink.UDP_AUDIO_HDR, len))
    }

    /** TCP 明文音频帧：外层类型 [MmLink.T_PLAIN_AUDIO]，内容 = [tcpAudio] */
    fun tcpPlainAudio(a: MmAudio): ByteArray = frame(MmLink.T_PLAIN_AUDIO, tcpAudio(a))

    /** 解密音频数据报；认证失败返回 null（不检查重放，调用方用 pn 查 ReplayWindow） */
    fun udpOpenAudio(box: GcmBox, d: ByteArray, len: Int): MmAudio? {
        if (len < MmLink.UDP_AUDIO_HDR + MmLink.TAG) return null
        val i = BIn(d, MmLink.UDP_HDR, len)
        val seq = i.u32(); val ts = i.u32(); val codec = i.u8(); val fl = i.u8(); val ns = i.u16()
        val pn = BIn(d, 8, 12).u32()
        val pt = box.open(pn.toLong() and 0xffffffffL, d, 0, MmLink.UDP_AUDIO_HDR, d, MmLink.UDP_AUDIO_HDR, len - MmLink.UDP_AUDIO_HDR) ?: return null
        return MmAudio(seq, ts, codec, fl, ns, pt)
    }

    /** 解密探测包，返回对方发送时刻；失败 null */
    fun udpOpenProbe(box: GcmBox, d: ByteArray, len: Int): Long? {
        val pn = BIn(d, 8, 12).u32()
        val pt = box.open(pn.toLong() and 0xffffffffL, d, 0, MmLink.UDP_HDR, d, MmLink.UDP_HDR, len - MmLink.UDP_HDR) ?: return null
        return if (pt.size >= 8) BIn(pt).u64() else null
    }

    /** TCP 上的音频（内层 M_AUDIO）：seq | ts | codec | flags | 样本数 | 数据 */
    fun tcpAudio(a: MmAudio): ByteArray = BOut().u8(MmLink.M_AUDIO).u32(a.seq).u32(a.ts).u8(a.codec).u8(a.flags).u16(a.samples).raw(a.data).toBytes()
    fun tcpAudioDecode(i: BIn): MmAudio { val s = i.u32(); val t = i.u32(); val c = i.u8(); val f = i.u8(); val n = i.u16(); return MmAudio(s, t, c, f, n, i.rest()) }

    // ------------------------------------------------------------------ PCM

    fun pcmToBytes(s: ShortArray, off: Int, n: Int): ByteArray {
        val b = ByteArray(n * 2)
        for (k in 0 until n) { val v = s[off + k].toInt(); b[2 * k] = v.toByte(); b[2 * k + 1] = (v shr 8).toByte() }
        return b
    }
    fun bytesToPcm(b: ByteArray): ShortArray = ShortArray(b.size / 2) { ((b[2 * it].toInt() and 0xff) or (b[2 * it + 1].toInt() shl 8)).toShort() }
}


/**
 * 网络辅助（纯 java.net，两端共用）：本机全部网卡地址（含 VPN / 虚拟网卡）、手填地址解析、连接失败分类。
 */
object MmNet {
    /** 本机地址：接口名、IP、类型（wifi/hotspot/usb/ethernet/vpn/cellular/other）、VPN 提示（Tailscale/ZeroTier/EasyTier/空） */
    data class LocalAddr(val iface: String, val ip: String, val kind: String, val vpn: String, val v6: Boolean)

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Windows 等平台的虚拟网卡显示名关键字 → 隧道名（Windows 上接口名是 ethN / netN，只有显示名能认出 EasyTier / ZeroTier / WireGuard） */
    private val VPN_DISPLAY = listOf("easytier" to "EasyTier", "zerotier" to "ZeroTier", "tailscale" to "Tailscale", "wireguard" to "WireGuard",
        "wintun" to "", "openvpn" to "", "tap-windows" to "", "radmin" to "", "hamachi" to "", "sakura" to "", "n2n" to "")

    /**
     * 按接口名、显示名与地址推断类型。Android 上第三方 VPN 一律是 tunN，只能按网段猜（EasyTier 默认 10.144.144.0/24，Tailscale 100.64.0.0/10）；
     * Windows 上 EasyTier / ZeroTier 的网卡名是 ethN，靠 [display]（NetworkInterface.displayName）识别（alpha.25 / 电脑 alpha.6 起）。[p2p] = 点对点接口。
     */
    fun kindOf(iface: String, ip: String, display: String = "", p2p: Boolean = false): Pair<String, String> {
        val n = iface.lowercase()
        val d = display.lowercase()
        val byDisplay = VPN_DISPLAY.firstOrNull { (k, _) -> d.contains(k) || n.contains(k) }
        val vpn = when {
            n.startsWith("tailscale") || n.startsWith("utun") && ip.startsWith("100.") || isCgnat(ip) || ip.lowercase().startsWith("fd7a:115c:a1e0") -> "Tailscale"
            n.startsWith("zt") -> "ZeroTier"
            Regex("^et(\\d+|_.*)?$").matches(n) || n.contains("easytier") || ip.startsWith("10.144.144.") -> "EasyTier"
            byDisplay != null -> byDisplay.second
            else -> ""
        }
        val kind = when {
            vpn.isNotEmpty() || byDisplay != null || n.startsWith("tun") || n.startsWith("tap") || n.startsWith("ppp") || n.startsWith("wg") || n.startsWith("ipsec") || n.startsWith("utun") -> "vpn"
            // round16：新版 JDK 在 Windows 上把接口名写成「类型_序号」，iftype53_* = IF_TYPE_PROP_VIRTUAL（Wintun / TAP 等虚拟隧道网卡），
            // 显示名里没有可认的关键字时也算隧道（与 Android 上 tunN 一律算 VPN 同口径）
            n.startsWith("iftype53") -> "vpn"
            p2p && !n.startsWith("rmnet") && !n.startsWith("ccmni") && !n.startsWith("pdp") && !n.startsWith("v4-rmnet") -> "vpn"
            n.startsWith("wlan") && n != "wlan1" || n.startsWith("wifi") -> "wifi"
            n.startsWith("ap") || n.startsWith("swlan") || n == "wlan1" || n.startsWith("softap") -> "hotspot"
            n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm") -> "usb"
            n.startsWith("eth") || n.startsWith("en") -> "ethernet"
            n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp") || n.startsWith("v4-rmnet") -> "cellular"
            else -> "other"
        }
        return kind to vpn
    }

    /** 100.64.0.0/10（运营商级 NAT，Tailscale 用这段） */
    fun isCgnat(ip: String): Boolean {
        val p = ip.split('.'); if (p.size != 4 || p[0] != "100") return false
        val b = p[1].toIntOrNull() ?: return false
        return b in 64..127
    }

    /** fd7a:115c:a1e0::/48（Tailscale IPv6） */
    fun isTailnet6(ip: String) = ip.lowercase().startsWith("fd7a:115c:a1e0:")

    /**
     * 这条连接是否在 VPN 隧道里（第 6 轮，「隧道内不加密」的前提）：返回隧道名（Tailscale / ZeroTier / EasyTier / VPN），不是隧道返回空串。
     * 依据：对端地址在 tailnet（100.64.0.0/10、fd7a:115c:a1e0::/48）；或本端用来连它的本机地址在 VPN 类网卡上（tun / wg / tailscale / zt …）；
     * 或对端是回环且 Tailscale 插件在用（插件 userspace 模式经 127.0.0.1 代理）。局域网 / 公网直连一律不算。
     */
    fun tunnelOf(peer: java.net.InetAddress?, local: java.net.InetAddress?, addrs: List<LocalAddr>? = null, tsPlugin: Boolean = TsBridge.current.enabled): String {
        val pip = peer?.hostAddress?.substringBefore('%') ?: return ""
        if (isCgnat(pip) || isTailnet6(pip)) return "Tailscale"
        if (peer.isLoopbackAddress) return if (tsPlugin) "Tailscale" else ""
        val lip = local?.hostAddress?.substringBefore('%') ?: return ""
        val l = (addrs ?: localAddrs()).firstOrNull { it.ip.equals(lip, ignoreCase = true) } ?: return ""
        return if (l.kind == "vpn") l.vpn.ifEmpty { "VPN" } else ""
    }

    private fun kindRank(k: String) = when (k) { "wifi" -> 0; "hotspot" -> 1; "usb" -> 2; "ethernet" -> 3; "vpn" -> 4; "other" -> 5; else -> 6 }

    /** 本机全部可用地址：IPv4 在前，IPv6 只要全局/ULA（不要 fe80 链路本地）；Wi-Fi/热点/USB 优先，VPN 其次，蜂窝最后 */
    fun localAddrs(includeV6: Boolean = true): List<LocalAddr> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList().filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { ni -> ni.inetAddresses.toList().mapNotNull { a ->
                if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress) return@mapNotNull null
                val v6 = a is java.net.Inet6Address
                if (v6 && !includeV6) return@mapNotNull null
                val ip = (a.hostAddress ?: return@mapNotNull null).substringBefore('%')
                if (ip.startsWith("169.254.")) return@mapNotNull null
                val (k, v) = kindOf(ni.name, ip, runCatching { ni.displayName ?: "" }.getOrDefault(""), runCatching { ni.isPointToPoint }.getOrDefault(false))
                LocalAddr(ni.name, ip, k, v, v6)
            } }
            .let { l -> l + TsBridge.current.tailnetAddrs().filter { ip -> l.none { it.ip == ip } }.map { ip -> LocalAddr("tailscale", ip, "vpn", "Tailscale", ip.contains(':')) } }
            .distinctBy { it.ip }
            .sortedWith(compareBy({ it.v6 }, { kindRank(it.kind) }, { it.iface }))
    }.getOrDefault(emptyList())

    /**
     * 扫码 / 多地址连接时的尝试顺序：与本机某个 IPv4 同 /24 的优先，其次私网局域网，再次隧道（VPN / CGNAT / 主机名），IPv6 最后。
     * 同类保持原顺序（接收端已按网卡类型排好）。
     */
    fun orderHosts(hosts: List<String>, local: List<String>): List<String> {
        fun p24(ip: String) = ip.split('.').takeIf { it.size == 4 }?.take(3)?.joinToString(".")
        val mine = local.mapNotNull { p24(it) }.toSet()
        fun rank(h: String) = when {
            h.contains(':') -> 3
            p24(h)?.let { it in mine } == true -> 0
            !looksRemote(h) -> 1
            else -> 2
        }
        return hosts.distinct().withIndex().sortedWith(compareBy({ rank(it.value) }, { it.index })).map { it.value }
    }

    /**
     * 解析手填地址：`host`、`host:port`、`[v6]:port`、裸 IPv6（含 2 个以上冒号）。去掉首尾空白和 http(s):// 前缀。
     * 端口非法或主机为空返回 null。
     */
    fun parseHostPort(input: String, defPort: Int): Pair<String, Int>? {
        var s = input.trim().removePrefix("http://").removePrefix("https://").removePrefix("micmask://").trimEnd('/')
        if (s.isEmpty()) return null
        if (s.startsWith("[")) {
            val e = s.indexOf(']'); if (e < 2) return null
            val h = s.substring(1, e); val rest = s.substring(e + 1)
            val port = if (rest.isEmpty()) defPort else if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: return null else return null
            return if (port in 1..65535) h to port else null
        }
        if (s.count { it == ':' } >= 2) return s to defPort   // 裸 IPv6
        val i = s.lastIndexOf(':')
        if (i < 0) return s to defPort
        val h = s.substring(0, i); val port = s.substring(i + 1).toIntOrNull() ?: return null
        if (h.isEmpty() || port !in 1..65535) return null
        return h to port
    }

    /** 地址是否像跨网段 / 隧道（VPN、CGNAT、公网），用于提示「mDNS 搜不到请手填」与放宽超时 */
    fun looksRemote(host: String): Boolean {
        if (host == "127.0.0.1" || host == "localhost") return false
        if (host.contains(':')) return !host.lowercase().startsWith("fe80")
        val p = host.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return true   // 主机名
        return when {
            p[0] == 192 && p[1] == 168 -> false
            p[0] == 172 && p[1] in 16..31 -> false
            p[0] == 10 -> host.startsWith("10.144.144.")   // EasyTier 默认段算隧道
            else -> true
        }
    }

    // 连接失败分类（MmConnectFail.kind）
    const val F_TIMEOUT = 1        // TCP 连接超时：对方不在线 / 防火墙丢包 / 隧道没打通
    const val F_REFUSED = 2        // 对方明确拒绝：端口没开（没打开「接收」）
    const val F_UNREACHABLE = 3    // 本机没有到对方的路由 / 地址写错 / 主机名解析失败
    const val F_HS_TIMEOUT = 4     // TCP 连上了但对方不回握手：不是 MicMask、被别的程序占用端口、中间设备拦截
    const val F_CLOSED = 5         // 握手中对方断开：对方忙 / 不是 MicMask / 被防火墙重置
    const val F_OTHER = 9

    fun failText(kind: Int, host: String, port: Int): String = when (kind) {
        F_TIMEOUT -> "连接超时：$host:$port 没有响应（对方没开接收、防火墙拦截，或 VPN/打洞还没通）"
        F_REFUSED -> "连接被拒绝：$host 在线，但端口 $port 没在监听（对方没打开「接收」或协议选错）"
        F_UNREACHABLE -> "无法到达 $host（地址写错、不在同一网络，或 VPN 没连上）"
        F_HS_TIMEOUT -> "已连上 $host:$port，但对方没有回应握手（端口被别的程序占用，或对方不是 MicMask）"
        F_CLOSED -> "握手时对方断开了连接（对方不是 MicMask 自有协议，或连接被防火墙重置）"
        else -> "连接失败"
    }
}

/** 客户端连接失败（非协议错误）：[kind] 见 MmNet.F_*，[stage] 0 = TCP 连接，1 = 握手 */
class MmConnectFail(val kind: Int, val stage: Int, msg: String, cause: Throwable?) : IOException(msg, cause)

// ====================================================================== 二维码配对

/**
 * 二维码配对内容（2.1.1-alpha.13）：`micmask://link?h=<地址,…>&p=<端口>&c=<配对码>&id=<设备 ID 32 位十六进制>&n=<设备名>`。
 * 值做 URL 编码（UTF-8）；`h` 是逗号分隔的地址列表（IPv4 / IPv6 / 主机名，接收端全部网卡，局域网在前、VPN 其次、IPv6 最后）。
 * 只在本地二维码里出现，不上网络线格式；纯 Kotlin，两端共用。
 */
data class MmPairUri(val hosts: List<String>, val port: Int, val code: String, val id: String, val name: String) {
    fun encode(): String {
        fun e(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        return "micmask://link?h=${e(hosts.joinToString(","))}&p=$port&c=$code&id=${e(id)}&n=${e(name)}"
    }

    /**
     * 二维码用的精简写法（2.1.1-alpha.14）：字段名与 [encode] 完全相同，只省略可选字段，旧版 [parse] 照样能解析：
     *  - 只保留 `h`（必填）和 `c`（必填）；`p` 等于默认端口时省略（解析端缺省即 [MmLink.DEFAULT_PORT]）；
     *  - 省略 `id`、`n`：连上后设备 ID 和名字以握手（HELLO）里的为准保存，二维码里的只用于连接前的显示；
     *  - `h` 只放 IPv4（没有 IPv4 才放 IPv6），最多 [maxHosts] 个；纯 IPv4 / 主机名的逗号不做 %2C 编码（URLDecoder 原样还原）。
     * 内容从约 150–250 字符降到约 40–90 字符，二维码可以用 H 级纠错并在中间放 logo。
     */
    fun encodeQr(maxHosts: Int = 4): String {
        val v4 = hosts.filter { h -> h.isNotEmpty() && !h.contains(':') }
        val hs = (v4.ifEmpty { hosts }).take(maxHosts)
        val plain = hs.all { h -> h.all { c -> c.isLetterOrDigit() && c.code < 128 || c == '.' || c == '-' } }
        val h = if (plain) hs.joinToString(",") else java.net.URLEncoder.encode(hs.joinToString(","), "UTF-8")
        return "micmask://link?h=$h" + (if (port != MmLink.DEFAULT_PORT) "&p=$port" else "") + "&c=$code"
    }
    companion object {
        const val PREFIX = "micmask://link?"
        /** 解析扫到的文字；不是 MicMask 配对二维码、没有地址或配对码不是 6 位数字时返回 null */
        fun parse(text: String?): MmPairUri? {
            val t = text?.trim() ?: return null
            if (!t.startsWith(PREFIX, ignoreCase = true) || t.length > 2048) return null
            val q = t.substring(PREFIX.length).split('&').mapNotNull { kv ->
                val i = kv.indexOf('='); if (i <= 0) null else kv.substring(0, i) to runCatching { java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8") }.getOrNull()
            }.filter { it.second != null }.associate { it.first to it.second!! }
            val hosts = (q["h"] ?: "").split(',').map { it.trim().removePrefix("[").removeSuffix("]") }.filter { it.isNotEmpty() && it.length <= 253 && it.none { c -> c.isWhitespace() || c == '/' } }.distinct()
            val port = q["p"]?.toIntOrNull() ?: MmLink.DEFAULT_PORT
            val code = q["c"] ?: ""
            if (hosts.isEmpty() || port !in 1..65535 || code.length != 6 || !code.all(Char::isDigit)) return null
            val id = (q["id"] ?: "").lowercase().takeIf { it.length == 32 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } } ?: ""
            return MmPairUri(hosts.take(12), port, code, id, (q["n"] ?: "").take(64))
        }
    }
}

// ====================================================================== 接收缓冲：目标水位、漂移裁剪、播放缓冲

/** 小工具：10 ms 帧的能量判断、淡入淡出 */
object MmDsp {
    /** 峰值低于这个（约 −40 dBFS）算「低能量帧」：在这里丢 / 插 10 ms 听不出来 */
    const val QUIET_PEAK = 330
    fun peak(s: ShortArray, off: Int = 0, n: Int = s.size - off): Int { var p = 0; for (i in off until off + n) { val a = kotlin.math.abs(s[i].toInt()); if (a > p) p = a }; return p }
    fun quiet(s: ShortArray, off: Int = 0, n: Int = s.size - off) = peak(s, off, n) < QUIET_PEAK
    fun fadeIn(s: ShortArray, off: Int, n: Int) { for (i in 0 until n) s[off + i] = (s[off + i] * (i + 1) / (n + 1)).toShort() }
    fun fadeOut(s: ShortArray, off: Int, n: Int) { for (i in 0 until n) s[off + i] = (s[off + i] * (n - i) / (n + 1)).toShort() }
}

/**
 * 接收缓冲目标水位（毫秒），两端共用的控制律：
 *  - UDP：clamp(2.5×抖动 + 30, 40, 120)；
 *  - TCP（UDP 不通 / USB / 隧道）：clamp(3×抖动 + RTT, 80, 200)——TCP 丢一个段要等重传（≈ 1 个 RTT）后面的包才一起到，缓冲至少要盖住一次重传；
 *  - 加上断流补偿：每次断流 +15 ms（最多 +80），20 s 没断流后每 5 s 回落 5 ms；
 *  - 目标升高立即生效，降低每 5 s 最多降 10 ms（避免抖来抖去）。
 * 单线程使用（接收端统计线程每 250 ms–1 s 调一次 [update]）。
 */
class MmBufTarget(private val udpMin: Int = 40, private val udpMax: Int = 120, private val tcpMin: Int = 80, private val tcpMax: Int = 200) {
    var targetMs = udpMin; private set
    var boostMs = 0; private set
    private var lastUnder = -1L
    private var lastUnderAt = 0L
    private var lastDecayAt = 0L
    private var lastDownAt = 0L

    fun base(jitterMs: Float, tcp: Boolean, rttMs: Int): Int =
        if (tcp) (3 * jitterMs + rttMs.coerceIn(0, 400)).toInt().coerceIn(tcpMin, tcpMax)
        else (2.5f * jitterMs + 30).toInt().coerceIn(udpMin, udpMax)

    /** [underruns] = 累计断流次数；返回新的目标水位 */
    fun update(jitterMs: Float, tcp: Boolean, rttMs: Int, underruns: Long, nowMs: Long): Int {
        if (lastUnder < 0) { lastUnder = underruns; lastUnderAt = nowMs; lastDecayAt = nowMs; lastDownAt = nowMs }
        if (underruns > lastUnder) { boostMs = (boostMs + 15 * (underruns - lastUnder).toInt().coerceAtMost(4)).coerceAtMost(80); lastUnder = underruns; lastUnderAt = nowMs; lastDecayAt = nowMs }
        else if (boostMs > 0 && nowMs - lastUnderAt > 20_000 && nowMs - lastDecayAt >= 5_000) { boostMs = (boostMs - 5).coerceAtLeast(0); lastDecayAt = nowMs }
        val want = (base(jitterMs, tcp, rttMs) + boostMs).coerceAtMost(if (tcp) tcpMax + 40 else udpMax + 60)
        if (want >= targetMs) { targetMs = want; lastDownAt = nowMs }
        else if (nowMs - lastDownAt >= 5_000) { targetMs = maxOf(want, targetMs - 10); lastDownAt = nowMs }
        return targetMs
    }
}

/**
 * 有声段的平滑丢 / 插（WSOLA 式单次拼接，第 5 轮）：在 [MIN_SHIFT, MAX_SHIFT]（5–15 ms）里找与当前位置最相似（归一化互相关最大）的偏移，
 * 用 [OV]（5 ms）升余弦交叉淡化把两段接起来。偏移落在周期信号（音乐、元音）的整数个周期上，接缝几乎听不出来，也没有硬跳变。
 *  - 丢：输出 x[p..p+OV) 淡出、x[p+d..p+d+OV) 淡入，然后从 x[p+d+OV] 接着放 → 少放 d 个样本；
 *  - 插：d 取负（往回找），同样的拼接 → 多放 |d| 个样本（重复一段刚放过的声音）。
 * 纯计算，无状态；单次搜索约 3 万次乘加（10 ms 帧里可忽略）。
 */
object MmStretch {
    const val OV = 240
    const val MIN_SHIFT = 240
    const val MAX_SHIFT = 720

    /** 归一化互相关 x[i0..i0+n) · x[j0..j0+n)（每 [step] 个取一个）；两段都几乎无声时返回 0 */
    fun ncc(a: ShortArray, i0: Int, j0: Int, n: Int, step: Int = 1): Double {
        var xy = 0.0; var xx = 0.0; var yy = 0.0
        var k = 0
        while (k < n) { val x = a[i0 + k].toDouble(); val y = a[j0 + k].toDouble(); xy += x * y; xx += x * x; yy += y * y; k += step }
        val e = xx * yy
        return if (e < 1e-3) 0.0 else xy / Math.sqrt(e)
    }

    /** [dMin, dMax] 里使 a[p..p+ov) 与 a[p+d..p+d+ov) 最相似的 d（先隔 2 粗搜，再 ±1 细化）。调用方保证下标不越界 */
    fun bestShift(a: ShortArray, p: Int, dMin: Int, dMax: Int, ov: Int = OV): Int {
        var best = dMin; var bs = -2.0
        var d = dMin
        while (d <= dMax) { val s = ncc(a, p, p + d, ov, 2); if (s > bs) { bs = s; best = d }; d += 2 }
        var b2 = best; var s2 = -2.0
        for (dd in maxOf(dMin, best - 1)..minOf(dMax, best + 1)) { val s = ncc(a, p, p + dd, ov, 1); if (s > s2) { s2 = s; b2 = dd } }
        return b2
    }

    /** 升余弦淡入权重（第 k 个 / 共 n 个），两端不取 0 和 1，接缝两侧都连续 */
    fun w(k: Int, n: Int): Float = (0.5 - 0.5 * Math.cos(Math.PI * (k + 0.5) / n)).toFloat()

    /** dst[d0+k] = from[f0+k]·(1−w) + to[t0+k]·w，k < n（from / to / dst 可以是同一个数组，只要 from 段与 dst 段不重叠） */
    fun xfade(from: ShortArray, f0: Int, to: ShortArray, t0: Int, dst: ShortArray, d0: Int, n: Int = OV) {
        for (k in 0 until n) { val ww = w(k, n); dst[d0 + k] = (from[f0 + k] * (1 - ww) + to[t0 + k] * ww).toInt().coerceIn(-32768, 32767).toShort() }
    }
}

/**
 * 漂移裁剪决策（推入式：手机注入路径经 [MmDriftPush] 用它；[MmPlayout] 内部也用它）。
 *  - [report] 喂当前水位（毫秒）与时刻；每 [windowMs] 结算一次：
 *    窗口最低水位 > 目标 + [highMs]（持续超标，不是一次突发）→ 要丢 偏差×3/4（10 ms 取整，至少 10 ms），每窗口最多 [maxDropMs]；
 *    窗口最高水位 < 目标 且 最低水位 < 目标 − [lowMs]（持续偏低）→ 要补 偏差/2，至少 10 ms、每窗口最多 [maxDropMs]。
 *  - [decide] 对每一帧给出动作：低能量帧上直接执行（整帧丢 / 插静音，[lastQuiet] = true）；
 *    一直有声（音乐、连续说话）时最多等 [waitLimit] 帧（偏差越大等得越短：≥60 ms 1 帧、≥35 ms 4 帧、≥25 ms 10 帧，否则 [maxWaitFrames]），
 *    然后在有声段执行（[lastQuiet] = false，计入 [forced]）：调用方用 [MmStretch] 做平滑拼接，不再整帧硬丢。
 *  第 5 轮前的问题：有声段要等 150 帧（1.5 s）才强制丢 10 ms，连续音乐时最多 0.67 % 的追赶速度，1 % 漂移下缓冲涨到 ~390 ms。
 *  现在每窗口（1 s）最多追 40 ms（4 %），±300 ppm 漂移只需每 30 s 左右动一次。
 * 单线程使用；时间由调用方给（单测可快进）。
 */
class MmDriftCtl(@Volatile var targetMs: Int = 80, private val highMs: Int = 10, private val lowMs: Int = 20, private val windowMs: Int = 1000,
                 private val maxDropMs: Int = 40, private val maxWaitFrames: Int = 30) {
    companion object { const val KEEP = 0; const val DROP = -1; const val INSERT = 1 }
    private var winMin = Int.MAX_VALUE; private var winMax = Int.MIN_VALUE; private var winStart = -1L
    private var lowMin = Int.MAX_VALUE; private var lowStart = -1L
    /** 最近一个完整 1 秒窗口里的最低水位（谷底），用作 STATS.bufMs；-1 = 还没有 */
    @Volatile var lowWaterMs = -1; private set
    var dropMs = 0; private set
    var insertMs = 0; private set
    /** 最近一次结算的偏差（毫秒，正 = 偏高，负 = 偏低；没有动作时 0） */
    var excessMs = 0; private set
    /** 最近一次返回 DROP / INSERT 的那一帧是低能量帧（true）还是有声帧（false，调用方要平滑拼接） */
    var lastQuiet = true; private set
    private var waited = 0
    var dropped = 0L; private set
    var inserted = 0L; private set
    var forced = 0L; private set

    fun report(levelMs: Int, nowMs: Long) {
        if (winStart < 0) { winStart = nowMs; lowStart = nowMs }
        if (levelMs < winMin) winMin = levelMs
        if (levelMs > winMax) winMax = levelMs
        if (levelMs < lowMin) lowMin = levelMs
        if (nowMs - lowStart >= 1000) { lowWaterMs = lowMin; lowMin = Int.MAX_VALUE; lowStart = nowMs }
        if (nowMs - winStart < windowMs) return
        val t = targetMs
        if (winMin > t + highMs) { excessMs = winMin - t; dropMs = (excessMs * 3 / 4 / 10 * 10).coerceIn(10, maxDropMs); insertMs = 0 }
        else if (winMax < t && winMin < t - lowMs && winMax > 0) { excessMs = winMin - t; insertMs = ((t - winMin) / 2).coerceIn(10, maxDropMs) / 10 * 10; dropMs = 0 }
        else { dropMs = 0; insertMs = 0; excessMs = 0 }
        winMin = Int.MAX_VALUE; winMax = Int.MIN_VALUE; winStart = nowMs
    }

    /** 清掉待执行的动作（断流、重新预缓冲时） */
    fun reset() { dropMs = 0; insertMs = 0; excessMs = 0; waited = 0; winMin = Int.MAX_VALUE; winMax = Int.MIN_VALUE; winStart = -1L }

    /** 有声段最多等几帧再执行：偏差越大越短 */
    fun waitLimit(): Int { val e = kotlin.math.abs(excessMs); return when { e >= 60 -> 1; e >= 35 -> 4; e >= 25 -> 10; else -> maxWaitFrames } }

    /** 对即将送出的这一帧（10 ms）做决定：KEEP / DROP / INSERT；[lastQuiet] 说明这一帧是不是低能量帧 */
    fun decide(frame: ShortArray, off: Int = 0, n: Int = frame.size - off): Int {
        if (dropMs <= 0 && insertMs <= 0) { waited = 0; return KEEP }
        val q = MmDsp.quiet(frame, off, n)
        val go = q || ++waited > waitLimit()
        if (!go) return KEEP
        if (!q) forced++
        lastQuiet = q
        waited = 0
        return if (dropMs > 0) { dropMs -= 10; dropped++; DROP } else { insertMs -= 10; inserted++; INSERT }
    }
}

/**
 * 推入式漂移执行器（手机注入路径：每收到 10 ms 帧调 [process]，输出交给注入服务）。动作来自 [ctl]：
 *  - 低能量帧：丢 = 整帧不送；插 = 先送一帧静音（与以前相同）；
 *  - 有声帧（音乐、连续说话）：丢 = 先扣下这一帧，下一帧来时把两帧（20 ms）用 [MmStretch] 拼成 20 ms − d（d = 5–15 ms）；
 *    插 = 用上一帧已送出的 10 ms 往回找相似处拼接，这一帧变成 10 ms + d（d = 5–10 ms）。接缝连续，没有硬跳变。
 * 实际丢 / 插的样本数记在 [droppedSamples] / [insertedSamples]。单线程使用。
 */
class MmDriftPush(val ctl: MmDriftCtl, private val frame: Int = MmLink.FRAME) {
    private val prev = ShortArray(frame)
    private var havePrev = false
    private var held: ShortArray? = null
    private val work = ShortArray(frame * 2)
    var droppedSamples = 0L; private set
    var insertedSamples = 0L; private set

    fun reset() { held = null; havePrev = false; ctl.reset() }

    private fun out(s: ShortArray, emit: (ShortArray) -> Unit) {
        if (s.size >= frame) { System.arraycopy(s, s.size - frame, prev, 0, frame); havePrev = true }
        else if (havePrev) { System.arraycopy(prev, s.size, prev, 0, frame - s.size); System.arraycopy(s, 0, prev, frame - s.size, s.size) }
        if (s.isNotEmpty()) emit(s)
    }

    /** [f] 必须是 [frame] 个样本；[emit] 可能被调用 0–2 次，每次的长度不一定是 10 ms */
    fun process(f: ShortArray, emit: (ShortArray) -> Unit) {
        val h = held
        if (h != null) {
            held = null
            System.arraycopy(h, 0, work, 0, frame); System.arraycopy(f, 0, work, frame, frame)
            val maxD = minOf(MmStretch.MAX_SHIFT, 2 * frame - MmStretch.OV)
            val d = MmStretch.bestShift(work, 0, MmStretch.MIN_SHIFT, maxD)
            val o = ShortArray(2 * frame - d)
            MmStretch.xfade(work, 0, work, d, o, 0)
            System.arraycopy(work, d + MmStretch.OV, o, MmStretch.OV, 2 * frame - d - MmStretch.OV)
            droppedSamples += d
            out(o, emit); return
        }
        when (ctl.decide(f)) {
            MmDriftCtl.DROP -> if (ctl.lastQuiet) droppedSamples += frame else held = f.copyOf()
            MmDriftCtl.INSERT -> {
                if (ctl.lastQuiet || !havePrev) { insertedSamples += frame; out(ShortArray(frame), emit); out(f, emit) }
                else {
                    System.arraycopy(prev, 0, work, 0, frame); System.arraycopy(f, 0, work, frame, frame)
                    val dMax = minOf(MmStretch.MAX_SHIFT, frame)
                    val d = MmStretch.bestShift(work, frame, -dMax, -MmStretch.MIN_SHIFT)   // d < 0
                    // d < 0：输出 = xfade(work[frame..], work[frame+d..]) + work[frame+d+OV .. 2·frame)
                    val o = ShortArray(frame - d)
                    MmStretch.xfade(work, frame, work, frame + d, o, 0)
                    System.arraycopy(work, frame + d + MmStretch.OV, o, MmStretch.OV, frame - d - MmStretch.OV)
                    insertedSamples += -d
                    out(o, emit)
                }
            }
            else -> out(f, emit)
        }
    }
}

/**
 * 拉取式播放缓冲（手机外放、电脑端接收）：网络线程 [write]，播放线程 [read]，线程安全。
 *  - 目标水位 [targetMs] 由上层设置（手机按 [MmBufTarget]，电脑按自己的到达间隔规则）；攒够目标才出声，出声时 2 ms 淡入；
 *  - 漂移：读之前按水位喂 [MmDriftCtl]。低能量段整帧丢（2 ms 交叉淡化接缝）/ 插静音；有声段（音乐）用 [MmStretch]
 *    平滑丢 5–15 ms / 往回重复 5–15 ms（第 5 轮：连续音乐时缓冲不再涨到硬上限）；
 *  - 断流：已有的尾部之后用最后几毫秒「镜像衰减」补 10 ms（简单 PLC，避免硬切到 0 的爆音），然后静音并重新预缓冲；
 *  - 硬上限 [hardMs]：异常堆积时直接丢旧的回到目标。
 */
class MmPlayout(@Volatile var targetMs: Int = 80, private val hardMs: Int = 500, private val sr: Int = MmLink.SR) {
    private val cap = sr                       // 1 秒环形缓冲
    private val buf = ShortArray(cap)
    private var r = 0; private var n = 0
    /** 读指针之前还连续可用的已播放样本数（平滑插帧往回找相似段要用） */
    private var hist = 0
    private var primed = false
    private val ms = sr / 1000
    private val fade = 2 * ms
    private val frame = MmLink.FRAME
    private var needFadeIn = false
    private var clockMs = 0L
    private var clockRem = 0
    private val last = ShortArray(frame)
    private val tmp = ShortArray(frame)
    private val work = ShortArray(MmStretch.MAX_SHIFT + MmStretch.OV)
    val drift = MmDriftCtl(targetMs)
    var underruns = 0L; private set
    var trimmedMs = 0L; private set
    var insertedMs = 0L; private set
    var plcFrames = 0L; private set
    /** 有声段平滑拼接的次数（丢 + 插） */
    var smoothOps = 0L; private set
    private var trimRem = 0; private var insRem = 0

    @Synchronized fun size() = n
    @Synchronized fun sizeMs() = n / ms
    /** STATS.bufMs：最近 1 s 的最低水位（谷底）；还没有完整窗口时给瞬时值 */
    fun lowWaterMs(): Int = drift.lowWaterMs.takeIf { it >= 0 } ?: sizeMs()
    @Synchronized fun clear() { r = 0; n = 0; hist = 0; primed = false; drift.reset() }

    @Synchronized fun write(s: ShortArray, off: Int = 0, len: Int = s.size) {
        for (i in 0 until len) { buf[(r + n) % cap] = s[off + i]; if (n < cap) n++ else r = (r + 1) % cap }
        if (n + hist > cap) hist = cap - n
        if (n > hardMs * ms) { val drop = n - targetMs * ms; r = (r + drop) % cap; n -= drop; trimmedMs += drop / ms; needFadeIn = true; hist = 0 }
    }

    private fun peekQuiet(len: Int): Boolean { var p = 0; for (i in 0 until minOf(len, n)) { val a = kotlin.math.abs(buf[(r + i) % cap].toInt()); if (a > p) p = a }; return p < MmDsp.QUIET_PEAK }
    private fun addTrim(s: Int) { trimRem += s; trimmedMs += trimRem / ms; trimRem %= ms }
    private fun addIns(s: Int) { insRem += s; insertedMs += insRem / ms; insRem %= ms }

    /** 总是填满 [len]（不够的补 PLC / 静音），返回其中真实音频的样本数 */
    @Synchronized fun read(dst: ShortArray, len: Int): Int {
        clockRem += len; clockMs += clockRem / ms; clockRem %= ms
        val target = targetMs * ms
        drift.targetMs = targetMs
        if (!primed && n >= target) { primed = true; needFadeIn = true; drift.reset() }
        if (!primed) { for (i in 0 until len) dst[i] = 0; return 0 }
        drift.report(n / ms, clockMs)
        val ov = MmStretch.OV; val mx = MmStretch.MAX_SHIFT
        if (n >= len + mx + ov) {
            val m = minOf(frame, n); for (i in 0 until m) tmp[i] = buf[(r + i) % cap]
            when (drift.decide(tmp, 0, m)) {
                MmDriftCtl.DROP -> if (drift.lastQuiet) {
                    val drop = frame
                    for (i in 0 until fade) { val a = buf[(r + i) % cap].toInt(); val b = buf[(r + drop + i) % cap].toInt(); buf[(r + drop + i) % cap] = ((a * (fade - i) + b * i) / fade).toShort() }
                    r = (r + drop) % cap; n -= drop; addTrim(drop); hist = 0
                } else {
                    // 有声段：在 5–15 ms 里找最相似的偏移 d，交叉淡化后跳过 d 个样本
                    for (i in 0 until mx + ov) work[i] = buf[(r + i) % cap]
                    val d = MmStretch.bestShift(work, 0, MmStretch.MIN_SHIFT, mx)
                    for (k in 0 until ov) { val ww = MmStretch.w(k, ov); buf[(r + d + k) % cap] = (work[k] * (1 - ww) + work[d + k] * ww).toInt().coerceIn(-32768, 32767).toShort() }
                    r = (r + d) % cap; n -= d; addTrim(d); hist = 0; smoothOps++
                }
                MmDriftCtl.INSERT -> {
                    if (!drift.lastQuiet && hist >= mx && n + mx < cap) {
                        // 有声段：往回 5–15 ms 找最相似的一段，交叉淡化后重复它（多放 |d| 个样本）
                        for (i in 0 until mx + ov) work[i] = buf[(r - mx + i + cap) % cap]
                        val d = MmStretch.bestShift(work, mx, -mx, -MmStretch.MIN_SHIFT)   // d < 0
                        for (k in 0 until ov) { val ww = MmStretch.w(k, ov); buf[(r + d + k + cap) % cap] = (work[mx + k] * (1 - ww) + work[mx + d + k] * ww).toInt().coerceIn(-32768, 32767).toShort() }
                        r = (r + d + cap) % cap; n -= d; hist += d; addIns(-d); smoothOps++
                    } else {
                        // 低能量段直接给静音（两侧各 2 ms 渐变由前后音频本身很小保证）；没有足够历史时给 PLC
                        plc(dst, 0, len, if (peekQuiet(frame)) 0 else len)
                        addIns(len)
                        return len
                    }
                }
            }
        }
        val k = minOf(len, n)
        for (i in 0 until k) { dst[i] = buf[r]; r = (r + 1) % cap }
        n -= k; hist = minOf(hist + k, cap - n)
        if (needFadeIn && k > 0) { MmDsp.fadeIn(dst, 0, minOf(fade, k)); needFadeIn = false }
        if (k < len) {
            // 断流：尾部之后补一段 PLC（镜像衰减，最多 10 ms），其余静音；重新预缓冲
            plc(dst, k, len - k, minOf(len - k, frame))
            primed = false; underruns++; needFadeIn = true; drift.reset(); hist = 0
        }
        if (len >= frame) System.arraycopy(dst, len - frame, last, 0, frame)
        return k
    }

    /** 从 dst[off] 起写 [count] 个样本：前 [plcN] 个是上一段末尾的镜像（连续无跳变）并线性衰减到 0，其余为 0 */
    private fun plc(dst: ShortArray, off: Int, count: Int, plcN: Int) {
        val src = if (off > 0) null else last
        for (i in 0 until count) {
            dst[off + i] = if (i < plcN) {
                val j = i + 1
                val v = if (src == null) dst[(off - j).coerceAtLeast(0)].toInt() else src[(frame - j).coerceAtLeast(0)].toInt()
                (v * (plcN - i) / (plcN + 1)).toShort()
            } else 0
        }
        if (plcN > 0) plcFrames++
    }
}


/** 简单分位数（日志汇总用） */
internal fun mmPct(a: List<Int>, p: Double): Int = if (a.isEmpty()) -1 else a.sorted()[((a.size - 1) * p).toInt()]

/**
 * 推理节点端到端延迟（第 6 轮，请求方一侧，纯逻辑，线程安全）。
 * 发送线程每发一帧调 [onSend]（到点返回要发的打点）；收到节点回传的音频时调 [onRx]（回传流的样本位置 + 时刻）；
 * 收到节点回应调 [onReply]。回应和对应音频谁先到都行：两边都齐了才出一个样本。
 */
class MmVcTiming(private val intervalMs: Long = 200, private val windowMs: Long = 10_000) {
    /** 一个块的各段耗时（毫秒）：上行、凑块等待、推理、节点回传缓冲、下行、合计（请求方发出 → 请求方收到） */
    data class Sample(val up: Int, val wait: Int, val infer: Int, val outBuf: Int, val down: Int, val total: Int, val gated: Boolean, val atMs: Long)
    private var nextId = 1
    private var lastMarkMs = 0L
    private val sent = HashMap<Int, Long>()                       // id → t1
    private val waiting = ArrayList<Pair<MmVcMark, Long>>()      // 回应已到、音频还没到：(回应, t4)
    private val rx = java.util.ArrayDeque<LongArray>()            // [回传流样本位置终点, 时刻]
    private val off = java.util.ArrayDeque<LongArray>()           // [时刻, 往返, θ]
    private val win = java.util.ArrayDeque<Sample>()
    @Volatile var last: Sample? = null; private set
    /** 当前时钟差 θ（节点 − 本机，毫秒）与估计它那次的控制往返 */
    @Volatile var theta = 0L; private set
    @Volatile var thetaRtt = -1; private set
    var lost = 0L; private set

    @Synchronized fun reset() { sent.clear(); waiting.clear(); rx.clear(); off.clear(); win.clear(); last = null; lastMarkMs = 0 }

    /** 发送线程：刚发出一帧（[pos] = 这帧的起始样本位置）。到点返回一个打点（调用方发出去） */
    @Synchronized fun onSend(pos: Int, nowMs: Long): MmVcMark? {
        if (nowMs - lastMarkMs < intervalMs) return null
        lastMarkMs = nowMs
        val id = nextId++
        sent[id] = nowMs
        if (sent.size > 100) { val old = sent.keys.minOrNull(); if (old != null) { sent.remove(old); lost++ } }
        return MmVcMark(0, id, nowMs, pos)
    }

    /** 收到回传音频：[endPos] = 这帧结束处在回传流里的样本位置 */
    @Synchronized fun onRx(endPos: Int, nowMs: Long) {
        rx.addLast(longArrayOf(endPos.toLong() and 0xffffffffL, nowMs))
        while (rx.size > 1000) rx.removeFirst()
        if (waiting.isNotEmpty()) { val it = waiting.iterator(); while (it.hasNext()) { val (m, t4) = it.next(); val tb = rxTime(m.outPos); if (tb != null) { it.remove(); finish(m, t4, tb) } else if (nowMs - t4 > 5000) { it.remove(); lost++ } } }
    }

    private fun rxTime(outPos: Int): Long? {
        val p = outPos.toLong() and 0xffffffffL
        for (e in rx) if (e[0] > p) return e[1]
        return null
    }

    /** 节点回应（[t4] = 本机收到时刻） */
    @Synchronized fun onReply(m: MmVcMark, t4: Long) {
        if (m.kind != 1 || sent.remove(m.id) == null) return
        val rtt = ((t4 - m.t1) - (m.t3 - m.t2)).toInt()
        val th = ((m.t2 - m.t1) + (m.t3 - t4)) / 2
        off.addLast(longArrayOf(t4, rtt.toLong(), th))
        while (off.isNotEmpty() && t4 - off.first()[0] > 30_000) off.removeFirst()
        off.minByOrNull { it[1] }?.let { theta = it[2]; thetaRtt = it[1].toInt() }
        if (m.flags and MmVcMark.F_NOBLOCK != 0) { lost++; return }
        val tb = rxTime(m.outPos)
        if (tb != null) finish(m, t4, tb) else { waiting.add(m to t4); if (waiting.size > 50) { waiting.removeAt(0); lost++ } }
    }

    private fun finish(m: MmVcMark, t4: Long, tBack: Long) {
        val th = theta
        val up = (m.tRecv - th - m.t1).toInt()
        val down = (tBack - (m.tSend - th)).toInt()
        val s = Sample(up, (m.tInfer0 - m.tRecv).toInt(), (m.tInfer1 - m.tInfer0).toInt(), (m.tSend - m.tInfer1).toInt(), down, (tBack - m.t1).toInt(), m.flags and MmVcMark.F_GATED != 0, t4)
        last = s
        win.addLast(s)
        while (win.isNotEmpty() && t4 - win.first().atMs > windowMs) win.removeFirst()
    }

    /** 最近一个窗口的样本（汇总用） */
    @Synchronized fun window(): List<Sample> = win.toList()
    /** 最近 2 s 的端到端中位数（界面显示用，抖得没那么厉害）；没有样本 −1 */
    @Synchronized fun currentMs(nowMs: Long): Int = mmPct(win.filter { nowMs - it.atMs < 2000 }.map { it.total }, .5).let { if (it < 0) last?.takeIf { l -> nowMs - l.atMs < 5000 }?.total ?: -1 else it }

    /** 一行汇总：p50/p95，各段 p50（日志） */
    fun summary(): String {
        val w = window(); if (w.isEmpty()) return "无样本（丢 $lost）"
        val v = w.filter { !it.gated }
        fun f(sel: (Sample) -> Int, l: List<Sample> = w) = "${mmPct(l.map(sel), .5)}/${mmPct(l.map(sel), .95)}"
        return "端到端 p50/p95 ${f({ it.total })}ms（${w.size} 个，其中静音 ${w.size - v.size}）= 上行 ${f({ it.up })} + 凑块 ${f({ it.wait })} + 推理 ${f({ it.infer }, v.ifEmpty { w })}" +
            " + 回传缓冲 ${f({ it.outBuf })} + 下行 ${f({ it.down })}；时钟差 ${theta}ms（往返 ${thetaRtt}ms 估计），丢 $lost"
    }
}

/**
 * 推理节点一侧的打点（第 6 轮，纯逻辑，线程安全）：把请求方的样本位置一路对到「到达 → 推理块开始 / 结束 → 回传出去」。
 *  - [onReq]：收到打点；[onIn]：收到一帧原声（请求方位置终点 + 时刻）；
 *  - [onBlock]：引擎每块（输入位置区间、开始 / 结束时刻、是否静音块、这块输出在回传缓冲里的写入起点）；
 *  - [onSent]：回传线程每发一帧后调（已消费的写入位置 = 写入总数 − 缓冲余量；本帧在回传流里的结束位置）。完成的打点经 [send] 回去。
 */
class MmVcNodeTiming(private val now: () -> Long = { System.currentTimeMillis() }) {
    private class P(val m: MmVcMark, val t2: Long) { var tRecv = 0L; var t0 = 0L; var t1e = 0L; var outW = -1L; var gated = false }
    private val pend = ArrayList<P>()
    private val inRing = java.util.ArrayDeque<LongArray>()   // [位置终点, 时刻]
    @Synchronized fun reset() { pend.clear(); inRing.clear() }

    @Synchronized fun onReq(m: MmVcMark, t2: Long) {
        if (m.kind != 0) return
        val p = P(m, t2); val pos = m.pos.toLong() and 0xffffffffL
        for (e in inRing) if (e[0] > pos) { p.tRecv = e[1]; break }
        pend.add(p); if (pend.size > 60) pend.removeAt(0)
    }

    @Synchronized fun onIn(endPos: Int, t: Long) {
        val e = endPos.toLong() and 0xffffffffL
        inRing.addLast(longArrayOf(e, t)); while (inRing.size > 600) inRing.removeFirst()
        for (p in pend) if (p.tRecv == 0L && (p.m.pos.toLong() and 0xffffffffL) < e) p.tRecv = t
    }

    /** 推理块：输入是请求方位置 [inStart, inEnd)，输出写入回传缓冲的位置从 [outStartW] 起（与输入一一对应） */
    @Synchronized fun onBlock(inStart: Long, inEnd: Long, t0: Long, t1: Long, gated: Boolean, outStartW: Long) {
        for (p in pend) {
            if (p.outW >= 0) continue
            val pos = p.m.pos.toLong() and 0xffffffffL
            if (pos in inStart until inEnd) { p.t0 = t0; p.t1e = t1; p.gated = gated; p.outW = outStartW + (pos - inStart) }
        }
    }

    /** 回传线程发出一帧后：[consumedW] = 回传缓冲已消费到的写入位置；[txEndPos] = 这帧在回传流里的结束位置。返回要回给请求方的打点 */
    @Synchronized fun onSent(consumedW: Long, txEndPos: Int): List<MmVcMark> {
        if (pend.isEmpty()) return emptyList()
        val t = now(); val out = ArrayList<MmVcMark>()
        val it = pend.iterator()
        while (it.hasNext()) {
            val p = it.next()
            val stale = t - p.t2 > 5000
            if ((p.outW in 0..consumedW) || stale) {
                it.remove()
                val back = (consumedW - p.outW).coerceIn(0, MmLink.FRAME.toLong()).toInt()
                val tr = if (p.tRecv > 0) p.tRecv else p.t2
                out += p.m.copy(kind = 1, t2 = p.t2, tRecv = tr, tInfer0 = if (p.t0 > 0) p.t0 else tr, tInfer1 = if (p.t1e > 0) p.t1e else tr, tSend = t, t3 = now(),
                    outPos = txEndPos - back, flags = (if (p.gated) MmVcMark.F_GATED else 0) or (if (p.outW < 0) MmVcMark.F_NOBLOCK else 0))
            }
        }
        return out
    }
}
