package com.taocrypt.micmask.inject

/**
 * 低延迟变调（双读头延迟线 + 三角窗交叉淡化）。
 * 窗长约 40 ms → 额外延迟约 20–40 ms。不改共振峰，只是「变调」，用来先打通实时链路。
 */
class PitchShifter(private val sr: Int, windowMs: Int = 40) {
    private val win = (sr * windowMs / 1000).coerceAtLeast(256)
    private val size = win * 2
    private val buf = FloatArray(size)
    private var w = 0
    private var phase = 0f // 0..win

    // ---- 抗混叠：变调超过 +12 半音（ratio > 2）时，读头比写头快一倍以上，
    // 高于 sr/2/ratio 的成分会折叠成刺耳的金属声 → 输入先过 4 阶巴特沃斯低通（两级 biquad）
    private var aaRatio = 0f
    private var aaOn = false
    private val aa1 = FloatArray(7); private val aa2 = FloatArray(7) // b0 b1 b2 a1 a2 z1 z2

    private fun setAa(ratio: Float) {
        aaRatio = ratio
        aaOn = ratio > 2.0001f
        if (!aaOn) return
        val fc = (0.45f * sr / ratio).coerceAtLeast(1500f)
        lp(aa1, fc, 0.5412); lp(aa2, fc, 1.3066)
    }
    private fun lp(q: FloatArray, f: Float, Q: Double) {
        val w = 2 * Math.PI * f / sr; val c = Math.cos(w); val a = Math.sin(w) / (2 * Q); val a0 = 1 + a
        q[0] = ((1 - c) / 2 / a0).toFloat(); q[1] = ((1 - c) / a0).toFloat(); q[2] = q[0]
        q[3] = (-2 * c / a0).toFloat(); q[4] = ((1 - a) / a0).toFloat()
    }
    private fun bq(q: FloatArray, x: Float): Float {
        val y = q[0] * x + q[5]; q[5] = q[1] * x - q[3] * y + q[6]; q[6] = q[2] * x - q[4] * y; return y
    }

    fun process(x: Float, ratio: Float): Float {
        if (ratio != aaRatio && (Math.abs(ratio - aaRatio) > aaRatio * 0.005f || (ratio > 2.0001f) != aaOn)) setAa(ratio)
        buf[w] = if (aaOn) bq(aa2, bq(aa1, x)) else x
        // 读头相对写头的延迟在 [0, win) 里滑动；ratio>1 时读得比写快
        phase += 1f - ratio
        while (phase < 0f) phase += win
        while (phase >= win) phase -= win
        val d1 = phase
        var d2 = phase + win / 2f
        if (d2 >= win) d2 -= win
        val g1 = 1f - Math.abs(d1 - win / 2f) / (win / 2f)
        val g2 = 1f - Math.abs(d2 - win / 2f) / (win / 2f)
        val y = read(d1) * g1 + read(d2) * g2
        w = (w + 1) % size
        return y
    }

    private fun read(delay: Float): Float {
        var p = w - delay
        while (p < 0f) p += size
        val i = p.toInt()
        val f = p - i
        val a = buf[i % size]
        val b = buf[(i + 1) % size]
        return a + (b - a) * f
    }
}
