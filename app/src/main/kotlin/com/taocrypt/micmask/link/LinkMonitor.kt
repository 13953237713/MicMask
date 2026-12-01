package com.taocrypt.micmask.link

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import com.taocrypt.micmask.L
import com.taocrypt.micmask.tr

/**
 * 传音 / 推理节点的耳返（第 6 轮）。远程模式下本机没有变声引擎输出，注入服务的耳返（只接本地引擎）就没声：
 *  - 「请对方代为变声」：播放节点回传的变声结果（[SRC_VC]，本来就在回传，只是以前只注入不耳返）；
 *  - 传音发送、本机没变声：请接收方回传一路低码率监听流（CAP_MON_REQ / CAP_MON，[SRC_MON]），听到的是对方实际收到的声音；
 *  - 上面两种都没有（对方旧版 / 电脑没开 / 断了）：「本地原声耳返」兜底（[SRC_RAW]，界面明确写「原声」）；
 *  - 本机自己在变声（发送取的是变声输出）：注入服务原有耳返在工作（[SRC_SHELL]），这里不出声。
 *  - alpha.25 规则「耳返 = 最终送进目标应用的那路」：接收注入时放收到并注入的那路（[SRC_RX]，例如电脑第三方变声软件传回的声音），
 *    不放本机变声 / 原声（注入期间注入服务的耳返已关，发送取的是真麦）。
 * App 进程里一条低延迟 AudioTrack（媒体流），缓冲只盖网络抖动（30–100 ms，随抖动自适应），不额外加大延迟。
 */
object LinkMonitor {
    const val SRC_NONE = 0; const val SRC_VC = 1; const val SRC_MON = 2; const val SRC_RAW = 3; const val SRC_SHELL = 4
    /** alpha.25：接收注入中收到并注入目标应用的那路（耳返 = 最终送进目标应用的声音，例如电脑第三方变声软件传回的） */
    const val SRC_RX = 5
    /** 模式：0 关；1 自动（远端回传优先，没有时本地原声）；2 只听远端回传 */
    const val MODE_OFF = 0; const val MODE_AUTO = 1; const val MODE_REMOTE = 2

    @Volatile var mode = MODE_OFF
    @Volatile var src = SRC_NONE; private set
    /** 当前耳返延迟估计（毫秒）：远端 = 实测往返（打点 / 监听流）+ 本机耳返缓冲；原声 = 采集 10 + 缓冲；−1 = 不在放 */
    @Volatile var latencyMs = -1; private set
    @Volatile private var pathMs = 0
    @Volatile private var lastRemoteMs = 0L
    @Volatile private var lastAnyMs = 0L
    private val buf = MmPlayout(40, 300)
    private val target = MmBufTarget(udpMin = 30, udpMax = 100, tcpMin = 60, tcpMax = 160)
    @Volatile private var th: Thread? = null

    fun label(s: Int = src): String = when (s) {
        SRC_VC -> tr("远端回传（对方变声后）")
        SRC_MON -> tr("远端回传（对方收到的声音）")
        SRC_RAW -> tr("本地原声（不是变声后的声音）")
        SRC_SHELL -> tr("本机变声（注入服务耳返）")
        SRC_RX -> tr("接收注入（送进目标应用的声音）")
        else -> tr("无")
    }

    /** 远端回传的一帧：[kind] = SRC_VC / SRC_MON；[netMs] = 到这里为止的实测延迟（−1 = 未知）；[jitterMs]/[tcp] 定缓冲 */
    fun remote(pcm: ShortArray, kind: Int, netMs: Int, jitterMs: Float, tcp: Boolean) {
        if (mode == MODE_OFF) return
        val now = System.currentTimeMillis()
        lastRemoteMs = now
        feed(pcm, kind, netMs, jitterMs, tcp, now)
    }

    /** 本地原声（发送线程）：只在自动模式、0.6 s 内没有远端回传时用 */
    fun local(pcm: ShortArray, off: Int = 0, len: Int = pcm.size) {
        if (mode != MODE_AUTO) return
        val now = System.currentTimeMillis()
        if (now - lastRemoteMs < 600) return
        feed(if (off == 0 && len == pcm.size) pcm else pcm.copyOfRange(off, off + len), SRC_RAW, 10, 0f, false, now)
    }

    /** 本机变声在跑：注入服务的耳返负责，这里停掉自己的 */
    fun shellActive(on: Boolean) {
        if (on && src != SRC_SHELL) { stopTrack(); src = SRC_SHELL; latencyMs = -1 }
        else if (!on && src == SRC_SHELL) src = SRC_NONE
    }

    @Synchronized private fun feed(pcm: ShortArray, kind: Int, netMs: Int, jitterMs: Float, tcp: Boolean, now: Long) {
        if (src != kind) {
            if (src != SRC_NONE && src != SRC_SHELL) L.i("传音：耳返来源 ${label(src)} → ${label(kind)}")
            else L.i("传音：耳返开始，来源 ${label(kind)}")
            src = kind; buf.clear()
        }
        val t = if (kind == SRC_RAW) 30 else target.update(jitterMs, tcp, 0, buf.underruns, now)
        buf.targetMs = t
        pathMs = netMs
        buf.write(pcm)
        lastAnyMs = now
        if (th == null) startTrack()
        latencyMs = (if (netMs >= 0) netMs else 0) + buf.sizeMs()
    }

    private fun startTrack() {
        val t = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val min = AudioTrack.getMinBufferSize(MmLink.SR, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val at = runCatching {
                val b = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(MmLink.SR).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(min, MmLink.SR / 25 * 2)).setTransferMode(AudioTrack.MODE_STREAM)
                if (Build.VERSION.SDK_INT >= 26) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                b.build()
            }.getOrNull()
            if (at == null) { L.w("传音：耳返 AudioTrack 打开失败"); th = null; return@Thread }
            at.play()
            val f = ShortArray(MmLink.FRAME)
            try {
                while (th === Thread.currentThread() && mode != MODE_OFF && System.currentTimeMillis() - lastAnyMs < 2000) {
                    buf.read(f, f.size)
                    if (at.write(f, 0, f.size) < 0) break
                }
            } finally {
                runCatching { at.stop() }; runCatching { at.release() }
                if (th === Thread.currentThread()) { th = null; if (src != SRC_SHELL) { src = SRC_NONE; latencyMs = -1 } }
            }
        }, "link-monitor")
        th = t; t.start()
    }

    private fun stopTrack() { th = null; buf.clear() }

    fun stop() { stopTrack(); if (src != SRC_SHELL) src = SRC_NONE; latencyMs = -1 }
}
