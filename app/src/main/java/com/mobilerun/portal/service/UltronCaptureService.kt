package com.mobilerun.portal.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import com.mobilerun.portal.BuildConfig
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.mobilerun.portal.R
import com.mobilerun.portal.ai.ScreenCaptureState
import com.mobilerun.portal.ui.LocalAgentActivity
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated foreground service (type = mediaProjection) that manages user-consented
 * real-time screen capture for Ultron 2.0 visual perception.
 *
 * Privacy guarantees:
 * - Only starts after explicit Android MediaProjection consent.
 * - Keeps only the latest resized frame in memory (never written to disk).
 * - Immediately tears down projection and clears memory when stopped or revoked.
 */
class UltronCaptureService : Service() {
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var captureWidth = 0
    private var captureHeight = 0

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    captureStateLive.postValue(ScreenCaptureState.Revoked("Screen capture permission was denied."))
                    stopSelf()
                    return START_NOT_STICKY
                }
                startProjectionForeground()
                startProjection(resultCode, resultData)
            }
            ACTION_STOP -> {
                tearDownProjection(ScreenCaptureState.Revoked("Screen capture stopped by user."))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        tearDownProjection(
            if (captureStateLive.value is ScreenCaptureState.Active) {
                ScreenCaptureState.Revoked("Screen capture ended.")
            } else {
                captureStateLive.value ?: ScreenCaptureState.NotGranted
            },
        )
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun startProjectionForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        tearDownProjection(null)
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = manager.getMediaProjection(resultCode, data)
            if (projection == null) {
                captureStateLive.postValue(ScreenCaptureState.Error("MediaProjection unavailable."))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }

            val thread = HandlerThread("UltronCaptureThread").apply { start() }
            val handler = Handler(thread.looper)
            captureThread = thread
            captureHandler = handler

            val metrics = resolveDisplayMetrics()
            val scale = minOf(1f, MAX_CAPTURE_EDGE.toFloat() / maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1))
            captureWidth = (metrics.widthPixels * scale).toInt().coerceAtLeast(1)
            captureHeight = (metrics.heightPixels * scale).toInt().coerceAtLeast(1)

            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped/revoked by system or user")
                    tearDownProjection(ScreenCaptureState.Revoked("Screen capture permission was revoked."))
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }, handler)

            val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r ->
                val image = try {
                    r.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return@setOnImageAvailableListener
                try {
                    val bitmap = imageToBitmap(image, captureWidth, captureHeight) ?: return@setOnImageAvailableListener
                    updateLatestFrame(bitmap)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to process captured frame: ${e.message}")
                } finally {
                    try {
                        image.close()
                    } catch (_: Exception) {
                    }
                }
            }, handler)

            val display = projection.createVirtualDisplay(
                "ultron-perception",
                captureWidth,
                captureHeight,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler,
            )

            mediaProjection = projection
            imageReader = reader
            virtualDisplay = display
            captureStateLive.postValue(ScreenCaptureState.Active)
            Log.i(TAG, "Ultron MediaProjection capture started (${captureWidth}x$captureHeight)")
        } catch (e: SecurityException) {
            Log.e(TAG, "MediaProjection permission denied", e)
            tearDownProjection(ScreenCaptureState.Error("Screen capture permission denied: ${e.message}"))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaProjection", e)
            tearDownProjection(ScreenCaptureState.Error("Failed to start screen capture: ${e.message}"))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun imageToBitmap(image: android.media.Image, targetWidth: Int, targetHeight: Int): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0) return null
        val rowPadding = rowStride - pixelStride * targetWidth
        val paddedWidth = targetWidth + (rowPadding / pixelStride).coerceAtLeast(0)
        val raw = Bitmap.createBitmap(paddedWidth, targetHeight, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buffer)
        return if (rowPadding == 0) {
            raw
        } else {
            val cropped = Bitmap.createBitmap(raw, 0, 0, targetWidth, targetHeight)
            raw.recycle()
            cropped
        }
    }

    private fun tearDownProjection(newState: ScreenCaptureState?) {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        clearLatestFrame()
        if (newState != null) {
            captureStateLive.postValue(newState)
        }
    }

    private fun resolveDisplayMetrics(): DisplayMetrics {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return metrics
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.ultron_capture_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, LocalAgentActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, UltronCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.ultron_capture_notification_title))
            .setContentText(getString(R.string.ultron_capture_notification_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.ultron_stop_capture),
                stopIntent,
            )
            .build()
    }

    companion object {
        private const val TAG = "UltronCaptureService"
        private const val CHANNEL_ID = "ultron_capture_channel"
        private const val NOTIFICATION_ID = 4200
        private const val MAX_CAPTURE_EDGE = 1024
        private const val JPEG_QUALITY = 72
        private const val MIN_PREVIEW_PUBLISH_MS = 450L

        val ACTION_START = "${BuildConfig.APPLICATION_ID}.ultron.CAPTURE_START"
        val ACTION_STOP = "${BuildConfig.APPLICATION_ID}.ultron.CAPTURE_STOP"
        const val EXTRA_RESULT_CODE = "ultron_result_code"
        const val EXTRA_RESULT_DATA = "ultron_result_data"

        @Volatile
        private var instance: UltronCaptureService? = null
        @Volatile
        private var lastPreviewPublishMs = 0L

        private val latestJpegBytes = AtomicReference<ByteArray?>(null)
        private val captureStateLive = MutableLiveData<ScreenCaptureState>(ScreenCaptureState.NotGranted)
        val captureState: LiveData<ScreenCaptureState> = captureStateLive

        private val previewFrameLive = MutableLiveData<ByteArray?>(null)
        val previewFrame: LiveData<ByteArray?> = previewFrameLive

        fun isActive(): Boolean = captureStateLive.value is ScreenCaptureState.Active && instance != null

        fun getLatestJpegBase64(): String? {
            val bytes = latestJpegBytes.get() ?: return null
            return Base64.encodeToString(bytes, Base64.NO_WRAP)
        }

        fun publishExternalPreview(jpegBytes: ByteArray?) {
            if (jpegBytes == null) {
                previewFrameLive.postValue(null)
            } else {
                previewFrameLive.postValue(jpegBytes)
            }
        }

        fun updateLatestFrame(bitmap: Bitmap) {
            try {
                ByteArrayOutputStream().use { out ->
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                        val bytes = out.toByteArray()
                        latestJpegBytes.set(bytes)
                        val now = System.currentTimeMillis()
                        if (now - lastPreviewPublishMs >= MIN_PREVIEW_PUBLISH_MS) {
                            lastPreviewPublishMs = now
                            previewFrameLive.postValue(bytes)
                        }
                    }
                }
            } finally {
                bitmap.recycle()
            }
        }

        fun clearLatestFrame() {
            latestJpegBytes.set(null)
            previewFrameLive.postValue(null)
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, UltronCaptureService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            if (instance != null) {
                context.startService(Intent(context, UltronCaptureService::class.java).setAction(ACTION_STOP))
            } else {
                clearLatestFrame()
                captureStateLive.postValue(ScreenCaptureState.NotGranted)
            }
        }
    }
}
