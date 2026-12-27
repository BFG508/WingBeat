package com.shareaudio.offline

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.roundToInt

object AltairTheme {
    const val BG = 0xFF0B0814.toInt()
    const val CARD = 0xFF141022.toInt()
    const val TILE = 0xFF1D1732.toInt()
    const val STROKE = 0xFF2A2145.toInt()
    const val STROKE_IN = 0xFF352959.toInt()
    const val VIOLET = 0xFF7C3AED.toInt()
    const val VIOLET_LT = 0xFF8B5CF6.toInt()
    const val VIOLET_DK = 0xFF5B21B6.toInt()
    const val TXT = 0xFFF8F7FC.toInt()
    const val MUTED = 0xFF9489B8.toInt()
    const val LAV = 0xFFC4B5FD.toInt()
    const val GLOW = 0xFFF5D0FE.toInt()
    const val AMBER = 0xFFFBBF24.toInt()

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).roundToInt()
    fun dpf(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density

    fun pill(ctx: Context, bg: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (stroke != 0) setStroke(dp(ctx, 1), stroke)
        }

    fun lbl(
        ctx: Context,
        txt: String,
        sp: Float,
        col: Int,
        bold: Boolean = false,
        tabular: Boolean = false
    ): TextView = TextView(ctx).apply {
        text = txt
        textSize = sp
        setTextColor(col)
        if (bold) setTypeface(null, Typeface.BOLD)
        if (tabular) fontFeatureSettings = "tnum"
    }

    fun miniBtn(
        ctx: Context,
        txt: String,
        onClick: () -> Unit,
        onLongClick: (() -> Unit)? = null
    ): TextView = lbl(ctx, txt, 12f, LAV, bold = true).apply {
        background = pill(ctx, TILE, STROKE_IN, 10)
        setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
        if (onLongClick != null) {
            setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongClick()
                true
            }
        }
    }

    fun input(ctx: Context, hintText: String, type: Int, maxLen: Int): EditText = EditText(ctx).apply {
        hint = hintText
        inputType = type
        isSingleLine = true
        setTextColor(TXT)
        setHintTextColor(MUTED)
        background = pill(ctx, TILE, STROKE_IN, 12)
        setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12))
        filters = arrayOf(InputFilter.LengthFilter(maxLen))
    }

    fun showLoadingDialog(ctx: Context, message: String): AlertDialog {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 20), dp(ctx, 18), dp(ctx, 20), dp(ctx, 18))
            addView(ProgressBar(ctx).apply {
                indeterminateDrawable?.setTint(LAV)
            }, LinearLayout.LayoutParams(dp(ctx, 28), dp(ctx, 28)))
            addView(
                lbl(ctx, message, 14f, TXT, bold = false),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(ctx, 16) }
            )
        }
        return AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(box)
            .setCancelable(true)
            .create()
            .also { dlg ->
                dlg.show()
                dlg.window?.setBackgroundDrawable(pill(ctx, CARD, STROKE, 16))
            }
    }
}

class PrimaryIconView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }

    init {
        contentDescription = "Auriculares principales"
        isFocusable = true
        isClickable = true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        if (isFocused) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = AltairTheme.dpf(context, 2f)
            p.color = AltairTheme.GLOW
            c.drawCircle(cx, cy, minOf(cx, cy) - AltairTheme.dpf(context, 3f), p)
        }
        val r = AltairTheme.dp(context, 11).toFloat()
        p.style = Paint.Style.STROKE
        p.strokeWidth = AltairTheme.dpf(context, 2.2f)
        p.color = AltairTheme.TXT
        c.drawArc(cx - r, cy - r, cx + r, cy + r, 180f, 180f, false, p)
        p.style = Paint.Style.FILL
        val d1 = AltairTheme.dp(context, 1).toFloat()
        val d2 = AltairTheme.dp(context, 2).toFloat()
        val d3 = AltairTheme.dp(context, 3).toFloat()
        val d4 = AltairTheme.dp(context, 4).toFloat()
        val d9 = AltairTheme.dp(context, 9).toFloat()
        c.drawRoundRect(cx - r - d2, cy - d1, cx - r + d4, cy + d9, d3, d3, p)
        c.drawRoundRect(cx + r - d4, cy - d1, cx + r + d2, cy + d9, d3, d3, p)
    }
}

