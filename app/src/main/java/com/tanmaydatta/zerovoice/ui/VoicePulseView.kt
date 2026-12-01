package com.tanmaydatta.zerovoice.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors
import com.tanmaydatta.zerovoice.R
import kotlin.math.min
import kotlin.math.sin

class VoicePulseView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class VisualState {
        IDLE,
        LISTENING,
        TRANSCRIBING,
    }

    private var state: VisualState = VisualState.IDLE
    private var targetAmplitude: Float = 0f
    private var displayedAmplitude: Float = 0f
    private var phase: Float = 0f

    private val primaryColor: Int = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorPrimary,
        ContextCompat.getColor(context, R.color.zv_primary),
    )
    private val recordingColor: Int = ContextCompat.getColor(context, R.color.zv_recording)
    private val secondaryColor: Int = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorSecondary,
        ContextCompat.getColor(context, R.color.zv_secondary),
    )

    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val spinnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dpToPx(3.5f)
    }
    private val arcBounds = RectF()

    private val pulseAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 1400L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            phase = anim.animatedValue as Float
            displayedAmplitude += (targetAmplitude - displayedAmplitude) * 0.25f
            invalidate()
        }
    }

    fun setVisualState(newState: VisualState) {
        if (state == newState) return
        state = newState
        if (state == VisualState.IDLE) {
            targetAmplitude = 0f
            displayedAmplitude = 0f
            if (pulseAnimator.isRunning) {
                pulseAnimator.cancel()
            }
            invalidate()
        } else if (!pulseAnimator.isRunning && isAttachedToWindow) {
            pulseAnimator.start()
        }
    }

    fun updateAmplitude(normalizedRms: Float) {
        targetAmplitude = normalizedRms.coerceIn(0f, 1f)
        if (state == VisualState.LISTENING && !pulseAnimator.isRunning && isAttachedToWindow) {
            pulseAnimator.start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (state != VisualState.IDLE && !pulseAnimator.isRunning) {
            pulseAnimator.start()
        }
    }

    override fun onDetachedFromWindow() {
        if (pulseAnimator.isRunning) {
            pulseAnimator.cancel()
        }
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val maxRadius = min(width, height) * 0.5f - dpToPx(2f)
        val baseMicRadius = dpToPx(38f)

        when (state) {
            VisualState.IDLE -> {
                outerRingPaint.color = primaryColor
                outerRingPaint.alpha = 26
                canvas.drawCircle(cx, cy, baseMicRadius + dpToPx(8f), outerRingPaint)
            }

            VisualState.LISTENING -> {
                val breathe = (sin(Math.toRadians(phase.toDouble())).toFloat() + 1f) * 0.5f
                val amplitudeSpan = (maxRadius - baseMicRadius).coerceAtLeast(dpToPx(6f))
                val outerRadius = baseMicRadius + dpToPx(6f) + amplitudeSpan * (0.28f + 0.72f * displayedAmplitude)
                val innerRadius = baseMicRadius + dpToPx(4f) + amplitudeSpan * (0.18f + 0.48f * displayedAmplitude + 0.08f * breathe)

                outerRingPaint.color = recordingColor
                outerRingPaint.alpha = (32 + (displayedAmplitude * 52f).toInt()).coerceIn(28, 92)
                canvas.drawCircle(cx, cy, min(outerRadius, maxRadius), outerRingPaint)

                innerRingPaint.color = recordingColor
                innerRingPaint.alpha = (64 + (displayedAmplitude * 68f).toInt()).coerceIn(55, 138)
                canvas.drawCircle(cx, cy, min(innerRadius, maxRadius), innerRingPaint)
            }

            VisualState.TRANSCRIBING -> {
                outerRingPaint.color = secondaryColor
                outerRingPaint.alpha = 34
                canvas.drawCircle(cx, cy, baseMicRadius + dpToPx(12f), outerRingPaint)

                val spinnerRadius = baseMicRadius + dpToPx(9f)
                arcBounds.set(
                    cx - spinnerRadius,
                    cy - spinnerRadius,
                    cx + spinnerRadius,
                    cy + spinnerRadius,
                )
                spinnerPaint.color = primaryColor
                spinnerPaint.alpha = 230
                canvas.drawArc(arcBounds, phase, 110f, false, spinnerPaint)
            }
        }
    }

    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density
}
