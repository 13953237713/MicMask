package com.taocrypt.micmask

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 启动崩溃守护（2.1.1-alpha.17）：
 *  - 启动标记：MainActivity.onCreate 写 crash/boot（含 pid），首帧画完 5 秒后删；下次启动发现它还在 = 上次启动阶段就退出了。
 *    API 30+ 再用 ApplicationExitInfo 核对那个 pid 的退出原因（CRASH / CRASH_NATIVE / ANR / 自行退出且 status≠0，
 *    后者是 Go 运行时 panic 的退出方式），用户划掉、系统清理不算；API 26–29 没有退出原因，标记还在就算。
 *  - 连续 2 次启动崩溃 → 本次自动安全模式；也可从崩溃提示 / 桌面长按快捷方式选「以安全模式启动」（crash/safe_once，用一次）。
 *    安全模式：不自动启动 Tailscale 插件、不恢复悬浮窗、传音不自动连接 / 接收。
 *  - 未捕获 Java 异常：同步写崩溃报告。原生崩溃 / ANR / 异常退出：下次启动（或 :crash 进程）从 ApplicationExitInfo 取原因与
 *    tombstone / traces 摘要（getTraceInputStream），连同最近日志尾部写崩溃报告。
 *  - 崩溃报告三处各一份：files/crash/（App 内导出用）、Android/data/<包名>/files/crash/（免权限）、
 *    下载/MicMask/crash-*.txt（API 29+ 经 MediaStore，免权限，任何文件管理器可见）。
 *  - 组件标记 [enter] / [leave]：加载插件等高风险步骤前同步写 crash/comp-<名>，完成后删；进程死在中间，下次就知道是谁。
 *
 * 这里只用 Android 框架与 java.*，不碰引擎 / 注入 / 插件 / Compose，主进程和 :crash 进程都能安全调用。
 */
object CrashGuard {
    const val COMP_TAILSCALE = "tailscale"

    /** 本进程是否安全模式（主进程在 MainActivity.onCreate 里决定） */
    @Volatile var safeMode = false; private set
    /** 安全模式是因为连续 2 次启动崩溃自动进入的 */
    @Volatile var autoSafe = false; private set
    @Volatile private var decided = false
    @Volatile private var appCtx: Context? = null

    private val tsName = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private fun now(fmt: String = "yyyy-MM-dd HH:mm:ss") = SimpleDateFormat(fmt, Locale.US).format(Date())

    fun dir(ctx: Context): File = File(ctx.applicationContext.filesDir, "crash").apply { mkdirs() }
    private fun f(ctx: Context, n: String) = File(dir(ctx), n)
    private fun write(file: File, s: String) = runCatching {
        java.io.FileOutputStream(file).use { o -> o.write(s.toByteArray(Charsets.UTF_8)); o.fd.sync() }
    }
    private fun read(file: File): String? = runCatching { if (file.isFile) file.readText() else null }.getOrNull()

    // ------------------------------------------------------------ 主进程入口

    /** MicMaskApp.onCreate（主进程）最先调用：装未捕获异常记录器，整理上次退出（不决定安全模式，见 [onLaunch]） */
    fun onAppCreate(ctx: Context) {
        appCtx = ctx.applicationContext
        runCatching { installJavaHandler(ctx.applicationContext) }
        runCatching { collectExits(ctx.applicationContext) }
    }

    /**
     * MainActivity.onCreate 最先调用（setContent 之前）。返回 true = 应先去崩溃提示页（:crash 进程），调用方 finish。
     * 同时决定本进程是否安全模式，并写新的启动标记。
     */
    fun onLaunch(ctx: Context): Boolean = runCatching {
        val c = ctx.applicationContext
        val boot = f(c, "boot")
        // 同一进程里主界面再次创建（提示页回来、旋转以外的重建）：只补启动标记
        if (decided) { if (!boot.exists()) write(boot, "pid=${Process.myPid()} t=${System.currentTimeMillis()} ver=${verName(c)}"); return@runCatching false }
        decided = true
        val prev = read(boot)
        var streak = read(f(c, "streak"))?.trim()?.toIntOrNull() ?: 0
        val crashed = prev != null && prevBootCrashed(c, prev)
        streak = if (crashed) streak + 1 else 0
        write(f(c, "streak"), streak.toString())
        if (f(c, "safe_once").let { it.exists() && it.delete() }) safeMode = true
        if (streak >= 2) { safeMode = true; autoSafe = true }
        if (safeMode) L.w("安全模式启动：${if (autoSafe) "连续 $streak 次启动崩溃，自动进入" else "用户选择"}；本次不自动启动插件、不恢复悬浮窗、传音不自动连接")
        val prompt = crashed && !f(c, "prompted_${prev.hashCode()}").exists()
        if (prompt) {
            write(f(c, "prompted_${prev.hashCode()}"), "1")
            dir(c).listFiles()?.filter { it.name.startsWith("prompted_") && System.currentTimeMillis() - it.lastModified() > 7 * 86400_000L }?.forEach { it.delete() }
            write(f(c, "pending"), JSON(prev, streak))
            boot.delete()          // 去提示页不是崩溃，别让下次误判
            return@runCatching true
        }
        write(boot, "pid=${Process.myPid()} t=${System.currentTimeMillis()} ver=${verName(c)}")
        false
    }.getOrDefault(false)

