package com.mobilerun.portal.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.mobilerun.portal.R
import com.mobilerun.portal.ai.AIProviderConfig
import com.mobilerun.portal.ai.AIProviderManager
import com.mobilerun.portal.ai.ExecutionPhase
import com.mobilerun.portal.ai.ExecutionStepRecord
import com.mobilerun.portal.ai.LocalAgentExecutionPolicy
import com.mobilerun.portal.ai.LocalAgentRunState
import com.mobilerun.portal.ai.ScreenCaptureState
import com.mobilerun.portal.ai.VisionCapabilityDetector
import com.mobilerun.portal.ai.VoiceCommandEngine
import com.mobilerun.portal.ai.VoiceState
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.databinding.ActivityLocalAgentBinding
import com.mobilerun.portal.databinding.BottomSheetUltronDrawerBinding
import com.mobilerun.portal.service.LocalAgentService
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.service.UltronCaptureService
import com.mobilerun.portal.ui.settings.AIProvidersActivity

class LocalAgentActivity : AppCompatActivity() {
    private lateinit var binding: ActivityLocalAgentBinding
    private lateinit var providerManager: AIProviderManager
    private lateinit var voiceEngine: VoiceCommandEngine

    private val uiPrefs by lazy {
        getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
    }

    private var selectedProviderId: String? = null
    private var selectedProvider: AIProviderConfig? = null
    private var isVoiceListening = false
    private var lastSpokenTaskId: String? = null
    private var latestHistory: List<ExecutionStepRecord> = emptyList()

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        updatePermissionPills()
        if (granted) {
            toggleVoiceInput()
        } else {
            showStatus("Microphone permission denied.")
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            UltronCaptureService.start(this, result.resultCode, data)
        } else {
            showStatus("Screen capture denied. Zero-screenshot DOM remains active.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLocalAgentBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.statusBarColor = ContextCompat.getColor(this, R.color.ultron_bg)
        window.navigationBarColor = ContextCompat.getColor(this, R.color.ultron_bg)

        providerManager = AIProviderManager(this)
        voiceEngine = VoiceCommandEngine(
            context = this,
            onState = { state -> runOnUiThread { renderVoiceState(state) } },
            onSpeakingStateChanged = { speaking ->
                runOnUiThread {
                    binding.heroGlobeView.setPulseMode(speaking || isVoiceListening || LocalAgentService.isRunning())
                    binding.heroGlobeView.setAudioLevel(if (speaking) 0.55f else 0f)
                }
            },
        )
        voiceEngine.setManglishMode(isManglishEnabled())
        voiceEngine.initTts()

        binding.backButton.setOnClickListener { finish() }
        binding.accessibilityPill.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.micPill.setOnClickListener { ensureMicAndToggleVoice() }
        binding.assistantPill.setOnClickListener { openAssistantSettings() }

        binding.heroGlobeView.setOnClickListener { ensureMicAndToggleVoice() }
        binding.voiceButton.setOnClickListener { ensureMicAndToggleVoice() }

        binding.providerButton.setOnClickListener { chooseProvider() }
        binding.backupButton.setOnClickListener { chooseBackupProvider() }
        binding.manglishToggle.setOnClickListener { toggleManglishVoice() }

        binding.runButton.setOnClickListener { startLocalTask() }
        binding.cancelButton.setOnClickListener { LocalAgentService.cancel(this) }
        binding.promptInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                startLocalTask()
                true
            } else {
                false
            }
        }

        binding.confirmApproveButton.setOnClickListener {
            LocalAgentService.resolveConfirmation(true)
            binding.confirmationCard.visibility = View.GONE
        }
        binding.confirmDenyButton.setOnClickListener {
            LocalAgentService.resolveConfirmation(false)
            binding.confirmationCard.visibility = View.GONE
        }

        binding.drawerHandle.setOnClickListener { showDrawerSheet() }

        LocalAgentService.runState.observe(this) { state -> renderState(state) }
        UltronCaptureService.captureState.observe(this) { state -> renderCaptureState(state) }

        selectDefaultProvider()
        renderManglishToggle()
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

    private fun openAssistantSettings() {
        val intent = runCatching {
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
        }.getOrElse {
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        }
        runCatching { startActivity(intent) }
    }

