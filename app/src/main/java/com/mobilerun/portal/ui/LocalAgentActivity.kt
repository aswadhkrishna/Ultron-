package com.mobilerun.portal.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mobilerun.portal.R
import com.mobilerun.portal.ai.AIProviderConfig
import com.mobilerun.portal.ai.AIProviderManager
import com.mobilerun.portal.ai.ExecutionPhase
import com.mobilerun.portal.ai.ExecutionStepRecord
import com.mobilerun.portal.ai.LocalAgentExecutionPolicy
import com.mobilerun.portal.ai.LocalAgentRunState
import com.mobilerun.portal.ai.ScreenCaptureState
import com.mobilerun.portal.ai.VisionCapabilityDetector
import com.mobilerun.portal.ai.VisionSupport
import com.mobilerun.portal.ai.VoiceCommandEngine
import com.mobilerun.portal.ai.VoiceState
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.databinding.ActivityLocalAgentBinding
import com.mobilerun.portal.service.LocalAgentService
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.service.UltronCaptureService
import com.mobilerun.portal.ui.settings.AIProvidersActivity

class LocalAgentActivity : AppCompatActivity() {
    private lateinit var binding: ActivityLocalAgentBinding
    private lateinit var providerManager: AIProviderManager
    private lateinit var voiceEngine: VoiceCommandEngine
    private var selectedProviderId: String? = null
    private var selectedProvider: AIProviderConfig? = null
    private var isVoiceListening = false
    private var lastSpokenTaskId: String? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        updatePermissionPills()
        if (granted) {
            toggleVoiceInput()
        } else {
            showStatus("Microphone permission denied. You can still type commands.")
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            UltronCaptureService.start(this, result.resultCode, data)
        } else {
            showStatus("Screen capture consent denied. Accessibility capture fallback remains available on Android 11+.")
        }
        updatePermissionPills()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLocalAgentBinding.inflate(layoutInflater)
        setContentView(binding.root)

        providerManager = AIProviderManager(this)
        voiceEngine = VoiceCommandEngine(this) { state -> runOnUiThread { renderVoiceState(state) } }
        voiceEngine.initTts()

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.providerButton.setOnClickListener { chooseProvider() }
        binding.configureProvidersButton.setOnClickListener {
            startActivity(Intent(this, AIProvidersActivity::class.java))
        }
        binding.accessibilityButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.accessibilityPill.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.capturePill.setOnClickListener { toggleScreenCapture() }
        binding.captureToggleButton.setOnClickListener { toggleScreenCapture() }
        binding.micPill.setOnClickListener { ensureMicAndToggleVoice() }
        binding.voiceButton.setOnClickListener { ensureMicAndToggleVoice() }
        binding.cancelVoiceButton.setOnClickListener {
            voiceEngine.cancel()
            isVoiceListening = false
            updateVoiceButtons()
        }
        binding.runButton.setOnClickListener { startLocalTask() }
        binding.cancelButton.setOnClickListener { LocalAgentService.cancel(this) }
        binding.confirmApproveButton.setOnClickListener {
            LocalAgentService.resolveConfirmation(true)
            binding.confirmationCard.visibility = View.GONE
        }
        binding.confirmDenyButton.setOnClickListener {
            LocalAgentService.resolveConfirmation(false)
            binding.confirmationCard.visibility = View.GONE
        }
        binding.clearHistoryButton.setOnClickListener {
            binding.historyText.text = getString(R.string.ultron_history_empty)
        }

        LocalAgentService.runState.observe(this) { state -> renderState(state) }
        UltronCaptureService.captureState.observe(this) { state -> renderCaptureState(state) }
        UltronCaptureService.previewFrame.observe(this) { bytes -> renderPreviewFrame(bytes) }

