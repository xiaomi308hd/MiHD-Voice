package com.mhd.voice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * Smooth bottom-edge RGB neon wash.
 * The light is a continuous blended colour band, NOT a waveform or moving wave line.
 * A horizontal RGB gradient drifts slowly while a vertical alpha gradient fades it
 * upward, allowing the TV picture to remain visible through the light.
 */
class WaveView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
    }
    private val horizontalMatrix = Matrix()
    private val darkFadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var darkFade: LinearGradient? = null

    private var phase = 0f
    private var lastFrame = 0L
    private var active = true
    private var lastWidth = 0
    private var lastHeight = 0
    private var horizontalGradient: LinearGradient? = null

    // Cyan -> blue -> violet -> magenta -> cyan, with smooth interpolation.
    private val rgbColors = intArrayOf(
        0xFF00DFFF.toInt(),
        0xFF087BFF.toInt(),
        0xFF514BFF.toInt(),
        0xFFB52CFF.toInt(),
        0xFFFF35C8.toInt(),
        0xFF514BFF.toInt(),
        0xFF00BFFF.toInt(),
        0xFF00DFFF.toInt()
    )

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 28000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            // The colour drift is very slow; 20 frames a second is enough.
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastFrame >= 50L) { lastFrame = now; invalidate() }
        }
    }

    init {
        // No offscreen full-screen hardware layer: on Android 9 TV GPUs it can be composited
        // as a milky white veil over the app underneath.
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
    }

    /** Kept for compatibility with the existing MainActivity microphone callback. */
    var level: Float = 0f
        set(value) { field = value.coerceIn(-2f, 12f) }

    fun animateWave(enabled: Boolean) {
        active = enabled
        if (enabled && !animator.isStarted) animator.start()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    private fun ensureShader(w: Int, h: Int) {
        if (w == lastWidth && h == lastHeight && horizontalGradient != null) return
        lastWidth = w
        lastHeight = h

        darkFade = LinearGradient(
            0f, h * 0.56f, 0f, h.toFloat(),
            intArrayOf(
                0x00071325,
                0x52071325,
                0xB807102B.toInt(),
                0xE6070B25.toInt()
            ),
            floatArrayOf(0f, 0.38f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
        darkFadePaint.shader = darkFade

        horizontalGradient = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            rgbColors, null, Shader.TileMode.MIRROR
        )

        // The vertical fade is applied per strip through the paint alpha instead of a
        // ComposeShader(DST_IN), which old TV GPU drivers render without the alpha mask.
        paint.shader = horizontalGradient
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        ensureShader(w, h)

        // Darken the lower edge for readable text while fading smoothly into the TV picture.
        canvas.drawRect(0f, h * 0.56f, w.toFloat(), h.toFloat(), darkFadePaint)

        // Very slow horizontal colour drift; no pulsing, oscillating or wave geometry.
        horizontalMatrix.setTranslate(-phase * w.toFloat(), 0f)
        horizontalGradient?.setLocalMatrix(horizontalMatrix)

        val baseAlpha = if (active) 235 else 175
        val top = (h * FADE_START).toInt()
        val span = (h - top).coerceAtLeast(1)
        for (i in 0 until STRIPS) {
            val y0 = top + span * i / STRIPS
            val y1 = top + span * (i + 1) / STRIPS
            if (y1 <= y0) continue
            val t = (i + 0.5f) / STRIPS
            val a = fadeAlpha(t)
            paint.alpha = (baseAlpha * a / 255f).toInt()
            if (paint.alpha == 0) continue
            canvas.drawRect(0f, y0.toFloat(), w.toFloat(), y1.toFloat(), paint)
        }
    }

    /** Piecewise-linear alpha (0..255) of the old vertical fade; t = 0 top .. 1 bottom. */
    private fun fadeAlpha(t: Float): Float {
        for (i in 1 until FADE_POS.size) {
            if (t <= FADE_POS[i]) {
                val f = (t - FADE_POS[i - 1]) / (FADE_POS[i] - FADE_POS[i - 1])
                return FADE_ALPHA[i - 1] + (FADE_ALPHA[i] - FADE_ALPHA[i - 1]) * f
            }
        }
        return FADE_ALPHA.last()
    }

    private companion object {
        const val FADE_START = 0.48f
        const val STRIPS = 40
        val FADE_POS = floatArrayOf(0f, 0.30f, 0.62f, 0.86f, 1f)
        val FADE_ALPHA = floatArrayOf(0f, 8f, 38f, 88f, 150f)
    }
}
