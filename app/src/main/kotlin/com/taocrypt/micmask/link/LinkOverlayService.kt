package com.taocrypt.micmask.link

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.taocrypt.micmask.L
import com.taocrypt.micmask.Prefs
import com.taocrypt.micmask.tr

/**
 * 传音性能悬浮窗（第 6 轮，round7 重做交互与样式）：屏幕顶部正中一个半透明单行小胶囊，显示
 * 端到端延迟（圆点颜色分级：&lt;150 ms 绿、&lt;300 黄、更高红）· 抖动 / 缓冲 · 丢包 · 码率 · 对方推理耗时 · 本机 CPU · 加密 / 耳返。
 *  - 与变声悬浮窗（LiveFloatService）完全独立；只在「性能悬浮窗」开着且传音在收发时显示；
 *  - 窗口只有胶囊那么大（WRAP_CONTENT + FLAG_NOT_TOUCH_MODAL），屏幕其余地方的触摸照常给下面的应用；
 *  - round7：默认水平居中、紧贴状态栏 / 刘海安全区下沿（不再压在状态栏上——压在上面时触摸被状态栏吃掉，
 *    这是 alpha.18「长按拖不动、单击不切换」的原因，推断）；长按后拖动（拖动不算单击），松手按屏幕比例记住位置；
 *    单击切换完整 / 精简（精简只显示延迟）；旋转屏幕后：没拖过就重新居中贴顶，拖过就按比例换算。
 * 不是 Service：用 Application Context 加 TYPE_APPLICATION_OVERLAY 窗口即可（有「显示在其他应用上层」权限时），由 [LinkHub] 收发启停时调 [sync]。
 */
@SuppressLint("StaticFieldLeak")
object LinkOverlayService {
    private val main = Handler(Looper.getMainLooper())
    private var view: LinearLayout? = null
    private var text: TextView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var app: Context? = null
    private var compact = false
    private val tick = object : Runnable { override fun run() { refresh(); if (view != null) main.postDelayed(this, 500) } }
    /** 旋转 / 分辨率变化时重新摆放 */
    private var cfgCb: android.content.ComponentCallbacks? = null
    private var lastW = 0; private var lastH = 0

    /** 按开关 + 收发状态 + 权限显示或移除（任意线程调用） */
    fun sync(ctx: Context) {
        val c = ctx.applicationContext
        main.post {
            val st = LinkHub.state.value
            // round8：权限判断改用 OverlayPerm（canDrawOverlays + appops + addView 试探，HyperOS 上 canDrawOverlays 可能是旧值），每次检查写日志
            val want = st.overlay && (st.txOn || st.rxOn) && (view != null || OverlayPerm.granted(c, "性能悬浮窗显示"))
            if (want && view == null) show(c) else if (!want && view != null) hide()
        }
    }

    private fun dp(v: Int) = (v * (app?.resources?.displayMetrics?.density ?: 3f) + 0.5f).toInt()

    /** 当前屏幕宽高（含系统栏，窗口用 FLAG_LAYOUT_IN_SCREEN 按整屏坐标摆） */
    private fun screen(wm: WindowManager, c: Context): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.let { it.width() to it.height() }
        else c.resources.displayMetrics.let { it.widthPixels to it.heightPixels }

