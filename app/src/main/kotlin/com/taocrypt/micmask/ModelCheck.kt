package com.taocrypt.micmask

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * round7 N14：ONNX 文件完整性快速检查（不加载模型）。按 protobuf 线格式走一遍 ModelProto 顶层字段和 GraphProto 的一层字段：
 * 截断（字段长度越过文件尾）、不是 protobuf（非法线类型）、没有图（字段 7）都会查出来。mmap 读，不占 Java 堆。
 * 返回问题描述；没问题返回 null。
 */
object ModelCheck {
    fun onnxProblem(f: File): String? = runCatching {
        val len = f.length()
        if (len < 1024) return "文件太小（$len 字节）"
        if (len > Int.MAX_VALUE) return null   // 超过 2 GB 的不查（实时模型都远小于这个）
        val b = RandomAccessFile(f, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, len) }
        val n = len.toInt()
        var graph: IntArray? = null
        walk(b, 0, n) { num, wire, vs, ve -> if (num == 7 && wire == 2) graph = intArrayOf(vs, ve) }?.let { return it }
        val g = graph ?: return "没有计算图（不是 ONNX 模型）"
        walk(b, g[0], g[1]) { _, _, _, _ -> }?.let { return "计算图$it" }
        null
    }.getOrElse { "读取失败：${it.message}" }

    private fun walk(b: java.nio.ByteBuffer, from: Int, to: Int, cb: (Int, Int, Int, Int) -> Unit): String? {
        var p = from
        fun varint(): Long? {
            var r = 0L; var sh = 0
            while (true) {
                if (p >= to || sh > 63) return null
                val x = b.get(p++).toInt() and 0xff
                r = r or ((x and 0x7f).toLong() shl sh)
                if (x < 0x80) return r
                sh += 7
            }
        }
        while (p < to) {
            val at = p
            val tag = varint() ?: return "在 $at 处截断"
            val num = (tag ushr 3).toInt(); val w = (tag and 7).toInt()
            if (num <= 0) return "在 $at 处字段号无效"
            when (w) {
                0 -> { varint() ?: return "在 $at 处截断"; cb(num, w, p, p) }
                1 -> { if (p + 8 > to) return "在 $at 处截断"; cb(num, w, p, p + 8); p += 8 }
                5 -> { if (p + 4 > to) return "在 $at 处截断"; cb(num, w, p, p + 4); p += 4 }
                2 -> {
                    val l = varint() ?: return "在 $at 处截断"
                    if (l < 0 || p + l > to) return "在 $at 处截断（字段 $num 长 $l，超出文件尾 ${to - p}）"
                    cb(num, w, p, (p + l).toInt()); p += l.toInt()
                }
                else -> return "在 $at 处线类型 $w 无效（不是 ONNX / 已损坏）"
            }
        }
        return null
    }
}
