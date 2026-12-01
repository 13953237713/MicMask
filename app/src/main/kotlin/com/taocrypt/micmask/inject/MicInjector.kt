package com.taocrypt.micmask.inject

import com.taocrypt.micmask.tr

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import micmask.core.Resampler
import micmask.core.Wav
import com.taocrypt.micmask.BuildConfig
import com.taocrypt.micmask.L
import rikka.shizuku.Shizuku
import java.io.File
import kotlin.math.roundToInt

/**
 * App 侧：通过 Shizuku 拉起 [InjectorService]（shell 身份），把待发送语音直接「注入」目标 App 的麦克风。
 * 不外放、不受蓝牙耳机影响、目标 App 不需要在前台小窗。
 */
object MicInjector {

    const val DEFAULT_TARGET = "com.tencent.mobileqq,com.tencent.mm"
    private const val REQ_CODE = 7301

    enum class Phase { IDLE, CONNECTING, WAITING, PLAYING, TAIL, LIVE, ERROR }

    @Volatile var binder: IBinder? = null
        private set
    @Volatile var phase: Phase = Phase.IDLE
        private set
    @Volatile var lastMessage: String = ""
        private set

    /** 状态变化回调（UI / 悬浮球） */
    @Volatile var onPhase: ((Phase, String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val pendingAfterBind = ArrayList<() -> Unit>()
    private var bindAttempt = 0

    // ------------------------------------------------------------ Shizuku

    /** 查哪些包的 PLAY_AUDIO 被设成 ignore/deny（会让该应用完全没声音）。MicMask 自身从不写 appops，这里只是自检 */
    fun mutedByAppOps(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (mode in listOf("ignore", "deny")) {
            val r = shell("cmd appops query-op PLAY_AUDIO $mode 2>&1 || appops query-op PLAY_AUDIO $mode 2>&1")
            if (r.startsWith("ERR")) throw IllegalStateException(r)
            r.lines().map { it.trim() }.filter { Regex("^[A-Za-z][\\w.]*\\.[\\w.]+$").matches(it) }.forEach { out += it to mode }
        }
        return out.distinctBy { it.first }
    }

    /** 开始变声时顺手自检一次，只写日志 */
    fun auditPlayAudio() {
        if (privMode) { L.i("音频自检：系统权限模式下 App 无权查询其他应用的 appops，跳过"); return }
        if (!shizukuPermitted()) return
        val m = mutedByAppOps()
        if (m.isNotEmpty()) L.w("音频自检：以下应用的 PLAY_AUDIO 被设为禁止，会完全没声音（不是 MicMask 写的）：${m.joinToString { "${it.first}=${it.second}" }}；可在 设置→音频还原 一键恢复")
        else L.i("音频自检：没有应用的 PLAY_AUDIO 被禁止")
    }

    /**
     * 一键还原：停掉注入（注销 AudioPolicy、还原真麦），把所有被设成 ignore/deny 的 PLAY_AUDIO 改回 allow。
     * 返回给用户看的结果。需要 Shizuku。
     */
    fun repairAudio(app: Context): String {
        if (privMode) { runCatching { stopLive() }; return tr("已停止变声并还原麦克风（系统权限模式无法检查其他应用是否被禁止播放声音）") }
        if (!shizukuPermitted()) return if (rootMode) tr("需要 Root 授权才能还原") else tr("需要 Shizuku 授权才能还原")
        runCatching { stopLive() }
        // 注释里一直说「清掉残留注入进程」，以前没做：保留当前连着的，其余结束（exitstuck）
        val connected = binder?.pingBinder() == true
        if (!connected || injPid > 0) runCatching { sweepInjectors(app, "音频还原", keep = if (connected) injPid else -1) }
        val m = mutedByAppOps()
        L.i("音频还原：PLAY_AUDIO 被禁止的应用 ${m.ifEmpty { null }?.joinToString { "${it.first}=${it.second}" } ?: "无"}")
        val fixed = ArrayList<String>(); val failed = ArrayList<String>()
        for ((pkg, _) in m) {
            val r = shell("cmd appops set $pkg PLAY_AUDIO allow 2>&1 || appops set $pkg PLAY_AUDIO allow 2>&1")
            val now = shell("cmd appops get $pkg PLAY_AUDIO 2>&1")
            L.i("音频还原：$pkg → ${r.ifEmpty { "ok" }} 现在=${now.replace('\n', ';')}")
            if (now.contains("ignore") || now.contains("deny")) failed += pkg else fixed += pkg
        }
        val names = { l: List<String> -> l.joinToString("、") { p -> runCatching { app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(p, 0)).toString() }.getOrDefault(p) } }
        return when {
            m.isEmpty() -> tr("已停止变声并还原麦克风；没有应用被禁止播放声音")
            failed.isEmpty() -> tr("已恢复 {0} 的声音，请把它们彻底关掉再打开", names(fixed))
            else -> tr("已恢复 {0}；{1} 改不回来，请在系统设置里检查", names(fixed).ifEmpty { tr("无") }, names(failed))
        }
    }

    /** ROOT 模式下表示 su 可用；Shizuku 模式下表示 Shizuku 服务在跑 */
    fun shizukuRunning(): Boolean = if (privMode) true else if (rootMode) rootOk else runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    // ------------------------------------------------------------ ROOT 模式（2.1-alpha.8）
    /**
     * 不经 Shizuku：命令用 su 执行，注入进程走自启路径（app_process 跑 ShellMain，su 2000 降成 shell 身份，
     * binder 经 ShellBinderProvider 交回）。uid 0 录音会让目标应用被系统静音（realme/小米 实测），所以优先降权。
     */
    @Volatile var rootMode = false
    /** 上次 su 检测结果（checkRoot 更新） */
    @Volatile var rootOk = false
        private set
    /** 阻塞：跑一次 su -c id（首次会弹 Magisk/KernelSU 授权框），不要在主线程调用 */
    fun checkRoot(): Boolean {
        val out = runCatching {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val done = p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) { p.destroy(); "timeout" } else p.inputStream.bufferedReader().readText().trim()
        }.getOrElse { "ERR ${it.message}" }
        rootOk = out.contains("uid=0")
        L.i("ROOT 检测：${if (rootOk) "已获取" else "未获取"}（$out）")
        if (rootOk) L.i("ROOT 环境：" + suExec("for d in /data/adb/magisk /data/adb/ksu /data/adb/ap; do [ -e \$d ] && echo -n \"\$d \"; done; su -v 2>&1 | head -1; echo; su 2000 -c id 2>&1 | head -1; getenforce").replace("\n", " | "))
        return rootOk
    }
    /**
     * round10 P1（模块 2.0）：进程内供音白名单里正在运行、且主进程启动早于加入白名单的应用（Zygisk 只在 fork 时读白名单，这些主进程没被加载）。
     * addedAt：包名 → 加入白名单的时刻（System.currentTimeMillis）。需要 root；读不到返回空。
     */
    fun zygStaleRunning(addedAt: Map<String, Long>): List<String> {
        if (addedAt.isEmpty()) return emptyList()
        val pkgs = addedAt.keys.filter { it.matches(Regex("[A-Za-z0-9_.]+")) }
        if (pkgs.isEmpty()) return emptyList()
        val out = suExec("for n in ${pkgs.joinToString(" ")}; do for p in \$(pidof \$n 2>/dev/null); do echo \"P|\$n|\$(cat /proc/\$p/stat 2>/dev/null)\"; done; done; echo \"U|\$(cut -d' ' -f1 /proc/uptime)\"")
        val up = out.lineSequence().firstOrNull { it.startsWith("U|") }?.removePrefix("U|")?.trim()?.toDoubleOrNull() ?: return emptyList()
        val tck = runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L)
        val now = System.currentTimeMillis()
        // 已挂钩的目标进程：先问注入服务（它读得到 /dev/micmask/stat），不行再在 App 进程里直接读
        val hooked = HashSet<Int>()
        Regex("\\(pid (\\d+)\\) 已挂钩").findAll(runCatching { zygConsumers() }.getOrDefault("")).forEach { m -> m.groupValues[1].toIntOrNull()?.let { hooked += it } }
        if (hooked.isEmpty()) runCatching { if (ShmSink.available()) ShmSink.consumers().filter { it.stage == 3 && it.alive }.forEach { hooked += it.pid } }
        val res = LinkedHashSet<String>()
        for (l in out.lineSequence().filter { it.startsWith("P|") }) {
            val a = l.split('|', limit = 3); if (a.size < 3) continue
            // /proc/pid/stat：comm 在括号里，其后第 20 个字段（总第 22 个）是启动时刻（开机后 clock ticks）
            val tail = a[2].substringAfterLast(')').trim().split(' ')
            val st = tail.getOrNull(19)?.toLongOrNull() ?: continue
            val startWall = now - ((up - st.toDouble() / tck) * 1000).toLong()
            val added = addedAt[a[1]] ?: continue
            // round11：已接入（共享统计槽里有这个 pid 且已挂钩）的不提示；加入时刻 0 = 升级前就选了、时刻未知，按已生效处理
            val pid = a[2].trim().substringBefore(' ').toIntOrNull()
            if (pid != null && pid in hooked) continue
            if (added > 0 && startWall < added - 2000) res += a[1]
        }
        L.i("进程内供音：检查已在运行的目标 ${pkgs.size} 个 → 需重启 ${res.joinToString().ifEmpty { "无" }}")
        return res.toList()
    }
    /** round10：经 root 结束（am force-stop）这些应用，返回失败说明（null = 成功） */
    fun forceStopPkgs(pkgs: Collection<String>): String? {
        val ok = pkgs.filter { it.matches(Regex("[A-Za-z0-9_.]+")) }
        if (ok.isEmpty()) return null
        val out = suExec(ok.joinToString("; ") { "am force-stop $it" } + "; echo MM_OK")
        L.i("进程内供音：一键重启（am force-stop）${ok.joinToString()} → ${out.replace("\n", " ").take(200)}")
        return if (out.contains("MM_OK")) null else out.take(200)
    }
    private fun suExec(cmd: String): String = runCatching {
        val p = ProcessBuilder("su", "-c", cmd).start()
        val out = p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()
        p.waitFor(); out.trim()
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    /** 用户在设置里选了「普通模式」：即使 Shizuku 已授权，也按外放模式工作 */
    @Volatile var forceNormal = false
    /** 设置「兼容录音」：shell 端跳过常规 AudioRecord，强制 native_setup 兜底（测试/排障用） */
    @Volatile var recCompat = false
    /** 生效范围：true=自动识别（任何应用用麦克风/通话等录音源录音都会被接管，不用选应用），false=只对「目标应用」生效 */
    @Volatile var scopeAuto = false
    fun loadScope(sp: android.content.SharedPreferences) {
        // 老用户沿用手动（他们选过目标应用）；新装默认自动
        scopeAuto = sp.getBoolean("scope_auto", sp.getString("qqInjectTarget", null) == null)
    }

    fun notReadyMsg(): String = if (privMode) tr("系统权限不可用：请确认已刷入 MicMask 系统权限模块并重启手机")
        else if (rootMode) tr("没有获取到 Root 权限，请在 Magisk / KernelSU / APatch 里允许 MicMask")
        else if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) tr("还没授权 Shizuku") else tr("Shizuku 没有运行")

    /** 变声是否走 Shizuku 注入（已授权且用户没选普通模式） */
    fun shizukuGranted(): Boolean = !forceNormal && shizukuPermitted()

    /** Shizuku 本身是否已授权（不看用户选的模式；音频还原/自检/授权页用） */
    fun shizukuPermitted(): Boolean = if (privMode) true else if (rootMode) rootOk else runCatching {
        shizukuRunning() && !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestShizuku(onResult: (Boolean) -> Unit) {
        if (privMode) { onResult(true); return }
        if (rootMode) { Thread { onResult(checkRoot()) }.start(); return }
        if (!shizukuRunning()) { onResult(false); return }
        if (shizukuPermitted()) { onResult(true); return }
        val l = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != REQ_CODE) return
                Shizuku.removeRequestPermissionResultListener(this)
                onResult(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }
        Shizuku.addRequestPermissionResultListener(l)
        Shizuku.requestPermission(REQ_CODE)
    }

    private val conn: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binder = service
            val pg = runCatching { ping() }.getOrDefault("")
            // root 的 Shizuku 用户服务是 uid 0：改用 su 2000 自启（只试一次，失败由快速自启看门狗回退）
            if (pg.startsWith("uid=0 ") && rootAsShell && !selfLaunched && appCtx != null) {
                L.i("MicInjector 注入服务是 root（$pg），改用 shell 身份自启")
                binder = null
                val app = appCtx!!
                selfLaunched = true
                Thread {
                    runCatching { Shizuku.unbindUserService(args(app), conn, true) }
                    selfLaunch(app)
                    Thread.sleep(8000)
                    if (binder?.pingBinder() != true) {
                        L.w("MicInjector su 2000 自启没交回 binder：" + shell("tail -n 20 /data/local/tmp/micmask-models/shellmain.log"))
                        rootAsShell = false; selfLaunched = false
                        main.post { doBind(app) }
                    }
                }.start()
                return
            }
            val prev = binder
            binder = service
            // exitstuck：新注入进程的日志序号从 0 开始；以前沿用上一个进程的序号，新进程的日志要等它超过旧序号才出现（日志里看像「没有新进程」）
            shellSeq = 0L
            injPid = -1
            if (service != null && service !is InjectorService) {
                // 登记 App 主进程 pid 与令牌：App 被清理 / 强停 / 不再管理它时，注入进程自己注销注入、还原并退出
                runCatching {
                    call(InjectorService.TX_GUARD, { it.writeInt(1); it.writeInt(android.os.Process.myPid()); it.writeStrongBinder(appToken) }) { r ->
                        if (r.dataAvail() >= 8 && r.readInt() == InjectorService.GUARD_MAGIC) injPid = r.readInt()
                    }
                }
                if (prev != null && prev !== service && runCatching { prev.pingBinder() }.getOrDefault(false)) {
                    // 两条连接路径都交回了 binder（如快速自启超时回退 Shizuku 后，自启进程又迟到交回）：只留新的，旧的让它自清理退出
                    L.w("MicInjector 已有另一个注入服务还活着，让旧的注销注入并退出")
                    Thread { exitInjector(prev, "被新的注入服务取代") }.start()
                }
            }
            L.i("MicInjector 注入服务已连接：$pg${if (injPid > 0) " pid=$injPid" else ""}")
            appCtx?.let { app -> Thread { importGuardLog(app) }.start() }
            startShellLogPump()
            bindAttempt = 0
            val todo = synchronized(pendingAfterBind) { pendingAfterBind.toList().also { pendingAfterBind.clear() } }
            todo.forEach { it() }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            binder = null
            setPhase(Phase.IDLE, tr("注入服务断开"))
        }
    }

    private fun args(ctx: Context) = Shizuku.UserServiceArgs(
        ComponentName(ctx.packageName, InjectorService::class.java.name)
    ).daemon(false)  // 1.10 用 daemon 后升级会卡在连接，改回
        .processNameSuffix("injector")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private fun ensureBound(ctx: Context, then: () -> Unit) {
        if (binder?.pingBinder() == true) { then(); return }
        if (!shizukuPermitted()) {
            setPhase(Phase.ERROR, notReadyMsg())
            return
        }
        val first = synchronized(pendingAfterBind) { pendingAfterBind.add(then); pendingAfterBind.size == 1 }
        if (!first) return   // 已在连接中，排队
        setPhase(Phase.CONNECTING, tr("正在启动注入服务…"))
        bindAttempt = 0; selfLaunched = false
        val app = ctx.applicationContext
        appCtx = app
        if (privMode) {
            // 系统权限模式：App 自己有 MODIFY_AUDIO_ROUTING，注入服务直接在 App 进程里实例化，不起 shell 进程
            Thread { startLocal(app) }.start()
            return
        }
        if (rootMode) {
            // ROOT 模式：不碰 Shizuku，清掉残留进程后直接自启
            staleCleared = true
            Thread { killStaleInjector(app); main.post { startRoot(app) } }.start()
            return
        }
        if (!staleCleared) {
            // App 重启后上一个进程留下的注入服务可能还没退干净，直接绑会卡住（1.13 日志：重启后卡加载，重新授权才好）
            staleCleared = true
            L.i("MicInjector 冷启动：先清理旧注入服务 peek=${runCatching { Shizuku.peekUserService(args(app), conn) }.getOrDefault(-99)}")
            Thread {
                runCatching { Shizuku.unbindUserService(args(app), conn, true) }.onFailure { L.w("清理旧服务：${it.message}") }
                killStaleInjector(app)
                main.post { startConnect(app) }
            }.start()
        } else startConnect(app)
    }
    @Volatile private var appCtx: Context? = null
    private fun selfPref(app: Context) = app.getSharedPreferences("live", 0)

    /** 上次自启成功过 → 直接自启（省掉等 Shizuku 的 5 s）；不行再回退 Shizuku */
    private fun startConnect(app: Context) {
        if (!selfPref(app).getBoolean("self_ok", false)) { doBind(app); return }
        val attempt = ++bindAttempt
        selfLaunched = true
        L.i("MicInjector 快速启动：直接自启注入进程（上次自启成功）")
        Thread { selfLaunch(app) }.start()
        val t0 = android.os.SystemClock.elapsedRealtime()
        fun check() {
            if (binder?.pingBinder() == true || bindAttempt != attempt) return
            val waited = (android.os.SystemClock.elapsedRealtime() - t0) / 1000
            if (waited >= 8) {
                L.w("MicInjector 快速自启 ${waited}s 没交回 binder，回退 Shizuku 用户服务")
                Thread { L.w("MicInjector 自启日志：" + shell("tail -n 20 /data/local/tmp/micmask-models/shellmain.log")) }.start()
                selfPref(app).edit().putBoolean("self_ok", false).apply()
                selfLaunched = false
                doBind(app)
            } else main.postDelayed({ check() }, 1000)
        }
        main.postDelayed({ check() }, 1000)
    }
    private var staleCleared = false

    /** 切换 Shizuku/ROOT 时调用：断开当前注入服务，下次按新模式重新拉起 */
    fun resetBackend() {
        val b = binder
        binder = null; staleCleared = false; selfLaunched = false; rootAsShell = true; bindAttempt++
        synchronized(pendingAfterBind) { pendingAfterBind.clear() }
        if (b != null) L.i("MicInjector 切换运行模式：断开当前注入服务")
        // 系统权限模式的服务在本进程：没有进程可杀，先把策略注销、真麦还原（shell 模式下 b 是 BinderProxy，不会进这里）
        if (b is InjectorService) runCatching { val d = Parcel.obtain(); val r = Parcel.obtain(); try { b.transact(InjectorService.TX_DISARM, d, r, 0) } finally { d.recycle(); r.recycle() } }
        appCtx?.let { app -> Thread { killStaleInjector(app) }.start() }
    }

    /** ROOT 模式启动：先 su 2000 降权自启；12 s 没交回 binder 就改用 root 身份自启（目标应用可能被静音，记日志） */
    private fun startRoot(app: Context) {
        val attempt = ++bindAttempt
        selfLaunched = true
        setPhase(Phase.CONNECTING, tr("正在启动注入服务（Root）…"))
        Thread { selfLaunch(app) }.start()
        val t0 = android.os.SystemClock.elapsedRealtime()
        fun check() {
            if (binder?.pingBinder() == true || bindAttempt != attempt) return
            val waited = (android.os.SystemClock.elapsedRealtime() - t0) / 1000
            if (waited < 12) { main.postDelayed({ check() }, 1000); return }
            Thread { L.w("MicInjector Root 自启 ${waited}s 没交回 binder（降权=${rootAsShell}）：" + shell("tail -n 30 /data/local/tmp/micmask-models/shellmain.log")) }.start()
            if (rootAsShell) {
                L.w("MicInjector su 2000 降权失败，改用 root 身份启动注入进程（部分机型目标应用会被系统静音）")
                rootAsShell = false
                startRoot(app)
            } else {
                synchronized(pendingAfterBind) { pendingAfterBind.clear() }
                selfLaunched = false
                setPhase(Phase.ERROR, tr("Root 模式启动注入服务失败，请导出日志反馈"))
            }
        }
        main.postDelayed({ check() }, 1000)
    }

    /** 交给 ShellMain 做死亡监听：App 进程没了，shell 侧自己退出 */
    val appToken = android.os.Binder()
    @Volatile private var selfLaunched = false

    /** ShellMain 交回来的 binder，等同 onServiceConnected */
    fun onShellBinder(b: android.os.IBinder): Boolean {
        // 不收：ShellBinderProvider 回 null，自启进程（还没注册任何注入）随即退出，不会留下孤儿
        if (binder?.pingBinder() == true) { L.w("MicInjector 已有注入服务，拒收自启进程的 binder（它会自行退出）"); return false }
        L.i("MicInjector 自启注入进程已交回 binder")
        appCtx?.let { selfPref(it).edit().putBoolean("self_ok", true).apply() }
        runCatching { b.linkToDeath({ main.post { if (binder === b) conn.onServiceDisconnected(null) } }, 0) }
        main.post { conn.onServiceConnected(null, b) }
        return true
    }

    /** 不走 Shizuku UserService，用 newProcess 起 app_process 跑 ShellMain */
    private fun selfLaunch(app: Context) {
        val apk = app.applicationInfo.sourceDir
        val pkg = app.packageName
        val dir = "/data/local/tmp/micmask-models"
        val logF = "$dir/shellmain.log"
        val run = "CLASSPATH='$apk' exec app_process -Djava.class.path='$apk' /system/bin --nice-name=$pkg:injector com.taocrypt.micmask.inject.ShellMain $pkg"
        // root 启动的 Shizuku：注入进程用 su 2000 降成真正的 shell 身份。
        // uid 0 的录音会让目标应用（TT 语音 realme/小米 实测）一直被系统静音；adb 启动（uid 2000）的机器正常。
        val root = rootAsShell && shell("id -u") == "0"
        val cmd = if (root)
            "rm -rf /data/local/tmp/andrvc-models; mkdir -p $dir; chown -R 2000:2000 $dir; " +
            "printf '%s\\n' \"$run\" > $dir/start.sh; chown 2000:2000 $dir/start.sh; " +
            "setsid nohup su 2000 -c 'sh $dir/start.sh' >$logF 2>&1 </dev/null &"
        else "rm -rf /data/local/tmp/andrvc-models; mkdir -p $dir; " +
            "setsid nohup sh -c \"$run\" >$logF 2>&1 </dev/null &"
        // exitstuck：同一时刻只留一个注入进程。新进程启动时自己也会清（InjectorGuard），这里先在 App 侧清一遍并记日志
        sweepInjectors(app, "启动新注入进程前")
        L.i("MicInjector 改用自启注入进程（绕过 Shizuku 用户服务）${if (root) "，root → su 2000 降为 shell" else ""}")
        L.i("MicInjector 自启结果：${shell(cmd).ifEmpty { "已发出" }}")
    }

    /** 调试开关：root 下把注入进程降为 shell(2000)。降权失败（8 s 没交回 binder）会自动关掉并回退 root 用户服务 */
    @Volatile var rootAsShell = true

    // ------------------------------------------------------------ 系统权限模式（priv-app）
    /**
     * 给已 ROOT 但 shell 没有 MODIFY_AUDIO_ROUTING 的机型（小米 Android 11 实测）：刷 tools/magisk-module 的模块，
     * 把 MicMask 挂成 /product/priv-app 并在 privapp-permissions 里授予 MODIFY_AUDIO_ROUTING / CAPTURE_AUDIO_OUTPUT
     * （思路来自 VirtuMic 的 systemless-overlay-module，MIT）。之后 App 进程自己就能注册 AudioPolicy，
     * 注入服务 [InjectorService] 直接在 App 进程里实例化，事务走同一套 binder 接口（本地 Binder，transact 直接调 onTransact）。
     * 只有 [privGranted] 为真且用户选了（或首次自动选了）系统权限模式时才为 true；为 false 时 Shizuku / ROOT / 普通模式一行不变。
     */
    @Volatile var privMode = false
    @Volatile private var localSvc: InjectorService? = null

    // ------------------------------------------------------------ 进程内供音（模块的 Zygisk 部分）

    /** 模块的 Zygisk loader 在 MicMask 进程启动时设的环境变量（值 = Zygisk 部分版本）；null = Zygisk 部分没生效 */
    fun zygiskVersion(): String? = runCatching { android.system.Os.getenv("MICMASK_ZYGISK") }.getOrNull()?.takeIf { it.isNotBlank() }
    /** round11：本版 App 对应的模块构建号（= 模块 module.prop versionCode = loader 设的 MICMASK_ZYGISK = micmask_shm.h MM_MODULE_BUILD） */
    const val MODULE_BUILD = 3
    /**
     * round11：手机上的模块与 App 版本不一致（多为升级 App 后没重刷模块）→ 返回给用户看的提示；一致 / 没装模块 → null。
     * 依据：loader 设的 MICMASK_ZYGISK（实际加载的 Zygisk 部分），以及 post-fs-data 写的 module_code（旧模块没有这一行）。开机后不会变，算一次缓存。
     */
    val zygModuleMismatch: String? by lazy {
        runCatching {
            val zyg = zygiskVersion()
            val present = ShmSink.present()
            val code = if (present) ShmSink.moduleCode() else null
            val got = when {
                zyg != null && zyg != MODULE_BUILD.toString() -> "Zygisk $zyg"
                present && code == null -> ShmSink.moduleName().ifEmpty { "?" }
                present && code != MODULE_BUILD -> "versionCode $code"
                else -> null
            }
            got?.let { tr("模块版本与 App 不一致（手机上的模块：{0}，App 需要：{1}）：请重新刷入与 App 同版本的模块并重启", it, MODULE_BUILD) }
        }.getOrNull()
    }
    /** 进程内供音可用：Zygisk loader 生效 + 共享通道在 */
    fun zygAvailable(): Boolean = zygiskVersion() != null && ShmSink.present()
    /** 不可用时的原因（日志 / 界面） */
    fun zygUnavailableWhy(): String = when {
        zygiskVersion() == null && !ShmSink.present() -> tr("没有检测到新版 MicMask 模块（需刷入含进程内供音的模块并重启）")
        zygiskVersion() == null -> tr("模块已装但 Zygisk 没有生效：请在 Magisk 开启 Zygisk，KernelSU / APatch 需装 Zygisk Next 等")
        !ShmSink.present() -> tr("Zygisk 已生效但共享通道 /dev/micmask 不存在：请重启手机")
        else -> ""
    }
    /** 用户开启了进程内供音（设置「运行模式」） */
    @Volatile var zygMode = false
    /** 进程内供音的目标应用白名单（与 AudioPolicy 的「目标应用」分开，默认空） */
    @Volatile var zygTargets: Set<String> = emptySet()
    /** 最近一次实时变声实际用的供音方式（日志 / 状态行）："shm" / "policy" / "" */
    @Volatile var sinkNow = ""

    /** 写白名单：App 直接写 /dev/micmask/targets.txt，失败再经注入服务写；返回 null = 成功 */
    fun pushZygTargets(): String? {
        val text = ShmSink.normalize(zygTargets)
        val direct = ShmSink.writeTargets(text) ?: return null
        if (binder == null) return direct
        return runCatching {
            call(InjectorService.TX_SINK, { it.writeInt(2); it.writeString(text) }) { r -> if (r.readInt() == InjectorService.SINK_MAGIC) r.readString() else tr("注入服务版本过旧") }
        }.getOrElse { it.message ?: direct }
    }

    /** 读取端状态（每行一个目标进程）；服务不支持时为空 */
    fun zygConsumers(): String = runCatching {
        call(InjectorService.TX_SINK, { it.writeInt(3) }) { r -> if (r.readInt() == InjectorService.SINK_MAGIC) r.readString().orEmpty() else "" }
    }.getOrDefault("")

    /** 开始实时变声前选供音方式（在注入服务线程里调用）：进程内供音的条件不满足就回退 AudioPolicy，并写日志原因 */
    private fun selectSink() {
        val want = zygMode
        val why = when {
            !want -> null
            !zygAvailable() -> zygUnavailableWhy()
            zygTargets.isEmpty() -> tr("进程内供音的目标应用白名单为空")
            else -> null
        }
        val wantShm = want && why == null
        val text = if (wantShm) ShmSink.normalize(zygTargets) else null
        if (wantShm) ShmSink.writeTargets(text!!)?.let { L.w("进程内供音：App 直接写白名单失败（$it），交给注入服务写") }
        val res = runCatching {
            call(InjectorService.TX_SINK, { it.writeInt(1); it.writeInt(if (wantShm) 1 else 0); it.writeString(text) }) { r ->
                if (r.readInt() != InjectorService.SINK_MAGIC) null else (r.readInt() to r.readString())
            }
        }.getOrNull()
        sinkNow = when {
            res == null -> { if (want) L.w("进程内供音：注入服务版本过旧（不认识供音方式），回退 AudioPolicy 注入"); "policy" }
            res.first == 1 -> {
                L.i("供音方式：进程内供音（模块 Zygisk ${zygiskVersion()}），目标：${zygTargets.sorted().joinToString()}")
                zygModuleMismatch?.let { L.w("进程内供音：$it") }
                "shm"
            }
            else -> { if (want) L.w("进程内供音不可用，回退 AudioPolicy 注入：${why ?: res.second ?: "?"}"); "policy" }
        }
    }

    /** App 自身是否被系统授予了 MODIFY_AUDIO_ROUTING（只有装了系统权限模块成为 priv-app 才会有） */
    fun privGranted(ctx: Context): Boolean = android.os.Build.VERSION.SDK_INT >= 29 &&
        ctx.checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING") == PackageManager.PERMISSION_GRANTED

    private fun startLocal(app: Context) {
        try {
            if (!privGranted(app)) { synchronized(pendingAfterBind) { pendingAfterBind.clear() }; setPhase(Phase.ERROR, notReadyMsg()); return }
            if (localSvc == null) {
                val ex = privHiddenApi()
                val cap = app.checkSelfPermission("android.permission.CAPTURE_AUDIO_OUTPUT") == PackageManager.PERMISSION_GRANTED
                val ai = app.applicationInfo
                L.i("MicInjector 系统权限模式：uid=${android.os.Process.myUid()} 路由权限=有 CAPTURE_AUDIO_OUTPUT=${if (cap) "有" else "无"} " +
                    "系统应用=${(ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0} 已更新=${(ai.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0} 隐藏API=$ex apk=${ai.sourceDir}")
                localSvc = InjectorService(app, true)
            }
            val s = localSvc!!
            main.post { conn.onServiceConnected(null, s) }
        } catch (t: Throwable) {
            L.e("MicInjector 系统权限模式启动注入服务失败", t)
            synchronized(pendingAfterBind) { pendingAfterBind.clear() }
            setPhase(Phase.ERROR, tr("启动注入服务失败：{0}", t.message))
        }
    }

    /**
     * 放开本进程的隐藏 API 限制（AudioSystem.setA11yServicesUids 等不是 SystemApi）。
     * 模块已把包加进 hidden-api-whitelisted-app（系统应用生效），这里只是兜底：Android 9~10 的元反射。返回说明文字记日志
     */
    private fun privHiddenApi(): String {
        val direct = runCatching {
            val vm = Class.forName("dalvik.system.VMRuntime")
            val rt = vm.getMethod("getRuntime").invoke(null)
            vm.getMethod("setHiddenApiExemptions", Array<String>::class.java).invoke(rt, arrayOf("L"))
        }
        if (direct.isSuccess) return "已放开"
        val meta = runCatching {
            val forName = Class::class.java.getDeclaredMethod("forName", String::class.java)
            val getDm = Class::class.java.getDeclaredMethod("getDeclaredMethod", String::class.java, arrayOf<Class<*>>()::class.java)
            val vm = forName.invoke(null, "dalvik.system.VMRuntime") as Class<*>
            val getRt = getDm.invoke(vm, "getRuntime", null) as java.lang.reflect.Method
            val setEx = getDm.invoke(vm, "setHiddenApiExemptions", arrayOf(Array<String>::class.java)) as java.lang.reflect.Method
            setEx.invoke(getRt.invoke(null), arrayOf("L") as Any)
        }
        return if (meta.isSuccess) "已放开（元反射）" else "未放开（${direct.exceptionOrNull()?.javaClass?.simpleName}；依赖模块的白名单）"
    }

    /** 系统权限模式：以 App 自己的身份跑命令（没有 shell/root 权限，只用于诊断） */
    private fun localExec(cmd: String): String = runCatching {
        val p = ProcessBuilder("sh", "-c", cmd).start()
        val out = p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()
        p.waitFor(); out.trim()
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    /** 供设置页用：以 shell（或 root）身份跑一条命令，返回输出 */
    fun shellCmd(cmd: String): String = shell(cmd)

    /** 通过 Shizuku 以 shell 身份跑命令（newProcess 在 API 13 是私有的，反射调用） */
    private fun shell(cmd: String): String = if (privMode) localExec(cmd) else if (rootMode) suExec(cmd) else runCatching {
        val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
        val out = p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()
        p.waitFor(); out.trim()
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    /**
     * App 重启后，上个进程留下的「:injector」shell 进程有时还活着，Shizuku 的 remove 清不掉它，
     * 新绑定就一直等不到回调（1.15 日志：3 次都连不上，重新授权才好）。直接按进程名清理。
     */
    private fun killStaleInjector(app: Context) { sweepInjectors(app, "冷启动 / 切换模式") }

    /** 当前注入进程的 pid（TX_GUARD 登记时由注入进程回报；-1 = 未知或旧版） */
    @Volatile var injPid = -1
        private set
    private val sweepLock = Any()

    /**
     * 清理注入进程（exitstuck）：找出所有 <包名>:injector 进程（除了 [keep]），先写停止请求（DIR/stop.<pid>，
     * 注入进程看门狗 ≤0.5 s 内注销注入、还原无障碍 uid 后自杀），2.5 s 还在就 kill -9（AudioPolicy 由系统随进程死亡注销）。
     * 每个 pid、原因、结果都写日志。需要 Shizuku / Root；系统权限模式没有独立进程，直接返回。返回给用户看的摘要。
     */
    fun sweepInjectors(app: Context?, why: String, keep: Int = -1): String = synchronized(sweepLock) {
        if (privMode) return tr("系统权限模式没有独立的注入进程")
        if (!shizukuPermitted()) return if (rootMode) tr("需要 Root 授权才能结束注入进程") else tr("需要 Shizuku 授权才能结束注入进程")
        val pkg = app?.packageName ?: BuildConfig.APPLICATION_ID
        val dir = InjectorGuard.DIR
        val ps = shell("ps -A -o PID,USER,NAME | grep -F '$pkg:injector' | grep -v grep")
        if (ps.startsWith("ERR")) { L.w("清理注入进程[$why]：查进程失败 $ps"); return tr("查不到进程：{0}", ps) }
        val rows = ps.lines().mapNotNull { l -> l.trim().split(Regex("\\s+")).takeIf { it.size >= 2 }?.let { a -> a[0].toIntOrNull()?.let { it to a[1] } } }
        val pids = rows.filter { it.first != keep }.map { it.first }
        if (pids.isEmpty()) {
            L.i("清理注入进程[$why]：没有${if (keep > 0) "（保留当前 pid=$keep）" else ""}其他注入进程")
            importGuardLog(app)
            return tr("没有残留的注入进程")
        }
        L.w("清理注入进程[$why]：发现 ${rows.filter { it.first != keep }.joinToString { "pid=${it.first}(${it.second})" }}${if (keep > 0) "，保留当前 pid=$keep" else ""}；先发停止请求")
        shell("mkdir -p $dir; for p in ${pids.joinToString(" ")}; do echo app-sweep > $dir/stop.\$p; done")
        val t0 = android.os.SystemClock.elapsedRealtime()
        var left = pids
        while (left.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - t0 < 2500) {
            Thread.sleep(250)
            val alive = shell("for p in ${left.joinToString(" ")}; do [ -d /proc/\$p ] && echo \$p; done").lines().mapNotNull { it.trim().toIntOrNull() }.toSet()
            left = left.filter { it in alive }
        }
        val graceful = pids - left.toSet()
        if (graceful.isNotEmpty()) L.i("清理注入进程[$why]：$graceful 收到停止请求后已自行注销注入并退出（${android.os.SystemClock.elapsedRealtime() - t0}ms）")
        if (left.isNotEmpty()) {
            val r = shell("kill -9 ${left.joinToString(" ")} 2>&1")
            Thread.sleep(200)
            val still = shell("for p in ${left.joinToString(" ")}; do [ -d /proc/\$p ] && echo \$p; done").lines().mapNotNull { it.trim().toIntOrNull() }
            L.w("清理注入进程[$why]：$left 2.5 s 未退出（旧版或卡死），已 kill -9 ${r.ifEmpty { "ok" }}${if (still.isNotEmpty()) "；仍在：$still" else ""}")
        }
        shell("rm -f ${pids.joinToString(" ") { "$dir/stop.$it" }}")
        importGuardLog(app)
        if (keep < 0 || injPid in pids) { injPid = -1 }
        return tr("已结束 {0} 个注入进程", pids.size)
    }

    /** 导入注入进程落在文件里的清理记录（App 不在时它自清理退出的记录），导入后清空 */
    private fun importGuardLog(app: Context?) {
        if (privMode || !shizukuPermitted()) return
        val f = InjectorGuard.LOG
        val t = shell("[ -s $f ] && cat $f && : > $f")
        if (t.isBlank() || t.startsWith("ERR")) return
        t.lines().filter { it.isNotBlank() }.takeLast(100).forEach { L.i("注入进程清理记录：$it") }
    }

    /** 让一个注入进程自清理退出（TX_GUARD EXIT）；旧版不认识就 TX_DISARM */
    private fun exitInjector(b: IBinder, why: String) {
        val d = Parcel.obtain(); val r = Parcel.obtain()
        try {
            d.writeInt(2); d.writeString(why)
            b.transact(InjectorService.TX_GUARD, d, r, 0)
            r.readException()
            if (r.dataAvail() >= 8 && r.readInt() == InjectorService.GUARD_MAGIC) { L.i("MicInjector 注入进程 pid=${r.readInt()} 自清理退出：$why"); return }
        } catch (t: Throwable) { L.w("MicInjector 请注入进程退出失败：${t.message}") } finally { d.recycle(); r.recycle() }
        runCatching { val d2 = Parcel.obtain(); val r2 = Parcel.obtain(); try { b.transact(InjectorService.TX_DISARM, d2, r2, 0) } finally { d2.recycle(); r2.recycle() } }
    }

    /**
     * App 启动时：上一个 App 进程留下的注入进程都是孤儿（正常情况下 App 死亡时它会自己退出），清掉并导入清理记录。
     * 等 Shizuku binder / Root 检测就绪最多约 8 s；期间用户已开始连接注入服务就不做（连接流程自己会清）。
     */
    fun startupSweep(app: Context) {
        if (privMode || forceNormal) return
        Thread {
            var n = 0
            while (n++ < 32 && !shizukuPermitted()) Thread.sleep(250)
            if (!shizukuPermitted()) { L.i("启动检查注入进程：没有 ${if (rootMode) "Root" else "Shizuku"} 授权，跳过"); return@Thread }
            val go = java.util.concurrent.CountDownLatch(1)
            var run = false
            main.post {
                run = !staleCleared && binder == null && synchronized(pendingAfterBind) { pendingAfterBind.isEmpty() }
                if (run) staleCleared = true
                go.countDown()
            }
            go.await(2, java.util.concurrent.TimeUnit.SECONDS)
            if (run) sweepInjectors(app, "App 启动时检查残留") else L.i("启动检查注入进程：已在连接注入服务，交给连接流程清理")
        }.start()
    }

    /**
     * round11 P1-c：设置「清除换源记录」。注入进程在的话让它删（同时清内存记录）；再以 shell 身份（Shizuku / root）或在 App 进程里（系统权限模式）删一遍文件，
     * 注入进程没在跑也能清。返回给用户看的结果。
     */
    fun clearSwitchRecords(app: Context): String {
        val names = listOf("tgt_silence_fail.txt", "voip_silence.txt")
        val viaSvc = if (binder == null) null else runCatching {
            call(InjectorService.TX_GUARD, { it.writeInt(4) }) { r -> if (r.dataAvail() >= 8 && r.readInt() == InjectorService.GUARD_MAGIC) { r.readInt(); if (r.dataAvail() > 0) r.readString() else null } else null }
        }.getOrNull()
        // 系统权限模式：注入服务在 App 进程里，记录在 no_backup/injector-models
        runCatching { names.forEach { File(File(app.noBackupFilesDir, "injector-models"), it).delete() } }
        val viaShell = if (!privMode && shizukuPermitted()) runCatching {
            shell("rm -f " + names.joinToString(" ") { "/data/local/tmp/micmask-models/$it" } + " && echo ok").trim()
        }.getOrNull() else null
        L.i("清除换源记录：注入进程=${viaSvc ?: "未连接/旧版"} shell=${viaShell ?: "不可用"}")
        return if (viaSvc != null || viaShell?.endsWith("ok") == true || privMode) tr("已清除换源记录，下次变声重新判定")
            else tr("没有 Shizuku / Root 授权，无法清除换源记录")
    }

    /** 设置「停止注入」：当前的先让它自清理退出，再清掉所有注入进程（含卡死的） */
    fun forceKillAll(app: Context): String {
        liveOn = false; perfLine = ""; perfDetail = ""
        val b = binder
        if (b != null && b !is InjectorService) exitInjector(b, "用户强制停止")
        else if (b is InjectorService) runCatching { call(InjectorService.TX_DISARM) { } }
        val r = sweepInjectors(app, "用户强制停止")
        setPhase(Phase.IDLE, tr("已停止注入，真麦克风已还原"))
        return r
    }

    /** 绑定看门狗：8 s 没连上就强制移除旧服务进程（含旧版遗留的常驻进程）再绑一次 */
    private fun doBind(app: Context) {
        val attempt = ++bindAttempt
        L.i("MicInjector 绑定注入服务 第${attempt}次 version=${BuildConfig.VERSION_CODE}")
        runCatching { Shizuku.bindUserService(args(app), conn) }
            .onFailure { L.e("bindUserService", it); setPhase(Phase.ERROR, tr("启动注入服务失败：{0}", it.message)); return }
        // 新装/升级后第一次起 shell 进程要编译校验整个 APK 的 dex，可能远超 5 s。
        // 1.15~1.17 每 5 s 就 remove 重来，等于把正在启动的进程反复杀掉 → 永远连不上。
        // 现在：只要进程在就一直等（最多 40 s）；连进程都没有才重绑。
        val t0 = android.os.SystemClock.elapsedRealtime()
        fun check(n: Int) {
            if (binder?.pingBinder() == true || bindAttempt != attempt) return
            Thread {
                val ps = shell("ps -A -o PID,NAME,S | grep -F '${app.packageName}:injector' | grep -v grep").replace('\n', ';')
                val waited = (android.os.SystemClock.elapsedRealtime() - t0) / 1000
                main.post {
                    if (binder?.pingBinder() == true || bindAttempt != attempt) return@post
                    L.i("MicInjector 等待注入服务 ${waited}s 进程：${ps.ifEmpty { "无" }}")
                    when {
                        waited >= 30 || (ps.isEmpty() && waited >= 12 && selfLaunched) -> {
                            L.w("MicInjector 注入服务没连上（第${attempt}次，${waited}s）")
                            synchronized(pendingAfterBind) { pendingAfterBind.clear() }
                            setPhase(Phase.ERROR, tr("注入服务连不上：请在 Shizuku 里停止再启动服务后重试"))
                            Thread { val sl = shell("tail -n 40 /data/local/tmp/micmask-models/shellmain.log"); L.w("MicInjector 自启日志：$sl"); val spid = Regex("pid=(\\d+)").find(sl)?.groupValues?.get(1); if (spid != null) L.w("MicInjector 自启进程系统日志：\n" + shell("logcat -d -t 2000 | grep -E ' $spid |$spid\\]|pid=$spid|pid $spid|\\($spid\\)' | tail -n 60")); L.w("MicInjector 系统日志：\n" + shell("logcat -d -t 400 | grep -i -E 'shizuku|micmask|injector|app_process|UserService|AndroidRuntime' | tail -n 80")) }.start()
                        }
                        ps.isEmpty() && waited >= 4 && !selfLaunched -> {
                            L.w("MicInjector ${waited}s 内 Shizuku 没拉起注入进程，改为自启")
                            selfLaunched = true
                            runCatching { Shizuku.unbindUserService(args(app), conn, true) }
                            Thread { selfLaunch(app) }.start()
                            main.postDelayed({ check(n + 1) }, 2500)
                        }
                        else -> {
                            if (n == 1) setPhase(Phase.CONNECTING, tr("首次启动注入服务较慢，请稍等…"))
                            main.postDelayed({ check(n + 1) }, 2500)
                        }
                    }
                }
            }.start()
        }
        main.postDelayed({ check(0) }, 2500)
    }

    // ------------------------------------------------------------ 对外

    /** 目标 App 的 uid；没装返回 -1 */
    fun uidOf(ctx: Context, pkg: String): Int = runCatching {
        ctx.packageManager.getApplicationInfo(pkg, 0).uid
    }.getOrDefault(-1)

    /**
     * 装载 [wav] 并接管目标 App 的麦克风。目标开始录音时自动放，录音结束自动还原真麦克风。
     * 立即返回；结果走 [onPhase]。
     */
    fun inject(ctx: Context, wav: File, targetPkg: String, timeoutMs: Long = 60_000L) {
        val app = ctx.applicationContext
        val pkgs = targetPkg.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }
        val uids = if (scopeAuto) IntArray(0) else pkgs.map { uidOf(app, it) }.filter { it >= 0 }.distinct().toIntArray()
        if (uids.isEmpty() && !scopeAuto) { setPhase(Phase.ERROR, tr("没找到目标 App：{0}", targetPkg)); return }
        ensureBound(app) {
            Thread {
                try {
                    val raw = toPcm48kStereo(app, wav)
                    val loaded = loadPcm(raw)
                    raw.delete()
                    if (loaded <= 0) { setPhase(Phase.ERROR, tr("语音装载失败")); return@Thread }
                    val err = arm(uids, timeoutMs, auto = true)
                    if (err != null) { setPhase(Phase.ERROR, err); return@Thread }
                    setPhase(Phase.WAITING, tr("已接管麦克风（{0} 个 App），现在去按住说话", uids.size))
                    pollUntilIdle()
                } catch (t: Throwable) {
                    L.e("MicInjector 注入失败", t)
                    setPhase(Phase.ERROR, tr("注入失败：{0}", t.message))
                }
            }.start()
        }
    }

    // ------------------------------------------------------------ 实时变声

    @Volatile var liveOn = false
        private set

    /** 开始实时变声：真麦 → 变调 → 持续注入 [targetPkg]（逗号分隔多个）。[status] 回调运行状态文字。 */
    fun startLive(ctx: Context, targetPkg: String, semis: Float, source: Int, external: Boolean = false, primeMs: Int = 100, rvcInShell: Boolean = false, linkRx: Boolean = false, status: (String) -> Unit) {
        val app = ctx.applicationContext
        val uids0 = targetPkg.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }
            .map { uidOf(app, it) }.filter { it >= 0 }.distinct().toIntArray().let { if (scopeAuto) IntArray(0) else it }
        // round7 N12：系统应用（系统电话 com.android.phone / incallui 等 uid < 10000）注入接管不了，先在 App 侧过滤并给人话提示
        val sys = uids0.filter { it < 10000 }
        val uids = uids0.filter { it >= 10000 }.toIntArray()
        if (sys.isNotEmpty()) L.w("MicInjector 目标里有系统应用 uid=${sys.joinToString()}（如系统电话），不能变声，已跳过")
        if (uids.isEmpty() && !scopeAuto) {
            val msg = if (sys.isNotEmpty()) tr("系统电话（运营商通话）等系统应用不能变声，只支持微信、QQ、游戏等网络语音") else tr("没找到目标 App：{0}", targetPkg)
            L.w("MicInjector 实时变声没有启动：$msg")
            status(tr("启动失败：{0}", msg)); return
        }
        if (!shizukuGranted()) { status(notReadyMsg()); return }
        // 系统权限模式在 App 进程里录真麦，需要 App 自己的录音权限（Shizuku/ROOT 模式由 shell 录，不需要）
        if (privMode && app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status(tr("系统权限模式需要录音权限：请在系统设置里允许 MicMask 使用麦克风")); return
        }
        ensureBound(app) {
            Thread {
                // 传音接收模式开关每次都下发（旧 shell 不认识就忽略），保证普通变声/AI 变声不会沿用上一次接收的设置
                runCatching { call(InjectorService.TX_LINK, { it.writeInt(1); it.writeInt(if (linkRx) 1 else 0) }) { } }
                selectSink()
                val err = runCatching {
                    call(InjectorService.TX_LIVE_START, {
                        it.writeInt(uids.size); uids.forEach { u -> it.writeInt(u) }
                        it.writeFloat(semis); it.writeInt(source or (if (recCompat) InjectorService.REC_COMPAT_FLAG else 0)); it.writeInt(if (external) 1 else 0); it.writeInt(primeMs); it.writeInt(if (rvcInShell) 1 else 0)
                        writeTune(it)
                    }) { r -> r.readString() }
                }.getOrElse { it.message ?: tr("调用失败") }
                if (err != null) { main.post { status(tr("启动失败：{0}", err)) }; setPhase(Phase.ERROR, tr("实时变声启动失败：{0}", err)); return@Thread }
                recPathNow = ""; underNow = -1L; stuckFired = false
                liveOn = true
                var lastBench = ""
                setPhase(Phase.LIVE, tr("实时变声中"))
                while (liveOn) {
                    val s = status()
                    val kv = s.split("|").mapNotNull { p -> p.split("=", limit = 2).takeIf { it.size == 2 } }
                        .associate { it[0] to it[1] }
                    if (kv["phase"] != "LIVE") {
                        liveOn = false; perfLine = ""; perfDetail = ""
                        val e = kv["err"].orEmpty()
                        main.post { status(if (e.isNotEmpty()) tr("已停止：{0}", e) else tr("已停止")) }
                        setPhase(if (e.isNotEmpty()) Phase.ERROR else Phase.IDLE, if (e.isNotEmpty()) e else tr("实时变声已停止"))
                        break
                    }
                    engGen = kv["gen"]?.toIntOrNull() ?: -1
                    engState = kv["eng"].orEmpty()
                    noteCorrupt(engState)
                    // round7 R1：注入进程报推理加载卡住（engineLock 30 s 无进展）→ 交给界面自动重启注入进程（每次变声只触发一次）
                    if (kv["stuck"] == "1" && !stuckFired) { stuckFired = true; L.w("MicInjector 注入进程报推理加载卡住，自动重启注入进程"); main.post { onEngineStuck?.invoke() } }
                    benchNow = kv["bench"].orEmpty()
                    kv["recPath"]?.takeIf { it.isNotEmpty() }?.let { recPathNow = it }
                    kv["under"]?.toLongOrNull()?.let { underNow = it }
                    kv["bench"]?.takeIf { it.isNotEmpty() && it != lastBench }?.let { b -> lastBench = b; onBench?.invoke(b) }
                    perfOf(kv)
                    main.post { status((modeLabel ?: if (external) tr("AI 变声") else tr("普通变声")) + (if (kv["sink"] == "shm") tr(" · 进程内供音") else "") + tr(" · 麦电平 {0} · 目标在录={1} · 缓冲 {2} ms · 断流 {3}", kv["live"], kv["recs"], (kv["outBuf"]?.toIntOrNull() ?: 0) / 48, kv["under"]) + (kv["eng"]?.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: statusExtra?.invoke()?.let { " · $it" } ?: "") +
                        // shell 侧 micHint 原文（供 i18n_check）：tr("没有收到麦克风数据，正在重建录音") tr("采集到的是纯静音（麦克风可能被系统静音或被占用）") tr("麦克风被系统静音（其他应用可能占用了录音）") tr("通话占用了降噪录音，已自动改用原始麦克风") tr("麦克风只录到静音，正在换录音方式") tr("麦克风只录到静音：请检查系统的麦克风权限/隐私开关，或在设置里换录音方式")
                        // alpha.18 换源提示：tr("目标被系统静音，已切换方案：原始麦克风 + 无障碍登记") tr("目标被系统静音，已切换方案：无障碍录音") tr("目标被系统静音，已切换方案：未处理录音 + 无障碍登记") tr("目标被系统静音，已切换方案：原始麦克风") tr("目标仍被系统静音：已试过的录音方式都无法解除") tr("本机录音被路由进注入通道，已改用原始麦克风")
                        // round11（alpha.23）：tr("蓝牙耳机麦没有声音，正在重建") tr("蓝牙耳机麦没有声音（系统没建立通话链路），已改用手机麦")
                        // round9（alpha.21）：tr("此机系统录音机在本机开麦时会被系统静音，请用传音（电脑发送变声、手机只接收注入）") tr("此应用在本机开麦时会被系统静音（换录音方式无效），请用传音（电脑发送变声、手机只接收注入）")
                        (if (sinkNow == "shm") zygModuleMismatch?.let { "\n⚠ $it" } ?: "" else "") +
                        (kv["mic"]?.takeIf { it.isNotEmpty() }?.let { "\n⚠ " + if (it.startsWith(InjectorService.ZYG_HINT_PREFIX)) tr("{0} 在录音但没有接入进程内供音：需重启这些应用（设置›进程内供音目标应用 可一键重启）", it.removePrefix(InjectorService.ZYG_HINT_PREFIX)) else tr(it) + (if (it.contains("请用传音")) tr("（若是误判，如换了耳机 / 升级了系统：设置›其他›清除换源记录）") else "") } ?: "") +
                        // shell 侧 note 原文（2.1.1-alpha.6，供 i18n_check）：tr("注入通道不再取声音（可能被游戏或系统接管），正在重建") tr("声纹聚焦：本机性能不足，已降级")
                        (kv["note"]?.takeIf { it.isNotEmpty() }?.let { "\n⚠ " + tr(it) } ?: "")) }
                    Thread.sleep(300)
                }
            }.start()
        }
    }

    /** round7 R1：推理加载卡住时的处理（界面设置：重启注入进程并重新开始变声） */
    @Volatile var onEngineStuck: (() -> Unit)? = null
    @Volatile private var stuckFired = false
    /** round7 N14：注入进程报「模型文件损坏：<文件名>」时通知界面（每个文件只报一次） */
    @Volatile var onModelCorrupt: ((String) -> Unit)? = null
    private val corruptSeen = java.util.Collections.synchronizedSet(HashSet<String>())
    fun noteCorrupt(text: String?) {
        val name = Regex("模型文件损坏：([^，,\\s]+)").find(text ?: return)?.groupValues?.get(1) ?: return
        if (corruptSeen.add(name)) { L.w("MicInjector 模型文件损坏：$name"); main.post { onModelCorrupt?.invoke(name) } }
    }

    /**
     * round7 R1：推理加载卡住 → 让当前注入进程自清理退出、清掉所有注入进程；之后由界面重新开始变声（会起新的注入进程）。
     * 阻塞调用，别在主线程。
     */
    fun recycleStuck(app: Context, why: String) {
        liveOn = false; perfLine = ""; perfDetail = ""
        val b = binder
        binder = null
        if (b != null && b !is InjectorService) exitInjector(b, why) else if (b is InjectorService) runCatching { val d = Parcel.obtain(); val r = Parcel.obtain(); try { b.transact(InjectorService.TX_DISARM, d, r, 0) } finally { d.recycle(); r.recycle() } }
        if (!privMode) sweepInjectors(app, why)
        setPhase(Phase.IDLE, tr("推理卡住，已重启注入服务"))
    }

    /** 状态行性能摘要（估计延迟/推理/实时率）与展开后的各阶段明细；非 AI 模式为空 */
    @Volatile var perfLine = ""
    @Volatile var perfDetail = ""
    private fun perfOf(kv: Map<String, String>) {
        val p = kv["perf"].orEmpty().split(";").mapNotNull { it.split(":", limit = 2).takeIf { a -> a.size == 2 } }.associate { it[0] to (it[1].toLongOrNull() ?: 0L) }
        val ob = (kv["outBuf"]?.toIntOrNull() ?: 0) / 48
        val blk = p["blk"] ?: 0L
        if (blk <= 0L) { perfLine = ""; perfDetail = ""; return }
        if ((p["n"] ?: 0L) == 0L) {
            perfLine = tr("等待说话… · 块长 {0} ms", blk)
            perfDetail = tr("输出缓冲 {0} ms · 断流 {1} · 麦电平 {2} · 目标在录 {3}", ob, kv["under"], kv["live"], kv["recs"])
            return
        }
        val feat = p["feat"] ?: 0L; val syn = p["syn"] ?: 0L; val lag = p["lag"] ?: 0L
        val est = blk + lag + ob
        val rtf = maxOf(feat, syn).toFloat() / blk
        perfLine = tr("延迟约 {0} ms · 推理 {1} ms · 实时率 {2}", est, maxOf(feat, syn), "%.2f".format(rtf)) + if (rtf > 0.9f) " ⚠" else ""
        perfDetail = listOf(
            tr("特征 {0} / {1} ms（中位/p95）", feat, p["fp95"]),
            tr("合成 {0} / {1} ms（中位/p95）", syn, p["sp95"]),
            tr("端到端 {0} / {1} ms · 块长 {2} ms", lag, p["lp95"], blk),
            tr("超预算 {0}/{1} 块 · 丢块 {2} · 静音块 {3}", p["over"], p["n"], p["drop"], p["gated"]),
            tr("输出缓冲 {0} ms · 断流 {1} · 麦电平 {2} · 目标在录 {3}", ob, kv["under"], kv["live"], kv["recs"]),
            tr("估计延迟 = 块长 + 端到端 + 输出缓冲；实时率 = 较慢一段 ÷ 块长，接近 1 会断音"),
        ).joinToString("\n")
    }

    /** 附加状态（实时 RVC 引擎的耗时等） */
    @Volatile var statusExtra: (() -> String)? = null
    /** 实时变声启动后引擎报出的测速摘要（每个音色记一次，供状态行展示） */
    @Volatile var onBench: ((String) -> Unit)? = null
    /** 注入服务最近一次状态里的引擎代数（-1=旧服务不报）、引擎状态、测速摘要；热切换音色时用来等新音色真正生效 */
    @Volatile var engGen = -1
    @Volatile var engState = ""
    @Volatile var benchNow = ""
    /** 本次实时变声的录音路径（shell 状态 recPath=）、断流计数（under=）；统计用，取不到为 ""/-1 */
    @Volatile var recPathNow = ""
    @Volatile var underNow = -1L
    /** 状态栏显示的模式名（AI 变声 / 普通变声 / 虚拟声卡），由界面在启动时设置 */
    @Volatile var modeLabel: String? = null

    /** 把模型文件描述符交给 shell 进程（它读不了 App 私有目录），shell 侧 mmap */
    fun sendLiveModels(ctx: Context, names: List<String>): String? {
        val files = names.mapNotNull { n -> com.taocrypt.micmask.ModelStore.locate(ctx, n)?.let { n to it } }
        if (files.isEmpty()) return tr("没有模型")
        // 没连上注入服务又没有 Shizuku / Root 权限：ensureBound 不会回调，别干等 90 s 再报「传模型超时」
        if (binder?.pingBinder() != true && !shizukuPermitted()) return notReadyMsg() + tr("（性能测试要在 Shizuku 或 ROOT 模式下进行）")
        var err: String? = tr("未连接")
        val done = java.util.concurrent.CountDownLatch(1)
        val ph0 = errSeq
        ensureBound(ctx.applicationContext) { Thread {
            err = runCatching {
                val pfds = files.map { (n, f) -> n to android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY) }
                try {
                    call(InjectorService.TX_LIVE_MODELS, { p ->
                        p.writeInt(pfds.size); pfds.forEach { (n, fd) -> p.writeString(com.taocrypt.micmask.ModelStore.canonicalName(n)); p.writeFileDescriptor(fd.fileDescriptor) }
                    }) { r -> r.readString() }
                } finally { pfds.forEach { runCatching { it.second.close() } } }
            }.getOrElse { it.message ?: tr("调用失败") }
            done.countDown()
        }.start() }
        // 首次要把约 360 MB 模型拷进 shell 目录；注入服务启动失败（报 ERROR）就立刻返回那条原因
        val until = System.nanoTime() + 90_000_000_000L
        while (!done.await(250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            if (errSeq != ph0) return lastErr.ifEmpty { tr("注入服务启动失败") }
            if (System.nanoTime() > until) return tr("传模型超时")
        }
        return err
    }

    /** 性能测试：把模型交给 shell 后重新测速定档，返回摘要；阻塞调用，别在主线程 */
    fun liveBench(ctx: Context, names: List<String>): String {
        sendLiveModels(ctx, names)?.let { return "失败：$it" }
        return (runCatching { call(InjectorService.TX_LIVE_BENCH, { d -> writeTune(d) }) { r -> r.readString() } ?: "" }.getOrElse { "失败：${it.message}" }).also { noteCorrupt(it) }
    }

    /** 外部模式：拉取真麦 PCM（48k mono），没有则返回空数组 */
    fun livePull(max: Int): ShortArray {
        val bytes = runCatching { call(InjectorService.TX_LIVE_PULL, { it.writeInt(max) }) { r -> r.createByteArray() } }
            .getOrNull() ?: return ShortArray(0)
        return ShortArray(bytes.size / 2) { i -> ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort() }
    }

    /** 外部模式：推送处理后的 PCM（48k mono） */
    fun livePush(pcm: ShortArray) {
        val bytes = ByteArray(pcm.size * 2)
        for (i in pcm.indices) { val v = pcm[i].toInt(); bytes[2 * i] = v.toByte(); bytes[2 * i + 1] = (v shr 8).toByte() }
        runCatching { call(InjectorService.TX_LIVE_PUSH, { it.writeByteArray(bytes) }) { } }
    }

    /** 传音发送取点开关（shell 把注入前的 tapBuf 复制一份）；返回 shell 是否支持 */
    fun linkTap(on: Boolean): Boolean = runCatching {
        call(InjectorService.TX_LINK, { it.writeInt(2); it.writeInt(if (on) 1 else 0) }) { r -> r.dataAvail() >= 4 && r.readInt() == InjectorService.LINK_MAGIC }
    }.getOrDefault(false)

    /** 传音接收：按链路自适应改 shell 侧预缓冲（ms）；返回 shell 是否支持 */
    fun linkPrime(ms: Int): Boolean = runCatching {
        call(InjectorService.TX_LINK, { it.writeInt(4); it.writeInt(ms) }) { r -> r.dataAvail() >= 8 && r.readInt() == InjectorService.LINK_MAGIC && r.readInt() == 1 }
    }.getOrDefault(false)

    /** 传音发送取点来源：true = shell 录到的真麦（接收注入时用，防回环），false = 注入前输出；返回 shell 是否支持 */
    fun linkTapMic(on: Boolean): Boolean = runCatching {
        call(InjectorService.TX_LINK, { it.writeInt(5); it.writeInt(if (on) 1 else 0) }) { r -> r.dataAvail() >= 8 && r.readInt() == InjectorService.LINK_MAGIC && r.readInt() == 1 }
    }.getOrDefault(false)

    /** 传音：拉取取点 PCM（48k 单声道）；不支持/未连接返回 null，暂无数据返回空数组 */
    fun linkPull(max: Int): ShortArray? = runCatching {
        call(InjectorService.TX_LINK, { it.writeInt(3); it.writeInt(max) }) { r ->
            if (r.dataAvail() < 4 || r.readInt() != InjectorService.LINK_MAGIC) null
            else { val b = r.createByteArray() ?: ByteArray(0); ShortArray(b.size / 2) { i -> ((b[2 * i].toInt() and 0xff) or (b[2 * i + 1].toInt() shl 8)).toShort() } }
        }
    }.getOrNull()

    /** 变声中换音色：先 [sendLiveModels] 送新合成器，再调这个让 shell 重启推理；返回是否生效 */
    /** 当前引擎代数：直接问一次状态，不等轮询 */
    fun engGenNow(): Int {
        val kv = status().split("|").mapNotNull { p -> p.split("=", limit = 2).takeIf { it.size == 2 } }.associate { it[0] to it[1] }
        kv["eng"]?.let { engState = it }
        kv["bench"]?.let { benchNow = it }
        return kv["gen"]?.toIntOrNull()?.also { engGen = it } ?: -1
    }

    fun reloadLive(): Boolean = liveOn && runCatching { call(InjectorService.TX_LIVE_RELOAD) { r -> r.readInt() == 1 } }.getOrDefault(false)

    fun setLiveSemis(semis: Float) {
        if (!liveOn) return
        runCatching { call(InjectorService.TX_LIVE_SET, { it.writeFloat(semis) }) { } }
    }

    /** (距上次有声输出 ms, 输出缓冲 ms)；未连接返回 null */
    fun outState(): Pair<Int, Int>? = if (!liveOn) null else runCatching {
        call(InjectorService.TX_OUT_STATE) { r -> r.readInt() to r.readInt() }
    }.getOrNull()

    class SysStat(val cpu: Float, val temp: Float, val rssMb: Int, val underruns: Long)
    /** 需要注入服务已连接（实时变声开着或刚停）；失败返回 null */
    fun sysStat(): SysStat? = runCatching {
        call(InjectorService.TX_SYS_STAT) { r -> SysStat(r.readFloat(), r.readFloat(), r.readInt(), r.readLong()) }
    }.getOrNull()

    /** 实时 AI 高级参数（由 MainViewModel 从 prefs 设置） */
    @Volatile var tuneTier = 0
    @Volatile var tuneGate = -50f
    @Volatile var tuneFeat = 3
    @Volatile var tuneSyn = 4
    @Volatile var tunePin = true
    @Volatile var tuneIdx = 0.3f
    /** 声码器 0=自动 1=ORT 整图 2=NEON fp16 */
    @Volatile var tuneVoc = 0
    @Volatile var tuneRms = 0f
    @Volatile var tuneFormant = 0f
    @Volatile var tunePl = false
    @Volatile var tuneDnIn = false
    @Volatile var tuneDnOut = false
    /** 输入麦克风 0=自动（有耳机麦用耳机麦）1=机身麦 2=耳机麦（USB/有线） */
    @Volatile var tuneMic = 0
    /** 声纹门限：开关、阈值、录入的声纹嵌入（null = 未录入，shell 侧不拦截） */
    @Volatile var tuneVpOn = false
    @Volatile var tuneVpThr = com.taocrypt.micmask.SpeakerGate.DEFAULT_THR
    @Volatile var tuneVpEmb: FloatArray? = null
    /** 软件回声消除（WebRTC AEC3）0=关 1=开；默认关 */
    @Volatile var tuneAec = 0
    /** 声纹聚焦（Alkove）0=关 1=开（与声纹门限互斥，App 侧保证只开一个）；声纹 JSON（null = 未注册，按就近人声） */
    @Volatile var tuneFocus = 0
    @Volatile var tuneFocusPrint: String? = null
    /** 通话时自动重新接管（2.1.1-alpha.3 的 cyclePolicy）：默认开 */
    @Volatile var tuneCallRecycle = true
    private fun writeTune(d: android.os.Parcel) { d.writeInt(tuneTier); d.writeFloat(tuneGate); d.writeInt(tuneFeat); d.writeInt(tuneSyn); d.writeInt(if (tunePin) 1 else 0); d.writeFloat(tuneIdx); d.writeInt(tuneVoc); d.writeFloat(tuneRms); d.writeFloat(tuneFormant); d.writeInt(if (tunePl) 1 else 0); d.writeInt(if (tuneDnIn) 1 else 0); d.writeInt(if (tuneDnOut) 1 else 0); d.writeInt(tuneMic)
        // 声纹门限（追加在末尾，旧版 shell 读到 tuneMic 就停，兼容）
        val e = tuneVpEmb
        d.writeInt(if (tuneVpOn) 1 else 0); d.writeFloat(tuneVpThr); d.writeInt(e?.size ?: 0); e?.forEach { d.writeFloat(it) }
        // 软件回声消除（AEC3）：追加在声纹门限之后；旧版 shell 读完声纹段就停，忽略此字段
        d.writeInt(tuneAec)
        // 声纹聚焦（Alkove）：追加在 AEC 之后；旧版 shell 读完 aecMode 就停，忽略此段。JSON 每次都带（不管开关），shell 据此持久化
        d.writeInt(tuneFocus); d.writeString(tuneFocusPrint)
        // 通话时自动重新接管：追加在声纹聚焦之后；旧版 shell 读完聚焦段就停，忽略此字段（按开处理）
        d.writeInt(if (tuneCallRecycle) 1 else 0)
    }
    /** 变声中录入声纹门限的进度 / 结果（TX_VP_ENROLL 应答）；state 见 InjectorService.TX_VP_ENROLL */
    class VpEnroll(val state: Int, val sec: Int, val levelDb: Float, val err: Int, val detail: String,
                   val consistency: Float = 0f, val windows: Int = 0, val emb: FloatArray? = null)
    /** op：1 开始 0 取消 2 查询。注入服务太旧（不认识这个事务）返回 null */
    fun vpEnroll(op: Int, secs: Int = 0): VpEnroll? = runCatching {
        call(InjectorService.TX_VP_ENROLL, { d -> d.writeInt(op); if (op == 1) d.writeInt(secs) }) { r ->
            if (r.dataAvail() < 4 || r.readInt() != InjectorService.VP_ENROLL_MAGIC) null
            else {
                val st = r.readInt(); val sec = r.readInt(); val lv = r.readFloat(); val err = r.readInt(); val det = r.readString().orEmpty()
                if (st == 3) {
                    val c = r.readFloat(); val w = r.readInt(); val n = r.readInt()
                    VpEnroll(st, sec, lv, err, det, c, w, if (n in 1..1024) FloatArray(n) { r.readFloat() } else null)
                } else VpEnroll(st, sec, lv, err, det)
            }
        }
    }.getOrNull()

    fun pushTune() {
        if (!liveOn) return
        runCatching { call(InjectorService.TX_LIVE_TUNE, { d -> writeTune(d) }) { } }
    }

    /** round7 N9：注入进程在跑（传音接收注入 / 发送取点）但没在变声时也把参数推过去（目前用于输入麦克风）；
     *  shell 侧没有引擎时 readTune 只更新字段、不重载 */
    fun pushTuneIfAlive() {
        if (liveOn) return pushTune()
        val b = binder ?: return
        if (!runCatching { b.pingBinder() }.getOrDefault(false)) return
        runCatching { call(InjectorService.TX_LIVE_TUNE, { d -> writeTune(d) }) { } }
    }

    fun setFx(a: FloatArray) {
        if (!liveOn) return
        runCatching { call(InjectorService.TX_LIVE_FX, { d -> d.writeInt(a.size); a.forEach { d.writeFloat(it) } }) { } }
    }

    /** 语音包：把 48k mono s16le 文件交给注入进程混进麦克风通道。返回采样数，失败 -1 */
    fun playSfx(f: File, gain: Float, loop: Boolean): Int = runCatching {
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            call(InjectorService.TX_SFX_PLAY, { d -> d.writeFileDescriptor(pfd.fileDescriptor); d.writeFloat(gain); d.writeInt(if (loop) 1 else 0) }) { it.readInt() }
        }
    }.getOrDefault(-1)

    fun stopSfx() { runCatching { call(InjectorService.TX_SFX_STOP) { } } }

    fun setMonitor(on: Boolean) {
        if (!liveOn) return
        runCatching { call(InjectorService.TX_LIVE_MONITOR, { it.writeInt(if (on) 1 else 0) }) { } }
    }

    /** 返回 [尾巴 ms, 回放时长 ms]（只有 sec=0 有意义）；旧版 shell 服务不回包时读到 0 */
    fun capturePreview(sec: Int): IntArray {
        if (!liveOn) return intArrayOf(0, 0)
        return runCatching { call(InjectorService.TX_LIVE_CAPTURE, { it.writeInt(sec) }) { r ->
            if (r.dataAvail() >= 8) intArrayOf(r.readInt(), r.readInt()) else intArrayOf(0, 0) } }.getOrDefault(intArrayOf(0, 0))
    }

    /**
     * 停止实时变声。[app] 非空 = 用户按的「停止」（主按钮 / 悬浮窗 / 通知）：DISARM 当前注入进程后，
     * 再在后台清掉其他所有注入进程（孤儿）；当前进程 DISARM 失败或没连上时连它一起结束（exitstuck）。
     * 内部切换（改设置后重启变声、传音等）不传 [app]，保留当前进程，避免每次都重载模型。
     */
    fun stopLive(app: Context? = null) {
        liveOn = false; perfLine = ""; perfDetail = ""
        val b = binder
        val ok = b != null && runCatching { call(InjectorService.TX_DISARM) { }; true }.getOrDefault(false)
        setPhase(Phase.IDLE, tr("实时变声已停止，真麦克风已还原"))
        if (app != null && !privMode && !forceNormal) {
            val keep = if (ok) injPid.takeIf { it > 0 } else -1
            if (ok && keep == null) return   // 当前注入进程是旧版（不回报 pid）：分不清哪个是它，不动
            Thread { runCatching { sweepInjectors(app, if (ok) "停止：清理其他注入进程" else if (b == null) "停止：未连接注入服务，结束所有注入进程" else "停止：当前注入服务无响应，全部结束", keep ?: -1) } }.start()
        }
    }

    fun stop() {
        runCatching { call(InjectorService.TX_DISARM) { } }
        setPhase(Phase.IDLE, tr("已还原真麦克风"))
    }

    val active: Boolean get() = phase == Phase.WAITING || phase == Phase.PLAYING || phase == Phase.CONNECTING

    fun ping(): String = runCatching {
        call(InjectorService.TX_PING) { r -> tr("uid={0} 路由权限={1}", r.readInt(), if (r.readInt() == 1) tr("有") else tr("无")) }
    }.getOrElse { tr("未连接") }

    fun status(): String = runCatching { call(InjectorService.TX_STATUS) { it.readString() ?: "" } }
        .getOrElse { tr("未连接") }

    // ------------------------------------------------------------ 内部

    private fun pollUntilIdle() {
        while (true) {
            Thread.sleep(200)
            val s = status()
            val kv = s.split("|").mapNotNull { p -> p.split("=", limit = 2).takeIf { it.size == 2 } }
                .associate { it[0] to it[1] }
            when (kv["phase"]) {
                "PLAYING", "LEAD" -> if (phase != Phase.PLAYING) setPhase(Phase.PLAYING, tr("正在注入…"))
                // 语音已放完，目标还在录：继续垫底噪保持接管，等用户松手；UI 视为播完
                "TAIL" -> if (phase != Phase.TAIL) setPhase(Phase.TAIL, tr("播放完毕，可以松手发送了"))
                "WAITING" -> {}
                else -> {
                    val err = kv["err"].orEmpty()
                    if (err.isNotEmpty()) setPhase(Phase.ERROR, tr("注入中断：{0}", err))
                    else setPhase(Phase.IDLE, if (kv["seenRec"] == "1") tr("已注入（触发={0}），真麦克风已还原", kv["trig"])
                        else tr("等了 60 秒没看到目标录音，已还原（recs={0}）", kv["recs"]))
                    return
                }
            }
        }
    }

    private fun arm(uids: IntArray, timeoutMs: Long, auto: Boolean): String? = call(InjectorService.TX_ARM, {
        it.writeInt(uids.size); uids.forEach { u -> it.writeInt(u) }
        it.writeInt(if (auto) 1 else 0); it.writeLong(timeoutMs)
    }) { r -> r.readString() }

    // ------------------------------------------------------------ 自检

    /**
     * 注入自检：把本 App 自己当目标，注入 1 kHz 测试音，再用 AudioRecord 录 3 秒看录到了什么。
     * 分别测 VOICE_COMMUNICATION（QQ/微信语音常用）和 MIC 两种音源。
     * 结果文字回调到 [done]（主线程）。
     */
    fun selfTest(ctx: Context, done: (String) -> Unit) {
        val app = ctx.applicationContext
        if (app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            done(tr("自检需要录音权限，先在「变声」页录一次音授权")); return
        }
        if (!shizukuPermitted()) { done(notReadyMsg()); return }
        main.postDelayed({ if (binder == null) done(if (rootMode) tr("注入服务 10 秒没连上（Root 自启失败）") else tr("注入服务 10 秒没连上（Shizuku 拉起失败）")) }, 10_000)
        ensureBound(app) {
            Thread {
                val sb = StringBuilder()
                sb.append(tr("服务：")).append(ping()).append('\n')
                for ((name, src) in listOf(
                    "VOICE_COMMUNICATION" to android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    "MIC" to android.media.MediaRecorder.AudioSource.MIC,
                )) {
                    sb.append(name).append("：").append(runCatching { testOnce(app, src) }
                        .getOrElse { tr("出错 {0}", it.message) }).append('\n')
                }
                runCatching { call(InjectorService.TX_DISARM) { } }
                phase = Phase.IDLE
                val r = sb.toString().trim()
                L.i("MicInjector 自检结果：\n$r")
                main.post { done(r) }
            }.start()
        }
    }

    private fun testOnce(app: Context, source: Int): String {
        val sr = 48000
        // 2.5 秒 1 kHz 测试音（-12 dBFS）
        val n = sr * 5 / 2
        val pcm = ByteArray(n * 4)
        for (i in 0 until n) {
            val v = (Math.sin(2 * Math.PI * 1000.0 * i / sr) * 8000).toInt()
            val lo = (v and 0xff).toByte(); val hi = ((v shr 8) and 0xff).toByte()
            pcm[i * 4] = lo; pcm[i * 4 + 1] = hi; pcm[i * 4 + 2] = lo; pcm[i * 4 + 3] = hi
        }
        val f = File(app.cacheDir, "selftest.pcm").apply { writeBytes(pcm) }
        loadPcm(f); f.delete()
        val err = arm(intArrayOf(android.os.Process.myUid()), 8000L, auto = true)
        if (err != null) return tr("ARM 失败：{0}", err)
        Thread.sleep(200)
        val minBuf = android.media.AudioRecord.getMinBufferSize(sr,
            android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
        @Suppress("MissingPermission")
        val rec = android.media.AudioRecord(source, sr, android.media.AudioFormat.CHANNEL_IN_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, sr / 5 * 2))
        if (rec.state != android.media.AudioRecord.STATE_INITIALIZED) {
            call(InjectorService.TX_DISARM) { }; return tr("AudioRecord 初始化失败")
        }
        val buf = ShortArray(sr * 3)
        var got = 0
        rec.startRecording()
        val dev = runCatching { rec.routedDevice?.let { "${it.type}/${it.productName}" } }.getOrNull() ?: "?"
        while (got < buf.size) {
            val r = rec.read(buf, got, minOf(2048, buf.size - got))
            if (r <= 0) break
            got += r
        }
        rec.stop(); rec.release()
        val st = status()
        call(InjectorService.TX_DISARM) { }
        Thread.sleep(300)
        // 跳过前 0.4 秒，算整体能量和 1 kHz 能量占比（Goertzel）
        val from = minOf(got, sr * 2 / 5)
        var e = 0.0
        for (i in from until got) e += buf[i].toDouble() * buf[i]
        val cnt = (got - from).coerceAtLeast(1)
        val rms = Math.sqrt(e / cnt)
        val db = if (rms < 1e-9) -120.0 else 20 * Math.log10(rms / 32768.0)
        val k = 2 * Math.cos(2 * Math.PI * 1000.0 / sr)
        var s1 = 0.0; var s2 = 0.0
        for (i in from until got) { val s0 = buf[i] + k * s1 - s2; s2 = s1; s1 = s0 }
        val pTone = (s1 * s1 + s2 * s2 - k * s1 * s2) * 2 / cnt / cnt
        val ratio = if (e <= 0) 0.0 else (pTone / (e / cnt)).coerceIn(0.0, 1.0)
        val verdict = when {
            db < -70 -> tr("录到静音 → 麦克风被接管了，但注入的声音没进来")
            ratio > 0.4 -> tr("✅ 录到了测试音，注入可用")
            else -> tr("❌ 录到的是真实环境声 → 没被接管")
        }
        return tr("{0}（%.0f dBFS，测试音占比 %.0f%%，设备 {1}，{2}）", verdict, dev, st).format(db, ratio * 100)
    }

    private fun loadPcm(f: File): Int {
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            return call(InjectorService.TX_LOAD, { it.writeFileDescriptor(pfd.fileDescriptor) }) { it.readInt() }
        }
    }

    private fun <T> call(code: Int, reader: (Parcel) -> T): T = call(code, {}, reader)

    private fun <T> call(code: Int, writer: (Parcel) -> Unit, reader: (Parcel) -> T): T {
        val b = binder ?: throw IllegalStateException(tr("注入服务未连接"))
        val d = Parcel.obtain(); val r = Parcel.obtain()
        try {
            writer(d)
            b.transact(code, d, r, 0)
            r.readException()
            return reader(r)
        } finally { d.recycle(); r.recycle() }
    }

    /** WAV → 48k 立体声 PCM16LE 裸数据（写到 cache） */
    private fun toPcm48kStereo(ctx: Context, wav: File): File {
        val d = Wav.read(wav)
        val mono = if (d.sampleRate == 48000) d.samples else Resampler.convert(d.samples, d.sampleRate, 48000)
        val out = ByteArray(mono.size * 4)
        var o = 0
        for (x in mono) {
            val s = (x.coerceIn(-1f, 1f) * 32767f).roundToInt()
            val lo = (s and 0xff).toByte(); val hi = ((s shr 8) and 0xff).toByte()
            out[o++] = lo; out[o++] = hi; out[o++] = lo; out[o++] = hi
        }
        val f = File(ctx.cacheDir, "inject_${System.currentTimeMillis()}.pcm")
        f.writeBytes(out)
        return f
    }

    // ------------------------------------------------------------ shell 日志搬运

    @Volatile private var shellSeq = 0L
    @Volatile private var logPump: Thread? = null

    /** 每秒把注入服务（shell 进程）里的日志搬进 App 日志文件 */
    private fun startShellLogPump() {
        if (logPump?.isAlive == true) return
        logPump = Thread({
            while (binder != null) {
                pullShellLogs()
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }, "shell-log").apply { isDaemon = true; start() }
    }

    fun pullShellLogs() {
        runCatching {
            call(InjectorService.TX_LOG_DUMP, { it.writeLong(shellSeq) }) { r ->
                val next = r.readLong(); val lines = r.createStringArray() ?: emptyArray()
                shellSeq = next
                for (l in lines) L.shell(l)
            }
        }
    }

    /** 每次进入 ERROR 加一（sendLiveModels 等阻塞调用据此提前返回） */
    @Volatile private var errSeq = 0
    @Volatile private var lastErr = ""
    private fun setPhase(p: Phase, msg: String) {
        if (p == Phase.ERROR) { lastErr = msg; errSeq++ }
        phase = p
        lastMessage = msg
        L.i("MicInjector [$p] $msg")
        main.post { onPhase?.invoke(p, msg) }
    }
}
