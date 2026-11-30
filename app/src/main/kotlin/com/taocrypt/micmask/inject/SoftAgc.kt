/*
 * MicMask — GPL-3.0-or-later
 *
 * 软件自动增益（2.1.1-alpha.18）：换到增益偏低的录音源（vivo V2329A 上源 6 比源 7 低约 25 dB，实测块电平 -59~-64 dB 对 -34~-37 dB）时，
 * 把语音拉回改前的电平，否则 AI 的静音门限（-60 dB）会把整块当静音跳过，目标录到的就是静音。
 *  - 目标：语音帧（10 ms RMS）峰值保持在 [targetDb]（取改前实测的语音峰值，限 -45 ~ -20 dB）
 *  - 增益 0 ~ [maxGainDb]（30 dB）；降增益快（1 dB/帧），升增益慢（0.1 dB/帧 ≈ 10 dB/s）
 *  - 噪声门：帧电平低于「底噪 + 10 dB」且低于 [gateDb] 以上的语音判据时，总增益压到 ≤ 6 dB（开门 3 dB/帧，关门 0.3 dB/帧）
 *  - 输出软限幅（0.9 以上压缩），避免高增益时削波
 * 未启用时只量电平（[lastRawDb] / [secPeak]），供换源判定用。
 */
package com.taocrypt.micmask.inject

import kotlin.math.log10
import kotlin.math.pow

class SoftAgc {
    @Volatile var enabled = false; private set
    var targetDb = -32f; private set
    var maxGainDb = 30f
    var gateDb = -80f
    private var peakDb = -90f
    private var floorDb = -90f
    private var gainDb = 0f
    private var gateAttDb = 0f
    private var lastLin = 1f
    /** 最近一帧原始（增益前）电平 */
    var lastRawDb = -120f; private set
    /** 本秒内原始电平最大值（takeSecPeak 取走后清零） */
    private var secPeak = -200f

    fun start(refDb: Float, initGainDb: Float) {
        targetDb = refDb.coerceIn(-45f, -20f)
        gainDb = initGainDb.coerceIn(0f, maxGainDb)
        peakDb = targetDb - gainDb
        floorDb = -90f; gateAttDb = 0f
        lastLin = dbToLin(gainDb)
        enabled = true
    }

    fun stop() { enabled = false; gainDb = 0f; gateAttDb = 0f; lastLin = 1f }

    /** 当前总增益（dB，含噪声门） */
    fun gainNowDb(): Float = if (enabled) gainDb + gateAttDb else 0f

    /** 取走本秒原始电平峰值（没有帧时 -200） */
    fun takeSecPeak(): Float { val p = secPeak; secPeak = -200f; return p }

    /** 就地处理一帧 */
    fun process(buf: ShortArray, n: Int) {
        if (n <= 0) return
        var e = 0.0
        for (i in 0 until n) { val x = buf[i] / 32768.0; e += x * x }
        val db = (10 * log10(e / n + 1e-12)).toFloat()
        lastRawDb = db
        if (db > secPeak) secPeak = db
        if (!enabled) return
        // 底噪：低了立刻跟，高了每帧只升 0.02 dB（2 dB/s）
        floorDb = if (db < floorDb) db else minOf(floorDb + 0.02f, db)
        val voiced = db > maxOf(gateDb, floorDb + 10f)
        if (voiced) {
            peakDb = if (db > peakDb) peakDb + (db - peakDb) * 0.3f else maxOf(db, peakDb - 0.03f)
        }
        val want = (targetDb - peakDb).coerceIn(0f, maxGainDb)
        gainDb = if (want < gainDb) maxOf(want, gainDb - 1f) else minOf(want, gainDb + 0.1f)
        val attWant = if (voiced) 0f else -(gainDb - 6f).coerceAtLeast(0f)
        gateAttDb = if (attWant > gateAttDb) minOf(attWant, gateAttDb + 3f) else maxOf(attWant, gateAttDb - 0.3f)
        val lin = dbToLin(gainDb + gateAttDb)
        val l0 = lastLin
        for (i in 0 until n) {
            val g = l0 + (lin - l0) * (i + 1) / n
            var y = buf[i] / 32768f * g
            val a = kotlin.math.abs(y)
            if (a > 0.9f) y = (if (y > 0) 1f else -1f) * (0.9f + 0.1f * kotlin.math.tanh(((a - 0.9f) / 0.1f).toDouble()).toFloat())
            buf[i] = (y * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
        lastLin = lin
    }

    private fun dbToLin(db: Float): Float = 10.0.pow(db / 20.0).toFloat()
}