    private fun JSON(prev: String, streak: Int) = org.json.JSONObject().put("boot", prev).put("streak", streak).put("autoSafe", autoSafe).toString()

    /** 首帧画完后调用：5 秒后删启动标记（插件等后台初始化常在首帧之后才崩，留余量） */
    fun onFirstFrame(ctx: Context) {
        val c = ctx.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching { f(c, "boot").delete(); write(f(c, "streak"), "0") }
        }, 5000)
    }

    /** 提示页选「以安全模式启动」或快捷方式：下次（主进程下一次 onLaunch）用一次安全模式 */
    fun requestSafeOnce(ctx: Context) { write(f(ctx, "safe_once"), now()) }
    fun pending(ctx: Context): org.json.JSONObject? = read(f(ctx, "pending"))?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
    fun clearPending(ctx: Context) { f(ctx, "pending").delete() }

    private fun prevBootCrashed(c: Context, prev: String): Boolean {
        val pid = Regex("pid=(\\d+)").find(prev)?.groupValues?.get(1)?.toIntOrNull() ?: return true
        if (Build.VERSION.SDK_INT < 30) return true
        val am = c.getSystemService(ActivityManager::class.java) ?: return true
        val r = runCatching { am.getHistoricalProcessExitReasons(c.packageName, pid, 1).firstOrNull() }.getOrNull() ?: return true
        return isCrash(r.reason, r.status)
    }

    private fun isCrash(reason: Int, status: Int): Boolean = Build.VERSION.SDK_INT >= 30 && (reason == ApplicationExitInfo.REASON_CRASH ||
        reason == ApplicationExitInfo.REASON_CRASH_NATIVE || reason == ApplicationExitInfo.REASON_ANR ||
        reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE ||
        (reason == ApplicationExitInfo.REASON_EXIT_SELF && status != 0))

    // ------------------------------------------------------------ 组件标记

    /** 高风险步骤前（同步落盘）：进程死在 [leave] 之前，下次 [diedIn] 返回 true */
    fun enter(ctx: Context, comp: String, what: String) { write(f(ctx, "comp-$comp"), "${now()} pid=${Process.myPid()} $what") }
    fun leave(ctx: Context, comp: String) { f(ctx, "comp-$comp").delete() }
    /** 上次在 [comp] 的高风险步骤中途死掉（返回标记内容并清掉） */
    fun diedIn(ctx: Context, comp: String): String? = f(ctx, "comp-$comp").let { m -> read(m)?.also { m.delete() } }

    // ------------------------------------------------------------ Java 异常

    private fun installJavaHandler(c: Context) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, ex ->
            runCatching {
                val sw = StringWriter(); ex.printStackTrace(PrintWriter(sw))
                val body = buildString {
                    append("类型：Java 未捕获异常\n线程：").append(th.name).append('\n')
                    append("组件：").append(componentOf(sw.toString())).append('\n')
                    append("摘要：").append(ex.javaClass.name).append(": ").append(ex.message ?: "").append('\n')
                    append("\n--- 堆栈 ---\n").append(sw.toString().take(48_000))
                }
                write(f(c, "java-last.txt"), "${now()}\n$body")
                saveReport(c, "java", body)
            }
            prev?.uncaughtException(th, ex)
        }
    }

    // ------------------------------------------------------------ 退出原因（原生崩溃 / ANR / 异常退出）

    /** 把上次看过之后新增的异常退出写成崩溃报告（主进程启动时、:crash 进程打开时各调一次，按时间戳去重） */
    @Synchronized
    fun collectExits(c: Context): List<String> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        val am = c.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val seenF = f(c, "seen_exit")
        val seen = read(seenF)?.trim()?.toLongOrNull() ?: (System.currentTimeMillis() - 3 * 86400_000L)
        val list = runCatching { am.getHistoricalProcessExitReasons(c.packageName, 0, 16) }.getOrDefault(emptyList())
            .filter { it.timestamp > seen }.sortedBy { it.timestamp }
        if (list.isEmpty()) return emptyList()
        write(seenF, list.maxOf { it.timestamp }.toString())
        val out = ArrayList<String>()
        for (r in list) {
            if (!isCrash(r.reason, r.status)) continue
            // 注入服务（Shizuku shell）不是本 uid 的进程，这里只会是 App 自己的进程（主进程 / :ts / :crash）
            val trace = runCatching { r.traceInputStream?.use { readCapped(it, 2 shl 20) } }.getOrNull()
            val summary = when {
                trace == null -> ""
                r.reason == ApplicationExitInfo.REASON_ANR -> String(trace, Charsets.UTF_8).lineSequence().take(120).joinToString("\n")
                else -> tombstoneStrings(trace)
            }
            val javaLast = if (r.reason == ApplicationExitInfo.REASON_CRASH) read(f(c, "java-last.txt")) else null
            val comp = componentOf(summary + (javaLast ?: "") + (r.description ?: ""))
            val body = buildString {
                append("类型：").append(exitName(r.reason)).append(if (r.reason == ApplicationExitInfo.REASON_EXIT_SELF) "（status=${r.status}，Go 运行时 panic 等会这样退出）" else "").append('\n')
                append("进程：").append(r.processName).append(" pid=").append(r.pid).append('\n')
                append("时间：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(r.timestamp))).append('\n')
                append("组件：").append(comp).append('\n')
                append("系统描述：").append(r.description ?: "（无）").append('\n')
                append("status=").append(r.status).append(" importance=").append(r.importance).append(" pss=").append(r.pss / 1024).append("MB rss=").append(r.rss / 1024).append("MB\n")
                signalLine(summary)?.let { append("信号：").append(it).append('\n') }
                if (javaLast != null) append("\n--- Java 异常（同次）---\n").append(javaLast.take(24_000)).append('\n')
                if (summary.isNotEmpty()) append("\n--- ").append(if (r.reason == ApplicationExitInfo.REASON_ANR) "ANR traces（前 120 行）" else "tombstone 摘要（可读字符串）").append(" ---\n").append(summary).append('\n')
                else if (r.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) append("\n（系统没有提供 tombstone：Android 12 以下或厂商关闭）\n")
            }
            out += body
            // Java 崩溃在未捕获异常记录器里已经写过报告（含完整堆栈），这里不重复
            if (r.reason == ApplicationExitInfo.REASON_CRASH && javaLast != null) continue
            saveReport(c, if (r.reason == ApplicationExitInfo.REASON_ANR) "anr" else "native", body)
        }
        return out
    }

    private fun readCapped(ins: java.io.InputStream, max: Int): ByteArray {
        val o = java.io.ByteArrayOutputStream(); val b = ByteArray(16384)
        while (o.size() < max) { val n = ins.read(b); if (n < 0) break; o.write(b, 0, n) }
        return o.toByteArray()
    }

    /** tombstone 是 protobuf：不引解析库，抽可读字符串（信号名、abort 信息、栈帧函数名 / 库路径），去重保序，取前 160 条 */
    fun tombstoneStrings(b: ByteArray): String {
        val out = LinkedHashSet<String>(); val sb = StringBuilder()
        fun flush() { if (sb.length >= 5) out += sb.toString().trim(); sb.setLength(0) }
        var i = 0
        while (i < b.size && out.size < 400) {
            val x = b[i].toInt() and 0xff
            if (x in 0x20..0x7e) sb.append(x.toChar()) else flush()
            i++
        }
        flush()
        // 优先：信号 / abort / 本 App 与插件的库
        val pri = out.filter { s -> s.startsWith("SIG") || s.contains("abort", true) || s.contains("micmask") || s.contains("fatal", true) || s.contains("panic", true) || s.contains("Cause", true) }
        return (pri + out.filterNot { it in pri }).take(160).joinToString("\n")
    }

    private fun signalLine(s: String): String? = Regex("\\b(SIG[A-Z]{2,6})\\b").find(s)?.value?.let { sig ->
        val code = Regex("\\b((SEGV|BUS|ILL|FPE|SI|TRAP)_[A-Z_]+)\\b").find(s)?.value
        if (code != null) "$sig $code" else sig
    }

    /** 从堆栈 / tombstone 字符串猜涉及的组件 */
    fun componentOf(s: String): String = when {
        s.contains("libmicmask_tailscale") || s.contains("micmask.ts.") || s.contains("LinkTailscale") || s.contains("tailscale", true) -> "Tailscale 插件"
        s.contains("libmicmask_vocoder") || s.contains("NeonVocoder") -> "NEON 声码器"
        s.contains("libQnn") || s.contains("Qnn") -> "QNN NPU"
        s.contains("onnxruntime") -> "ONNX Runtime"
        s.contains("alkove", true) -> "声纹聚焦（Alkove）"
        s.contains("aec3", true) || s.contains("webrtc", true) -> "软件回声消除（AEC3）"
        s.contains("micmask.link.") -> "传音"
        s.contains("micmask.inject.") -> "注入"
        s.contains("micmask.ui2.") || s.contains("androidx.compose") -> "界面"
        else -> "未知"
    }

    private fun exitName(r: Int) = when (r) {
        ApplicationExitInfo.REASON_CRASH -> "Java 崩溃"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
        ApplicationExitInfo.REASON_ANR -> "无响应（ANR）"
        ApplicationExitInfo.REASON_EXIT_SELF -> "异常退出"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失败"
        else -> "原因 $r"
    }

    // ------------------------------------------------------------ 崩溃报告落盘

    /** 写崩溃报告（附设备信息与最近日志尾部）：私有目录 + Android/data + 下载/MicMask（API 29+）。返回给用户看的位置 */
    fun saveReport(c: Context, kind: String, body: String): List<String> {
        val name = "crash-${tsName.format(Date())}-$kind.txt"
        val text = buildString {
            append("MicMask 崩溃报告\n")
            append("记录时间：").append(now("yyyy-MM-dd HH:mm:ss Z")).append('\n')
            append("版本：").append(verName(c)).append('\n')
            append("设备：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("ABI：").append(Build.SUPPORTED_ABIS.joinToString(",")).append("\n\n")
            append(body).append('\n')
            append("\n--- 最近日志（尾部）---\n").append(logTail(c, 200)).append('\n')
            tsTail(c)?.let { append("\n--- Tailscale 插件进程 stderr / 日志（尾部）---\n").append(it).append('\n') }
        }
        val where = ArrayList<String>()
        val d = dir(c)
        runCatching { File(d, name).writeText(text); where += "files/crash/$name" }
        d.listFiles()?.filter { it.name.startsWith("crash-") }?.sortedByDescending { it.lastModified() }?.drop(10)?.forEach { it.delete() }
        runCatching {
            val ext = File(c.getExternalFilesDir(null) ?: throw IllegalStateException("no ext"), "crash").apply { mkdirs() }
            File(ext, name).writeText(text)
            ext.listFiles()?.filter { it.name.startsWith("crash-") }?.sortedByDescending { it.lastModified() }?.drop(10)?.forEach { it.delete() }
            where += "Android/data/${c.packageName}/files/crash/$name"
        }
        if (Build.VERSION.SDK_INT >= 29) runCatching {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MicMask")
            }
            val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IllegalStateException("insert")
            c.contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            where += "下载/MicMask/$name"
        }
        runCatching { write(f(c, "last_report"), (listOf(name) + where).joinToString("\n")) }
        return where
    }

    fun lastReport(c: Context): Pair<String, List<String>>? = read(f(c, "last_report"))?.lines()?.filter { it.isNotBlank() }
        ?.takeIf { it.isNotEmpty() }?.let { it.first() to it.drop(1) }

    private fun logTail(c: Context, lines: Int): String = runCatching {
        val lf = File(c.filesDir, "logs").listFiles()?.filter { it.name.startsWith("micmask-") && it.name.endsWith(".log") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        // 当前会话文件可能刚建、几乎是空的：取最近两个
        lf.take(2).reversed().joinToString("\n") { f -> "## ${f.name}\n" + tail(f, lines) }
    }.getOrDefault("（读不到日志）")

    private fun tsTail(c: Context): String? = listOf("tailscale-stderr.log", "tailscale-plugin.log").mapNotNull { n ->
        File(File(c.filesDir, "logs"), n).takeIf { it.isFile && it.length() > 0 }?.let { "## $n\n" + tail(it, 80) }
    }.joinToString("\n").ifEmpty { null }

    fun tail(f: File, lines: Int): String = runCatching {
        java.io.RandomAccessFile(f, "r").use { raf ->
            val len = raf.length(); val start = maxOf(0L, len - 64 * 1024)
            raf.seek(start); val b = ByteArray((len - start).toInt()); raf.readFully(b)
            String(b, Charsets.UTF_8).lines().takeLast(lines).joinToString("\n")
        }
    }.getOrDefault("")

    fun verName(c: Context): String = runCatching {
        c.packageManager.getPackageInfo(c.packageName, 0).let { "${it.versionName} (${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(it)})" }
    }.getOrDefault("?")

    fun versionCode(c: Context): Long = runCatching {
        androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(c.packageManager.getPackageInfo(c.packageName, 0))
    }.getOrDefault(0L)
}