    private fun toggleScreenCapture() {
        if (UltronCaptureService.isActive()) {
            UltronCaptureService.stop(this)
            return
        }
        val projectionManager = getSystemService(MediaProjectionManager::class.java) ?: run {
            showStatus("Screen capture unavailable.")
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
            binding.heroGlobeView.setPulseMode(false)
            binding.heroGlobeView.setAudioLevel(0f)
        } else {
            if (!voiceEngine.isAvailable) {
                showStatus(getString(R.string.ultron_voice_unavailable))
                return
            }
            binding.voiceTranscriptText.visibility = View.VISIBLE
            binding.voiceTranscriptText.text = getString(R.string.ultron_voice_listening)
            binding.phaseBadge.text = getString(R.string.ultron_hero_listening)
            binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_signal_red))
            binding.heroGlobeView.setPulseMode(true)
            isVoiceListening = true
            voiceEngine.startListening()
        }
        updateVoiceButtonTint()
    }

    private fun updateVoiceButtonTint() {
        val tintColor = ContextCompat.getColor(
            this,
            if (isVoiceListening) R.color.ultron_signal_red else R.color.ultron_text_primary,
        )
        binding.voiceButton.setColorFilter(tintColor)
    }

    private fun renderVoiceState(state: VoiceState) {
        when (state) {
            VoiceState.Idle -> {
                isVoiceListening = false
                binding.heroGlobeView.setPulseMode(LocalAgentService.isRunning())
                binding.heroGlobeView.setAudioLevel(0f)
                updateVoiceButtonTint()
            }
            is VoiceState.Listening -> {
                isVoiceListening = true
                binding.heroGlobeView.setPulseMode(true)
                val normalized = ((state.rmsDb + 2f) / 12f).coerceIn(0f, 1.4f)
                binding.heroGlobeView.setAudioLevel(normalized)
                updateVoiceButtonTint()
            }
            is VoiceState.Partial -> {
                binding.voiceTranscriptText.visibility = View.VISIBLE
                binding.voiceTranscriptText.text = state.text
            }
            is VoiceState.Recognized -> {
                isVoiceListening = false
                binding.heroGlobeView.setPulseMode(false)
                binding.heroGlobeView.setAudioLevel(0f)
                updateVoiceButtonTint()
                binding.voiceTranscriptText.visibility = View.VISIBLE
                binding.voiceTranscriptText.text = state.command
                binding.promptInput.setText(state.command)
                binding.promptInput.setSelection(state.command.length)
                if (!LocalAgentService.isRunning() && binding.runButton.isEnabled) {
                    speakIfEnabled(state.command)
                    startLocalTask()
                }
            }
            VoiceState.Cancelled -> {
                isVoiceListening = false
                binding.heroGlobeView.setPulseMode(false)
                binding.heroGlobeView.setAudioLevel(0f)
                binding.voiceTranscriptText.visibility = View.GONE
                binding.phaseBadge.text = getString(R.string.ultron_hero_idle)
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_text_primary))
                updateVoiceButtonTint()
            }
            is VoiceState.Error -> {
                isVoiceListening = false
                binding.heroGlobeView.setPulseMode(false)
                binding.heroGlobeView.setAudioLevel(0f)
                binding.voiceTranscriptText.visibility = View.VISIBLE
                binding.voiceTranscriptText.text = state.message
                binding.phaseBadge.text = getString(R.string.ultron_hero_idle)
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_text_primary))
                updateVoiceButtonTint()
            }
            VoiceState.Unavailable -> {
                isVoiceListening = false
                binding.heroGlobeView.setPulseMode(false)
                updateVoiceButtonTint()
                showStatus(getString(R.string.ultron_voice_unavailable))
            }
        }
    }

    private fun renderCaptureState(state: ScreenCaptureState) {
        if (state is ScreenCaptureState.Error) {
            showStatus(state.message)
        }
    }

    private fun updatePermissionPills() {
        val a11yOn = MobilerunAccessibilityService.getInstance() != null
        binding.accessibilityDot.setBackgroundResource(
            if (a11yOn) R.drawable.bg_ultron_dot_white else R.drawable.bg_ultron_dot_off,
        )

        val micOn = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        binding.micDot.setBackgroundResource(
            if (micOn) R.drawable.bg_ultron_dot_white else R.drawable.bg_ultron_dot_off,
        )

        val assistantConfigured = isUltronDefaultAssistant()
        binding.assistantDot.setBackgroundResource(
            if (assistantConfigured) R.drawable.bg_ultron_dot_active else R.drawable.bg_ultron_dot_off,
        )
    }

    private fun isUltronDefaultAssistant(): Boolean {
        val assistant = runCatching {
            Settings.Secure.getString(contentResolver, "assistant")
                ?: Settings.Secure.getString(contentResolver, "voice_interaction_service")
        }.getOrNull().orEmpty()
        return assistant.contains(packageName, ignoreCase = true)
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
            startActivity(Intent(this, AIProvidersActivity::class.java))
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
            .setNeutralButton(R.string.ultron_model_button) { _, _ ->
                startActivity(Intent(this, AIProvidersActivity::class.java))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseBackupProvider() {
        val providers = providerManager.getProviders().filter { it.id != selectedProviderId }
        if (providers.isEmpty()) {
            showStatus("Add a second provider in Models to enable 429 auto-failover.")
            return
        }
        val labels = arrayOf("None (disable failover)") + providers.map { "${it.name} · ${it.modelId}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.ultron_backup_button)
            .setItems(labels) { _, index ->
                if (index == 0) {
                    providerManager.setBackupProvider(null)
                } else {
                    providerManager.setBackupProvider(providers[index - 1].id)
                }
                updateSelectedProvider()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun toggleManglishVoice() {
        val enabled = !isManglishEnabled()
        uiPrefs.edit().putBoolean(KEY_MANGLISH_VOICE, enabled).apply()
        voiceEngine.setManglishMode(enabled)
        if (enabled && voiceEngine.isMalayalamVoiceMissing) {
            AlertDialog.Builder(this)
                .setTitle("Malayalam Voice Data")
                .setMessage("ml-IN TTS voice data is missing. Falling back to en-IN. Install Malayalam voice data now?")
                .setPositiveButton("Install") { _, _ ->
                    runCatching { startActivity(VoiceCommandEngine.installTtsDataIntent()) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        renderManglishToggle()
    }

    private fun isManglishEnabled(): Boolean = uiPrefs.getBoolean(KEY_MANGLISH_VOICE, false)

    private fun renderManglishToggle() {
        val enabled = isManglishEnabled()
        binding.manglishToggle.setTextColor(
            ContextCompat.getColor(
                this,
                if (enabled) R.color.ultron_signal_red else R.color.ultron_text_secondary,
            ),
        )
    }

    private fun updateSelectedProvider() {
        selectedProvider = providerManager.getProviders().firstOrNull { it.id == selectedProviderId }
        val config = selectedProvider
        binding.providerButton.text = if (config == null) {
            getString(R.string.ultron_pill_model_none)
        } else {
            config.modelId.substringAfterLast('/')
        }
        val backup = providerManager.backupProvider
        binding.backupButton.setTextColor(
            ContextCompat.getColor(
                this,
                if (backup != null) R.color.ultron_text_primary else R.color.ultron_text_secondary,
            ),
        )
        updateReadiness()
    }

    private fun updateReadiness() {
        val enabled = MobilerunAccessibilityService.getInstance() != null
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
            showStatus(getString(R.string.local_agent_prompt_required))
            return
        }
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
            showStatus(getString(R.string.local_agent_accessibility_required))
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
            binding.runButton.visibility = View.GONE
            binding.cancelButton.visibility = View.VISIBLE
            binding.providerButton.isEnabled = false
            binding.heroGlobeView.setPulseMode(true)
            showStatus(getString(R.string.local_agent_starting))
        } catch (exception: RuntimeException) {
            showStatus(exception.message ?: getString(R.string.local_agent_failed))
        }
    }

    private fun renderState(state: LocalAgentRunState) {
        when (state) {
            is LocalAgentRunState.Running -> {
                latestHistory = state.history
                binding.confirmationCard.visibility = View.GONE
                binding.heroGlobeView.setPulseMode(true)
                binding.phaseBadge.text = getString(R.string.ultron_hero_acting, state.phase.label)
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_signal_red))
                binding.stepProgress.visibility = View.VISIBLE
                binding.stepProgress.max = state.maxSteps.coerceAtLeast(1)
                binding.stepProgress.progress = state.step.coerceIn(0, state.maxSteps)
                val progressLine = state.currentAction.ifBlank { state.message }
                showStatus(if (state.notice.isNullOrBlank()) progressLine else "$progressLine · ${state.notice}")
            }
            is LocalAgentRunState.AwaitingConfirmation -> {
                latestHistory = state.history
                binding.phaseBadge.text = ExecutionPhase.AWAITING_CONFIRMATION.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_signal_red))
                binding.confirmationCard.visibility = View.VISIBLE
                binding.confirmationMessage.text = "${state.actionLabel}\n${state.reason}"
                speakIfEnabled("Confirmation required before ${state.actionLabel}")
            }
            is LocalAgentRunState.Completed -> {
                latestHistory = state.history
                binding.confirmationCard.visibility = View.GONE
                binding.heroGlobeView.setPulseMode(false)
                binding.phaseBadge.text = ExecutionPhase.COMPLETED.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_text_primary))
                binding.stepProgress.visibility = View.GONE
                val summary = state.displayText.ifBlank { getString(R.string.local_agent_completed) }
                showStatus(summary)
                speakOnce(state.taskId, state.spokenText.ifBlank { summary })
            }
            is LocalAgentRunState.Failed -> {
                latestHistory = state.history
                binding.confirmationCard.visibility = View.GONE
                binding.heroGlobeView.setPulseMode(false)
                binding.phaseBadge.text = ExecutionPhase.FAILED.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_signal_red))
                binding.stepProgress.visibility = View.GONE
                showStatus(state.message)
                speakOnce(state.taskId, state.message)
            }
            is LocalAgentRunState.Cancelled -> {
                latestHistory = state.history
                binding.confirmationCard.visibility = View.GONE
                binding.heroGlobeView.setPulseMode(false)
                binding.phaseBadge.text = ExecutionPhase.CANCELLED.label
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_text_secondary))
                binding.stepProgress.visibility = View.GONE
                showStatus(getString(R.string.local_agent_cancelled))
            }
            LocalAgentRunState.Idle -> {
                binding.confirmationCard.visibility = View.GONE
                binding.heroGlobeView.setPulseMode(isVoiceListening)
                binding.stepProgress.visibility = View.GONE
                binding.phaseBadge.text = getString(R.string.ultron_hero_idle)
                binding.phaseBadge.setTextColor(ContextCompat.getColor(this, R.color.ultron_text_primary))
            }
        }
        renderRunningControls()
    }

    private fun showDrawerSheet() {
        val dialog = BottomSheetDialog(this)
        val sheet = BottomSheetUltronDrawerBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)

        sheet.sheetSpokenFeedbackSwitch.isChecked = isSpokenFeedbackEnabled()
        sheet.sheetSpokenFeedbackSwitch.setOnCheckedChangeListener { _, checked ->
            uiPrefs.edit().putBoolean(KEY_SPOKEN_FEEDBACK, checked).apply()
        }

        sheet.sheetVisionFallbackSwitch.isChecked = providerManager.isVisionFallbackEnabled
        sheet.sheetVisionFallbackSwitch.setOnCheckedChangeListener { _, checked ->
            providerManager.isVisionFallbackEnabled = checked
        }

        sheet.sheetConfigureProvidersButton.setOnClickListener {
            dialog.dismiss()
            startActivity(Intent(this, AIProvidersActivity::class.java))
        }

        sheet.sheetCaptureToggleButton.text = getString(
            if (UltronCaptureService.isActive()) R.string.ultron_stop_capture else R.string.ultron_start_capture,
        )
        sheet.sheetCaptureToggleButton.setOnClickListener {
            toggleScreenCapture()
            dialog.dismiss()
        }

        sheet.sheetHistoryText.text = formatHistory(latestHistory)
        sheet.sheetClearHistoryButton.setOnClickListener {
            latestHistory = emptyList()
            sheet.sheetHistoryText.text = getString(R.string.ultron_history_empty)
        }

        dialog.show()
    }

    private fun formatHistory(history: List<ExecutionStepRecord>): String {
        if (history.isEmpty()) return getString(R.string.ultron_history_empty)
        return history.takeLast(15).joinToString("\n") { rec ->
            val mark = if (rec.verified) "OK" else "!!"
            "#${rec.step} [$mark] ${rec.actionName} ${rec.detail}\n   ${rec.message}"
        }
    }

    private fun renderRunningControls() {
        val running = LocalAgentService.isRunning()
        binding.cancelButton.visibility = if (running) View.VISIBLE else View.GONE
        binding.runButton.visibility = if (running) View.GONE else View.VISIBLE
        binding.providerButton.isEnabled = !running
        if (!running) {
            updateReadiness()
        }
    }

    private fun isSpokenFeedbackEnabled(): Boolean = uiPrefs.getBoolean(KEY_SPOKEN_FEEDBACK, true)

    private fun speakOnce(taskId: String, message: String) {
        if (lastSpokenTaskId == taskId) return
        lastSpokenTaskId = taskId
        speakIfEnabled(message)
    }

    private fun speakIfEnabled(message: String) {
        if (isSpokenFeedbackEnabled()) {
            voiceEngine.speak(message)
        }
    }

    private fun showStatus(message: String) {
        binding.statusText.text = message
        binding.statusText.visibility = View.VISIBLE
    }

    companion object {
        const val UI_PREFS = "ultron_ui_prefs"
        const val KEY_MANGLISH_VOICE = "manglish_voice_enabled"
        const val KEY_SPOKEN_FEEDBACK = "spoken_feedback_enabled"
    }
}