        selectDefaultProvider()
        updatePermissionPills()
    }

    override fun onResume() {
        super.onResume()
        if (::providerManager.isInitialized) {
            selectDefaultProviderIfNeeded()
            updateReadiness()
        }
        updatePermissionPills()
        renderRunningControls()
    }

    override fun onDestroy() {
        if (::voiceEngine.isInitialized) voiceEngine.release()
        super.onDestroy()
    }

    private fun toggleScreenCapture() {
        if (UltronCaptureService.isActive()) {
            UltronCaptureService.stop(this)
            return
        }
        val projectionManager = getSystemService(MediaProjectionManager::class.java) ?: run {
            showStatus("Screen capture service is unavailable on this device.")
            return
        }
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projectionManager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            projectionManager.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(intent)
    }

    private fun ensureMicAndToggleVoice() {
        if (isVoiceListening) {
            voiceEngine.stopListening()
            return
        }
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            toggleVoiceInput()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun toggleVoiceInput() {
        if (isVoiceListening) {
            voiceEngine.stopListening()
            isVoiceListening = false
        } else {
            if (!voiceEngine.isAvailable) {
                showStatus(getString(R.string.ultron_voice_unavailable))
                return
            }
            binding.voiceTranscriptText.visibility = View.VISIBLE
            binding.voiceTranscriptText.text = getString(R.string.ultron_voice_listening)
            isVoiceListening = true
            voiceEngine.startListening()
        }
        updateVoiceButtons()
    }

    private fun updateVoiceButtons() {
        binding.voiceButton.text = getString(
            if (isVoiceListening) R.string.ultron_voice_listening else R.string.ultron_voice_listen,
        )
        binding.cancelVoiceButton.visibility = if (isVoiceListening) View.VISIBLE else View.GONE
    }

    private fun renderVoiceState(state: VoiceState) {
        when (state) {
            VoiceState.Idle -> {
                isVoiceListening = false
                updateVoiceButtons()
            }
            is VoiceState.Listening -> {
                isVoiceListening = true
                binding.voiceTranscriptText.visibility = View.VISIBLE
                updateVoiceButtons()
            }
            is VoiceState.Partial -> {
                binding.voiceTranscriptText.visibility = View.VISIBLE
                binding.voiceTranscriptText.text = "Hearing: \"${state.text}\""
            }
            is VoiceState.Recognized -> {
                isVoiceListening = false
                updateVoiceButtons()
                binding.voiceTranscriptText.visibility = View.VISIBLE
                binding.voiceTranscriptText.text = "Voice command: \"${state.command}\""
                binding.promptInput.setText(state.command)
                binding.promptInput.setSelection(state.command.length)
                if (!LocalAgentService.isRunning() && binding.runButton.isEnabled) {
                    speakIfEnabled("Executing ${state.command}")
                    startLocalTask()
                }
            }
            VoiceState.Cancelled -> {
                isVoiceListening = false
                updateVoiceButtons()
                binding.voiceTranscriptText.visibility = View.GONE
            }
            is VoiceState.Error -> {
                isVoiceListening = false
                updateVoiceButtons()
                binding.voiceTranscriptText.visibility = View.VISIBLE
                binding.voiceTranscriptText.text = state.message
            }
            VoiceState.Unavailable -> {
                isVoiceListening = false
                updateVoiceButtons()
                showStatus(getString(R.string.ultron_voice_unavailable))
            }
        }
    }

    private fun renderCaptureState(state: ScreenCaptureState) {
        updatePermissionPills()
        when (state) {
            ScreenCaptureState.Active -> {
                binding.captureToggleButton.text = getString(R.string.ultron_stop_capture)
            }
            is ScreenCaptureState.Revoked -> {
                binding.captureToggleButton.text = getString(R.string.ultron_start_capture)
                renderPreviewFrame(null)
            }
            is ScreenCaptureState.Error -> {
                binding.captureToggleButton.text = getString(R.string.ultron_start_capture)
                showStatus(state.message)
            }
            ScreenCaptureState.NotGranted -> {
                binding.captureToggleButton.text = getString(R.string.ultron_start_capture)
            }
        }
    }

    private fun renderPreviewFrame(jpegBytes: ByteArray?) {
        if (jpegBytes == null || jpegBytes.isEmpty()) {
            binding.livePreviewImage.setImageDrawable(null)
            binding.livePreviewImage.visibility = View.GONE
            binding.livePreviewPlaceholder.visibility = View.VISIBLE
            return
        }
        val bitmap = runCatching { BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) }.getOrNull()
        if (bitmap != null) {
            binding.livePreviewImage.setImageBitmap(bitmap)
            binding.livePreviewImage.visibility = View.VISIBLE
            binding.livePreviewPlaceholder.visibility = View.GONE
        }
    }

    private fun updatePermissionPills() {
        val a11yOn = MobilerunAccessibilityService.getInstance() != null
        binding.accessibilityPill.text = getString(
            if (a11yOn) R.string.ultron_perm_a11y_on else R.string.ultron_perm_a11y_off,
        )
        binding.accessibilityPill.setTextColor(
            ContextCompat.getColor(this, if (a11yOn) R.color.ultron_success else R.color.ultron_error),
        )

        val captureOn = UltronCaptureService.isActive()
        binding.capturePill.text = getString(
            if (captureOn) R.string.ultron_perm_capture_on else R.string.ultron_perm_capture_off,
        )
        binding.capturePill.setTextColor(
            ContextCompat.getColor(this, if (captureOn) R.color.ultron_cyan else R.color.ultron_warning),
        )
        binding.captureToggleButton.text = getString(
            if (captureOn) R.string.ultron_stop_capture else R.string.ultron_start_capture,
        )

        val micOn = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        binding.micPill.text = getString(
            if (micOn) R.string.ultron_perm_mic_on else R.string.ultron_perm_mic_off,
        )
        binding.micPill.setTextColor(
            ContextCompat.getColor(this, if (micOn) R.color.ultron_success else R.color.ultron_warning),
        )
    }

    private fun selectDefaultProvider() {
        selectedProviderId = providerManager.defaultProviderId
        updateSelectedProvider()
    }

    private fun selectDefaultProviderIfNeeded() {
        val providers = providerManager.getProviders()
        if (providers.none { it.id == selectedProviderId }) {
            selectDefaultProvider()
        } else {
            updateSelectedProvider()
        }
    }

    private fun chooseProvider() {
        val providers = providerManager.getProviders()
        if (providers.isEmpty()) {
            showStatus(getString(R.string.local_agent_no_providers))
            return
        }
        val labels = providers.map { cfg ->
            val vision = VisionCapabilityDetector.detectByModelId(cfg.type, cfg.modelId)
            "${cfg.name} · ${cfg.modelId} [${vision.label}]"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.local_agent_provider_label)
            .setItems(labels) { _, index ->
                selectedProviderId = providers[index].id
                updateSelectedProvider()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateSelectedProvider() {
        selectedProvider = providerManager.getProviders().firstOrNull { it.id == selectedProviderId }
        val config = selectedProvider
        binding.providerButton.text = if (config == null) {
            getString(R.string.local_agent_no_provider_selected)
        } else {
            "${config.name} · ${config.modelId}"
        }
        val visionSupport = if (config == null) {
            VisionSupport.UNKNOWN
        } else {
            VisionCapabilityDetector.detectByModelId(config.type, config.modelId)
        }
        binding.visionBadge.text = visionSupport.label
        binding.visionBadge.setTextColor(
            ContextCompat.getColor(
                this,
                when (visionSupport) {
                    VisionSupport.SUPPORTED -> R.color.ultron_cyan
                    VisionSupport.TEXT_ONLY -> R.color.ultron_warning
                    VisionSupport.UNKNOWN -> R.color.ultron_text_secondary
                },
            ),
        )
        binding.visionWarningText.visibility =
            if (visionSupport == VisionSupport.TEXT_ONLY) View.VISIBLE else View.GONE
        updateReadiness()
    }

    private fun updateReadiness() {
        val enabled = MobilerunAccessibilityService.getInstance() != null
        binding.accessibilityButton.visibility = if (enabled) View.GONE else View.VISIBLE
        val config = selectedProvider
        binding.runButton.isEnabled =
            !LocalAgentService.isRunning() &&
                config != null &&
                providerManager.hasCredentials(config.id) &&
                enabled
        if (config == null) {
            showStatus(getString(R.string.local_agent_no_providers))
        } else if (!providerManager.hasCredentials(config.id)) {
            showStatus(getString(R.string.local_agent_key_missing))
        } else if (!enabled) {
            showStatus(getString(R.string.local_agent_accessibility_required))
        } else if (!LocalAgentService.isRunning()) {
            binding.statusText.visibility = View.GONE
        }
    }

    private fun startLocalTask() {
        val prompt = binding.promptInput.text?.toString()?.trim().orEmpty()
        if (prompt.isBlank()) {
            binding.promptLayout.error = getString(R.string.local_agent_prompt_required)
            return
        }
        binding.promptLayout.error = null
        val config = selectedProvider ?: run {
            showStatus(getString(R.string.local_agent_no_providers))
            return
        }
        val activeCloudTask = ConfigManager.getInstance(this).activePortalTask
        if (!LocalAgentExecutionPolicy.canStartLocal(
                LocalAgentService.isRunning(),
                activeCloudTask?.lastStatus,
            )
        ) {
            showStatus(getString(R.string.local_agent_cloud_task_busy))
            return
        }
        if (MobilerunAccessibilityService.getInstance() == null) {
            updateReadiness()
            return
        }
        if (!providerManager.hasCredentials(config.id)) {
            showStatus(getString(R.string.local_agent_key_missing))
            return
        }
        try {
            lastSpokenTaskId = null
            binding.confirmationCard.visibility = View.GONE
            LocalAgentService.start(this, prompt, config.id)
            binding.runButton.isEnabled = false
            binding.providerButton.isEnabled = false
            binding.cancelButton.visibility = View.VISIBLE
            showStatus(getString(R.string.local_agent_starting))
        } catch (exception: RuntimeException) {
            showStatus(exception.message ?: getString(R.string.local_agent_failed))
        }
    }

    private fun renderState(state: LocalAgentRunState) {
        when (state) {
            is LocalAgentRunState.Running -> {
                binding.confirmationCard.visibility = View.GONE
                binding.phaseBadge.text = state.phase.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_cyan))
                binding.stepProgress.max = state.maxSteps.coerceAtLeast(1)
                binding.stepProgress.progress = state.step.coerceIn(0, state.maxSteps)
                binding.currentActionText.text = state.currentAction.ifBlank { state.message }
                val progressLine = getString(R.string.local_agent_progress, state.step, state.maxSteps, state.message)
                showStatus(if (state.notice.isNullOrBlank()) progressLine else "$progressLine\n${state.notice}")
                renderHistory(state.history)
            }
            is LocalAgentRunState.AwaitingConfirmation -> {
                binding.phaseBadge.text = ExecutionPhase.AWAITING_CONFIRMATION.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_warning))
                binding.confirmationCard.visibility = View.VISIBLE
                binding.confirmationMessage.text = "${state.actionLabel}\n${state.reason}"
                renderHistory(state.history)
                speakIfEnabled("Confirmation required before ${state.actionLabel}")
            }
            is LocalAgentRunState.Completed -> {
                binding.confirmationCard.visibility = View.GONE
                binding.phaseBadge.text = ExecutionPhase.COMPLETED.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_success))
                binding.stepProgress.progress = binding.stepProgress.max
                binding.currentActionText.text = "Completed"
                val summary = state.summary.ifBlank { getString(R.string.local_agent_completed) }
                showStatus(summary)
                renderHistory(state.history)
                speakOnce(state.taskId, summary)
            }
            is LocalAgentRunState.Failed -> {
                binding.confirmationCard.visibility = View.GONE
                binding.phaseBadge.text = ExecutionPhase.FAILED.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_error))
                binding.currentActionText.text = "Stopped with error"
                showStatus(state.message)
                renderHistory(state.history)
                speakOnce(state.taskId, state.message)
            }
            is LocalAgentRunState.Cancelled -> {
                binding.confirmationCard.visibility = View.GONE
                binding.phaseBadge.text = ExecutionPhase.CANCELLED.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_warning))
                binding.currentActionText.text = "Cancelled by user"
                showStatus(getString(R.string.local_agent_cancelled))
                renderHistory(state.history)
            }
            LocalAgentRunState.Idle -> {
                binding.confirmationCard.visibility = View.GONE
                binding.phaseBadge.text = ExecutionPhase.IDLE.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_text_secondary))
            }
        }
        renderRunningControls()
    }

    private fun renderHistory(history: List<ExecutionStepRecord>) {
        if (history.isEmpty()) {
            binding.historyText.text = getString(R.string.ultron_history_empty)
            return
        }
        val lines = history.takeLast(12).joinToString("\n") { rec ->
            val icon = if (rec.verified) "OK" else "!!"
            "#${rec.step} [$icon] ${rec.actionName} ${rec.detail}\n   ${rec.message}"
        }
        binding.historyText.text = lines
    }

    private fun renderRunningControls() {
        val running = LocalAgentService.isRunning()
        binding.cancelButton.visibility = if (running) View.VISIBLE else View.GONE
        binding.providerButton.isEnabled = !running
        if (running) {
            binding.runButton.isEnabled = false
        } else {
            updateReadiness()
        }
    }

    private fun speakOnce(taskId: String, message: String) {
        if (lastSpokenTaskId == taskId) return
        lastSpokenTaskId = taskId
        speakIfEnabled(message)
    }

    private fun speakIfEnabled(message: String) {
        if (binding.spokenFeedbackSwitch.isChecked) {
            voiceEngine.speak(message)
        }
    }

    private fun showStatus(message: String) {
        binding.statusText.text = message
        binding.statusText.visibility = View.VISIBLE
    }
}
