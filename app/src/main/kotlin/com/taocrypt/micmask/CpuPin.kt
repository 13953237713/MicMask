package com.taocrypt.micmask

import java.io.File

/**
 * 把 shell 注入进程的线程绑到大核（排除最低频的小核簇）。
 * ORT 的 intra_op_thread_affinities 在 Android 上不生效，Java 也没有 sched_setaffinity，
 * 所以用 toybox 的 `taskset -ap`（shell 进程可以改自己 uid 的线程）。只在 shell（uid 2000）里调用。
 */
object CpuPin {
    @Volatile private var logged = false

    /** ARM 小核微架构（/proc/cpuinfo 的 CPU part）：A53/A35/A55/A510/A520/A32，高通 Kryo 银核 */
    private val LITTLE_PARTS = setOf(0xd03, 0xd04, 0xd05, 0xd46, 0xd80, 0xd01, 0x801, 0x803, 0x805)
    /** 最低频簇 ≥ 此值（kHz）且识别不出小核微架构时视为「全是性能核」（round7 N7：天玑 9300/9400 的 A720 约 2.0 GHz） */
    private const val PERF_MIN_KHZ = 1_800_000L

    /** 每个 cpu 的 CPU part（读不到返回空表） */
    private fun cpuParts(): Map<Int, Int> = runCatching {
        val m = HashMap<Int, Int>(); var cur = -1
        File("/proc/cpuinfo").forEachLine { l ->
            val k = l.substringBefore(':').trim(); val v = l.substringAfter(':', "").trim()
            when (k) {
                "processor" -> cur = v.toIntOrNull() ?: -1
                "CPU part" -> if (cur >= 0) v.removePrefix("0x").toIntOrNull(16)?.let { m[cur] = it }
            }
        }
        m
    }.getOrDefault(emptyMap())

    /** 大核编号（按最高频率降序）；全是性能核或没法区分时返回空（= 不绑、按全部核心算）
     *  round7 N7：先按微架构判断小核（A5xx/A3x/Kryo 银核），全大核芯片（天玑 9300/9400、骁龙 8 Elite）不再只取 4 核；
     *  读不到 CPU part 时：低于 1.8 GHz 且低于最高频 70% 的才算小核 */
    fun bigCores(): List<Int> = runCatching {
        val cpus = File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }.orEmpty()
            .mapNotNull { d ->
                val f = File(d, "cpufreq/cpuinfo_max_freq").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull() ?: return@mapNotNull null
                d.name.removePrefix("cpu").toInt() to f
            }
        if (cpus.isEmpty()) return emptyList()
        val parts = cpuParts()
        val maxF = cpus.maxOf { it.second }
        val pick = if (parts.isNotEmpty() && cpus.all { parts.containsKey(it.first) }) {
            cpus.filter { parts[it.first] !in LITTLE_PARTS }
        } else {
            if (cpus.map { it.second }.distinct().size < 2) return emptyList()
            cpus.filter { it.second >= PERF_MIN_KHZ || it.second * 10 >= maxF * 7 }
        }
        if (pick.size == cpus.size || pick.size < 2) return emptyList()   // 全是性能核 / 只剩 1 个：不绑
        pick.sortedByDescending { it.second }.map { it.first }
    }.getOrDefault(emptyList())

    fun pinSelf(why: String) {
        if (android.os.Process.myUid() != 2000) return
        val big = bigCores()
        val status = runCatching { File("/proc/self/status").readLines().firstOrNull { it.startsWith("Cpus_allowed_list") }?.substringAfter(':')?.trim() }.getOrNull()
        val cpuset = runCatching { File("/proc/self/cpuset").readText().trim() }.getOrNull()
        if (big.size < 2) { if (!logged) { logged = true; L.i("绑大核：跳过（无法区分大小核） cpuset=$cpuset 允许=$status") }; return }
        val mask = big.fold(0L) { m, c -> m or (1L shl c) }
        val r = runCatching {
            val p = ProcessBuilder("taskset", "-ap", java.lang.Long.toHexString(mask), android.os.Process.myPid().toString())
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor() to out
        }
        val ok = r.getOrNull()?.first == 0
        val after = runCatching { File("/proc/self/status").readLines().firstOrNull { it.startsWith("Cpus_allowed_list") }?.substringAfter(':')?.trim() }.getOrNull()
        L.i("绑大核（$why）：cpu ${big.sorted().joinToString(",")} ${if (ok) "成功" else "失败 " + (r.exceptionOrNull()?.message ?: r.getOrNull()?.second?.lines()?.lastOrNull { it.isNotBlank() })} cpuset=$cpuset 允许=$status→$after")
    }
}
