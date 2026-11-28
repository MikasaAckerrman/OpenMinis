package com.openminis.app.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * [T-overlay-v3-stage2] The sessions panel (tender stage 2): opens above
 * the capsule when the capsule is tapped, closes on a second tap or when
 * the last session finishes. Rows show status square (live = accent with
 * glow + pulse), session title, per-session timer / traffic / CPU, a
 * 4-bar equalizer load meter and an "open" affordance; tapping a row
 * deep-links into that session.
 */
class SessionOverlayPanelView(
    context: Context,
    private val onRowTap: (SessionOverlayEntry) -> Unit,
) : View(context) {

    companion object {
        const val WIDTH_DP = 286f
        const val ROW_HEIGHT_DP = 46f
        private const val HEAD_PADDING_H_DP = 14f
        private const val HEAD_PADDING_V_DP = 13f
        private const val RADIUS_DP = 13f
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    var entries: List<SessionOverlayEntry> = emptyList()
        private set
    var totalMetrics: SessionOverlayMetrics = SessionOverlayMetrics(0f, 0f, 0, 0)
        private set

    fun update(list: List<SessionOverlayEntry>, m: SessionOverlayMetrics) {
        entries = list
        totalMetrics = m
        postInvalidateOnAnimation()
    }

    // row hit rects recomputed on draw; tapped in onTouch
    private val rowBounds = ArrayList<Pair<Int, RectF>>()
    private var closeRect = RectF()

    // ---------------------------------------------------------------- paints
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.PANEL_BG
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = SessionOverlayPalette.PANEL_BORDER
    }
    private val sepPaint = Paint().apply { color = SessionOverlayPalette.ROW_SEPARATOR }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.META_COLOR
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF16181D.toInt()
    }
    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF25272E.toInt()
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.METRIC_LABEL
        textAlign = Paint.Align.CENTER
    }
    private val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.NAME_COLOR
    }
    private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.META_COLOR
    }
    private val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.IDLE_STATUS
    }
    private val statusGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.ACCENT
    }
    private val statusRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(128, 107, 154, 238)
    }
    private val eqPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.EQ_COLOR
    }
    private val goBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.GO_BG
    }
    private val goBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = SessionOverlayPalette.GO_BORDER
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.GO_ARROW
        style = Paint.Style.FILL
    }
    // [T-overlay-v3-panel-scroll]
    private val scrollBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SessionOverlayPalette.METRIC_LABEL
    }
    // [T-overlay-v3-row-hold] progress ring on the go-button.
    private val holdRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = SessionOverlayPalette.ACCENT
    }

    // ---------------------------------------------------------------- layout
    fun panelHeightDp(rows: Int): Float =
        HEAD_PADDING_V_DP * 2 + 26f + rows * ROW_HEIGHT_DP

    // ------------------------------------------------------------------ touch
    private var pressedRow = -1

    // [T-overlay-v3-panel-scroll] vertical scroll when rows exceed the
    // visible window (wheel/drag; content offset clamped).
    private var scrollPx = 0f
    private var maxScrollPx = 0f
    private var lastScrollY = 0f

    // [T-overlay-v3-row-hold] opening a session = HOLD the row (2.5s) with
    // a progress ring on the arrow button; a short tap does NOT open
    // (accidental touch protection, mirrors the orb's 3s hold-to-open).
    private var holdAnimator: ValueAnimator? = null
    private var holdRow = -1
    private var holdSessionId = ""
    private var holdProgress = 0f

    /** Vibrates on hold-complete (set by the window; honors settings). */
    var hapticTick: () -> Unit = {}

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedRow = hitRow(event.x, event.y)
                lastScrollY = event.y
                postInvalidateOnAnimation()
                if (pressedRow >= 0) startRowHold(pressedRow)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - lastScrollY
                lastScrollY = event.y
                if (kotlin.math.abs(dy) > 2f) {
                    // [T-overlay-v3-row-hold] movement cancels the hold.
                    cancelRowHold()
                    pressedRow = -1
                }
                if (maxScrollPx > 0f) {
                    scrollPx = (scrollPx - dy).coerceIn(0f, maxScrollPx)
                    postInvalidateOnAnimation()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                cancelRowHold()
                // [T-overlay-v3-row-hold] rows open ONLY via the completed
                // 2.5s hold — a short tap deliberately does nothing.
                if (closeRect.contains(event.x, event.y)) {
                    // tap on the header pill / outside rows = close
                    onRowTap(SessionOverlayEntry("", "", 0L, false)) // sentinel → close
                }
                pressedRow = -1
                postInvalidateOnAnimation()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelRowHold()
                pressedRow = -1
                postInvalidateOnAnimation()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun startRowHold(row: Int) {
        cancelRowHold()
        holdRow = row
        // [T-overlay-v3-row-hold] remember the SESSION, not the index:
        // entries can shift under the finger while holding (a session
        // ends, another starts) — opening "whatever is now at index N"
        // would open the wrong chat.
        holdSessionId = entries.getOrNull(row)?.sessionId ?: ""
        holdProgress = 0f
        holdAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2500L
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                holdProgress = anim.animatedValue as Float
                postInvalidateOnAnimation()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (holdProgress >= 0.999f && holdSessionId.isNotEmpty()) {
                        val entry = entries.firstOrNull { it.sessionId == holdSessionId }
                        holdRow = -1
                        holdSessionId = ""
                        holdProgress = 0f
                        hapticTick()
                        postInvalidateOnAnimation()
                        if (entry != null) onRowTap(entry)
                    }
                }
            })
            start()
        }
    }

    private fun cancelRowHold() {
        holdAnimator?.cancel()
        holdAnimator = null
        holdRow = -1
        holdSessionId = ""
        holdProgress = 0f
    }

    private fun hitRow(x: Float, y: Float): Int {
        // [T-overlay-v3-panel-scroll] rowBounds live in the translated
        // content space (drawn with translate(0, -scrollPx)); the finger
        // reports panel-space coords — add the scroll back.
        val cy = y + scrollPx
        for ((idx, rect) in rowBounds) {
            if (rect.contains(x, cy)) return idx
        }
        return -1
    }

    // ------------------------------------------------------------------- draw
    override fun onDraw(canvas: Canvas) {
        val w = measuredWidth.toFloat()
        val h = measuredHeight.toFloat()
        if (w <= 0f || h <= 0f) return
        val now = SystemClock.elapsedRealtime()

        val r = dp(RADIUS_DP)
        contentRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(contentRect, r, r, bgPaint)
        borderPaint.strokeWidth = dp(1f)
        canvas.drawRoundRect(contentRect, r, r, borderPaint)

        // ---- header ----
        val padH = dp(HEAD_PADDING_H_DP)
        val headBottom = dp(HEAD_PADDING_V_DP) + dp(26f)
        titlePaint.textSize = dp(12.5f)
        val accent = SessionOverlayPalette.ACCENT
        titlePaint.color = Color.WHITE
        canvas.drawText("Активные сессии · ", padH, dp(HEAD_PADDING_V_DP) + dp(13f), titlePaint)
        val headW = titlePaint.measureText("Активные сессии · ")
        titlePaint.color = accent
        val countStr = "${entries.size}"
        canvas.drawText(countStr, padH + headW, dp(HEAD_PADDING_V_DP) + dp(13f), titlePaint)
        titlePaint.color = Color.WHITE

        subPaint.textSize = dp(9.5f)
        val subText = "↓${formatKb(totalMetrics.rxKbPerSec)} МБ/с · CPU ${totalMetrics.cpuPercent}% · RAM ${totalMetrics.ramMb}МБ"
        canvas.drawText(subText, padH, dp(HEAD_PADDING_V_DP) + dp(24f), subPaint)

        // total timer pill (right)
        val totalMs = entries.maxOfOrNull { now - it.startedAtMs } ?: 0L
        val timerText = "⌛ ${formatDuration(totalMs)}"
        pillTextPaint.textSize = dp(9f)
        val pillW = pillTextPaint.measureText(timerText) + dp(16f)
        val pillH = dp(20f)
        val pillX = w - padH - pillW
        val pillY = dp(HEAD_PADDING_V_DP) + dp(3f)
        tmpRect.set(pillX, pillY, pillX + pillW, pillY + pillH)
        canvas.drawRoundRect(tmpRect, dp(6f), dp(6f), pillBgPaint)
        canvas.drawRoundRect(tmpRect, dp(6f), dp(6f), pillBorderPaint)
        canvas.drawText(
            timerText,
            pillX + pillW / 2f,
            pillY + pillH / 2f - (pillTextPaint.descent() + pillTextPaint.ascent()) / 2f,
            pillTextPaint,
        )
        closeRect.set(pillX, pillY, pillX + pillW, pillY + pillH)

        // separator under header
        canvas.drawRect(0f, headBottom, w, headBottom + 1f, sepPaint)

        // ---- rows (scrollable: [T-overlay-v3-panel-scroll]) ----
        rowBounds.clear()
        var y = headBottom + 1f
        val rowH = dp(ROW_HEIGHT_DP)
        // Total content height vs visible → scroll budget.
        val contentH = entries.size * rowH
        val visibleH = h - (headBottom + 1f)
        maxScrollPx = (contentH - visibleH).coerceAtLeast(0f)
        if (maxScrollPx <= 0f) scrollPx = 0f
        val saveRows = canvas.save()
        // clip rows to the panel body (below header) and shift by scroll.
        canvas.clipRect(0f, headBottom + 1f, w, h)
        canvas.translate(0f, -scrollPx)
        for ((idx, entry) in entries.withIndex()) {
            drawRow(
                canvas, entry, y, rowH, w, now,
                pressed = pressedRow == idx,
                holdP = if (idx == holdRow) holdProgress else 0f,
            )
            // [T-overlay-v3-panel-scroll] hit-rects are computed in the same
            // translated space the finger uses (hitRow converts back).
            rowBounds.add(idx to RectF(0f, y, w, y + rowH))
            y += rowH
            if (idx < entries.size - 1) {
                canvas.drawRect(0f, y - 1f, w, y, sepPaint)
            }
        }
        canvas.restoreToCount(saveRows)
        // scroll bar when scrollable
        if (maxScrollPx > 0f) {
            val barH = (visibleH * visibleH / contentH).coerceAtLeast(dp(18f))
            val barY = headBottom + 1f + (visibleH - barH) * (scrollPx / maxScrollPx)
            scrollBarPaint.alpha = 90
            canvas.drawRoundRect(
                w - dp(3f), barY, w - dp(1.5f), barY + barH,
                dp(1f), dp(1f), scrollBarPaint,
            )
        }
    }

    private fun drawRow(
        canvas: Canvas,
        entry: SessionOverlayEntry,
        y: Float,
        rowH: Float,
        w: Float,
        now: Long,
        pressed: Boolean,
        holdP: Float = 0f,
    ) {
        if (pressed) {
            canvas.drawRect(0f, y, w, y + rowH, pressOverlayPaint)
        }
        val padH = dp(13f)
        // status square 7dp
        val side = dp(7f)
        val cy = y + rowH / 2f
        val stX = padH
        tmpRect.set(stX, cy - side / 2f, stX + side, cy + side / 2f)
        if (entry.live) {
            statusGlowPaint.setShadowLayer(dp(3.5f), 0f, 0f, Color.argb(150, 107, 154, 238))
            canvas.drawRoundRect(tmpRect, dp(2f), dp(2f), statusGlowPaint)
            // pulse ring
            val phase = ((now % 1900L) / 1900f)
            val ringAlpha = 0.75f * (1f - phase)
            if (ringAlpha > 0.03f) {
                statusRingPaint.alpha = (ringAlpha * 255).toInt()
                statusRingPaint.strokeWidth = dp(1f)
                val grow = lerp(1f, 1.8f, phase)
                val g = side * (grow - 1f) / 2f
                tmpRect.set(stX - g, cy - side / 2f - g, stX + side + g, cy + side / 2f + g)
                canvas.drawRoundRect(tmpRect, dp(3f), dp(3f), statusRingPaint)
            }
        } else {
            canvas.drawRoundRect(tmpRect, dp(2f), dp(2f), statusPaint)
        }

        // name + meta
        val textX = stX + side + dp(11f)
        val goBtnW = dp(22f)
        val eqW = dp(15f)
        val textMaxW = w - textX - goBtnW - eqW - dp(24f)
        namePaint.textSize = dp(11.5f)
        val name = ellipsize(entry.title, namePaint, textMaxW)
        canvas.drawText(name, textX, cy - dp(5f), namePaint)
        metaPaint.textSize = dp(9f)
        val elapsed = formatDuration(now - entry.startedAtMs)
        val meta = if (entry.live) "⌛ $elapsed · работает" else "⌛ $elapsed · ожидание"
        canvas.drawText(ellipsize(meta, metaPaint, textMaxW), textX, cy + dp(7f), metaPaint)

        // equalizer (live only): 4 bars, phase-shifted
        if (entry.live) {
            val eqX = w - goBtnW - dp(8f) - eqW
            val barW = dp(3f)
            for (b in 0 until 4) {
                val phase = ((now / 150f) + b * 0.9f) % 1.7f
                val amp = 0.5f - 0.5f * kotlin.math.cos(2f * Math.PI.toFloat() * (phase / 1.7f))
                val hgt = dp(13f) * lerp(0.55f, 1f, amp) * (0.45f + 0.55f * (b % 4) / 3f)
                val bx = eqX + b * (barW + dp(3f))
                tmpRect.set(bx, cy - hgt / 2f, bx + barW, cy + hgt / 2f)
                eqPaint.alpha = lerp(90f, 255f, amp).toInt()
                canvas.drawRoundRect(tmpRect, dp(1.5f), dp(1.5f), eqPaint)
            }
        }

        // go button (arrow)
        val goX = w - goBtnW - dp(10f)
        tmpRect.set(goX, cy - goBtnW / 2f, goX + goBtnW, cy + goBtnW / 2f)
        canvas.drawRoundRect(tmpRect, dp(6f), dp(6f), goBgPaint)
        canvas.drawRoundRect(tmpRect, dp(6f), dp(6f), goBorderPaint)
        val cx0 = goX + goBtnW / 2f
        val a = dp(4f)
        tmpPath.reset()
        tmpPath.moveTo(cx0 - a * 0.4f, cy - a)
        tmpPath.lineTo(cx0 + a * 0.6f, cy)
        tmpPath.lineTo(cx0 - a * 0.4f, cy + a)
        tmpPath.close()
        canvas.drawPath(tmpPath, arrowPaint)

        // [T-overlay-v3-row-hold] progress ring around the go-button while
        // the 2.5s hold runs — fills clockwise from 12 o'clock.
        if (holdP > 0f) {
            holdRingPaint.strokeWidth = dp(1.8f)
            holdRingPaint.alpha = 255
            holdArcRect.set(
                goX - dp(2f), cy - goBtnW / 2f - dp(2f),
                goX + goBtnW + dp(2f), cy + goBtnW / 2f + dp(2f),
            )
            canvas.drawArc(holdArcRect, -90f, 360f * holdP, false, holdRingPaint)
        }
    }

    private val pressOverlayPaint = Paint().apply { color = Color.argb(8, 255, 255, 255) }
    private val contentRect = RectF()
    private val tmpRect = RectF()
    private val tmpPath = Path()
    private val holdArcRect = RectF()

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var t = text
        while (t.length > 1 && paint.measureText(t + "…") > maxWidth) {
            t = t.dropLast(1)
        }
        return t + "…"
    }

    private fun formatKb(kb: Float): String =
        if (kb >= 1024f) String.format("%.1f", kb / 1024f) else String.format("%.0f", kb / 1024f * 1000) + "к"

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}

/**
 * [W0-dead-weight] The v3 SessionOverlayWindow class (attach/drag/panel
 * anchoring + /proc sampler) is removed: it was never instantiated —
 * AgentForegroundService kept its field null forever (T-overlay-restore-legacy).
 * The live overlay path is ToolOverlayController + SessionCapsuleView +
 * SessionOverlayPanelView, all kept.
 */
