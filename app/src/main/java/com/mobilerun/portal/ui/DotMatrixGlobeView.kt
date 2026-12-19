package com.mobilerun.portal.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight 3D Fibonacci Dot-Matrix Globe rendered on Android Canvas.
 * Zero external 3D dependencies. Pauses animation when hidden or detached.
 */
class DotMatrixGlobeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private data class SpherePoint(
        val x: Float,
        val y: Float,
        val z: Float,
        val isEquator: Boolean,
        val phase: Float,
    )

    private val points: List<SpherePoint> = buildFibonacciSphere(DOT_COUNT)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1f
        color = 0x1AFFFFFF
    }

    private var rotationY = 0f
    private var rotationX = 0.28f
    private var smoothedAudio = 0f
    private var targetAudio = 0f
    private var lastFrameMs = 0L
    private var pulseMode = false
    private var running = false

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.uptimeMillis()
            val dt = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 64L) / 1000f)
            lastFrameMs = now

            smoothedAudio += (targetAudio - smoothedAudio) * (dt * 8f).coerceAtMost(1f)
            val baseSpeed = if (pulseMode) 1.35f else 0.42f
            val speed = baseSpeed + smoothedAudio * 2.1f
            rotationY += speed * dt
            if (rotationY > TWO_PI) rotationY -= TWO_PI

            invalidate()
            postOnAnimation(this)
        }
    }

    /**
     * Sets normalized audio level (typically 0f..1f or SpeechRecognizer rmsDb in -2f..10f).
     */
    fun setAudioLevel(rms: Float) {
        targetAudio = rms.coerceIn(0f, 1.5f)
    }

    /**
     * Enables high-energy signal-red pulse state (e.g., listening / responding / active agent).
     */
    fun setPulseMode(active: Boolean) {
        pulseMode = active
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startLoopIfVisible()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow) {
            startLoopIfVisible()
        } else {
            stopLoop()
        }
    }

    private fun startLoopIfVisible() {
        if (running || visibility != VISIBLE) return
        running = true
        lastFrameMs = 0L
        postOnAnimation(frameRunnable)
    }

    private fun stopLoop() {
        running = false
        removeCallbacks(frameRunnable)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val minDim = minOf(width, height).toFloat()
        if (minDim <= 0f) return

        val baseRadius = minDim * 0.36f
        val density = resources.displayMetrics.density
        val minDotR = (density * 1.15f).coerceAtLeast(1.2f)
        val maxDotR = (density * 2.95f).coerceAtLeast(3.0f)

        // Subtle outer hairline halo
        canvas.drawCircle(cx, cy, baseRadius * 1.12f, ringPaint)

        val cosY = cos(rotationY)
        val sinY = sin(rotationY)
        val cosX = cos(rotationX)
        val sinX = sin(rotationX)
        val timeSec = SystemClock.uptimeMillis() * 0.004f

        val rippleStrength = smoothedAudio * 0.14f + if (pulseMode) 0.035f else 0f

        for (p in points) {
            // Rotate around Y then slight tilt around X
            val x1 = p.x * cosY + p.z * sinY
            val z1 = -p.x * sinY + p.z * cosY
            val y2 = p.y * cosX - z1 * sinX
            val z2 = p.y * sinX + z1 * cosX

            // Radial audio ripple
            val wave = sin(timeSec + p.phase) * rippleStrength
            val radius = baseRadius * (1f + wave)

            // Normalized depth: 0 (back) -> 1 (front)
            val depth = (z2 + 1f) * 0.5f
            val persp = 0.84f + depth * 0.24f
            val sx = cx + x1 * radius * persp
            val sy = cy + y2 * radius * persp

            val dotRadius = minDotR + (maxDotR - minDotR) * depth * (1f + smoothedAudio * 0.22f)
            val alpha = (42 + (213 * depth * depth)).toInt().coerceIn(30, 255)

            dotPaint.color = if (p.isEquator && (pulseMode || smoothedAudio > 0.12f)) {
                (alpha shl 24) or 0xE11D48 // Signal Red equatorial pulse
            } else if (p.isEquator && depth > 0.72f) {
                ((alpha * 0.85f).toInt().coerceIn(30, 255) shl 24) or 0xE11D48
            } else {
                (alpha shl 24) or 0xFFFFFF // Crisp monochrome white
            }

            canvas.drawCircle(sx, sy, dotRadius, dotPaint)
        }
    }

    companion object {
        private const val DOT_COUNT = 220
        private const val TWO_PI = (PI * 2.0).toFloat()
        private val GOLDEN_ANGLE = (PI * (3.0 - sqrt(5.0))).toFloat()

        private fun buildFibonacciSphere(count: Int): List<SpherePoint> {
            val list = ArrayList<SpherePoint>(count)
            for (i in 0 until count) {
                val y = 1f - (i.toFloat() / (count - 1).coerceAtLeast(1)) * 2f
                val radiusAtY = sqrt((1f - y * y).coerceAtLeast(0f))
                val theta = GOLDEN_ANGLE * i
                val x = cos(theta) * radiusAtY
                val z = sin(theta) * radiusAtY
                val isEquator = kotlin.math.abs(y) < 0.14f
                list += SpherePoint(x, y, z, isEquator, theta)
            }
            return list
        }
    }
}
