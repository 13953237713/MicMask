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
 * 传音性能悬浮窗（第 6 轮）：屏幕顶部正中（横屏也贴顶，刘海区可用）一个半透明圆角小胶囊，显示
 * 端到端延迟（圆点颜色分级：&lt;150 ms 绿、&lt;300 黄、更高红）· 抖动 / 缓冲 · 丢包 · 码率 · 对方推理耗时 · 本机 CPU · 加密 / 耳返。
 *  - 与变声悬浮窗（LiveFloatService）完全独立；只在「性能悬浮窗」开着且传音在收发时显示；
 *  - 窗口只有胶囊那么大（WRAP_CONTENT + FLAG_NOT_TOUCH_MODAL），屏幕其余地方的触摸照常给下面的应用；
 *    胶囊自身可左右拖动（位置记住），单击切换精简 / 详细。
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

    /** 按开关 + 收发状态 + 权限显示或移除（任意线程调用） */
    fun sync(ctx: Context) {
        val c = ctx.applicationContext
        main.post {
            val st = LinkHub.state.value
            val want = st.overlay && (st.txOn || st.rxOn) && Settings.canDrawOverlays(c)
            if (want && view == null) show(c) else if (!want && view != null) hide()
        }
    }

    private fun dp(v: Int) = (v * (app?.resources?.displayMetrics?.density ?: 3f) + 0.5f).toInt()

    @SuppressLint("ClickableViewAccessibility")
    private fun show(c: Context) {
        app = c
        val wm = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        compact = Prefs.main(c).getBoolean("link_overlay_compact", false)
        val tv = TextView(c).apply {
            setTextColor(Color.WHITE); textSize = 11.5f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1; includeFontPadding = false; letterSpacing = 0.01f
        }
        val v = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xB3141418.toInt()); setStroke(dp(1), 0x33FFFFFF) }
            setPadding(dp(10), dp(4), dp(10), dp(5))
            addView(tv)
            alpha = 0.92f
        }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = Prefs.main(c).getInt("link_overlay_x", -1).let { if (it < 0) (c.resources.displayMetrics.widthPixels - dp(220)) / 2 else it }
            y = dp(2)
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            title = "MicMask link overlay"
        }
        // 只左右拖动；移动不到 8 dp 算单击（切换精简 / 详细）
        var downX = 0f; var startX = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; startX = p.x; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt()
                    if (kotlin.math.abs(dx) > dp(8)) moved = true
                    if (moved) { p.x = (startX + dx).coerceIn(0, maxOf(0, c.resources.displayMetrics.widthPixels - v.width)); runCatching { wm.updateViewLayout(v, p) } }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) Prefs.main(c).edit().putInt("link_overlay_x", p.x).apply()
                    else { compact = !compact; Prefs.main(c).edit().putBoolean("link_overlay_compact", compact).apply(); refresh() }
                    true
                }
                else -> false
            }
        }
        runCatching { wm.addView(v, p) }.onFailure { L.w("传音：性能悬浮窗显示失败：${it.message}"); return }
        view = v; text = tv; lp = p
        L.i("传音：性能悬浮窗已显示")
        main.post(tick)
    }

    private fun hide() {
        val v = view ?: return
        view = null; text = null
        runCatching { (app?.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) }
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
        val a = b.length; b.append("● "); b.setSpan(ForegroundColorSpan(levelColor(e2e)), a, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        b.append(if (e2e >= 0) "$e2e ms" else "— ms")
        if (!compact) {
            val crypto = listOf(st.txCrypto, st.rxCrypto).firstOrNull { it.isNotEmpty() }
            dim("  ·  "); b.append(tr("抖 {0}", "%.0f".format(st.jitterMs))); dim(" / "); b.append(tr("缓 {0}", st.rxBufMs))
            val loss = if (st.txPeerLoss >= 0f) "%.1f%%".format(st.txPeerLoss * 100) else if (st.rxPackets > 0) "%.1f%%".format(st.rxLost * 100.0 / (st.rxPackets + st.rxLost)) else "—"
            dim("  ·  "); b.append(tr("丢 {0}", loss))
            if (st.txKbps > 0) { dim("  ·  "); b.append("${st.txKbps}k") }
            val node = Regex("(\\d+) ms").find(st.vcPeer.ifEmpty { st.vcNodeLine })?.groupValues?.get(1)
            if (node != null) { dim("  ·  "); b.append(tr("推理 {0}", node)) }
            val (cpu, _, _) = LinkHub.sysLoad()
            dim("  ·  "); b.append("CPU $cpu%")
            if (LinkMonitor.src != LinkMonitor.SRC_NONE) { dim("  ·  "); b.append(tr("耳返 {0}", if (LinkMonitor.latencyMs >= 0) "${LinkMonitor.latencyMs}" else "—")) }
            if (crypto != null && crypto != tr("已加密")) { dim("  ·  "); val c0 = b.length; b.append(tr("未加密")); b.setSpan(ForegroundColorSpan(0xFFFBBF24.toInt()), c0, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        tv.text = b
    }
}
