package com.taocrypt.micmask.link

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.system.Os
import android.system.OsConstants
import com.taocrypt.micmask.CrashGuard
import com.taocrypt.micmask.ts.TsException
import com.taocrypt.micmask.ts.TsNode
import com.taocrypt.micmask.ts.TsPlugin
import com.taocrypt.micmask.ts.TsStatus
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Tailscale 插件宿主（2.1.1-alpha.17）：插件 .so（Go 运行时 + tsnet）只在独立进程 :ts 里 System.load。
 * 插件在加载 / 运行中崩溃（原生信号、Go panic 以 exit(2) 退出）只会结束 :ts 进程，App 主进程不受影响：
 * 主进程经 [RemoteTsNode] 收到 binderDied，自动停用并提示。
 *
 * 插件对外只有「127.0.0.1 端口」（expose 把 tailnet 端口转到本机端口、dial 开本机代理端口），同 uid 跨进程照样能连，
 * 所以传音协议那边（TsLinkAdapter / MmLinkNet）不用改。
 *
 * :ts 进程把 stderr（fd 2）重定向到 files/logs/tailscale-stderr.log：Go 的 panic / fatal error 只写 stderr，
 * 以前在 Android 上直接丢了（这就是 alpha.16 闪退拿不到任何日志的原因之一）。
 */
class TsService : Service() {
    companion object {
        const val DESC = "com.taocrypt.micmask.ts.host"
        const val LOAD = 1; const val START = 2; const val STATUS = 3; const val EXPOSE = 4; const val UNEXPOSE = 5
        const val DIAL = 6; const val UNDIAL = 7; const val STOP = 8; const val LOGOUT = 9; const val IFACES = 10
        const val LOGFILE = 11; const val KILL = 12
    }

    @Volatile private var node: TsNode? = null

    override fun onCreate() {
        super.onCreate()
        runCatching {
            val f = File(filesDir, "logs/tailscale-stderr.log").apply { parentFile?.mkdirs() }
            if (f.length() > (2L shl 20)) f.delete()
            f.appendText("\n===== :ts 进程启动 pid=${android.os.Process.myPid()} ${java.util.Date()} =====\n")
            val fd = Os.open(f.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_APPEND, 384 /* 0600 */)
            Os.dup2(fd, 2)
            Os.close(fd)
        }
        prepareGoEnv()
    }

