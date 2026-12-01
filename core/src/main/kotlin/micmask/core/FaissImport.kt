package micmask.core

import java.io.BufferedInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 手机上把 RVC 训练出的 faiss `.index`（IndexIVFFlat 文件头 IwFl；round7 起也支持 IndexIVFScalarQuantizer 文件头 IwSq，反量化导入）转成 [FaissIvfIndex] 的 ATRIIDX1 格式。
 * 向量太多时按倒排表等比例抽样到 [cap] 个（默认 1 万，v2 约 30 MB），控制内存和检索耗时；聚类中心保持不变。
 */
object FaissImport {

    class Info(val d: Int, val nlist: Int, val ntotal: Long, val kept: Int, val lists: Int = nlist)

    private class Rd(i: InputStream) {
        val s = BufferedInputStream(i, 1 shl 20)
        private val b8 = ByteArray(8)
        fun bytes(n: Int): ByteArray { val a = ByteArray(n); var o = 0; while (o < n) { val r = s.read(a, o, n - o); if (r < 0) throw IllegalArgumentException("index 文件不完整"); o += r }; return a }
        fun skip(n0: Long) { var n = n0; while (n > 0) { val r = s.skip(n); if (r <= 0) { bytes(1); n-- } else n -= r } }
        fun u8() = bytes(1)[0].toInt() and 0xff
        fun i32() = ByteBuffer.wrap(bytes(4)).order(ByteOrder.LITTLE_ENDIAN).int
        fun i64() = ByteBuffer.wrap(bytes(8)).order(ByteOrder.LITTLE_ENDIAN).long
        fun f32() = ByteBuffer.wrap(bytes(4)).order(ByteOrder.LITTLE_ENDIAN).float
        fun fourcc() = String(bytes(4), Charsets.US_ASCII)
    }

    /** IEEE 754 半精度 → float */
    internal fun half(h: Int): Float {
        val sgn = (h ushr 15) and 1; val e = (h ushr 10) and 0x1f; val m = h and 0x3ff
        val v = when (e) { 0 -> m / 1024f * Math.pow(2.0, -14.0).toFloat(); 31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN; else -> (1 + m / 1024f) * Math.pow(2.0, (e - 15).toDouble()).toFloat() }
        return if (sgn == 1) -v else v
    }

    private class Hdr(val d: Int, val ntotal: Long, val metric: Int)
    private fun header(r: Rd): Hdr {
        val d = r.i32(); val nt = r.i64(); r.i64(); r.i64(); r.u8()
        val metric = r.i32(); if (metric > 1) r.f32()
        return Hdr(d, nt, metric)
    }