class SecondaryIconView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = AltairTheme.TXT
        strokeCap = Paint.Cap.ROUND
    }

    init {
        contentDescription = "Dispositivo secundario"
        isFocusable = true
        isClickable = true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        if (isFocused) {
            p.strokeWidth = AltairTheme.dpf(context, 2f)
            p.color = AltairTheme.GLOW
            c.drawCircle(cx, cy, minOf(cx, cy) - AltairTheme.dpf(context, 3f), p)
            p.color = AltairTheme.TXT
        }
        val r = AltairTheme.dp(context, 11).toFloat()
        p.strokeWidth = AltairTheme.dpf(context, 2.2f)
        c.drawCircle(cx, cy, AltairTheme.dpf(context, 3.5f), p)
        c.drawArc(cx - r * 0.75f, cy - r * 0.75f, cx + r * 0.75f, cy + r * 0.75f, -45f, 90f, false, p)
        c.drawArc(cx - r * 0.75f, cy - r * 0.75f, cx + r * 0.75f, cy + r * 0.75f, 135f, 90f, false, p)
        c.drawArc(cx - r * 1.15f, cy - r * 1.15f, cx + r * 1.15f, cy + r * 1.15f, -45f, 90f, false, p)
        c.drawArc(cx - r * 1.15f, cy - r * 1.15f, cx + r * 1.15f, cy + r * 1.15f, 135f, 90f, false, p)
    }
}

class BluetoothIconView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = AltairTheme.TXT
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()

    init {
        contentDescription = "Activar o desactivar Bluetooth"
        isFocusable = true
        isClickable = true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        if (isFocused) {
            p.strokeWidth = AltairTheme.dpf(context, 2f)
            p.color = AltairTheme.GLOW
            c.drawCircle(cx, cy, minOf(cx, cy) - AltairTheme.dpf(context, 3f), p)
            p.color = AltairTheme.TXT
        }
        val h = AltairTheme.dp(context, 15).toFloat()
        val w = AltairTheme.dp(context, 8).toFloat()
        p.strokeWidth = AltairTheme.dpf(context, 2.6f)
        path.reset()
        path.moveTo(cx - w, cy - h * 0.45f)
        path.lineTo(cx + w, cy + h * 0.45f)
        path.lineTo(cx, cy + h)
        path.lineTo(cx, cy - h)
        path.lineTo(cx + w, cy - h * 0.45f)
        path.lineTo(cx - w, cy + h * 0.45f)
        c.drawPath(path, p)
    }
}

class WingsView(ctx: Context) : View(ctx) {
    private var leftProg = 0f
    private var rightProg = 0f
    private var pulse = 0f
    private var audioGlow = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val baseAlphas = intArrayOf(0x66, 0xAA, 0xEE)
    private val scales = floatArrayOf(1.0f, 0.78f, 0.56f)
    private val yOff = floatArrayOf(-0.08f, 0.06f, 0.18f)

    private var leftShader: LinearGradient? = null
    private var rightShader: LinearGradient? = null
    private var leftAnim: ValueAnimator? = null
    private var rightAnim: ValueAnimator? = null

