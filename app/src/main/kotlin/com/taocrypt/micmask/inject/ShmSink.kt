/*
 * MicMask — GPL-3.0-or-later
 *
 * 「进程内供音（模块）」写入端：注入服务把变声后的 48 kHz 单声道 s16 写进 /dev/micmask/pcm，
 * 目标应用进程里的 Zygisk 后端在录音读取时直接取用（不注册 AudioPolicy、不建注入轨道）。
 * 共享内存布局见 tools/magisk-module/native/micmask_shm.h；JNI 在 libmicmask_vocoder（app/src/main/cpp/shm/jni_shm.cpp）。
 * App 侧（检测模块、写白名单）也用这里的常量与 [writeTargets]。
 */
package com.taocrypt.micmask.inject

import java.io.File

object ShmSink {
    const val DIR = "/dev/micmask"
    const val PCM = "$DIR/pcm"
    const val STAT = "$DIR/stat"
    const val TARGETS = "$DIR/targets.txt"
    const val STATUS = "$DIR/status"
    /** 与 micmask_shm.h 的 sizeof(MmPcm) 一致 */
    const val PCM_SIZE = 192128L
    const val TARGET_MS = 40

    @Volatile private var lib: Boolean? = null
    @Volatile var loadError: String? = null; private set

    fun available(): Boolean {
        lib?.let { return it }
        synchronized(this) {
            lib?.let { return it }
            // 注入服务在 shell 进程里时 loadLibrary 按 APK 的原生库目录找（与 NeonVocoder 相同）
            val ok = runCatching { System.loadLibrary("micmask_vocoder"); true }
                .onFailure { loadError = it.toString() }.getOrDefault(false)
            lib = ok
            return ok
        }
    }

    /** 共享通道文件是否在（模块已装且重启过） */
    fun present(): Boolean = runCatching { File(PCM).let { it.exists() && it.length() == PCM_SIZE } }.getOrDefault(false)

    /** 模块 post-fs-data 写的状态（selinux=fail 表示标签没打上） */
    fun status(): String = runCatching { File(STATUS).readText().trim() }.getOrDefault("")
    /** round11：status 里的模块 versionCode（2.1.1-alpha.23 起的模块才写 module_code；旧模块 → null） */
    fun moduleCode(): Int? = status().lineSequence().firstOrNull { it.startsWith("module_code=") }?.substringAfter('=')?.trim()?.toIntOrNull()
    /** status 里的模块版本名（module=…） */
    fun moduleName(): String = status().lineSequence().firstOrNull { it.startsWith("module=") }?.substringAfter('=')?.trim().orEmpty()
    /** round11：共享统计头「version|build」（旧模块 build=0）；读不到为空 */
    fun statHdr(): String = if (!available()) "" else runCatching { nStatHdr() }.getOrDefault("")

    /** 打开写入端；成功返回 null */
    fun open(targetMs: Int = TARGET_MS): String? {
        if (!available()) return "原生库加载失败：${loadError ?: "?"}"
        if (!File(PCM).exists()) return "$PCM 不存在（模块未安装或未重启）"
        return runCatching { nOpen(targetMs) }.getOrElse { "打开共享通道出错：$it" }
    }

    fun close() { if (lib == true) runCatching { nClose() } }
    fun setState(on: Boolean) { if (lib == true) runCatching { nSetState(if (on) 1 else 0) } }
    fun write(pcm: ShortArray, off: Int, n: Int): Boolean = lib == true && runCatching { nWrite(pcm, off, n) }.getOrDefault(false)
    fun beat() { if (lib == true) runCatching { nBeat() } }
    fun target(ms: Int) { if (lib == true) runCatching { nTarget(ms) } }

    /** 一个读取端（目标应用进程）的状态 */
    class Consumer(val pkg: String, val pid: Int, val uid: Int, val hookMask: Int, val stage: Int, val error: Int,
                   val lastReadAgoMs: Long, val reads: Long, val underrunMs: Long, val skippedMs: Long, val passthru: Long,
                   val rate: Int, val channels: Int, val alive: Boolean, val smoothed: Long = 0) {
        fun hooks(): String = buildList {
            if (hookMask and 2 != 0) add("AudioRecord")
            if (hookMask and 4 != 0) add("AAudio.read")
            if (hookMask and 8 != 0) add("AAudio.cb")
            if (hookMask and 16 != 0) add("OpenSL")
        }.joinToString("+").ifEmpty { "无" } + (if (hookMask and 64 != 0) "（AAudio 独占已降级为共享）" else if (hookMask and 32 != 0) "（应用请求过 AAudio 独占/低延迟）" else "")
        fun stageText(): String = when (stage) { 1 -> "已映射"; 2 -> "安装中"; 3 -> "已挂钩"; 4 -> "失败"; else -> "未开始" }
        fun line(): String = "$pkg(pid $pid) ${stageText()} hook=${hooks()}" + (if (error != 0) " err=$error" else "") +
            " 最近读取=${if (lastReadAgoMs < 0) "无" else "${lastReadAgoMs}ms前"} 替换=$reads 次 欠载=${underrunMs}ms 前跳=${skippedMs}ms 放行=$passthru 平滑拼接=$smoothed 次" +
            (if (rate > 0) " ${rate}Hz/${channels}ch" else "") + (if (!alive) " 已退出" else "")
    }

    fun consumers(): List<Consumer> {
        if (lib != true) return emptyList()
        val s = runCatching { nStats() }.getOrDefault("")
        return s.lineSequence().mapNotNull { l ->
            val a = l.split('|'); if (a.size < 14) return@mapNotNull null
            runCatching {
                Consumer(a[0], a[1].toInt(), a[2].toLong().toInt(), a[3].toLong().toInt(), a[4].toInt(), a[5].toLong().toInt(),
                    a[6].toLong(), a[7].toLong(), a[8].toLong(), a[9].toLong(), a[10].toLong(), a[11].toInt(), a[12].toInt(), a[13] == "1", a.getOrNull(14)?.toLongOrNull() ?: 0L)
            }.getOrNull()
        }.toList()
    }

    /** 白名单规范化：去重、只留合法包名，一行一个 */
    fun normalize(pkgs: Collection<String>): String = pkgs.map { it.trim() }
        .filter { it.length in 3..220 && it.contains('.') && it.all { c -> c.isLetterOrDigit() || c == '.' || c == '_' } }
        .distinct().sorted().let { l -> if (l.isEmpty()) "" else l.joinToString("\n", postfix = "\n") }

    /** 写白名单（App 进程直接写 / 注入服务写）；成功返回 null */
    fun writeTargets(text: String): String? = runCatching {
        val f = File(TARGETS)
        if (!f.exists()) return "$TARGETS 不存在（模块未安装或未重启）"
        if (f.readText() != text) f.writeText(text)
        null
    }.getOrElse { "写白名单失败：${it.message}" }

    @JvmStatic private external fun nOpen(targetMs: Int): String?
    @JvmStatic private external fun nClose()
    @JvmStatic private external fun nSetState(on: Int)
    @JvmStatic private external fun nTarget(ms: Int)
    @JvmStatic private external fun nWrite(pcm: ShortArray, off: Int, n: Int): Boolean
    @JvmStatic private external fun nBeat()
    @JvmStatic private external fun nStats(): String
    @JvmStatic private external fun nStatHdr(): String
}
