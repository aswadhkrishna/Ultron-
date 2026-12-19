package com.mobilerun.portal.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.mobilerun.portal.R
import com.mobilerun.portal.ai.AIProviderConfig
import com.mobilerun.portal.ai.AIProviderManager
import com.mobilerun.portal.ai.LocalAgentExecutionPolicy
import com.mobilerun.portal.databinding.ActivityLocalAgentBinding
import com.mobilerun.portal.service.LocalAgentService
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.ui.settings.AIProvidersActivity
import com.mobilerun.portal.config.ConfigManager

class LocalAgentActivity : AppCompatActivity() {
    private lateinit var binding: ActivityLocalAgentBinding
    private lateinit var providerManager: AIProviderManager
    private var selectedProviderId: String? = null
    private var selectedProvider: AIProviderConfig? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLocalAgentBinding.inflate(layoutInflater)
        setContentView(binding.root)
        providerManager = AIProviderManager(this)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.providerButton.setOnClickListener { chooseProvider() }
        binding.configureProvidersButton.setOnClickListener {
            startActivity(Intent(this, AIProvidersActivity::class.java))
        }
        binding.accessibilityButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.runButton.setOnClickListener { startLocalTask() }
        binding.cancelButton.setOnClickListener { LocalAgentService.cancel(this) }
        LocalAgentService.runState.observe(this) { state -> renderState(state) }
        selectDefaultProvider()
    }

    override fun onResume() {
        super.onResume()
        if (::providerManager.isInitialized) {
            selectDefaultProviderIfNeeded()
            updateReadiness()
        }
        renderRunningControls()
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
        AlertDialog.Builder(this)
            .setTitle(R.string.local_agent_provider_label)
            .setItems(providers.map { "${it.name} — ${it.modelId}" }.toTypedArray()) { _, index ->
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
            LocalAgentService.start(this, prompt, config.id)
            binding.runButton.isEnabled = false
            binding.providerButton.isEnabled = false
            binding.cancelButton.visibility = View.VISIBLE
            showStatus(getString(R.string.local_agent_starting))
        } catch (exception: RuntimeException) {
            showStatus(exception.message ?: getString(R.string.local_agent_failed))
        }
    }

    private fun renderState(state: com.mobilerun.portal.ai.LocalAgentRunState) {
        when (state) {
            is com.mobilerun.portal.ai.LocalAgentRunState.Running -> {
                showStatus(getString(R.string.local_agent_progress, state.step, state.maxSteps, state.message))
            }
            is com.mobilerun.portal.ai.LocalAgentRunState.Completed -> {
                showStatus(state.summary.ifBlank { getString(R.string.local_agent_completed) })
            }
            is com.mobilerun.portal.ai.LocalAgentRunState.Failed -> showStatus(state.message)
            is com.mobilerun.portal.ai.LocalAgentRunState.Cancelled -> showStatus(getString(R.string.local_agent_cancelled))
            com.mobilerun.portal.ai.LocalAgentRunState.Idle -> Unit
        }
        renderRunningControls()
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

    private fun showStatus(message: String) {
        binding.statusText.text = message
        binding.statusText.visibility = View.VISIBLE
    }
}
