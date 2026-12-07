package org.homeassistant.voicebridge.assistant

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.service.voice.VoiceInteractionSession
import android.util.Log
import android.view.View
import android.view.WindowManager

/** Transparent, touch-through assistant layer with an Alexa-style blue/cyan edge glow. */
class BridgeVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    private var indicator: VoiceChromeView? = null

    override fun onCreateContentView(): View = VoiceChromeView(context).also { indicator = it }

    override fun onPrepareShow(args: android.os.Bundle?, showFlags: Int) {
        super.onPrepareShow(args, showFlags)
        setUiEnabled(true)
        window?.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            )
            attributes = attributes.apply { dimAmount = 0f }
        }
    }

    override fun onShow(args: android.os.Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        indicator?.startPulse()
        indicator?.setState(args?.getString(STATE_KEY) ?: STATE_LISTENING)
    }

    override fun onHide() {
        Log.i(TAG, "Assistant chrome hidden")
        indicator?.stopPulse()
        super.onHide()
    }

    fun setState(state: String) {
        indicator?.post { indicator?.setState(state) }
    }

    companion object {
        private const val TAG = "VoiceBridgeSession"
        const val STATE_KEY = "voice_bridge_state"
        const val STATE_LISTENING = "listening"
        const val STATE_THINKING = "thinking"
        const val STATE_SPEAKING = "speaking"
    }
}

private class VoiceChromeView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 15f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(180, 7, 16, 32) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * density
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.08f
    }
    private val bounds = RectF()
    private var state = VoiceInteractionState.STATE_LISTENING
    private var pulse = 0.5f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1450L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        addUpdateListener { pulse = it.animatedValue as Float; invalidate() }
    }

    init {
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    fun setState(value: String) {
        state = value
        invalidate()
    }

    fun stopPulse() {
        animator.cancel()
    }

    fun startPulse() {
        if (!animator.isStarted) animator.start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val inset = 7f * density
        bounds.set(inset, inset, width - inset, height - inset)
        val colors = intArrayOf(
            Color.rgb(61, 138, 255),
            Color.rgb(62, 224, 255),
            Color.rgb(102, 133, 255),
            Color.rgb(61, 138, 255),
        )
        val shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), colors, null, Shader.TileMode.CLAMP)
        val alpha = (95 + pulse * 110).toInt().coerceIn(0, 205)
        glow.shader = shader
        glow.alpha = alpha / 2
        glow.setShadowLayer((10f + pulse * 9f) * density, 0f, 0f, Color.rgb(57, 184, 255))
        canvas.drawRoundRect(bounds, 25f * density, 25f * density, glow)
        border.shader = shader
        border.alpha = alpha
        canvas.drawRoundRect(bounds, 25f * density, 25f * density, border)

        val text = when (state) {
            VoiceInteractionState.STATE_THINKING -> "JARVIS · THINKING"
            VoiceInteractionState.STATE_SPEAKING -> "JARVIS · SPEAKING"
            else -> "JARVIS · LISTENING"
        }
        val textWidth = label.measureText(text)
        val pill = RectF((width - textWidth) / 2f - 17f * density, 20f * density, (width + textWidth) / 2f + 17f * density, 53f * density)
        canvas.drawRoundRect(pill, 18f * density, 18f * density, badge)
        label.alpha = alpha
        canvas.drawText(text, width / 2f, 41.5f * density, label)
    }

    private object VoiceInteractionState {
        const val STATE_LISTENING = "listening"
        const val STATE_THINKING = "thinking"
        const val STATE_SPEAKING = "speaking"
    }
}
