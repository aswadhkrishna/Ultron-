package com.mobilerun.portal.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.view.KeyEvent
import com.mobilerun.portal.api.ApiResponse
import com.mobilerun.portal.service.ActionDispatcher
import com.mobilerun.portal.service.MobilerunAccessibilityService
import org.json.JSONObject
import java.io.ByteArrayOutputStream

data class LocalAgentObservation(
    val accessibilityJson: String,
    val screenshotJpegBase64: String,
    val screenWidth: Int,
    val screenHeight: Int,
)

class LocalAgentDeviceControl(
    private val accessibilityService: MobilerunAccessibilityService,
) {
    fun observe(): LocalAgentObservation {
        requireConnected()
        val dispatcher = accessibilityService.getActionDispatcher()
        val state = when (val result = dispatcher.dispatch("state", JSONObject())) {
            is ApiResponse.RawObject -> result.json.toString()
            is ApiResponse.Error -> throw IllegalStateException(deviceError(result.message))
            else -> throw IllegalStateException("Could not read the current accessibility state.")
        }
        val screenshotBase64 = when (
            val result = dispatcher.dispatch("screenshot", JSONObject().put("hideOverlay", true))
        ) {
            is ApiResponse.Text -> result.data
            is ApiResponse.Error -> throw IllegalStateException(deviceError(result.message))
            else -> throw IllegalStateException("Could not capture the current screen.")
        }
        val bounds = accessibilityService.getScreenBounds()
        return LocalAgentObservation(
            accessibilityJson = state.take(MAX_ACCESSIBILITY_CONTEXT_CHARS),
            screenshotJpegBase64 = compactScreenshot(screenshotBase64),
            screenWidth = bounds.width(),
            screenHeight = bounds.height(),
        )
    }

    fun execute(action: LocalAgentAction): String {
        requireConnected()
        val dispatcher = accessibilityService.getActionDispatcher()
        val result = when (action) {
            is LocalAgentAction.Tap -> dispatcher.dispatch(
                "tap",
                JSONObject().put("x", action.x).put("y", action.y),
                ActionDispatcher.Origin.WEBSOCKET_LOCAL,
            )

            is LocalAgentAction.Swipe -> dispatcher.dispatch(
                "swipe",
                JSONObject()
                    .put("startX", action.startX)
                    .put("startY", action.startY)
                    .put("endX", action.endX)
                    .put("endY", action.endY)
                    .put("duration", action.durationMs),
                ActionDispatcher.Origin.WEBSOCKET_LOCAL,
            )

            is LocalAgentAction.TypeText -> dispatcher.dispatch(
                "keyboard/input",
                JSONObject()
                    .put("base64_text", Base64.encodeToString(action.text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                    .put("clear", action.clear),
                ActionDispatcher.Origin.WEBSOCKET_LOCAL,
            )

            is LocalAgentAction.PressKey -> dispatcher.dispatch(
                "keyboard/key",
                JSONObject().put("key_code", keyCode(action.key)),
                ActionDispatcher.Origin.WEBSOCKET_LOCAL,
            )

            is LocalAgentAction.Finish -> return action.summary
        }
        return when (result) {
            is ApiResponse.Error -> throw IllegalStateException(deviceError(result.message))
            is ApiResponse.Success -> "Action completed."
            else -> throw IllegalStateException("The device did not confirm the action.")
        }
    }

    private fun keyCode(key: String): Int = when (key) {
        "BACK" -> KeyEvent.KEYCODE_BACK
        "HOME" -> KeyEvent.KEYCODE_HOME
        "RECENTS" -> KeyEvent.KEYCODE_APP_SWITCH
        "ENTER" -> KeyEvent.KEYCODE_ENTER
        "TAB" -> KeyEvent.KEYCODE_TAB
        "DELETE" -> KeyEvent.KEYCODE_DEL
        else -> throw IllegalArgumentException("Unsupported key action.")
    }

    private fun requireConnected() {
        check(MobilerunAccessibilityService.getInstance() === accessibilityService) {
            "Accessibility service disconnected. Local agent stopped."
        }
    }

    private fun deviceError(message: String): String =
        if (message.contains("permission_denied", ignoreCase = true)) {
            "Screen capture permission was denied. Allow screen capture and retry."
        } else {
            message
    }

    private fun compactScreenshot(base64: String): String {
        val source = Base64.decode(base64, Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(source, 0, source.size)
            ?: throw IllegalStateException("Could not decode the screen capture.")
        source.fill(0)
        val scale = minOf(1f, MAX_SCREEN_EDGE.toFloat() / maxOf(bitmap.width, bitmap.height))
        val resized = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            ).also { bitmap.recycle() }
        } else {
            bitmap
        }
        return try {
            ByteArrayOutputStream().use { output ->
                check(resized.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
                    "Could not compress the screen capture."
                }
                Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
            }
        } finally {
            resized.recycle()
        }
    }

    companion object {
        private const val MAX_SCREEN_EDGE = 1024
        private const val JPEG_QUALITY = 72
        private const val MAX_ACCESSIBILITY_CONTEXT_CHARS = 18_000
    }
}
