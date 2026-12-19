package com.mobilerun.portal.ui.overlay

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.mobilerun.portal.R
import com.mobilerun.portal.ai.AIProviderManager
import com.mobilerun.portal.ai.VoiceCommandEngine
import com.mobilerun.portal.ai.VoiceState
import com.mobilerun.portal.service.LocalAgentService
import com.mobilerun.portal.ui.DotMatrixGlobeView

enum class UltronOverlayState {
    HIDDEN,
    LISTENING,
    ACTING,
    RESPONDING,
}

/**
 * System-wide OLED Dot-Matrix Globe overlay rendered via TYPE_ACCESSIBILITY_OVERLAY.
 * Works over Home Screen, third-party apps, and Lock Screen without SYSTEM_ALERT_WINDOW prompts.
 */
@SuppressLint("RtlHardcoded")
class UltronOverlayManager(
    private val service: AccessibilityService,
) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = service.resources.displayMetrics.density

    private var rootView: FrameLayout? = null
    private var backdropView: View? = null
    private var globeView: DotMatrixGlobeView? = null
    private var transcriptText: TextView? = null
    private var statusCaption: TextView? = null
    private var rootParams: WindowManager.LayoutParams? = null

    private var stopOrbView: View? = null
    private var stopOrbParams: WindowManager.LayoutParams? = null

    private var voiceEngine: VoiceCommandEngine? = null
    private var state: UltronOverlayState = UltronOverlayState.HIDDEN
    private var autoDismissRunnable: Runnable? = null

    val currentState: UltronOverlayState get() = state

    fun showListening() {
        mainHandler.post {
            cancelAutoDismiss()
            ensureOverlayAttached()
            state = UltronOverlayState.LISTENING
            setRootTouchable(true)
            removeStopOrb()

            val backdrop = backdropView ?: return@post
            val globe = globeView ?: return@post
            val transcript = transcriptText ?: return@post
            val caption = statusCaption ?: return@post

            backdrop.visibility = View.VISIBLE
            backdrop.animate().alpha(1f).setDuration(220L).start()

            caption.visibility = View.VISIBLE
            caption.text = "LISTENING…"
            caption.setTextColor(COLOR_SIGNAL_RED)

            transcript.visibility = View.VISIBLE
            transcript.text = ""

            globe.setPulseMode(true)
            globe.setAudioLevel(0.15f)
            springTo(globe, DynamicAnimation.SCALE_X, 1f)
            springTo(globe, DynamicAnimation.SCALE_Y, 1f)
            springTo(globe, DynamicAnimation.TRANSLATION_X, 0f)
            springTo(globe, DynamicAnimation.TRANSLATION_Y, 0f)

            startVoiceCapture()
        }
    }

    fun showActing(actionLabel: String = "ACTING…") {
        mainHandler.post {
            cancelAutoDismiss()
            stopVoiceCapture()
            ensureOverlayAttached()
            state = UltronOverlayState.ACTING
            // Critical: allow virtual gestures and user taps to pass through unobstructed.
            setRootTouchable(false)

            val backdrop = backdropView ?: return@post
            val globe = globeView ?: return@post
            val transcript = transcriptText ?: return@post
            val caption = statusCaption ?: return@post

            backdrop.animate().alpha(0f).setDuration(220L).withEndAction {
                if (state == UltronOverlayState.ACTING) backdrop.visibility = View.GONE
            }.start()

            transcript.visibility = View.GONE
            caption.visibility = View.GONE

            val dm = service.resources.displayMetrics
            val targetScale = (ORB_SIZE_DP / HERO_SIZE_DP).coerceIn(0.15f, 1f)
            val dockX = dm.widthPixels * 0.5f - (ORB_SIZE_DP * density * 0.5f) - (16f * density)
            val dockY = -dm.heightPixels * 0.16f

            globe.setPulseMode(true)
            globe.setAudioLevel(0.25f)
            springTo(globe, DynamicAnimation.SCALE_X, targetScale)
            springTo(globe, DynamicAnimation.SCALE_Y, targetScale)
            springTo(globe, DynamicAnimation.TRANSLATION_X, dockX)
            springTo(globe, DynamicAnimation.TRANSLATION_Y, dockY)

            attachStopOrb(dockY)
            if (actionLabel.isNotBlank()) {
                globe.contentDescription = actionLabel
            }
        }
    }

    fun showResponding(
        message: String,
        spokenText: String = message,
        speak: Boolean = true,
        autoDismissMs: Long = AUTO_DISMISS_MS,
    ) {
        mainHandler.post {
            cancelAutoDismiss()
            stopVoiceCapture()
            ensureOverlayAttached()
            state = UltronOverlayState.RESPONDING
            setRootTouchable(true)
            removeStopOrb()

            val backdrop = backdropView ?: return@post
            val globe = globeView ?: return@post
            val transcript = transcriptText ?: return@post
            val caption = statusCaption ?: return@post

            backdrop.visibility = View.VISIBLE
            backdrop.animate().alpha(1f).setDuration(220L).start()

            val dm = service.resources.displayMetrics
            val compactScale = (ORB_SIZE_DP * 1.2f / HERO_SIZE_DP).coerceIn(0.2f, 1f)
            val dockX = dm.widthPixels * 0.5f - (ORB_SIZE_DP * 1.2f * density * 0.5f) - (16f * density)
            val dockY = -dm.heightPixels * 0.14f

            globe.setPulseMode(false)
            globe.setAudioLevel(if (speak) 0.35f else 0.05f)
            springTo(globe, DynamicAnimation.SCALE_X, compactScale)
            springTo(globe, DynamicAnimation.SCALE_Y, compactScale)
            springTo(globe, DynamicAnimation.TRANSLATION_X, dockX)
            springTo(globe, DynamicAnimation.TRANSLATION_Y, dockY)

            // Left-aligned editorial English response text (never overlaps docked globe)
            val sideMargin = (20f * density).toInt()
            val rightReserve = ((ORB_SIZE_DP * 1.2f + 36f) * density).toInt()
            (caption.layoutParams as? FrameLayout.LayoutParams)?.apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                leftMargin = sideMargin
                rightMargin = rightReserve
                topMargin = (-42f * density).toInt()
                caption.layoutParams = this
            }
            caption.gravity = Gravity.START
            caption.visibility = View.VISIBLE
            caption.text = "ULTRON"
            caption.setTextColor(COLOR_TEXT_PRIMARY)

            (transcript.layoutParams as? FrameLayout.LayoutParams)?.apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                leftMargin = sideMargin
                rightMargin = rightReserve
                topMargin = (8f * density).toInt()
                transcript.layoutParams = this
            }
            transcript.gravity = Gravity.START
            transcript.visibility = View.VISIBLE
            transcript.text = message.take(360)

            val manglishEnabled = service.getSharedPreferences(
                com.mobilerun.portal.ui.LocalAgentActivity.UI_PREFS,
                android.content.Context.MODE_PRIVATE,
            ).getBoolean(com.mobilerun.portal.ui.LocalAgentActivity.KEY_MANGLISH_VOICE, false)
            val engine = ensureVoiceEngine()
            engine.setManglishMode(manglishEnabled)

            if (speak && spokenText.isNotBlank()) {
                engine.speak(spokenText)
            }

            if (autoDismissMs > 0L) {
                val r = Runnable { dismiss() }
                autoDismissRunnable = r
                mainHandler.postDelayed(r, autoDismissMs)
            }
        }
    }

    fun dismiss() {
        mainHandler.post {
            cancelAutoDismiss()
            stopVoiceCapture()
            removeStopOrb()
            state = UltronOverlayState.HIDDEN
            val root = rootView ?: return@post
            rootView = null
            backdropView = null
            globeView = null
            transcriptText = null
            statusCaption = null
            rootParams = null
            runCatching { windowManager.removeView(root) }
        }
    }

    fun detach() {
        dismiss()
        runCatching { voiceEngine?.release() }
        voiceEngine = null
    }

    private fun ensureOverlayAttached() {
        if (rootView != null) return

        val container = FrameLayout(service).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }

        val backdrop = View(service).apply {
            setBackgroundColor(COLOR_BACKDROP)
            alpha = 0f
            setOnClickListener {
                if (state == UltronOverlayState.LISTENING || state == UltronOverlayState.RESPONDING) {
                    dismiss()
                }
            }
        }
        container.addView(
            backdrop,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val heroPx = (HERO_SIZE_DP * density).toInt()
        val globe = DotMatrixGlobeView(service)
        container.addView(
            globe,
            FrameLayout.LayoutParams(heroPx, heroPx, Gravity.CENTER),
        )

        val caption = TextView(service).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.18f
            setTextColor(COLOR_SIGNAL_RED)
            gravity = Gravity.CENTER
            text = "LISTENING…"
        }
        container.addView(
            caption,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                topMargin = (HERO_SIZE_DP * 0.5f * density + 20f * density).toInt()
            },
        )

        val transcript = TextView(service).apply {
            typeface = Typeface.SANS_SERIF
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(COLOR_TEXT_PRIMARY)
            gravity = Gravity.CENTER
            setPadding((28f * density).toInt(), 0, (28f * density).toInt(), 0)
            maxLines = 4
        }
        container.addView(
            transcript,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                topMargin = (HERO_SIZE_DP * 0.5f * density + 58f * density).toInt()
            },
        )

        val params = buildBaseLayoutParams(touchable = true)
        runCatching { windowManager.addView(container, params) }

        rootView = container
        backdropView = backdrop
        globeView = globe
        statusCaption = caption
        transcriptText = transcript
        rootParams = params
    }

    private fun attachStopOrb(dockY: Float) {
        removeStopOrb()
        val orbPx = (ORB_SIZE_DP * density).toInt()
        val stopTarget = View(service).apply {
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "Stop ULTRON"
            setOnClickListener {
                LocalAgentService.cancel(service)
                dismiss()
            }
        }
        val params = WindowManager.LayoutParams(
            orbPx,
            orbPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LOCK_SCREEN_FLAGS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            x = (16f * density).toInt()
            y = dockY.toInt()
        }
        runCatching {
            windowManager.addView(stopTarget, params)
            stopOrbView = stopTarget
            stopOrbParams = params
        }
    }

    private fun removeStopOrb() {
        val v = stopOrbView ?: return
        stopOrbView = null
        stopOrbParams = null
        runCatching { windowManager.removeView(v) }
    }

    private fun setRootTouchable(touchable: Boolean) {
        val root = rootView ?: return
        val params = rootParams ?: return
        params.flags = if (touchable) {
            LOCK_SCREEN_FLAGS or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        } else {
            LOCK_SCREEN_FLAGS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun buildBaseLayoutParams(touchable: Boolean): WindowManager.LayoutParams {
        val flags = if (touchable) {
            LOCK_SCREEN_FLAGS or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        } else {
            LOCK_SCREEN_FLAGS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun ensureVoiceEngine(): VoiceCommandEngine {
        voiceEngine?.let { return it }
        val engine = VoiceCommandEngine(
            context = service,
            onState = { voiceState -> mainHandler.post { handleVoiceState(voiceState) } },
            onSpeakingStateChanged = { speaking ->
                mainHandler.post {
                    globeView?.setPulseMode(speaking || state == UltronOverlayState.LISTENING || state == UltronOverlayState.ACTING)
                    globeView?.setAudioLevel(if (speaking) 0.55f else 0f)
                }
            },
        )
        engine.initTts()
        voiceEngine = engine
        return engine
    }

    private fun startVoiceCapture() {
        val engine = ensureVoiceEngine()
        if (!engine.isAvailable) {
            showResponding(service.getString(R.string.ultron_voice_unavailable), speak = false)
            return
        }
        engine.startListening()
    }

    private fun stopVoiceCapture() {
        runCatching { voiceEngine?.cancel() }
    }

    private fun handleVoiceState(voiceState: VoiceState) {
        if (state != UltronOverlayState.LISTENING) return
        when (voiceState) {
            is VoiceState.Listening -> {
                val normalized = ((voiceState.rmsDb + 2f) / 12f).coerceIn(0f, 1.4f)
                globeView?.setAudioLevel(normalized)
            }
            is VoiceState.Partial -> {
                transcriptText?.text = voiceState.text
            }
            is VoiceState.Recognized -> {
                val command = voiceState.command.trim()
                val providerManager = AIProviderManager(service)
                val providerId = providerManager.defaultProviderId
                if (providerId == null) {
                    showResponding("Configure an AI provider in ULTRON first.", speak = true)
                    return
                }
                showActing(command)
                LocalAgentService.start(service, command, providerId)
            }
            VoiceState.Cancelled -> dismiss()
            is VoiceState.Error -> showResponding(voiceState.message, speak = false, autoDismissMs = 2800L)
            VoiceState.Unavailable -> showResponding(
                service.getString(R.string.ultron_voice_unavailable),
                speak = false,
                autoDismissMs = 2800L,
            )
            VoiceState.Idle -> Unit
        }
    }

    private fun springTo(view: View, prop: DynamicAnimation.ViewProperty, target: Float) {
        SpringAnimation(view, prop, target).apply {
            spring.stiffness = SpringForce.STIFFNESS_LOW
            spring.dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
            start()
        }
    }

    private fun cancelAutoDismiss() {
        autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        autoDismissRunnable = null
    }

    companion object {
        private const val HERO_SIZE_DP = 220f
        private const val ORB_SIZE_DP = 52f
        private const val AUTO_DISMISS_MS = 4_000L

        private const val COLOR_BACKDROP = 0xD9050507.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF4F4F5.toInt()
        private const val COLOR_SIGNAL_RED = 0xFFE11D48.toInt()

        @Suppress("DEPRECATION")
        private val LOCK_SCREEN_FLAGS =
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
    }
}
