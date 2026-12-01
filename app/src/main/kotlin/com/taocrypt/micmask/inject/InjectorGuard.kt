package com.taocrypt.micmask.inject

import android.os.Process
import java.io.File

/**
 * 注入进程（shell / root 身份，Shizuku 用户服务或自启 ShellMain）的单例与清理记录（2.1.1 exitstuck）。
 *
 * 背景：注入进程不是 App 的进程，vivo「一键清理」/ 强行停止 App 不会结束它。以前只靠「App 死亡 → System.exit」，
 * 一旦退出卡住（或 App 换了一个新的注入进程却没结束旧的），旧进程会继续持有 AudioPolicy 注入，用户只能重启手机。
 *
 * 这里只做与具体服务无关的部分：
 *  - [acquire]：同一时刻只留一个注入进程，「新的优先」——发现更早的注入进程就先写停止请求（stop.<pid>，对方看门狗
 *    1 s 内注销策略、还原后自杀），超时再 SIGKILL；发现比自己新的就自己让路。另用抽象 socket 占一个锁名，方便排查。
 *  - [stopRequested]：看门狗轮询的停止请求文件（App 经 Shizuku / su 写，或新注入进程写）。
 *  - [record]：清理记录追加到 [LOG]，App 下次连上 / 启动时导入自己的日志（App 可能已经不在，只能落文件）。
 */
object InjectorGuard {
    const val DIR = "/data/local/tmp/micmask-models"
    const val LOG = "$DIR/injector-cleanup.log"
    /** 停止请求：DIR/stop.<pid>（只停这个进程）或 DIR/stop.all（修改时间晚于进程启动 → 停） */
    const val STOP_PREFIX = "stop."
    const val LOCK_NAME = "com.taocrypt.micmask.injector.lock"

    @Volatile private var lock: android.net.LocalServerSocket? = null
    val startWallMs = System.currentTimeMillis()

