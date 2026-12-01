package com.taocrypt.micmask.inject

import kotlin.math.floor

/**
 * round7 N6：传音接收注入的连续追速（自适应重采样）。
 *
 * 打 QQ 电话日志（小米 25102RKBEC，仅接收）：电脑按实时发包，手机注入通道的实际消费比墙钟慢约 6.5%，
 * 接收缓冲每秒多出 60–70 ms，只能靠「每秒裁一刀」+ 断流补静音维持，QQ 的 AGC 跟着抽动（忽大忽小）。
 * 这里按输出缓冲近 1 s 谷底相对目标的偏差，用 PI 控制连续改读取速率（±[MAX]，默认 ±8%），线性插值重采样：
 * 正常设备时钟差 < 0.1%，速率几乎恒为 1（插值位置为整数时输出与输入逐样本相同）；持续偏慢时速率平滑升到 1.0x，不再硬裁。
 * 只在 InjectorService 的 liveLoop 线程里用（单线程）。
 */
class RxRateTracker(private val src: ShortRing, private val sr: Int = 48000) {
    companion object {
        const val MAX = 0.08
        /** 比例项：谷底高出目标 100 ms → 速率 +3% */
        const val KP = 0.3
        /** 积分项：谷底持续高出 100 ms，每秒速率再 +1.5%（吸收恒定的速率差） */
        const val KI = 0.15
        /** 每帧（10 ms）速率最多变 0.1%，避免音高抖动 */
        const val SLEW = 0.001
    }

    private val buf = FloatArray(4096)
    private val tmp = ShortArray(2048)
    private var have = 0
    private var pos = 0.0
    @Volatile var ratio = 1.0; private set
    private var target = 1.0
    private var integ = 0.0
    // 统计（日志用，取走后清零）
    private var sumR = 0.0; private var nR = 0; private var minR = 9.0; private var maxR = 0.0
    var consumedIn = 0L; private set
    var produced = 0L; private set

    /** 还没吐出去的输入样本（算进缓冲水位） */
    fun buffered(): Int = (have - floor(pos).toInt()).coerceAtLeast(0)

    /** 断流 / 重新预缓冲 / 换会话时调；[keepDrift] = 保留已学到的速率差（积分项） */
    fun reset(keepDrift: Boolean) {
        have = 0; pos = 0.0
        if (!keepDrift) integ = 0.0
        target = (1.0 + integ).coerceIn(1 - MAX, 1 + MAX); ratio = target
    }

    /** 每秒一次：[valley] 近 1 s 输出缓冲谷底（样本），[want] 目标水位（样本） */
    fun update(valley: Int, want: Int) {
        val e = (valley - want).toDouble() / sr
        integ = (integ + e * KI).coerceIn(-MAX, MAX)
        target = (1.0 + integ + e * KP).coerceIn(1 - MAX, 1 + MAX)
    }

    /** 读 [n] 个输出样本到 [out]，返回实际个数（< n = 输入不够，断流） */
    fun read(out: ShortArray, n: Int): Int {
        ratio += (target - ratio).coerceIn(-SLEW, SLEW)
        val r = ratio
        val need = floor(pos + (n - 1) * r).toInt() + 2
        if (have < need) {
            val drop = floor(pos).toInt().coerceAtMost(have)
            if (drop > 0) { System.arraycopy(buf, drop, buf, 0, have - drop); have -= drop; pos -= drop }
            val want = (need - have).coerceAtMost(minOf(tmp.size, buf.size - have))
            val k = src.read(tmp, 0, want)
            for (i in 0 until k) buf[have + i] = tmp[i].toFloat()
            have += k
        }
        var o = 0
        val p0 = pos
        while (o < n) {
            val i0 = floor(pos).toInt()
            if (i0 + 1 >= have) break
            val f = pos - i0
            out[o++] = (buf[i0] + (buf[i0 + 1] - buf[i0]) * f).toInt().coerceIn(-32768, 32767).toShort()
            pos += r
        }
        consumedIn += floor(pos).toLong() - floor(p0).toLong()
        produced += o
        sumR += r; nR++; if (r < minR) minR = r; if (r > maxR) maxR = r
        return o
    }

    /** 取走统计：平均 / 最小 / 最大速率；没有数据返回 null */
    fun takeStats(): Triple<Double, Double, Double>? {
        if (nR == 0) return null
        val t = Triple(sumR / nR, minR, maxR)
        sumR = 0.0; nR = 0; minR = 9.0; maxR = 0.0
        return t
    }
}
