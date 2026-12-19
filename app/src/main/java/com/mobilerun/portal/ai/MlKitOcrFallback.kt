package com.mobilerun.portal.ai

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class OcrTextItem(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    fun formatLine(index: Int): String {
        val safe = text.replace('\n', ' ').trim().take(80)
        return "[O$index] \"$safe\" ($left,$top,$right,$bottom)"
    }
}

object OcrResultFormatter {
    const val MAX_LINES = 80
    const val MAX_CHARS = 4_000

    fun format(items: List<OcrTextItem>, maxChars: Int = MAX_CHARS): String = buildString {
        if (items.isEmpty()) return@buildString
        appendLine("On-device OCR text (fallback):")
        items.take(MAX_LINES).forEachIndexed { idx, item ->
            val line = item.formatLine(idx + 1)
            if (length + line.length + 1 > maxChars) {
                appendLine("... (additional OCR lines omitted)")
                return@buildString
            }
            appendLine(line)
        }
    }.trimEnd()
}

/**
 * Zero-image-token OCR fallback using API 30+ AccessibilityService.takeScreenshot()
 * and offline Google ML Kit Text Recognition. Never persists bitmaps to disk and
 * recycles them immediately after inference.
 */
object MlKitOcrFallback {
    private const val SCREENSHOT_TIMEOUT_MS = 3_000L
    private const val OCR_TIMEOUT_MS = 4_000L

    fun captureAndRecognize(service: AccessibilityService): List<OcrTextItem> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val bitmap = takeInMemoryBitmap(service) ?: return emptyList()
        return try {
            recognizeBitmap(bitmap)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun takeInMemoryBitmap(service: AccessibilityService): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        val bitmapRef = AtomicReference<Bitmap?>(null)
        return try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hw != null) {
                                val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                                hw.recycle()
                                bitmapRef.set(soft)
                            }
                        } catch (_: Exception) {
                            bitmapRef.set(null)
                        } finally {
                            buffer.close()
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                },
            )
            latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            bitmapRef.get()
        } catch (_: Exception) {
            null
        }
    }

    private fun recognizeBitmap(bitmap: Bitmap): List<OcrTextItem> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Text?>(null)
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    resultRef.set(result)
                    latch.countDown()
                }
                .addOnFailureListener {
                    latch.countDown()
                }
            latch.await(OCR_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val textResult = resultRef.get() ?: return emptyList()
            val items = mutableListOf<OcrTextItem>()
            for (block in textResult.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val raw = line.text.trim()
                    if (raw.isEmpty()) continue
                    val safe = PrivacyRedactor.redactText(raw)
                    items += OcrTextItem(
                        text = safe,
                        left = box.left,
                        top = box.top,
                        right = box.right,
                        bottom = box.bottom,
                    )
                }
            }
            items
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { recognizer.close() }
        }
    }
}
