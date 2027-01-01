package com.mhd.voice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.sin

/** Distinct MiHD Voice equalizer mark used in the bottom RGB overlay. */
class WaveMarkView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private var phase = 0f
    private var gradient: LinearGradient? = null
    private var lastFrame = 0L
    private var listening = true
    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
        duration = 850L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastFrame >= 33L) { lastFrame = now; invalidate() }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { gradient = null }

    fun setListening(value: Boolean) { listening = value; invalidate() }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (!animator.isStarted) animator.start() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val colors = intArrayOf(0xFF00E5FF.toInt(), 0xFF287BFF.toInt(), 0xFF9B48FF.toInt(), 0xFFFF42C8.toInt())
        paint.shader = gradient ?: LinearGradient(0f, 0f, w, 0f, colors, null, Shader.TileMode.CLAMP).also { gradient = it }
        val centerY = h / 2f
        val count =  nineBars
        val gap = w * 0.075f
        val centerX = w / 2f
        for (i in 0 until count) {
            val envelope = 0.28f + 0.72f * (1f - abs(i - (count - 1) / 2f) / ((count + 1) / 2f))
            val motion = if (listening) 0.28f + 0.72f * abs(sin(phase + i * 0.66f)) else 0.35f
            val barHeight = h * 0.78f * envelope * motion
            val x = centerX + (i - (count - 1) / 2f) * gap
            paint.strokeWidth = maxOf(2.3f * density, w * 0.035f)
            paint.alpha = 235
            canvas.drawLine(x, centerY - barHeight / 2f, x, centerY + barHeight / 2f, paint)
        }
        paint.shader = null
    }

    companion object { private const val nineBars = 9 }
}
