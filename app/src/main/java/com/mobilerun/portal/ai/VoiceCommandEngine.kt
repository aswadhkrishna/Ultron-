package com.mobilerun.portal.ai

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Normalizes voice transcripts before forwarding them to the autonomous planner.
 */
object VoiceCommandParser {
    private val wakePrefix = Regex(
        """^\s*(?:(?:hey|ok|okay|yo)\s+)?ultron[\s,.:;!\-]*""",
        RegexOption.IGNORE_CASE,
    )

    fun normalizeCommand(rawTranscript: String): String {
        val stripped = rawTranscript.replace(wakePrefix, "").trim()
        return stripped.replace(Regex("""\s+"""), " ")
    }

    fun isCancelPhrase(rawTranscript: String): Boolean {
        val lower = normalizeCommand(rawTranscript).lowercase()
        return lower == "cancel" || lower == "stop" || lower == "abort" || lower == "never mind"
    }
}

sealed class VoiceState {
    object Idle : VoiceState()
    data class Listening(val rmsDb: Float = 0f) : VoiceState()
    data class Partial(val text: String) : VoiceState()
    data class Recognized(val command: String) : VoiceState()
    object Cancelled : VoiceState()
    data class Error(val message: String) : VoiceState()
    object Unavailable : VoiceState()
}

/**
 * Push-to-talk speech input and spoken status feedback for Ultron 2.0.
 * Strictly foreground/user-initiated; never records audio in the background.
 */
class VoiceCommandEngine(
    private val context: Context,
    private val onState: (VoiceState) -> Unit,
) {
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var active = false

    val isAvailable: Boolean
        get() = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)

    fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                runCatching { tts?.language = Locale.getDefault() }
            }
        }
    }

    fun speak(message: String) {
        if (!ttsReady || message.isBlank()) return
        runCatching {
            tts?.speak(message.take(280), TextToSpeech.QUEUE_FLUSH, null, "ultron-${System.nanoTime()}")
        }
    }

    fun startListening() {
        if (!isAvailable) {
            onState(VoiceState.Unavailable)
            return
        }
        cancel()
        val sr = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
        recognizer = sr
        active = true
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                onState(VoiceState.Listening(0f))
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) {
                if (active) onState(VoiceState.Listening(rmsdB))
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                if (!active) return
                active = false
                if (error == SpeechRecognizer.ERROR_CLIENT) {
                    onState(VoiceState.Cancelled)
                } else {
                    onState(VoiceState.Error(describeError(error)))
                }
            }

            override fun onResults(results: Bundle?) {
                if (!active) return
                active = false
                val best = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (best.isEmpty()) {
                    onState(VoiceState.Error("No speech detected. Try again."))
                } else if (VoiceCommandParser.isCancelPhrase(best)) {
                    onState(VoiceState.Cancelled)
                } else {
                    val normalized = VoiceCommandParser.normalizeCommand(best)
                    if (normalized.isEmpty()) {
                        onState(VoiceState.Error("Command was empty after wake phrase."))
                    } else {
                        onState(VoiceState.Recognized(normalized))
                    }
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!active) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) {
                    onState(VoiceState.Partial(VoiceCommandParser.normalizeCommand(text).ifEmpty { text }))
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            active = false
            onState(VoiceState.Error("Voice input failed: ${e.message ?: "unknown error"}"))
        }
    }

    fun stopListening() {
        runCatching { recognizer?.stopListening() }
    }

    fun cancel() {
        active = false
        val old = recognizer
        recognizer = null
        if (old != null) {
            runCatching { old.cancel() }
            runCatching { old.destroy() }
        }
    }

    fun release() {
        cancel()
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
    }

    private fun describeError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Network error during speech recognition."
        SpeechRecognizer.ERROR_NO_MATCH -> "Could not understand that command."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy. Wait a moment."
        SpeechRecognizer.ERROR_SERVER -> "Speech service error. Try again."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard."
        else -> "Voice recognition failed (code $code)."
    }
}
