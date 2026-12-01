package com.taocrypt.micmask

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 日志：logcat（TAG = MicMask）+ 文件（每次启动一个会话文件）+ 内存环形缓冲（App 内查看）。
 *
 * - 文件：files/logs/micmask-yyyyMMdd-HHmmss.log，单文件上限 8 MB，最多保留 12 个
 * - 写文件在独立线程，不阻塞实时链路
 * - [exportToDownloads] 把全部日志打成 zip 放到「下载/MicMask」，方便发给开发者
 */
object L {
    const val TAG = "MicMask"
    private const val MAX_FILE = 8L shl 20
    private const val KEEP_FILES = 12
    private const val RING = 4000

    var enabled: Boolean = true

    /** shell 进程里没有文件目录：日志交给注入服务的环形缓冲 */
    @Volatile var sink: ((Char, String) -> Unit)? = null

    @Volatile private var dir: File? = null
    @Volatile private var file: File? = null
    private val q = LinkedBlockingQueue<String>(20000)
    private val ring = ArrayDeque<Entry>(RING)
    @Volatile private var seq = 0L
    /** 每写一行 +1，查看器据此判断有无新日志 */
    @Volatile var version = 0L; private set

    /** 一条日志。cat = 分类（变声/注入/TTS/音频/模型/界面/服务/系统/其他） */
    class Entry(val seq: Long, val time: String, val level: Char, val cat: String, val thread: String, val msg: String) {
        fun line() = "$time $level [$thread] {$cat} $msg"
    }