    /**
     * 第 6 轮（alpha.17 实测：每次 start 都 panic「no safe place found to store log state」，logpolicy.LogsDir）：
     * Android 上没有 HOME / XDG 目录、工作目录是 /，tailscale 找不到放日志状态的地方。
     *  1. 设环境变量 TS_LOGS_DIR / HOME / XDG_CACHE_HOME / XDG_CONFIG_HOME / TMPDIR（目录先建好）。注意：Go c-shared 在 Android 上
     *     运行时只拿到一个空的 envp（rt0_android_lib），这些变量对 0.1.0 插件的 os.Getenv 不可见；插件侧补丁会在 doStart 里自己补，
     *     这里先设好给以后的插件 / 子进程用；
     *  2. 真正让 0.1.0 不再 panic 的是 chdir：LogsDir 在拿不到 TS_LOGS_DIR、UserCacheDir 时用「当前目录（不是 /）」。
     *     加载插件前用 App 自带的原生库（libmicmask_vocoder，只依赖 liblog）把 :ts 进程的工作目录改到 files/plugins/tailscale/logs。
     */
    private fun prepareGoEnv() {
        val err = File(filesDir, "logs/tailscale-stderr.log")
        fun note(m: String) = runCatching { err.appendText("[MicMask] $m\n") }
        runCatching {
            val base = File(filesDir, "plugins/tailscale").apply { mkdirs() }
            val logs = File(base, "logs").apply { mkdirs() }
            val cache = File(cacheDir, "tailscale").apply { mkdirs() }
            val conf = File(base, "config").apply { mkdirs() }
            val tmp = File(cacheDir, "tailscale/tmp").apply { mkdirs() }
            Os.setenv("TS_LOGS_DIR", logs.path, true); Os.setenv("HOME", base.path, true)
            Os.setenv("XDG_CACHE_HOME", cache.path, true); Os.setenv("XDG_CONFIG_HOME", conf.path, true); Os.setenv("TMPDIR", tmp.path, true)
            System.loadLibrary("micmask_vocoder")
            val r = TsProc.chdir(logs.path)
            note(if (r == 0) "工作目录 → ${TsProc.getcwd()}（logpolicy 回退用）；已设 TS_LOGS_DIR=${logs.path} HOME=${base.path}" else "chdir 失败 errno=${-r}")
        }.onFailure { note("准备插件环境失败：${it.javaClass.simpleName}: ${it.message}") }
    }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code < LOAD || code > KILL) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(DESC)
            try {
                val out: String? = handle(code, data)
                reply?.writeInt(0); reply?.writeString(out)
            } catch (t: Throwable) {
                reply?.writeInt(1); reply?.writeString(t.message ?: t.javaClass.simpleName)
            }
            return true
        }
    }

    private fun n(): TsNode = node ?: throw IllegalStateException("plugin not loaded")

    private fun handle(code: Int, d: Parcel): String? = when (code) {
        LOAD -> {
            val inst = TsPlugin.Installed(d.readString()!!, d.readString()!!, d.readString()!!, File(d.readString()!!))
            // 标记：进程死在 System.load / 运行时初始化里，主进程下次就知道（见 CrashGuard.diedIn）
            CrashGuard.enter(this, CrashGuard.COMP_TAILSCALE, "load ${inst.version} ${inst.file.name}")
            val b = TsPlugin.load(inst)
            val v = runCatching { b.pluginVersion }.getOrDefault("?")
            CrashGuard.leave(this, CrashGuard.COMP_TAILSCALE)
            node = b; v
        }
        START -> {
            val dir = d.readString()!!; val host = d.readString()!!; val key = d.readString(); val ctl = d.readString()
            val eph = d.readInt() == 1; val wait = d.readInt()
            CrashGuard.enter(this, CrashGuard.COMP_TAILSCALE, "start")
            val url = n().start(dir, host, key, ctl, eph, wait)
            CrashGuard.leave(this, CrashGuard.COMP_TAILSCALE)
            url
        }
        STATUS -> { n(); String(com.taocrypt.micmask.ts.TsNative.statusJson(d.readInt() == 1), Charsets.UTF_8) }
        EXPOSE -> { val p = d.readInt(); val udp = d.readInt() == 1; val lp = d.readInt(); n().expose(p, udp, lp); null }
        UNEXPOSE -> { val p = d.readInt(); n().unexpose(p, d.readInt() == 1); null }
        DIAL -> { val h = d.readString()!!; val p = d.readInt(); n().dial(h, p, d.readInt() == 1).toString() }
        UNDIAL -> { val p = d.readInt(); n().undial(p, d.readInt() == 1); null }
        STOP -> { n().stop(); null }
        LOGOUT -> { n().logout(d.readInt() == 1); null }
        IFACES -> { n().setInterfaces(d.readString()!!); null }
        LOGFILE -> { n().setLogFile(d.readString()); null }
        KILL -> { Thread { Thread.sleep(150); android.os.Process.killProcess(android.os.Process.myPid()) }.start(); null }
        else -> null
    }

    override fun onBind(intent: Intent?): IBinder = binder
}

/** :ts 进程的小工具（JNI 在 libmicmask_vocoder 的 proc/jni_proc.cpp） */
object TsProc {
    /** 0 = 成功，否则 −errno */
    @JvmStatic external fun chdir(path: String): Int
    @JvmStatic external fun getcwd(): String?

    /**
     * 读 tailscale-stderr.log 里最后一次 :ts 进程启动之后的崩溃原因（Go 的 `panic: …` / `fatal error: …` 行，带上第一处 tailscale 源码位置）。
     * 没有返回 null。主进程在插件进程意外退出时显示具体原因。
     */
    fun lastPanic(filesDir: File): String? = runCatching {
        val f = File(filesDir, "logs/tailscale-stderr.log")
        if (!f.exists()) return null
        val text = f.readText().let { it.substring(maxOf(0, it.length - 64 * 1024)) }
        val seg = text.substringAfterLast("===== :ts 进程启动")
        val lines = seg.lines()
        val i = lines.indexOfLast { it.startsWith("panic: ") || it.startsWith("fatal error: ") }
        if (i < 0) return null
        val msg = lines[i].trim()
        val at = lines.drop(i + 1).firstOrNull { it.trim().startsWith("tailscale.com") && it.contains(".go:") }?.trim()?.substringBefore(" +")?.substringAfterLast('/')
        if (at != null) "$msg（$at）" else msg
    }.getOrNull()
}