    private val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)

    /** 追加一行清理记录（带时间、本进程 pid）；文件超过 64 KB 时只保留后半 */
    fun record(line: String) {
        runCatching {
            val f = File(LOG)
            f.parentFile?.mkdirs()
            if (f.length() > 64 * 1024) runCatching { val t = f.readText(); f.writeText(t.substring(t.length / 2)) }
            f.appendText(synchronized(fmt) { fmt.format(java.util.Date()) } + " [pid ${Process.myPid()} uid ${Process.myUid()}] " + line + "\n")
        }
    }

    /** /proc 里所有名为 <pkg>:injector 的进程（不含自己） */
    fun scan(pkg: String): List<Int> {
        val me = Process.myPid()
        val name = "$pkg:injector"
        return (File("/proc").list() ?: emptyArray()).mapNotNull { it.toIntOrNull() }.filter { it != me }.filter { pid ->
            runCatching { File("/proc/$pid/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8) == name }.getOrDefault(false)
        }
    }

    /** /proc/<pid>/stat 第 22 列：进程启动时刻（开机后的时钟滴答），比较新旧用；读不到 = -1 */
    fun startTicks(pid: Int): Long = runCatching {
        val s = File("/proc/$pid/stat").readText()
        s.substring(s.lastIndexOf(')') + 2).split(' ')[19].toLong()
    }.getOrDefault(-1L)

    fun alive(pid: Int) = File("/proc/$pid").exists()

    /**
     * 单例：返回 true = 本进程继续当注入进程；false = 已有更新的注入进程，本进程应退出。
     * [log] 写服务日志（App 连上后经 TX_LOG_DUMP 搬走）。最多耗时约 4 s。
     */
    fun acquire(pkg: String, log: (Char, String) -> Unit): Boolean {
        val me = Process.myPid()
        val myStart = startTicks(me)
        val deadline = System.currentTimeMillis() + 4000
        var killedAny = false
        while (true) {
            val others = scan(pkg)
            val newer = others.filter { val t = startTicks(it); t > myStart || (t == myStart && it > me) }
            if (newer.isNotEmpty()) {
                log('W', "注入进程单例：已有更新的注入进程 $newer，本进程（pid=$me）让路退出")
                record("单例：已有更新的注入进程 $newer，本进程让路退出")
                return false
            }
            if (others.isNotEmpty()) {
                killedAny = true
                log('W', "注入进程单例：发现旧注入进程 $others，先发停止请求（等其注销注入并还原后自行退出）")
                for (p in others) runCatching { File(DIR, STOP_PREFIX + p).apply { parentFile?.mkdirs() }.writeText("singleton $me\n") }
                val t0 = System.currentTimeMillis()
                while (System.currentTimeMillis() - t0 < 2000 && others.any { alive(it) }) Thread.sleep(100)
                for (p in others) {
                    if (!alive(p)) {
                        log('I', "注入进程单例：旧注入进程 pid=$p 已自行退出（${System.currentTimeMillis() - t0}ms）")
                        record("单例：旧注入进程 pid=$p 收到停止请求后已退出")
                    } else {
                        val r = runCatching { android.system.Os.kill(p, android.system.OsConstants.SIGKILL); "已发送" }.getOrElse { "失败：${it.message}" }
                        log('W', "注入进程单例：旧注入进程 pid=$p 2 s 未退出，SIGKILL $r")
                        record("单例：旧注入进程 pid=$p 停止请求超时，SIGKILL $r")
                    }
                    runCatching { File(DIR, STOP_PREFIX + p).delete() }
                }
                Thread.sleep(150)
            }
            if (lock == null) lock = runCatching { android.net.LocalServerSocket(LOCK_NAME) }.getOrNull()
            if (lock != null && scan(pkg).isEmpty()) break
            if (System.currentTimeMillis() > deadline) {
                log('W', "注入进程单例：4 s 内没拿到锁 / 仍有其他注入进程 ${scan(pkg)}（可能身份不同杀不掉），继续启动")
                record("单例：4 s 内未能独占（剩余 ${scan(pkg)}），继续启动")
                break
            }
            Thread.sleep(200)
        }
        if (killedAny) log('I', "注入进程单例：本进程 pid=$me 已独占")
        return true
    }

    /** 看门狗轮询：有针对本进程或全部注入进程的停止请求 → 返回来源说明并删掉请求文件 */
    fun stopRequested(): String? {
        val me = Process.myPid()
        val mine = File(DIR, STOP_PREFIX + me)
        if (mine.exists()) {
            val who = runCatching { mine.readText().trim() }.getOrDefault("").ifEmpty { "App" }
            runCatching { mine.delete() }
            return "停止请求（$who）"
        }
        val all = File(DIR, STOP_PREFIX + "all")
        if (all.exists() && all.lastModified() >= startWallMs) return "停止全部注入进程的请求"
        return null
    }

    /** App 主进程还在不在：/proc/<pid> 存在且进程名就是包名 */
    fun appAlive(pid: Int, pkg: String): Boolean = runCatching {
        File("/proc/$pid/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8) == pkg
    }.getOrDefault(false)

    /** App 进程被系统冻结（cgroup v2 freezer，缓存应用冻结）：true / false / null（读不到） */
    fun appFrozen(pid: Int, uid: Int): Boolean? = runCatching {
        val f = File("/sys/fs/cgroup/uid_$uid/pid_$pid/cgroup.freeze")
        if (!f.exists()) null else f.readText().trim() == "1"
    }.getOrNull()

    /**
     * round10 P0：多路径判断 App 是否被冻结，返回命中的依据（日志用），null = 没检测到 / 读不到。
     * 只作诊断和「空闲时不退出」依据；注入中是否撤注入只看 App 进程 / 令牌是否还在（vivo OriginOS 等自有冻结机制常常读不到）。
     *  1. cgroup v2：/sys/fs/cgroup/uid_x/pid_y/cgroup.freeze = 1，或按 /proc/pid/cgroup 的 0:: 路径找 cgroup.freeze / cgroup.events 的 frozen 1；
     *  2. cgroup v1 freezer：/proc/pid/cgroup 里 freezer 路径含 frozen，或 freezer.state = FROZEN；
     *  3. 主线程 /proc/pid/wchan 为 do_freezer_trap / __refrigerator / freezer 相关（推断，OEM 冻结也常落在这里）。
     */
    fun appFrozenWhy(pid: Int, uid: Int): String? {
        if (appFrozen(pid, uid) == true) return "cgroup.freeze=1"
        runCatching {
            for (line in File("/proc/$pid/cgroup").readLines()) {
                val parts = line.split(":", limit = 3)
                if (parts.size < 3) continue
                val ctl = parts[1]; val path = parts[2]
                if (ctl.isEmpty()) {
                    val d = File("/sys/fs/cgroup$path")
                    if (runCatching { File(d, "cgroup.freeze").readText().trim() == "1" }.getOrDefault(false)) return "cgroup v2 $path freeze=1"
                    if (runCatching { File(d, "cgroup.events").readLines().any { it.trim() == "frozen 1" } }.getOrDefault(false)) return "cgroup v2 $path frozen"
                } else if (ctl.split(",").contains("freezer")) {
                    if (path.contains("frozen", ignoreCase = true)) return "freezer v1 $path"
                    val st = runCatching { File("/sys/fs/cgroup/freezer$path/freezer.state").readText().trim() }.getOrNull()
                    if (st == "FROZEN" || st == "FREEZING") return "freezer v1 $path $st"
                }
            }
        }
        runCatching {
            val w = File("/proc/$pid/wchan").readText().trim()
            if (w.contains("freezer", true) || w.contains("refrigerator", true) || w.contains("frozen", true)) return "wchan=$w"
        }
        return null
    }
}