    val CATS = listOf("变声", "注入", "TTS", "音频", "模型", "界面", "服务", "系统", "其他")
    private val catCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun catOf(cls: String): String = catCache.getOrPut(cls) {
        val n = cls.substringAfterLast('.').substringBefore('$')
        when {
            n in setOf("LiveRvc", "VcEngine", "Recorder", "RvcEngine") || n.startsWith("Rvc") -> "变声"
            n in setOf("MicInjector", "InjectorService", "ShellMain") -> "注入"
            n.startsWith("Tts") || n == "RefFeatureStore" -> "TTS"
            n in setOf("SoundBoard", "SpeakerSfx", "HeadsetLoopTest", "VoiceSender", "FloatingPlayService") || n.contains("Audio") -> "音频"
            n.startsWith("Model") -> "模型"
            n == "MainViewModel" || n == "MainActivity" || cls.contains(".ui") -> "界面"
            n.endsWith("Service") -> "服务"
            n == "L" -> "系统"
            else -> "其他"
        }
    }
    private fun callerCat(): String {
        for (f in Throwable().stackTrace) { val c = f.className; if (c != "com.taocrypt.micmask.L" && !c.startsWith("com.taocrypt.micmask.L$") && !c.startsWith("java.") && !c.startsWith("dalvik.")) return catOf(c) }
        return "其他"
    }
    @Volatile private var dropped = 0L
    private val tsFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    @Synchronized
    fun init(ctx: Context) {
        if (dir != null) return
        val d = File(ctx.applicationContext.filesDir, "logs").apply { mkdirs() }
        dir = d
        d.listFiles()?.filter { it.name.endsWith(".log") }?.sortedByDescending { it.lastModified() }
            ?.drop(KEEP_FILES - 1)?.forEach { it.delete() }
        newFile()
        Thread({ writerLoop() }, "micmask-log").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        i(header(ctx))
        // 崩溃：同步写入文件后交回系统处理
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, ex ->
            runCatching {
                e("崩溃 [${th.name}]", ex)
                file?.let { f -> FileWriter(f, true).use { w -> while (true) { val l = q.poll() ?: break; w.write(l); w.write("\n") } } }
            }
            prev?.uncaughtException(th, ex)
        }
        // 前后台切换、页面创建销毁
        (ctx.applicationContext as? android.app.Application)?.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            var started = 0
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) { sys('I', "界面创建 ${a.javaClass.simpleName}") }
            override fun onActivityStarted(a: android.app.Activity) { if (started++ == 0) sys('I', "App 回到前台") }
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivityStopped(a: android.app.Activity) { if (--started == 0) sys('I', "App 进入后台") }
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) { sys('I', "界面销毁 ${a.javaClass.simpleName}") }
        })
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            val am = ctx.getSystemService(android.app.ActivityManager::class.java)
            // phone15：多记 importance（被杀时在前台/前台服务/后台…）、pss/rss、进程名、status，方便判断被谁杀（系统省电、厂商清理、内存不足）
            am.getHistoricalProcessExitReasons(ctx.packageName, 0, 5).forEach { r ->
                if (r.timestamp > System.currentTimeMillis() - 3 * 86400_000L)
                    sys(if (r.reason == android.app.ApplicationExitInfo.REASON_CRASH || r.reason == android.app.ApplicationExitInfo.REASON_ANR ||
                            r.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) 'W' else 'I',
                        "上次退出：${exitName(r.reason)} ${SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(r.timestamp))} ${r.description ?: ""}" +
                            " | reason=${r.reason} 进程=${r.processName} pid=${r.pid} 当时=${importanceName(r.importance)}(${r.importance})" +
                            " pss=${r.pss / 1024}MB rss=${r.rss / 1024}MB status=${r.status}")
            }
        }
    }

    private fun importanceName(i: Int) = when {
        i <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "前台"
        i <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "前台服务"
        i <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "可见"
        i <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "可感知"
        i <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "后台服务"
        i <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "后台缓存"
        else -> "已结束"
    }

    private fun exitName(r: Int) = when (r) {
        android.app.ApplicationExitInfo.REASON_CRASH -> "崩溃"
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
        android.app.ApplicationExitInfo.REASON_ANR -> "无响应(ANR)"
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足被杀"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "用户结束"
        android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "自行退出"
        android.app.ApplicationExitInfo.REASON_SIGNALED -> "被系统信号结束"
        android.app.ApplicationExitInfo.REASON_OTHER -> "其他"
        android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变更"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "资源占用过多"
        android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依赖进程死亡"
        android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失败"
        11 -> "冻结中被杀(FREEZER)"
        13 -> "软件包状态变更"
        14 -> "软件包更新"
        else -> "原因$r"
    }

    private fun newFile() {
        val d = dir ?: return
        file = File(d, "micmask-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".log")
    }

    private fun header(ctx: Context): String {
        val pi = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }.getOrNull()
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
        val ort = runCatching { ai.onnxruntime.OrtEnvironment.getEnvironment().version }.getOrDefault("?")
        return "===== 会话开始 ===== app=${pi?.versionName}(${pi?.longVersionCode}) " +
            "device=${Build.MANUFACTURER} ${Build.MODEL} soc=$soc cores=${Runtime.getRuntime().availableProcessors()} " +
            "android=${Build.VERSION.RELEASE}(api ${Build.VERSION.SDK_INT}) abi=${Build.SUPPORTED_ABIS.joinToString(",")} " +
            "ram=${Runtime.getRuntime().maxMemory() shr 20}MB ort=$ort pid=${Process.myPid()}"
    }

    private fun writerLoop() {
        var w: FileWriter? = null
        var cur: File? = null
        while (true) {
            val first = try { q.take() } catch (_: InterruptedException) { return }
            try {
                val f = file ?: continue
                if (f.exists() && f.length() > MAX_FILE) { newFile() }
                if (cur != file) { runCatching { w?.close() }; cur = file; w = FileWriter(cur, true) }
                w!!.write(first); w!!.write("\n")
                var n = 0
                while (n < 500) { val s = q.poll() ?: break; w!!.write(s); w!!.write("\n"); n++ }
                if (dropped > 0) { w!!.write("[log] 队列满丢弃 $dropped 行\n"); dropped = 0 }
                w!!.flush()
            } catch (t: Throwable) {
                Log.e(TAG, "log write", t)
            }
        }
    }

    private fun put(level: Char, msg: String, t: Throwable? = null, cat: String = callerCat(),
                    time: String = tsFmt.get()!!.format(Date()), thread: String = Thread.currentThread().name) {
        val full = if (t != null) msg + "\n" + Log.getStackTraceString(t) else msg
        val en = synchronized(ring) {
            if (ring.size >= RING) ring.removeFirst()
            Entry(++seq, time, level, cat, thread, full).also { ring.addLast(it); version++ }
        }
        if (dir != null && !q.offer(en.line())) dropped++
    }

    private fun sys(level: Char, msg: String) { if (enabled) { Log.i(TAG, msg); put(level, msg, cat = "系统") } }

    /** 注入服务（shell 进程）搬过来的整行：「MM-dd HH:mm:ss.SSS X [shell/线程] 内容」 */
    fun shell(line: String) {
        if (!enabled) return
        val m = Regex("^(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}) (\\w) \\[([^\\]]*)\\] ([\\s\\S]*)$").find(line)
        if (m == null) { put('M', line, cat = "注入"); return }
        val (tm, lv, th, msg) = m.destructured
        val cat = when {
            msg.contains("rvc", true) || msg.contains("推理") || msg.contains("engine", true) -> "变声"
            else -> "注入"
        }
        put(lv.firstOrNull() ?: 'I', msg, cat = cat, time = tm, thread = th)
    }

    private fun out(level: Char, msg: String, t: Throwable? = null): Boolean {
        val s = sink ?: return false
        s(level, if (t != null) msg + "\n" + Log.getStackTraceString(t) else msg); return true
    }
    fun d(msg: String) { if (enabled && !out('D', msg)) { Log.d(TAG, msg); put('D', msg) } }
    fun i(msg: String) { if (enabled && !out('I', msg)) { Log.i(TAG, msg); put('I', msg) } }
    fun w(msg: String) { if (enabled && !out('W', msg)) { Log.w(TAG, msg); put('W', msg) } }
    fun e(msg: String, t: Throwable? = null) { if (enabled && !out('E', msg, t)) { Log.e(TAG, msg, t); put('E', msg, t) } }

    /** 只进文件/环形缓冲，不进 logcat（高频指标用） */
    fun m(msg: String) { if (enabled && !out('M', msg)) put('M', msg) }

    fun recent(n: Int = 300): List<String> = synchronized(ring) { ring.toList().takeLast(n).map { it.line() } }
    fun entries(): List<Entry> = synchronized(ring) { ring.toList() }
    /** 只清空 App 内查看用的缓冲，文件不动 */
    fun clearView() = synchronized(ring) { ring.clear(); version++ }

    /** 把日志文件 + 本进程 logcat 写进一个 zip 流（导出与反馈共用） */
    private fun writeZip(os: java.io.OutputStream, files: List<File>, logcatLines: Int, tailBytes: Long = 0L, report: String? = null) {
        ZipOutputStream(os).use { z ->
            // 用户填写的标题 / 问题描述（导出前弹框），放在包里第一个
            if (report != null) {
                z.putNextEntry(ZipEntry("report.txt"))
                z.write(report.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
            for (f in files) {
                z.putNextEntry(ZipEntry(f.name))
                f.inputStream().use { ins ->
                    // tailBytes>0：只留文件末尾（反馈附件超限时的最后手段）
                    if (tailBytes > 0 && f.length() > tailBytes) ins.skip(f.length() - tailBytes)
                    ins.copyTo(z)
                }
                z.closeEntry()
            }
            // 附带本进程的系统 logcat（含原生崩溃、系统音频报错）
            if (logcatLines > 0) runCatching {
                z.putNextEntry(ZipEntry("logcat.txt"))
                z.write(collectLogcat(logcatLines).toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
        }
    }

    /**
     * phone15：logcat.txt 以前常是 0 行（vivo 等机型实测）。推断原因：普通 App 只能读到自己 uid 的日志，且部分厂商默认关闭了日志缓冲
     * （vivo 需在拨号盘输入 *#*#112#*#* 打开「日志开关」）；以前 stderr 混在输出里、空了也不知道为什么。
     * round11（rec3 分诊 P2）：以前只有本进程为空时才以 shell 身份抓，录音机崩溃、模块、蓝牙这些问题都看不到。现在：
     *  1. 本进程：`logcat -d --pid=本进程`，为空再不带 --pid 读本 uid 可见的；
     *  2. 有 Shizuku / root（注入服务那套）时**始终**追加一段系统 logcat（main/system/crash），只留：本 App、崩溃（FATAL / DEBUG / tombstone）、
     *     MicMaskZyg（模块）、音频（AudioFlinger / AudioPolicy / AudioRecord / AudioService / AudioDeviceBroker…）、蓝牙（BtHelper / SCO / HFP / LE Audio）、
     *     ActivityManager / lmkd，以及进程内供音白名单里的包名；
     *  3. 都拿不到时写明原因和相关系统属性，而不是留一个空文件。
     */
    private fun collectLogcat(lines: Int): String {
        val sb = StringBuilder()
        fun run(vararg cmd: String): Triple<Int, String, String> = runCatching {
            val p = ProcessBuilder(*cmd).start()
            val err = StringBuilder()
            val et = Thread { runCatching { err.append(p.errorStream.bufferedReader().readText()) } }.apply { start() }
            val out = p.inputStream.bufferedReader().readText()
            val done = p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
            et.join(1000)
            if (!done) p.destroy()
            Triple(if (done) p.exitValue() else -1, out, err.toString().trim())
        }.getOrElse { Triple(-2, "", "${it.javaClass.simpleName}: ${it.message}") }
        val pid = Process.myPid()
        var own = false
        val a = run("logcat", "-d", "-v", "threadtime", "-t", "$lines", "--pid=$pid")
        if (a.second.isNotBlank()) { sb.append("# 本进程（logcat --pid=$pid）：\n").append(a.second); own = true }
        else {
            sb.append("# logcat --pid=$pid 为空：exit=${a.first} stderr=${a.third.ifEmpty { "（无）" }}\n")
            val b = run("logcat", "-d", "-v", "threadtime", "-t", "$lines")
            if (b.second.isNotBlank()) { sb.append("# 改为不带 --pid（本 App 可见的日志）：\n").append(b.second); own = true }
            else sb.append("# logcat（不带 --pid）也为空：exit=${b.first} stderr=${b.third.ifEmpty { "（无）" }}\n")
        }
        if (!sb.endsWith("\n")) sb.append('\n')
        val inj = com.taocrypt.micmask.inject.MicInjector
        val canShell = runCatching { inj.shizukuRunning() }.getOrDefault(false)
        val sh = if (!canShell) "ERR 没有 Shizuku / root" else runCatching {
            val pkg = BuildConfig.APPLICATION_ID
            val keys = mutableListOf(" $pid ", pkg.replace(".", "\\."), "MicMask", "FATAL", "AndroidRuntime", " DEBUG ", "[Tt]ombstone", "crash_dump", "libc ",
                "AudioFlinger", "AudioPolicy", "AudioRecord", "AudioService", "AudioDeviceBroker", "AudioSystem", "APM_", "audio_hw", "BtHelper", "[Bb]luetooth.*([Ss]co|SCO|[Hh]fp|HFP|[Hh]eadset|LeAudio|LE_AUDIO)",
                "ActivityManager", "lmkd", "LowMemoryKiller", "ApplicationExitInfo")
            // 进程内供音白名单里的包名（只留合法包名字符；点转义）
            inj.zygTargets.filter { t -> t.isNotEmpty() && t.all { it.isLetterOrDigit() || it == '.' || it == '_' } }.take(30).forEach { keys += it.replace(".", "\\.") }
            val pat = keys.joinToString("|")
            inj.shellCmd("logcat -d -b main -b system -b crash -v threadtime -t 30000 | grep -E '$pat' | tail -n 4000")
        }.getOrElse { "ERR ${it.message}" }
        if (sh.isNotBlank() && !sh.startsWith("ERR")) {
            sb.append("\n# 系统 logcat（以 shell 身份经 Shizuku/root 抓取，已过滤：本 App、崩溃、MicMaskZyg、音频、蓝牙、ActivityManager/lmkd、白名单包名）：\n").append(sh).append('\n')
            return sb.toString()
        }
        sb.append("# 系统 logcat 未附带：${sh.take(200).ifEmpty { "（输出为空）" }}\n")
        if (own) return sb.toString()
        val props = listOf("persist.sys.log.ctrl", "persist.log.tag", "log.tag", "persist.logd.size", "ro.logd.kernel", "persist.vivo.log.enable", "sys.vivo.log", "ro.vivo.product.release.name")
            .joinToString(" ") { k -> "$k=${run("getprop", k).second.trim().ifEmpty { "-" }}" }
        sb.append("# 推断：系统没有给本 App 保留日志（部分厂商默认关闭日志，vivo/iQOO 可在拨号盘输入 *#*#112#*#* 打开日志开关后重现问题再导出）。相关属性：$props\n")
        return sb.toString()
    }

    private fun flushQueue() {
        val t0 = System.currentTimeMillis()
        while (q.isNotEmpty() && System.currentTimeMillis() - t0 < 2000) Thread.sleep(20)
    }

    /**
     * 反馈附件：日志 zip 生成到 cache/feedback/，保证不超过 [maxBytes]。
     * 超了就从最旧的日志开始丢；只剩最新一个还超就只留它的末尾。
     */
    fun zipForFeedback(ctx: Context, maxBytes: Long): File {
        val d = dir ?: throw IllegalStateException("日志未初始化")
        flushQueue()
        val out = File(ctx.cacheDir, "feedback").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            .let { File(it, "micmask-logs-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".zip") }
        val all = d.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()
        var n = all.size
        var logcat = 20000
        while (true) {
            out.outputStream().use { writeZip(it, all.take(n).reversed(), logcat) }
            if (out.length() <= maxBytes) break
            when {
                logcat > 2000 -> logcat = 2000
                n > 1 -> n--
                else -> {
                    var tail = 4L shl 20
                    while (true) {
                        out.outputStream().use { writeZip(it, all.take(1), 0, tail) }
                        if (out.length() <= maxBytes || tail < (64L shl 10)) break
                        tail /= 2
                    }
                    break
                }
            }
        }
        i("反馈日志：${out.name} ${out.length() / 1024}KB（${minOf(n, all.size)}/${all.size} 个日志文件）")
        return out
    }

    /** 导出文件名清洗：去掉文件系统非法字符和控制字符，压空白，限长；清洗后为空返回 null（调用方用默认时间戳名） */
    fun safeExportName(title: String): String? {
        val t = title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").replace(Regex("\\s+"), " ").trim().trim('.', ' ', '_')
        return t.take(60).trim().ifEmpty { null }
    }

    /**
     * 导出并分享（设置 › 日志 › 导出）：用户先填「标题」和「遇到的具体问题」。
     * 标题清洗后作 zip 文件名（留空用 micmask-logs-时间）；两者写进包里的 report.txt，并在当前日志末尾追加一行标记，
     * 然后照旧存一份到「下载/MicMask」。返回 cache/logshare/ 下的 zip（经 FileProvider 分享）和下载目录里的路径（失败为 null）。
     */
    fun exportForShare(ctx: Context, title: String, problem: String): Pair<File, String?> {
        val d = dir ?: throw IllegalStateException("日志未初始化")
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val base = safeExportName(title) ?: "micmask-logs-$ts"
        val name = "$base.zip"
        val t = title.trim(); val pb = problem.trim()
        // 标记行进当前日志（末尾），方便在长日志里找到用户描述问题的时刻
        i("===== 用户导出日志：标题=${t.ifEmpty { "（未填）" }} 问题=${pb.replace('\n', ' ').take(200).ifEmpty { "（未填）" }} =====")
        flushQueue()
        val report = buildString {
            append("MicMask 日志导出\n")
            append("时间：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())).append('\n')
            append("版本：").append(runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).let { "${it.versionName} (${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(it)})" } }.getOrDefault("?")).append('\n')
            append("设备：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("\n标题：").append(t.ifEmpty { "（未填）" }).append('\n')
            append("\n遇到的具体问题：\n").append(pb.ifEmpty { "（未填）" }).append('\n')
        }
        val files = d.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: emptyList()
        val outDir = File(ctx.cacheDir, "logshare").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val out = File(outDir, name)
        out.outputStream().use { writeZip(it, files, 20000, report = report) }
        val saved = runCatching {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MicMask")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IllegalStateException("无法在下载目录创建文件")
            ctx.contentResolver.openOutputStream(uri)!!.use { os -> out.inputStream().use { it.copyTo(os) } }
            "下载/MicMask/$name"
        }.onFailure { w("日志导出：存到下载目录失败（${it.message}），只分享") }.getOrNull()
        i("日志已导出：$name（${files.size} 个文件，${out.length() / 1024}KB）")
        return out to saved
    }

    /** 打包全部日志到「下载/MicMask/micmask-logs-时间.zip」，返回给用户看的路径 */
    fun exportToDownloads(ctx: Context): String {
        val d = dir ?: throw IllegalStateException("日志未初始化")
        // 等写线程把队列写完
        flushQueue()
        val name = "micmask-logs-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".zip"
        val files = d.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: emptyList()
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MicMask")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            ?: throw IllegalStateException("无法在下载目录创建文件")
        ctx.contentResolver.openOutputStream(uri)!!.use { os -> writeZip(os, files, 20000) }
        i("日志已导出：$name（${files.size} 个文件）")
        return "下载/MicMask/$name"
    }
}