/**
 * 主进程里的 [TsNode]：所有调用经 Binder 转到 :ts 进程（阻塞调用，和原来一样不要在主线程用）。
 * :ts 进程死掉后调用抛 [TsException]，并回调 [onDied]（只回调一次）。
 */
class RemoteTsNode private constructor(private val ctx: Context, private val conn: ServiceConnection, private val b: IBinder, private val onDied: () -> Unit) : TsNode {
    @Volatile var dead = false; private set
    @Volatile private var ver = "?"

    companion object {
        /** 绑定（必要时拉起）:ts 进程；10 秒连不上抛异常 */
        fun connect(ctx: Context, onDied: () -> Unit): RemoteTsNode {
            val app = ctx.applicationContext
            val latch = CountDownLatch(1)
            var got: IBinder? = null
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) { got = service; latch.countDown() }
                override fun onServiceDisconnected(name: ComponentName?) {}
            }
            if (!app.bindService(Intent(app, TsService::class.java), conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT))
                throw TsException("cannot bind plugin host process")
            if (!latch.await(10, TimeUnit.SECONDS) || got == null) { runCatching { app.unbindService(conn) }; throw TsException("plugin host process did not start") }
            var r: RemoteTsNode? = null
            r = RemoteTsNode(app, conn, got!!, onDied)
            runCatching { got!!.linkToDeath({ r?.died() }, 0) }.onFailure { r.died() }
            return r
        }
    }

    private fun died() {
        if (dead) return
        dead = true
        runCatching { ctx.unbindService(conn) }
        onDied()
    }

    private fun call(code: Int, w: (Parcel) -> Unit = {}): String? {
        if (dead) throw TsException("插件进程已退出")
        val d = Parcel.obtain(); val r = Parcel.obtain()
        try {
            d.writeInterfaceToken(TsService.DESC); w(d)
            try { b.transact(code, d, r, 0) } catch (e: android.os.RemoteException) { died(); throw TsException("插件进程已退出（可能崩溃）") }
            val st = r.readInt(); val s = r.readString()
            if (st != 0) throw TsException(s ?: "error")
            return s
        } finally { d.recycle(); r.recycle() }
    }

    fun load(inst: TsPlugin.Installed): String {
        ver = call(TsService.LOAD) { it.writeString(inst.version); it.writeString(inst.platform); it.writeString(inst.sha256); it.writeString(inst.file.absolutePath) } ?: "?"
        return ver
    }

    /** 让 :ts 进程退出（登出删插件后用；下次打开开关会重新拉起并加载新文件） */
    fun kill() { runCatching { call(TsService.KILL) }; dead = true; runCatching { ctx.unbindService(conn) } }

    override val pluginVersion: String get() = ver
    override fun start(stateDir: String, hostname: String, authKey: String?, controlUrl: String?, ephemeral: Boolean, waitMs: Int): String? =
        call(TsService.START) { it.writeString(stateDir); it.writeString(hostname); it.writeString(authKey); it.writeString(controlUrl); it.writeInt(if (ephemeral) 1 else 0); it.writeInt(waitMs) }
    override fun status(withPeers: Boolean): TsStatus = TsStatus.parse(call(TsService.STATUS) { it.writeInt(if (withPeers) 1 else 0) } ?: "{}")
    override fun expose(port: Int, udp: Boolean, localPort: Int) { call(TsService.EXPOSE) { it.writeInt(port); it.writeInt(if (udp) 1 else 0); it.writeInt(localPort) } }
    override fun unexpose(port: Int, udp: Boolean) { call(TsService.UNEXPOSE) { it.writeInt(port); it.writeInt(if (udp) 1 else 0) } }
    override fun dial(host: String, port: Int, udp: Boolean): Int = call(TsService.DIAL) { it.writeString(host); it.writeInt(port); it.writeInt(if (udp) 1 else 0) }!!.toInt()
    override fun undial(localPort: Int, udp: Boolean) { call(TsService.UNDIAL) { it.writeInt(localPort); it.writeInt(if (udp) 1 else 0) } }
    override fun stop() { call(TsService.STOP) }
    override fun logout(wipe: Boolean) { call(TsService.LOGOUT) { it.writeInt(if (wipe) 1 else 0) } }
    override fun setInterfaces(json: String) { call(TsService.IFACES) { it.writeString(json) } }
    override fun setLogFile(path: String?) { call(TsService.LOGFILE) { it.writeString(path) } }
}