    /** 顶部安全区下沿（状态栏与刘海取大者）；读不到时用 status_bar_height */
    @SuppressLint("DiscouragedApi")
    private fun safeTop(wm: WindowManager, c: Context): Int {
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            val ins = wm.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.displayCutout())
            return ins.top
        }
        val id = c.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) c.resources.getDimensionPixelSize(id) else dp(24)
    }

    /** 按记住的位置（或默认居中贴顶）摆放；gravity = TOP|CENTER_HORIZONTAL，x 是相对屏幕中线的偏移 */
    private fun place(wm: WindowManager, c: Context, v: View, p: WindowManager.LayoutParams) {
        val (w, h) = screen(wm, c); lastW = w; lastH = h
        val top = safeTop(wm, c)
        val sp = Prefs.main(c)
        if (!sp.getBoolean("link_overlay_moved", false)) { p.x = 0; p.y = top }
        else {
            val vw = maxOf(v.width, dp(40)); val vh = maxOf(v.height, dp(16))
            val cx = (sp.getFloat("link_overlay_rx", 0.5f) * w).toInt()
            val ty = (sp.getFloat("link_overlay_ry", 0f) * h).toInt()
            p.x = (cx - w / 2).coerceIn(-(w - vw) / 2, (w - vw) / 2)
            p.y = ty.coerceIn(top, maxOf(top, h - vh))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun show(c: Context) {
        app = c
        val wm = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        compact = Prefs.main(c).getBoolean("link_overlay_compact", false)
        val tv = TextView(c).apply {
            setTextColor(Color.WHITE); textSize = 10f
            // 细字重（300）；Android 9 以下用 sans-serif-light
            typeface = if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, 300, false) else Typeface.create("sans-serif-light", Typeface.NORMAL)
            maxLines = 1; isSingleLine = true; includeFontPadding = false; letterSpacing = 0f
        }
        val v = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(9).toFloat(); setColor(0x66101014) }
            setPadding(dp(7), dp(1), dp(7), dp(2))
            addView(tv)
        }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            title = "MicMask link overlay"
        }
        place(wm, c, v, p)
        // 长按（系统长按时长）进入拖动，拖动松手不算单击；没到长按、移动不超过 touchSlop 松手 = 单击（切换完整 / 精简）
        val slop = android.view.ViewConfiguration.get(c).scaledTouchSlop
        val longMs = android.view.ViewConfiguration.getLongPressTimeout().toLong()
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var dragging = false; var cancelled = false
        val arm = Runnable { if (!cancelled) { dragging = true; v.alpha = 0.7f; runCatching { v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) } } }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y; dragging = false; cancelled = false
                    main.postDelayed(arm, longMs); true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging) { if (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) { cancelled = true; main.removeCallbacks(arm) } }
                    else {
                        val (w, h) = screen(wm, c); val top = safeTop(wm, c)
                        p.x = (startX + dx.toInt()).coerceIn(-(w - v.width) / 2, (w - v.width) / 2)
                        p.y = (startY + dy.toInt()).coerceIn(top, maxOf(top, h - v.height))
                        runCatching { wm.updateViewLayout(v, p) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(arm)
                    if (dragging) {
                        v.alpha = 1f
                        val (w, h) = screen(wm, c)
                        Prefs.main(c).edit().putBoolean("link_overlay_moved", true)
                            .putFloat("link_overlay_rx", (p.x + w / 2f) / w).putFloat("link_overlay_ry", p.y.toFloat() / h).apply()
                    } else if (!cancelled && e.actionMasked == MotionEvent.ACTION_UP) {
                        compact = !compact; Prefs.main(c).edit().putBoolean("link_overlay_compact", compact).apply(); refresh()
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
        runCatching { wm.addView(v, p) }.onFailure { L.w("传音：性能悬浮窗显示失败（addView ${it.javaClass.simpleName}：${it.message}；canDrawOverlays=${Settings.canDrawOverlays(c)} appops=${OverlayPerm.appOps(c)}）"); return }
        L.i("传音：性能悬浮窗已显示（addView 成功）")
        view = v; text = tv; lp = p
        // 宽度随内容（完整 / 精简）变化：拖过的按比例重新夹在屏内；没拖过的 gravity 居中自动保持
        v.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or2, _ ->
            if (r - l != or2 - ol && Prefs.main(c).getBoolean("link_overlay_moved", false)) main.post { if (view === v) { place(wm, c, v, p); runCatching { wm.updateViewLayout(v, p) } } }
        }
        cfgCb = object : android.content.ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
                // 旋转后窗口指标稍后才更新，延后一点再摆
                main.postDelayed({
                    val vv = view ?: return@postDelayed; val pp = lp ?: return@postDelayed
                    val (w, h) = screen(wm, c)
                    if (w != lastW || h != lastH) { place(wm, c, vv, pp); runCatching { wm.updateViewLayout(vv, pp) } }
                }, 150)
            }
            @Deprecated("Deprecated in Java") override fun onLowMemory() {}
        }.also { c.registerComponentCallbacks(it) }
        L.i("传音：性能悬浮窗已显示")
        main.post(tick)
    }

    private fun hide() {
        val v = view ?: return
        view = null; text = null
        runCatching { (app?.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) }
        cfgCb?.let { cb -> runCatching { app?.unregisterComponentCallbacks(cb) } }; cfgCb = null
        main.removeCallbacks(tick)
        L.i("传音：性能悬浮窗已关闭")
    }

    private fun levelColor(ms: Int): Int = when { ms < 0 -> 0xFF9E9E9E.toInt(); ms < 150 -> 0xFF4ADE80.toInt(); ms < 300 -> 0xFFFBBF24.toInt(); else -> 0xFFF87171.toInt() }

    private fun refresh() {
        val tv = text ?: return
        val st = LinkHub.state.value
        val b = SpannableStringBuilder()
        fun dim(s: String) { val a = b.length; b.append(s); b.setSpan(ForegroundColorSpan(0xB3FFFFFF.toInt()), a, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        val e2e = st.e2eMs
        val a = b.length; b.append("●"); b.setSpan(ForegroundColorSpan(levelColor(e2e)), a, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        b.append(if (e2e >= 0) " $e2e ms" else " — ms")
        if (!compact) {
            val crypto = listOf(st.txCrypto, st.rxCrypto).firstOrNull { it.isNotEmpty() }
            dim(" · "); b.append(tr("抖 {0}", "%.0f".format(st.jitterMs))); dim(" / "); b.append(tr("缓 {0}", st.rxBufMs))
            val loss = if (st.txPeerLoss >= 0f) "%.1f%%".format(st.txPeerLoss * 100) else if (st.rxPackets > 0) "%.1f%%".format(st.rxLost * 100.0 / (st.rxPackets + st.rxLost)) else "—"
            dim(" · "); b.append(tr("丢 {0}", loss))
            if (st.txKbps > 0) { dim(" · "); b.append("${st.txKbps}k") }
            val node = Regex("(\\d+) ms").find(st.vcPeer.ifEmpty { st.vcNodeLine })?.groupValues?.get(1)
            if (node != null) { dim(" · "); b.append(tr("推理 {0}", node)) }
            val (cpu, _, _) = LinkHub.sysLoad()
            dim(" · "); b.append("CPU $cpu%")
            if (LinkMonitor.src != LinkMonitor.SRC_NONE) { dim(" · "); b.append(tr("耳返 {0}", if (LinkMonitor.latencyMs >= 0) "${LinkMonitor.latencyMs}" else "—")) }
            if (crypto != null && crypto != tr("已加密")) { dim(" · "); val c0 = b.length; b.append(tr("未加密")); b.setSpan(ForegroundColorSpan(0xFFFBBF24.toInt()), c0, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        tv.text = b
    }
}
