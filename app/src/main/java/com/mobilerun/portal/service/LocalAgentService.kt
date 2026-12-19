package com.mobilerun.portal.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import com.mobilerun.portal.BuildConfig
import com.mobilerun.portal.R
import com.mobilerun.portal.ai.AIConnectionTester
import com.mobilerun.portal.ai.AIProviderManager
import com.mobilerun.portal.ai.AIProviderTarget
import com.mobilerun.portal.ai.ExecutionStepRecord
import com.mobilerun.portal.ai.LocalAgentDeviceControl
import com.mobilerun.portal.ai.LocalAgentEngine
import com.mobilerun.portal.ai.LocalAgentExecutionPolicy
import com.mobilerun.portal.ai.LocalAgentRunState
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.ui.LocalAgentActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class LocalAgentService : Service() {
    private lateinit var providerManager: AIProviderManager
    private lateinit var notificationManager: NotificationManager
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var runJob: Job? = null
    @Volatile
    private var cancelRequested = false
    @Volatile
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        providerManager = AIProviderManager(this)
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_CANCEL -> cancelRun()
            ACTION_START -> startRun(intent)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        pendingConfirmation?.complete(false)
        pendingConfirmation = null
        runJob?.cancel()
        serviceScope.cancel()
        isRunning.set(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startRun(intent: Intent) {
        if (runJob?.isActive == true || isRunning.get()) return
        enterForeground()
        val taskId = UUID.randomUUID().toString()
        cancelRequested = false
        pendingConfirmation = null

        val prompt = intent.getStringExtra(EXTRA_PROMPT)?.trim().orEmpty()
        val providerId = intent.getStringExtra(EXTRA_PROVIDER_ID).orEmpty()
        if (prompt.isBlank() || prompt.length > MAX_PROMPT_LENGTH) {
            failBeforeStart(taskId, "Enter a task of 1-$MAX_PROMPT_LENGTH characters.")
            return
        }
        val config = providerManager.getProviders().firstOrNull { it.id == providerId }
        if (config == null) {
            failBeforeStart(taskId, getString(R.string.local_agent_provider_missing))
            return
        }
        if (!providerManager.hasCredentials(config.id)) {
            failBeforeStart(taskId, getString(R.string.local_agent_key_missing))
            return
        }
        val accessibilityService = MobilerunAccessibilityService.getInstance()
        if (accessibilityService == null) {
            failBeforeStart(taskId, getString(R.string.local_agent_accessibility_required))
            return
        }
        val activeCloudTask = ConfigManager.getInstance(this).activePortalTask
        if (!LocalAgentExecutionPolicy.canStartLocal(isRunning.get(), activeCloudTask?.lastStatus)) {
            failBeforeStart(taskId, getString(R.string.local_agent_cloud_task_busy))
            return
        }

        isRunning.set(true)
        var latestHistory: List<ExecutionStepRecord> = emptyList()
        var latestStep = 0
        publish(
            LocalAgentRunState.Running(
                taskId = taskId,
                step = 0,
                maxSteps = LocalAgentEngine.DEFAULT_MAX_STEPS,
                message = getString(R.string.local_agent_starting),
            ),
        )
        runJob = serviceScope.launch {
            try {
                val secrets = providerManager.getSecrets(config.id)
                    ?: throw IllegalStateException(getString(R.string.local_agent_key_missing))
                val tester = AIConnectionTester(providerManager)
                val backupTarget = providerManager.backupProvider?.let { backupCfg ->
                    val backupSecrets = providerManager.getSecrets(backupCfg.id)
                    if (backupSecrets != null && backupCfg.id != config.id) {
                        AIProviderTarget(tester.providerFor(backupCfg.type), backupCfg, backupSecrets)
                    } else {
                        null
                    }
                }
                val manglishEnabled = getSharedPreferences(LocalAgentActivity.UI_PREFS, Context.MODE_PRIVATE)
                    .getBoolean(LocalAgentActivity.KEY_MANGLISH_VOICE, false)
                val engine = LocalAgentEngine(
                    provider = tester.providerFor(config.type),
                    deviceControl = LocalAgentDeviceControl(accessibilityService),
                    defaultIncludeImage = providerManager.isVisionFallbackEnabled,
                    manglishVoiceEnabled = manglishEnabled,
                    backupProviderTarget = backupTarget,
                    confirmationHandler = { actionLabel, reason ->
                        val deferred = CompletableDeferred<Boolean>()
                        pendingConfirmation = deferred
                        publish(
                            LocalAgentRunState.AwaitingConfirmation(
                                taskId = taskId,
                                step = latestStep,
                                maxSteps = LocalAgentEngine.DEFAULT_MAX_STEPS,
                                actionLabel = actionLabel,
                                reason = reason,
                                history = latestHistory,
                            ),
                        )
                        try {
                            withTimeoutOrNull(CONFIRMATION_TIMEOUT_MS) { deferred.await() } ?: false
                        } finally {
                            pendingConfirmation = null
                        }
                    },
                )
                val result = withTimeout(TASK_TIMEOUT_MS) {
                    engine.runWithDualChannel(taskId, prompt, config, secrets) { progress ->
                        latestStep = progress.step
                        latestHistory = progress.history
                        publish(progress)
                    }
                }
                latestHistory = result.history
                publish(
                    LocalAgentRunState.Completed(
                        taskId = taskId,
                        summary = result.displayText,
                        history = result.history,
                        displayText = result.displayText,
                        spokenText = result.spokenText,
                    ),
                )
            } catch (exception: TimeoutCancellationException) {
                publish(LocalAgentRunState.Failed(taskId, getString(R.string.local_agent_timed_out), latestHistory))
            } catch (exception: CancellationException) {
                if (cancelRequested) {
                    publish(LocalAgentRunState.Cancelled(taskId, latestHistory))
                } else {
                    publish(LocalAgentRunState.Failed(taskId, getString(R.string.local_agent_interrupted), latestHistory))
                }
            } catch (exception: Exception) {
                publish(
                    LocalAgentRunState.Failed(
                        taskId = taskId,
                        message = exception.message ?: getString(R.string.local_agent_failed),
                        history = latestHistory,
                    ),
                )
            } finally {
                pendingConfirmation?.complete(false)
                pendingConfirmation = null
                isRunning.set(false)
                runJob = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(lastStartId)
            }
        }
    }

    private fun cancelRun() {
        pendingConfirmation?.complete(false)
        pendingConfirmation = null
        val job = runJob ?: return
        if (!job.isActive) return
        cancelRequested = true
        job.cancel(CancellationException("Local agent cancelled by user"))
    }

    private fun failBeforeStart(taskId: String, message: String) {
        publish(LocalAgentRunState.Failed(taskId, message))
        isRunning.set(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    private fun publish(state: LocalAgentRunState) {
        runState.postValue(state)
        val notification = buildNotification(state)
        notificationManager.notify(NOTIFICATION_ID, notification)

        val overlay = MobilerunAccessibilityService.getInstance()?.getUltronOverlayManager()
        if (overlay != null && overlay.currentState != com.mobilerun.portal.ui.overlay.UltronOverlayState.HIDDEN) {
            when (state) {
                is LocalAgentRunState.Running -> overlay.showActing(state.currentAction.ifBlank { state.message })
                is LocalAgentRunState.AwaitingConfirmation -> overlay.showResponding("Confirm: ${state.actionLabel}", speak = true, autoDismissMs = 0L)
                is LocalAgentRunState.Completed -> overlay.showResponding(
                    message = state.displayText,
                    spokenText = state.spokenText,
                    speak = true,
                )
                is LocalAgentRunState.Failed -> overlay.showResponding(state.message, speak = true)
                is LocalAgentRunState.Cancelled -> overlay.dismiss()
                LocalAgentRunState.Idle -> Unit
            }
        }
    }

    private fun enterForeground() {
        val notification = buildNotification(
            LocalAgentRunState.Running("", 0, LocalAgentEngine.DEFAULT_MAX_STEPS, getString(R.string.local_agent_starting)),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(state: LocalAgentRunState): Notification {
        val text = when (state) {
            is LocalAgentRunState.Running -> getString(
                R.string.local_agent_notification_progress,
                state.step,
                state.maxSteps,
            )
            is LocalAgentRunState.AwaitingConfirmation -> getString(R.string.ultron_confirmation_required)
            is LocalAgentRunState.Completed -> getString(R.string.local_agent_notification_done)
            is LocalAgentRunState.Failed -> getString(R.string.local_agent_notification_failed)
            is LocalAgentRunState.Cancelled -> getString(R.string.local_agent_notification_cancelled)
            LocalAgentRunState.Idle -> getString(R.string.local_agent_starting)
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, LocalAgentActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.local_agent_notification_title))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(state is LocalAgentRunState.Running || state is LocalAgentRunState.AwaitingConfirmation)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (state is LocalAgentRunState.Running || state is LocalAgentRunState.AwaitingConfirmation) {
            val cancelIntent = PendingIntent.getService(
                this,
                CANCEL_REQUEST_CODE,
                Intent(this, LocalAgentService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.local_agent_cancel),
                cancelIntent,
            )
        }
        return builder.build()
    }

    private fun createNotificationChannel() {
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.local_agent_notification_channel), NotificationManager.IMPORTANCE_LOW),
        )
    }

    companion object {
        private val ACTION_START = "${BuildConfig.APPLICATION_ID}.localagent.START"
        private val ACTION_CANCEL = "${BuildConfig.APPLICATION_ID}.localagent.CANCEL"
        private const val EXTRA_PROMPT = "local_agent_prompt"
        private const val EXTRA_PROVIDER_ID = "local_agent_provider_id"
        private const val CHANNEL_ID = "local_agent_channel"
        private const val NOTIFICATION_ID = 4100
        private const val CANCEL_REQUEST_CODE = 4101
        private const val MAX_PROMPT_LENGTH = 4_000
        private const val TASK_TIMEOUT_MS = 15 * 60 * 1_000L
        private const val CONFIRMATION_TIMEOUT_MS = 60_000L
        private val isRunning = AtomicBoolean(false)
        @Volatile
        private var pendingConfirmation: CompletableDeferred<Boolean>? = null
        val runState = MutableLiveData<LocalAgentRunState>(LocalAgentRunState.Idle)

        fun isRunning(): Boolean = isRunning.get()

        fun resolveConfirmation(approved: Boolean) {
            pendingConfirmation?.complete(approved)
        }

        fun start(context: Context, prompt: String, providerId: String) {
            val intent = Intent(context, LocalAgentService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PROMPT, prompt)
                .putExtra(EXTRA_PROVIDER_ID, providerId)
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            pendingConfirmation?.complete(false)
            context.startService(Intent(context, LocalAgentService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