    fun convert(input: InputStream, out: File, cap: Int = 10000, maxLists: Int = 128): Info {
        val r = Rd(input)
        val h = r.fourcc()
        if (h == "IvSQ") throw IllegalArgumentException("这个索引是旧版 IVF-SQ 格式（IvSQ），暂不支持，可以不导入索引")
        if (h != "IwFl" && h != "IvFl" && h != "IwSq") throw IllegalArgumentException("不支持的 index 类型 $h（只支持 RVC 的 IVF-Flat / IVF-SQ），可以不导入索引")
        val hd = header(r)
        if (hd.metric != 1) throw IllegalArgumentException("只支持 L2 距离的 index")
        val d = hd.d
        val nlist = r.i64().toInt(); r.i64()   // nlist, nprobe
        // 量化器：IndexFlatL2
        val qh = r.fourcc()
        if (qh != "IxF2" && qh != "IxFl") throw IllegalArgumentException("不支持的量化器 $qh")
        val qhd = header(r)
        val qn = r.i64()   // 向量元素个数（float）
        if (qn != nlist.toLong() * d || qhd.d != d) throw IllegalArgumentException("聚类中心大小不符")
        val cent = r.bytes((qn * 4).toInt())
        // direct map
        if (h == "IwFl" || h == "IwSq") { val dm = r.u8(); r.skip(r.i64() * 8); if (dm == 2) r.skip(r.i64() * 16) }
        else { r.u8(); r.skip(r.i64() * 8) }
        // round7 N10：IVF-SQ（IwSq）= 标量量化码本 + by_residual，读的时候反量化成 float，后面走同一套精简流程
        val sq = if (h == "IwSq") Sq.read(r, d) else null
        // IwSq：ScalarQuantizer 之后是 code_size（size_t）再 by_residual（faiss write_index 顺序）
        if (sq != null && r.i64().toInt() != sq.codeSize) throw IllegalArgumentException("IVF-SQ 编码长度不符，可以不导入索引")
        val byResidual = sq != null && r.u8() != 0
        // 倒排表
        val il = r.fourcc()
        if (il != "ilar") throw IllegalArgumentException("不支持的倒排表 $il")
        if (r.i64().toInt() != nlist) throw IllegalArgumentException("倒排表数量不符")
        val codeSize = r.i64().toInt()
        if (sq == null && codeSize != d * 4) throw IllegalArgumentException("不是 Flat 编码（code_size=$codeSize）")
        if (sq != null && codeSize != sq.codeSize) throw IllegalArgumentException("IVF-SQ 编码长度不符（code_size=$codeSize，应为 ${sq.codeSize}），可以不导入索引")
        val sizes = LongArray(nlist)
        when (val kind = r.fourcc()) {
            "full" -> { val n = r.i64().toInt(); for (i in 0 until n) sizes[i] = r.i64() }
            "sprs" -> { val n = r.i64().toInt(); var i = 0; while (i < n) { sizes[r.i64().toInt()] = r.i64(); i += 2 } }
            else -> throw IllegalArgumentException("不支持的倒排表格式 $kind")
        }
        val ntotal = sizes.sum()
        val ratio = if (ntotal > cap) cap.toDouble() / ntotal else 1.0
        val keep = IntArray(nlist) { if (sizes[it] == 0L) 0 else maxOf(1, Math.round(sizes[it] * ratio).toInt()).coerceAtMost(sizes[it].toInt()) }
        // 读出保留的向量（约 1 万 × d，v2 约 30 MB）
        val lists = Array(nlist) { li ->
            val n = sizes[li].toInt(); val k = keep[li]
            val v = FloatArray(k * d); var next = 0
            for (i in 0 until n) {
                val want = next < k && i == (next.toLong() * n / k).toInt()
                if (want) {
                    if (sq == null) ByteBuffer.wrap(r.bytes(codeSize)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(v, next * d, d)
                    else {
                        sq.decode(r.bytes(codeSize), v, next * d)
                        if (byResidual) { val cb = ByteBuffer.wrap(cent).order(ByteOrder.LITTLE_ENDIAN); for (j in 0 until d) v[next * d + j] += cb.getFloat((li * d + j) * 4) }
                    }
                    next++
                } else r.skip(codeSize.toLong())
            }
            r.skip(n * 8L)   // ids
            v
        }
        val c0 = FloatArray(nlist * d).also { ByteBuffer.wrap(cent).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
        // 聚类中心太多（RVC 常见 1000~3000）时每帧找中心就要扫几千个向量，手机上太慢：
        // 把中心再聚成 maxLists 组、合并倒排表，新中心取组内向量的均值（nprobe=1 检索）
        val (groups, ng) = if (nlist > maxLists) regroup(c0, keep, nlist, d, maxLists) else IntArray(nlist) { it } to nlist
        val members = Array(ng) { g -> (0 until nlist).filter { groups[it] == g && keep[it] > 0 } }.filter { it.isNotEmpty() }
        val nl = members.size
        val kept = keep.sum()
        val starts = IntArray(nl + 1).also { for (g in 0 until nl) it[g + 1] = it[g] + members[g].sumOf { li -> keep[li] } }
        val newCent = FloatArray(nl * d)
        for (g in 0 until nl) {
            if (ng == nlist) { System.arraycopy(c0, members[g][0] * d, newCent, g * d, d); continue }
            val cnt = starts[g + 1] - starts[g]
            for (li in members[g]) { val v = lists[li]; for (i in v.indices) newCent[g * d + i % d] += v[i] }
            for (j in 0 until d) newCent[g * d + j] /= cnt
        }
        DataOutputStream(out.outputStream().buffered(1 shl 20)).use { o ->
            val bb = ByteBuffer.allocate(8 + 12 + (nl + 1) * 4).order(ByteOrder.LITTLE_ENDIAN)
            bb.put("ATRIIDX1".toByteArray(Charsets.US_ASCII)); bb.putInt(nl); bb.putInt(d); bb.putInt(kept)
            starts.forEach { bb.putInt(it) }
            o.write(bb.array())
            fun wf(a: FloatArray) { val x = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN); x.asFloatBuffer().put(a); o.write(x.array()) }
            wf(newCent)
            val ids = ByteBuffer.allocate(kept * 4).order(ByteOrder.LITTLE_ENDIAN); for (i in 0 until kept) ids.putInt(i); o.write(ids.array())
            for (g in 0 until nl) for (li in members[g]) wf(lists[li])
        }
        return Info(d, nlist, ntotal, kept, nl)
    }

    /** faiss ScalarQuantizer（qtype: 0=8bit 1=4bit 2=8bit_uniform 3=4bit_uniform 4=fp16 5=8bit_direct 7=bf16；6bit 等不支持） */
    private class Sq(val qtype: Int, val d: Int, val codeSize: Int, val trained: FloatArray) {
        fun decode(c: ByteArray, v: FloatArray, off: Int) {
            for (i in 0 until d) {
                v[off + i] = when (qtype) {
                    0, 2 -> { val x = (c[i].toInt() and 0xff); lin(i, (x + 0.5f) / 255f) }
                    1, 3 -> { val x = (c[i / 2].toInt() and 0xff) shr ((i and 1) * 4) and 0xf; lin(i, (x + 0.5f) / 15f) }
                    4 -> FaissImport.half(((c[2 * i].toInt() and 0xff) or ((c[2 * i + 1].toInt() and 0xff) shl 8)))
                    5 -> (c[i].toInt() and 0xff).toFloat()
                    7 -> java.lang.Float.intBitsToFloat(((c[2 * i].toInt() and 0xff) or ((c[2 * i + 1].toInt() and 0xff) shl 8)) shl 16)
                    else -> 0f
                }
            }
        }
        /** 非 uniform：trained = vmin[d] + vdiff[d]；uniform：trained = [vmin, vdiff] */
        private fun lin(i: Int, t: Float): Float =
            if (qtype == 0 || qtype == 1) trained[i] + t * trained[d + i] else trained[0] + t * trained[1]
        companion object {
            private val NAMES = mapOf(6 to "6bit", 8 to "8bit_direct_signed")
            fun read(r: Rd, d: Int): Sq {
                val qtype = r.i32(); r.i32(); r.f32()   // qtype, rangestat, rangestat_arg
                val sd = r.i64().toInt(); val cs = r.i64().toInt()
                val n = r.i64()
                if (n < 0 || n > 1_000_000) throw IllegalArgumentException("IVF-SQ 码本大小异常（$n），可以不导入索引")
                val tr = FloatArray(n.toInt()) { r.f32() }
                if (sd != d) throw IllegalArgumentException("IVF-SQ 维度不符（$sd ≠ $d）")
                val need = when (qtype) { 0, 1 -> 2 * d; 2, 3 -> 2; 4, 5, 7 -> 0; else -> -1 }
                if (need < 0) throw IllegalArgumentException("这个索引是 IVF-SQ（${NAMES[qtype] ?: "qtype=$qtype"}）格式，暂不支持，可以不导入索引")
                if (tr.size < need) throw IllegalArgumentException("IVF-SQ 码本不完整（${tr.size} < $need）")
                val expect = when (qtype) { 1, 3 -> (d + 1) / 2; 4, 7 -> 2 * d; else -> d }
                if (cs != expect) throw IllegalArgumentException("IVF-SQ 编码长度不符（$cs ≠ $expect）")
                return Sq(qtype, d, cs, tr)
            }
        }
    }

    /** 加权 k-means（权重=表内保留向量数），返回每个原中心所属的组 */
    private fun regroup(c: FloatArray, w: IntArray, n: Int, d: Int, k: Int, iters: Int = 10): Pair<IntArray, Int> {
        val cen = FloatArray(k * d)
        for (g in 0 until k) System.arraycopy(c, (g.toLong() * n / k).toInt() * d, cen, g * d, d)
        val asg = IntArray(n)
        repeat(iters) {
            for (i in 0 until n) {
                var best = 0; var bd = Float.MAX_VALUE
                for (g in 0 until k) { var s = 0f; for (j in 0 until d) { val t = c[i * d + j] - cen[g * d + j]; s += t * t }; if (s < bd) { bd = s; best = g } }
                asg[i] = best
            }
            val sum = DoubleArray(k * d); val cnt = DoubleArray(k)
            for (i in 0 until n) { val ww = maxOf(w[i], 1).toDouble(); val g = asg[i]; cnt[g] += ww; for (j in 0 until d) sum[g * d + j] += c[i * d + j] * ww }
            for (g in 0 until k) if (cnt[g] > 0) for (j in 0 until d) cen[g * d + j] = (sum[g * d + j] / cnt[g]).toFloat()
        }
        return asg to k
    }
}
