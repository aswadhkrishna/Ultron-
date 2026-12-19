package com.mobilerun.portal.ai

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.mobilerun.portal.api.ApiResponse
import com.mobilerun.portal.service.ActionDispatcher
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.service.UltronCaptureService
import org.json.JSONObject
import java.io.ByteArrayOutputStream

data class LocalAgentObservation(
    val accessibilityJson: String,
    val screenshotJpegBase64: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val screenContext: ScreenContext? = null,
    val installedApps: List<InstalledApp> = emptyList(),
    val semanticDomText: String = "",
    val semanticNodes: List<SemanticDomNode> = emptyList(),
    val ocrText: String = "",
    val usedOcrFallback: Boolean = false,
)

data class ActionExecutionOutcome(
    val success: Boolean,
    val message: String,
    val targetAppNotInstalled: Boolean = false,
)

class LocalAgentDeviceControl(
    private val accessibilityService: MobilerunAccessibilityService,
    private val touchController: VirtualTouchController = VirtualTouchController(accessibilityService),
) {
    @Volatile
    private var cachedInstalledApps: List<InstalledApp>? = null
    @Volatile
    private var lastSemanticSnapshot: SemanticDomSnapshot? = null

    fun observe(
        includeScreenshot: Boolean = false,
        previousSignature: String = "",
        screenStuck: Boolean = false,
    ): LocalAgentObservation {
        requireConnected()
        val dispatcher = accessibilityService.getActionDispatcher()
        val bounds = accessibilityService.getScreenBounds()
        val stateJson = when (val result = dispatcher.dispatch("state", JSONObject().put("filter", true))) {
            is ApiResponse.RawObject -> result.json.toString()
            is ApiResponse.Error -> throw IllegalStateException(deviceError(result.message))
            else -> throw IllegalStateException("Could not read the current accessibility state.")
        }

        var captureSource = CaptureSource.ACCESSIBILITY_TREE_ONLY
        var screenshotBase64 = ""
        var secureWindowBlocked = false

        if (includeScreenshot) {
            // 1. Prefer live consented MediaProjection frame (zero extra permission prompts).
            val liveProjectionFrame = if (UltronCaptureService.isActive()) {
                UltronCaptureService.getLatestJpegBase64()
            } else {
                null
            }
            if (!liveProjectionFrame.isNullOrBlank()) {
                screenshotBase64 = liveProjectionFrame
                captureSource = CaptureSource.MEDIA_PROJECTION
            } else {
                // 2. Fall back to AccessibilityService screenshot (API 30+).
                when (val result = dispatcher.dispatch("screenshot", JSONObject().put("hideOverlay", true))) {
                    is ApiResponse.Text -> {
                        val compressed = compactScreenshotBytes(result.data)
                        screenshotBase64 = Base64.encodeToString(compressed, Base64.NO_WRAP)
                        UltronCaptureService.publishExternalPreview(compressed)
                        captureSource = CaptureSource.ACCESSIBILITY_API30
                    }
                    is ApiResponse.Error -> {
                        if (ScreenPerceptionParser.isSecureWindowError(result.message)) {
                            secureWindowBlocked = true
                        }
                        // Continue with accessibility tree so tasks don't die on protected screens
                        captureSource = CaptureSource.ACCESSIBILITY_TREE_ONLY
                    }
                    else -> {
                        captureSource = CaptureSource.ACCESSIBILITY_TREE_ONLY
                    }
                }
            }
        }

        val screenContext = ScreenPerceptionParser.parseStateJson(
            stateJson = stateJson,
            screenWidth = bounds.width(),
            screenHeight = bounds.height(),
            captureSource = captureSource,
            secureWindowBlocked = secureWindowBlocked,
        )

        // Privacy rule: never send screenshots of detected sensitive apps/password screens to external AI.
        val safeScreenshot = if (screenContext.secureWindowBlocked ||
            PrivacyRedactor.isLikelySensitiveApp(screenContext.packageName)
        ) {
            ""
        } else {
            screenshotBase64
        }

        val apps = loadInstalledApps()
        val semanticSnapshot = runCatching {
            SemanticDomSerializer.captureFromRoot(accessibilityService.rootInActiveWindow)
        }.getOrElse {
            val fallbackNodes = SemanticDomSerializer.fromElements(screenContext.elements)
            SemanticDomSnapshot(fallbackNodes, SemanticDomSerializer.format(fallbackNodes))
        }
        lastSemanticSnapshot = semanticSnapshot

        val isSecure = screenContext.secureWindowBlocked ||
            PrivacyRedactor.isLikelySensitiveApp(screenContext.packageName)
        val shouldRunOcr = !includeScreenshot && OcrFallbackPolicy.shouldTriggerOcr(
            meaningfulNodeCount = semanticSnapshot.nodes.size,
            previousSignature = previousSignature,
            currentSignature = screenContext.signature,
            screenStuck = screenStuck,
            isSecureWindow = isSecure,
        )
        val ocrItems = if (shouldRunOcr) {
            runCatching { MlKitOcrFallback.captureAndRecognize(accessibilityService) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val ocrText = OcrResultFormatter.format(ocrItems)

        val formattedContext = if (semanticSnapshot.formattedText.isNotBlank()) {
            buildString {
                appendLine("App: ${screenContext.appName.ifBlank { "unknown" }} (${screenContext.packageName}) | ${bounds.width()}x${bounds.height()}")
                if (screenContext.keyboardVisible) appendLine("Keyboard: visible")
                if (screenContext.secureWindowBlocked) appendLine("Notice: Secure window — screenshot/OCR withheld.")
                if (screenContext.containsSensitiveContent) appendLine("Notice: Sensitive field(s) redacted.")
                appendLine("UI Elements:")
                appendLine(semanticSnapshot.formattedText)
                if (ocrText.isNotBlank()) {
                    appendLine()
                    appendLine(ocrText)
                }
            }.trimEnd()
        } else {
            buildString {
                appendLine(screenContext.formatForPrompt(MAX_ACCESSIBILITY_CONTEXT_CHARS))
                if (ocrText.isNotBlank()) {
                    appendLine()
                    appendLine(ocrText)
                }
            }.trimEnd()
        }

        return LocalAgentObservation(
            accessibilityJson = formattedContext,
            screenshotJpegBase64 = safeScreenshot,
            screenWidth = bounds.width(),
            screenHeight = bounds.height(),
            screenContext = screenContext,
            installedApps = apps,
            semanticDomText = semanticSnapshot.formattedText,
            semanticNodes = semanticSnapshot.nodes,
            ocrText = ocrText,
            usedOcrFallback = ocrItems.isNotEmpty(),
        )
    }

    fun execute(action: LocalAgentAction): String = executeWithOutcome(action).message

    fun executeWithOutcome(action: LocalAgentAction): ActionExecutionOutcome {
        requireConnected()
        val bounds = accessibilityService.getScreenBounds()
        val dispatcher = accessibilityService.getActionDispatcher()

        return when (action) {
            is LocalAgentAction.Tap -> {
                val res = touchController.tap(action.x, action.y, bounds.width(), bounds.height())
                ActionExecutionOutcome(res.success, res.message)
            }

            is LocalAgentAction.LongPress -> {
                val res = touchController.longPress(
                    action.x,
                    action.y,
                    action.durationMs,
                    bounds.width(),
                    bounds.height(),
                )
                ActionExecutionOutcome(res.success, res.message)
            }

            is LocalAgentAction.Swipe -> {
                val res = touchController.swipe(
                    action.startX,
                    action.startY,
                    action.endX,
                    action.endY,
                    action.durationMs,
                    bounds.width(),
                    bounds.height(),
                )
                ActionExecutionOutcome(res.success, res.message)
            }

            is LocalAgentAction.Scroll -> {
                val res = touchController.scroll(action.direction, bounds.width(), bounds.height())
                ActionExecutionOutcome(res.success, res.message)
            }

            is LocalAgentAction.Back -> {
                val res = touchController.back()
                ActionExecutionOutcome(res.success, res.message)
            }

            is LocalAgentAction.Home -> {
                val res = touchController.home()
                ActionExecutionOutcome(res.success, res.message)
            }

            is LocalAgentAction.OpenApp -> {
                val apps = loadInstalledApps()
                val query = action.packageName ?: action.appQuery
                when (val resolution = AppLaunchResolver.resolve(query, apps)) {
                    is AppResolution.Found -> {
                        val res = touchController.openApp(resolution.app.packageName, resolution.app.label)
                        ActionExecutionOutcome(res.success, res.message)
                    }
                    is AppResolution.Ambiguous -> {
                        val names = resolution.candidates.joinToString(", ") { "${it.label} (${it.packageName})" }
                        ActionExecutionOutcome(
                            success = false,
                            message = "Multiple apps match '${action.appQuery}': $names. Specify the exact packageName.",
                        )
                    }
                    is AppResolution.NotInstalled -> {
                        // Also try secondary appQuery if packageName missed
                        val fallback = if (action.packageName != null && action.appQuery != action.packageName) {
                            AppLaunchResolver.resolve(action.appQuery, apps)
                        } else {
                            resolution
                        }
                        if (fallback is AppResolution.Found) {
                            val res = touchController.openApp(fallback.app.packageName, fallback.app.label)
                            ActionExecutionOutcome(res.success, res.message)
                        } else {
                            ActionExecutionOutcome(
                                success = false,
                                message = "'${action.appQuery}' is not installed on this device.",
                                targetAppNotInstalled = true,
                            )
                        }
                    }
                }
            }

            is LocalAgentAction.TypeText -> {
                val result = dispatcher.dispatch(
                    "keyboard/input",
                    JSONObject()
                        .put("base64_text", Base64.encodeToString(action.text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                        .put("clear", action.clear),
                    ActionDispatcher.Origin.WEBSOCKET_LOCAL,
                )
                when (result) {
                    is ApiResponse.Error -> ActionExecutionOutcome(false, deviceError(result.message))
                    is ApiResponse.Success -> ActionExecutionOutcome(true, result.data.toString())
                    else -> ActionExecutionOutcome(false, "The device did not confirm text input.")
                }
            }

            is LocalAgentAction.PressKey -> {
                when (action.key) {
                    "BACK" -> touchController.back().let { ActionExecutionOutcome(it.success, it.message) }
                    "HOME" -> touchController.home().let { ActionExecutionOutcome(it.success, it.message) }
                    "RECENTS" -> touchController.recents().let { ActionExecutionOutcome(it.success, it.message) }
                    else -> {
                        val result = dispatcher.dispatch(
                            "keyboard/key",
                            JSONObject().put("key_code", keyCode(action.key)),
                            ActionDispatcher.Origin.WEBSOCKET_LOCAL,
                        )
                        when (result) {
                            is ApiResponse.Error -> ActionExecutionOutcome(false, deviceError(result.message))
                            is ApiResponse.Success -> ActionExecutionOutcome(true, result.data.toString())
                            else -> ActionExecutionOutcome(false, "The device did not confirm the key press.")
                        }
                    }
                }
            }

            is LocalAgentAction.ClickNode -> {
                val snapshot = lastSemanticSnapshot
                val meta = snapshot?.nodeByIndex(action.index)
                val liveNode = snapshot?.liveNodeByIndex(action.index)
                val directOk = runCatching {
                    liveNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                }.getOrDefault(false)
                if (directOk) {
                    ActionExecutionOutcome(true, "Clicked node #${action.index} (${meta?.label.orEmpty()}) directly.")
                } else if (meta != null) {
                    val res = touchController.tap(meta.centerX, meta.centerY, bounds.width(), bounds.height())
                    ActionExecutionOutcome(
                        res.success,
                        "Node #${action.index} refused direct click; fallback tap: ${res.message}",
                    )
                } else {
                    ActionExecutionOutcome(false, "Node #${action.index} was not found in the current UI tree.")
                }
            }

            is LocalAgentAction.SetTextNode -> {
                val snapshot = lastSemanticSnapshot
                val meta = snapshot?.nodeByIndex(action.index)
                val liveNode = snapshot?.liveNodeByIndex(action.index)
                val directOk = runCatching {
                    if (liveNode != null) {
                        val args = Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
                        }
                        liveNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    } else {
                        false
                    }
                }.getOrDefault(false)
                if (directOk) {
                    ActionExecutionOutcome(true, "Set text on node #${action.index} directly.")
                } else if (meta != null) {
                    val tapRes = touchController.tap(meta.centerX, meta.centerY, bounds.width(), bounds.height())
                    if (!tapRes.success) {
                        ActionExecutionOutcome(false, "Node #${action.index} refused set_text and focus tap failed: ${tapRes.message}")
                    } else {
                        val result = dispatcher.dispatch(
                            "keyboard/input",
                            JSONObject()
                                .put("base64_text", Base64.encodeToString(action.text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                                .put("clear", true),
                            ActionDispatcher.Origin.WEBSOCKET_LOCAL,
                        )
                        when (result) {
                            is ApiResponse.Error -> ActionExecutionOutcome(false, deviceError(result.message))
                            is ApiResponse.Success -> ActionExecutionOutcome(true, "Set text on node #${action.index} via fallback input.")
                            else -> ActionExecutionOutcome(false, "Fallback text input did not confirm.")
                        }
                    }
                } else {
                    ActionExecutionOutcome(false, "Node #${action.index} was not found in the current UI tree.")
                }
            }

            is LocalAgentAction.AskUser -> ActionExecutionOutcome(true, action.question)
            is LocalAgentAction.Finish -> ActionExecutionOutcome(action.success, action.summary)
        }
    }

    fun getInstalledApps(): List<InstalledApp> = loadInstalledApps()

    fun refreshInstalledApps(): List<InstalledApp> {
        cachedInstalledApps = null
        return loadInstalledApps()
    }

    private fun loadInstalledApps(): List<InstalledApp> {
        cachedInstalledApps?.let { return it }
        return try {
            val pm = accessibilityService.packageManager
            val intent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            val apps = resolved.mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
                InstalledApp(pkg, label)
            }.distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
            cachedInstalledApps = apps
            apps
        } catch (_: Exception) {
            emptyList()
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

    private fun compactScreenshotBytes(base64: String): ByteArray {
        val source = Base64.decode(base64, Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(source, 0, source.size)
            ?: throw IllegalStateException("Could not decode the screen capture.")
        source.fill(0)
        val scale = minOf(1f, MAX_SCREEN_EDGE.toFloat() / maxOf(bitmap.width, bitmap.height).coerceAtLeast(1))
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
                output.toByteArray()
            }
        } finally {
            resized.recycle()
        }
    }

    companion object {
        private const val MAX_SCREEN_EDGE = 1024
        private const val JPEG_QUALITY = 72
        private const val MAX_ACCESSIBILITY_CONTEXT_CHARS = 12_000
    }
}
