package com.mobilerun.portal.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.mobilerun.portal.service.MobilerunAccessibilityService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class GestureVector(
    val startX: Int,
    val startY: Int,
    val endX: Int,
    val endY: Int,
    val durationMs: Int,
)

data class TouchExecutionResult(
    val success: Boolean,
    val message: String,
    val timedOut: Boolean = false,
    val cancelled: Boolean = false,
    val throttled: Boolean = false,
)

/**
 * Pure-Kotlin coordinate validator, duplicate-tap debounce guard, and scroll geometry calculator.
 */
object VirtualTouchGeometry {
    const val DEFAULT_LONG_PRESS_MS = 650
    const val MIN_LONG_PRESS_MS = 300
    const val MAX_LONG_PRESS_MS = 2_000
    const val DEFAULT_SCROLL_DURATION_MS = 380
    const val DEFAULT_TAP_DEBOUNCE_MS = 250L
    private const val DUPLICATE_TAP_RADIUS_PX = 18

    fun validatePoint(x: Int, y: Int, screenWidth: Int, screenHeight: Int): String? {
        if (screenWidth <= 0 || screenHeight <= 0) return "Screen dimensions are unavailable."
        if (x !in 0 until screenWidth || y !in 0 until screenHeight) {
            return "Coordinates ($x, $y) are outside the screen (${screenWidth}x$screenHeight)."
        }
        return null
    }

    fun scrollVector(direction: String, screenWidth: Int, screenHeight: Int): GestureVector {
        require(screenWidth > 0 && screenHeight > 0) { "Screen dimensions are unavailable." }
        val midX = screenWidth / 2
        val midY = screenHeight / 2
        val top = (screenHeight * 0.25f).toInt().coerceIn(0, screenHeight - 1)
        val bottom = (screenHeight * 0.78f).toInt().coerceIn(0, screenHeight - 1)
        val left = (screenWidth * 0.15f).toInt().coerceIn(0, screenWidth - 1)
        val right = (screenWidth * 0.85f).toInt().coerceIn(0, screenWidth - 1)

        return when (direction.uppercase()) {
            // To reveal content below (scroll down), drag finger from bottom toward top.
            "DOWN" -> GestureVector(midX, bottom, midX, top, DEFAULT_SCROLL_DURATION_MS)
            "UP" -> GestureVector(midX, top, midX, bottom, DEFAULT_SCROLL_DURATION_MS)
            "RIGHT" -> GestureVector(right, midY, left, midY, DEFAULT_SCROLL_DURATION_MS)
            "LEFT" -> GestureVector(left, midY, right, midY, DEFAULT_SCROLL_DURATION_MS)
            else -> throw IllegalArgumentException("Unsupported scroll direction: $direction")
        }
    }

    class DuplicateTapGuard(
        private val minIntervalMs: Long = DEFAULT_TAP_DEBOUNCE_MS,
        private val radiusPx: Int = DUPLICATE_TAP_RADIUS_PX,
    ) {
        private var lastX = -1
        private var lastY = -1
        private var lastTimeMs = 0L

        @Synchronized
        fun shouldAllow(x: Int, y: Int, nowMs: Long): Boolean {
            if (lastTimeMs > 0L && nowMs - lastTimeMs < minIntervalMs) {
                val dx = kotlin.math.abs(x - lastX)
                val dy = kotlin.math.abs(y - lastY)
                if (dx <= radiusPx && dy <= radiusPx) {
                    return false
                }
            }
            lastX = x
            lastY = y
            lastTimeMs = nowMs
            return true
        }

        @Synchronized
        fun reset() {
            lastX = -1
            lastY = -1
            lastTimeMs = 0L
        }
    }
}

/**
 * Real Android Virtual Touch Controller backed by AccessibilityService.dispatchGesture()
 * with GestureResultCallback confirmation, strict timeouts, coordinate validation,
 * accidental duplicate-tap prevention, and verified app launching.
 */