    private val breather = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2200L
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { a ->
            pulse = a.animatedValue as Float
            if (leftProg > 0.02f || rightProg > 0.02f) invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!breather.isStarted) breather.start() else breather.resume()
    }

    override fun onDetachedFromWindow() {
        breather.pause()
        leftAnim?.cancel()
        rightAnim?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            if (breather.isStarted) breather.resume()
        } else {
            breather.pause()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val cx = w / 2f
        val cy = h / 2f - h * 0.04f
        val maxSpan = w * 0.56f
        leftShader = LinearGradient(
            cx - w * 0.10f, cy, cx - maxSpan, cy - h * 0.16f,
            Color.rgb(109, 40, 217), Color.rgb(245, 208, 254), Shader.TileMode.CLAMP
        )
        rightShader = LinearGradient(
            cx + w * 0.10f, cy, cx + maxSpan, cy - h * 0.16f,
            Color.rgb(109, 40, 217), Color.rgb(245, 208, 254), Shader.TileMode.CLAMP
        )
    }

    fun setAudioLevel(level: Int) {
        val target = (level.coerceIn(0, 100) / 100f) * 0.18f
        val next = audioGlow * 0.72f + target * 0.28f
        if (kotlin.math.abs(next - audioGlow) > 0.005f) {
            audioGlow = next
            if (leftProg > 0.02f || rightProg > 0.02f) invalidate()
        }
    }

    fun animateLeft(open: Boolean) {
        leftAnim?.cancel()
        leftAnim = ValueAnimator.ofFloat(leftProg, if (open) 1f else 0f).apply {
            duration = if (open) 680L else 420L
            interpolator = OvershootInterpolator(if (open) 1.25f else 0.4f)
            addUpdateListener {
                leftProg = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun animateRight(open: Boolean) {
        rightAnim?.cancel()
        rightAnim = ValueAnimator.ofFloat(rightProg, if (open) 1f else 0f).apply {
            duration = if (open) 680L else 420L
            interpolator = OvershootInterpolator(if (open) 1.25f else 0.4f)
            addUpdateListener {
                rightProg = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f - height * 0.04f
        drawWing(c, cx, cy, -1f, leftProg, leftShader)
        drawWing(c, cx, cy, 1f, rightProg, rightShader)
    }

    private fun drawWing(c: Canvas, cx: Float, cy: Float, dir: Float, prog: Float, shader: LinearGradient?) {
        val maxW = minOf(width * 0.45f, height * 0.85f)
        val spread = 0.16f + 0.84f * prog
        val lift = prog * height * 0.14f
        val alphaScale = (0.28f + 0.72f * prog + 0.08f * prog * pulse + audioGlow * prog).coerceIn(0f, 1.15f)
        paint.shader = shader
        for (f in 0..2) {
            val w = maxW * scales[f] * spread
            val topY = cy - lift * scales[f] + height * yOff[f] * (0.4f + 0.6f * prog)
            val baseX = cx + dir * width * 0.10f
            val tipX = cx + dir * (width * 0.11f + w)
            path.reset()
            path.moveTo(baseX, cy + height * 0.04f)
            path.quadTo(
                baseX + dir * w * 0.45f, topY - height * 0.10f * spread,
                tipX, topY - height * 0.06f * spread
            )
            path.quadTo(
                baseX + dir * w * 0.55f, cy + height * 0.09f,
                baseX, cy + height * 0.07f
            )
            path.close()
            paint.alpha = (baseAlphas[f] * alphaScale).roundToInt().coerceIn(0, 255)
            c.drawPath(path, paint)
        }
        paint.shader = null
        paint.alpha = 255
    }
}

/**
 * Accessible 48dp touch-target vertical volume capsule visually rendered as a 24dp track.
 * Zero allocations in onDraw.
 */
class VerticalVolumeBar @JvmOverloads constructor(
    ctx: Context,
    private val baseDesc: String = "",
    private val onChange: (Int) -> Unit = {}
) : View(ctx) {
    private var value = 80
    private var lastHapticStep = 16
    var isDragging = false
        private set

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private var fillShader: LinearGradient? = null
    private var trackLeft = 0f
    private var trackRight = 0f
    private var trackRadius = 0f

    init {
        isFocusable = true
        updateContentDesc()
    }

    private fun updateContentDesc() {
        contentDescription = if (baseDesc.isNotEmpty()) "$baseDesc: $value%" else "$value%"
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val delta = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> 5
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MINUS -> -5
            else -> 0
        }
        if (delta != 0) {
            val nv = (value + delta).coerceIn(0, 100)
            if (nv != value) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                setValue(nv)
                onChange(nv)
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val visualW = minOf(w.toFloat(), AltairTheme.dp(context, 24).toFloat())
        trackLeft = (w - visualW) / 2f
        trackRight = trackLeft + visualW
        trackRadius = visualW / 2f
        clipPath.reset()
        clipPath.addRoundRect(trackLeft, 0f, trackRight, h.toFloat(), trackRadius, trackRadius, Path.Direction.CW)
        fillShader = LinearGradient(
            0f, h.toFloat(), 0f, 0f,
            0xFF6D28D9.toInt(), AltairTheme.GLOW, Shader.TileMode.CLAMP
        )
    }

    fun setValue(v: Int) {
        val nv = v.coerceIn(0, 100)
        if (nv != value) {
            value = nv
            updateContentDesc()
            invalidate()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                isDragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                val h = maxOf(1f, height.toFloat())
                val nv = ((1f - e.y / h) * 100f).roundToInt().coerceIn(0, 100)
                val step = nv / 5
                if (step != lastHapticStep) {
                    lastHapticStep = step
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                setValue(nv)
                onChange(nv)
                return true
            }
            MotionEvent.ACTION_UP -> {
                isDragging = false
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        val trackW = trackRight - trackLeft
        p.shader = null
        p.style = Paint.Style.FILL
        p.color = AltairTheme.CARD
        c.drawRoundRect(trackLeft, 0f, trackRight, h, trackRadius, trackRadius, p)

        if (value > 0) {
            val fillH = maxOf(trackW * 0.6f, h * (value / 100f))
            val top = h - fillH
            p.shader = fillShader
            c.save()
            c.clipPath(clipPath)
            c.drawRoundRect(trackLeft, top, trackRight, h, trackRadius, trackRadius, p)
            c.restore()
            p.shader = null
        }

        p.style = Paint.Style.STROKE
        p.strokeWidth = if (isFocused) maxOf(3f, trackW * 0.08f) else maxOf(2f, trackW * 0.06f)
        p.color = if (isFocused) AltairTheme.GLOW else AltairTheme.STROKE_IN
        c.drawRoundRect(trackLeft + 1f, 1f, trackRight - 1f, h - 1f, trackRadius, trackRadius, p)
    }
}
