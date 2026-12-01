package com.taocrypt.micmask.link

import android.app.AppOpsManager
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import com.taocrypt.micmask.L

/**
 * round8（alpha.20）：「显示在其他应用上层」权限判断。
 * 用户反馈（Xiaomi 25102RKBEC，HyperOS / Android 17，alpha.19）：系统里已经允许了，打开性能悬浮窗仍提示要权限，日志里没有任何悬浮窗记录。
 * 推断：小米 / HyperOS 上 Settings.canDrawOverlays 可能返回旧值（从设置页返回后没刷新），或者 appops 是 MODE_ALLOWED 而 canDrawOverlays 仍为 false。
 * 现在三路判断，任一通过就算有权限，每次检查都写日志：
 *  1. Settings.canDrawOverlays；
 *  2. AppOpsManager OPSTR_SYSTEM_ALERT_WINDOW（unsafeCheckOpNoThrow / checkOpNoThrow）= MODE_ALLOWED；
 *  3. 前两路都不通过且在主线程：直接 addView 一个 1×1 透明 TYPE_APPLICATION_OVERLAY 窗口，成功（随即移除）即视为有权限。
 */
object OverlayPerm {
    @Volatile private var lastLine = ""
    @Volatile private var lastNs = 0L

    /** appops 结果：0 允许 / 1 忽略 / 2 拒绝 / 3 默认（跟随 canDrawOverlays）/ -1 读不到 */
    fun appOps(ctx: Context): Int = runCatching {
        val ao = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        if (Build.VERSION.SDK_INT >= 29) ao.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, Process.myUid(), ctx.packageName)
        else ao.checkOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, Process.myUid(), ctx.packageName)
    }.getOrDefault(-1)

    /** 直接加一个 1×1 透明悬浮窗再移除：成功 = 系统实际放行（只能在主线程调用） */
    fun probe(ctx: Context): Pair<Boolean, String> {
        if (Looper.myLooper() != Looper.getMainLooper()) return false to "不在主线程，未试"
        val c = ctx.applicationContext
        val wm = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = View(c)
        val p = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT).apply { alpha = 0f; title = "MicMask overlay probe" }
        return try {
            wm.addView(v, p)
            runCatching { wm.removeViewImmediate(v) }
            true to "成功"
        } catch (t: Throwable) {
            false to "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    /**
     * 是否能显示悬浮窗。[why] 写进日志（哪里在查）。[tryAdd]=false 时不做 addView 试探（只读状态，如定时同步）
     */
    fun granted(ctx: Context, why: String, tryAdd: Boolean = true): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val cd = runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)
        val ops = appOps(ctx)
        var add = "未试"
        val ok = when {
            cd -> true
            ops == AppOpsManager.MODE_ALLOWED -> true
            tryAdd -> probe(ctx).also { add = it.second }.first
            else -> false
        }
        val line = "悬浮窗权限检查[$why]：canDrawOverlays=$cd appops=${opsName(ops)} addView=$add → ${if (ok) "有权限" else "没有权限"} (${Build.MANUFACTURER}/${Build.MODEL} sdk=${Build.VERSION.SDK_INT})"
        val now = System.nanoTime()
        // 同一结果 10 s 内只记一次（悬浮窗同步会频繁调用）
        if (line != lastLine || now - lastNs > 10_000_000_000L) { lastLine = line; lastNs = now; if (ok) L.i(line) else L.w(line) }
        return ok
    }

    private fun opsName(m: Int) = when (m) { 0 -> "0 允许"; 1 -> "1 忽略"; 2 -> "2 拒绝"; 3 -> "3 默认"; 4 -> "4 仅前台"; -1 -> "读不到"; else -> "$m" }
}