class VirtualTouchController(
    private val service: MobilerunAccessibilityService,
    private val gestureTimeoutMs: Long = DEFAULT_GESTURE_TIMEOUT_MS,
    private val verifyTimeoutMs: Long = DEFAULT_APP_VERIFY_TIMEOUT_MS,
) {
    private val tapGuard = VirtualTouchGeometry.DuplicateTapGuard()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun tap(x: Int, y: Int, screenWidth: Int, screenHeight: Int): TouchExecutionResult {
        VirtualTouchGeometry.validatePoint(x, y, screenWidth, screenHeight)?.let {
            return TouchExecutionResult(false, it)
        }
        val now = System.currentTimeMillis()
        if (!tapGuard.shouldAllow(x, y, now)) {
            return TouchExecutionResult(
                success = false,
                message = "Duplicate tap at ($x, $y) prevented (too soon after previous tap).",
                throttled = true,
            )
        }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatchAndAwait(path, TAP_DURATION_MS, "Tap at ($x, $y)")
    }

    fun longPress(x: Int, y: Int, durationMs: Int, screenWidth: Int, screenHeight: Int): TouchExecutionResult {
        VirtualTouchGeometry.validatePoint(x, y, screenWidth, screenHeight)?.let {
            return TouchExecutionResult(false, it)
        }
        val safeDuration = durationMs.coerceIn(
            VirtualTouchGeometry.MIN_LONG_PRESS_MS,
            VirtualTouchGeometry.MAX_LONG_PRESS_MS,
        ).toLong()
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatchAndAwait(path, safeDuration, "Long press at ($x, $y) for ${safeDuration}ms")
    }

    fun swipe(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): TouchExecutionResult {
        VirtualTouchGeometry.validatePoint(startX, startY, screenWidth, screenHeight)?.let {
            return TouchExecutionResult(false, it)
        }
        VirtualTouchGeometry.validatePoint(endX, endY, screenWidth, screenHeight)?.let {
            return TouchExecutionResult(false, it)
        }
        val safeDuration = durationMs.coerceIn(
            LocalAgentActionParser.MIN_SWIPE_DURATION_MS,
            LocalAgentActionParser.MAX_SWIPE_DURATION_MS,
        ).toLong()
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        return dispatchAndAwait(path, safeDuration, "Swipe ($startX,$startY)->($endX,$endY)")
    }

    fun scroll(direction: String, screenWidth: Int, screenHeight: Int): TouchExecutionResult {
        val vector = VirtualTouchGeometry.scrollVector(direction, screenWidth, screenHeight)
        return swipe(vector.startX, vector.startY, vector.endX, vector.endY, vector.durationMs, screenWidth, screenHeight)
    }

    fun back(): TouchExecutionResult = performGlobal(AccessibilityService.GLOBAL_ACTION_BACK, "BACK")

    fun home(): TouchExecutionResult = performGlobal(AccessibilityService.GLOBAL_ACTION_HOME, "HOME")

    fun recents(): TouchExecutionResult = performGlobal(AccessibilityService.GLOBAL_ACTION_RECENTS, "RECENTS")

    fun openApp(packageName: String, label: String): TouchExecutionResult {
        if (MobilerunAccessibilityService.getInstance() !== service) {
            return TouchExecutionResult(false, "Accessibility service is disconnected.")
        }
        val pm = service.packageManager
        val launchIntent = pm.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } ?: if (packageName == "com.android.settings") {
            Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        } else {
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setPackage(packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }.takeIf { it.resolveActivity(pm) != null }
        }

        if (launchIntent == null) {
            return TouchExecutionResult(false, "$label ($packageName) has no launchable activity on this device.")
        }

        return try {
            service.startActivity(launchIntent)
            val deadline = System.currentTimeMillis() + verifyTimeoutMs
            var foregroundPkg: String? = null
            while (System.currentTimeMillis() < deadline) {
                foregroundPkg = readForegroundPackage()
                if (foregroundPkg.equals(packageName, ignoreCase = true)) {
                    return TouchExecutionResult(
                        success = true,
                        message = "Opened $label ($packageName) and verified it is in the foreground.",
                    )
                }
                Thread.sleep(POLL_INTERVAL_MS)
            }
            TouchExecutionResult(
                success = false,
                message = "Launch intent sent for $label ($packageName), but foreground app is '${foregroundPkg ?: "unknown"}'.",
                timedOut = true,
            )
        } catch (e: SecurityException) {
            TouchExecutionResult(false, "Permission denied while launching $label: ${e.message}")
        } catch (e: Exception) {
            TouchExecutionResult(false, "Failed to launch $label ($packageName): ${e.message}")
        }
    }

    private fun readForegroundPackage(): String? = runCatching {
        service.rootInActiveWindow?.packageName?.toString()
            ?: service.getPhoneState().packageName
    }.getOrNull()

    private fun performGlobal(actionId: Int, label: String): TouchExecutionResult {
        if (MobilerunAccessibilityService.getInstance() !== service) {
            return TouchExecutionResult(false, "Accessibility service is disconnected.")
        }
        return try {
            val ok = service.performGlobalAction(actionId)
            if (ok) {
                TouchExecutionResult(true, "Performed global action $label.")
            } else {
                TouchExecutionResult(false, "Android rejected global action $label.")
            }
        } catch (e: Exception) {
            TouchExecutionResult(false, "Global action $label failed: ${e.message}")
        }
    }

    private fun dispatchAndAwait(path: Path, durationMs: Long, label: String): TouchExecutionResult {
        if (MobilerunAccessibilityService.getInstance() !== service) {
            return TouchExecutionResult(false, "Accessibility service is disconnected.")
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val errorRef = AtomicReference<String?>(null)

        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                completed.set(true)
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                cancelled.set(true)
                latch.countDown()
            }
        }

        val dispatched = try {
            service.dispatchGesture(gesture, callback, mainHandler)
        } catch (e: Exception) {
            errorRef.set(e.message)
            false
        }

        if (!dispatched) {
            val detail = errorRef.get()?.let { ": $it" }.orEmpty()
            return TouchExecutionResult(false, "$label could not be dispatched$detail.")
        }

        val waitMs = (durationMs + gestureTimeoutMs).coerceAtMost(MAX_TOTAL_WAIT_MS)
        val finished = try {
            latch.await(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return TouchExecutionResult(false, "$label was interrupted.", cancelled = true)
        }

        return when {
            !finished -> TouchExecutionResult(false, "$label timed out waiting for confirmation.", timedOut = true)
            cancelled.get() -> TouchExecutionResult(false, "$label was cancelled by the system.", cancelled = true)
            completed.get() -> TouchExecutionResult(true, "$label confirmed.")
            else -> TouchExecutionResult(false, "$label did not confirm completion.")
        }
    }

    companion object {
        private const val TAP_DURATION_MS = 60L
        private const val DEFAULT_GESTURE_TIMEOUT_MS = 3_000L
        private const val DEFAULT_APP_VERIFY_TIMEOUT_MS = 4_000L
        private const val MAX_TOTAL_WAIT_MS = 10_000L
        private const val POLL_INTERVAL_MS = 200L
    }
}
