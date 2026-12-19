package com.mobilerun.portal.ui.settings

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.setPadding
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputLayout
import com.mobilerun.portal.R
import com.mobilerun.portal.ai.AIConnectionResult
import com.mobilerun.portal.ai.AIConnectionTester
import com.mobilerun.portal.ai.AIModel
import com.mobilerun.portal.ai.AIProviderConfig
import com.mobilerun.portal.ai.AIProviderManager
import com.mobilerun.portal.ai.AIProviderSecrets
import com.mobilerun.portal.ai.AIProviderType
import com.mobilerun.portal.databinding.ActivityAiProvidersBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

class AIProvidersActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAiProvidersBinding
    private lateinit var providerManager: AIProviderManager
    private lateinit var connectionTester: AIConnectionTester
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAiProvidersBinding.inflate(layoutInflater)
        setContentView(binding.root)

        providerManager = AIProviderManager(this)
        connectionTester = AIConnectionTester(providerManager)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.addProviderButton.setOnClickListener { chooseProviderType() }
        binding.defaultProviderButton.setOnClickListener { chooseDefaultProvider() }
        binding.defaultModelButton.setOnClickListener { chooseDefaultModel() }
        renderProviders()
    }

    override fun onDestroy() {
        activityScope.cancel()
        super.onDestroy()
    }

    private fun renderProviders() {
        binding.providerList.removeAllViews()
        providerManager.getProviders().forEach { config ->
            val card = MaterialCardView(this).apply {
                radius = dp(16).toFloat()
                cardElevation = 0f
                strokeWidth = dp(1)
                setStrokeColor(getColor(R.color.stroke_gray))
                setCardBackgroundColor(getColor(R.color.background_card))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    leftMargin = dp(20)
                    rightMargin = dp(20)
                    bottomMargin = dp(12)
                }
            }
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16))
            }
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val title = TextView(this).apply {
                text = config.name
                textSize = 17f
                setTextColor(getColor(R.color.text_white))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val status = TextView(this).apply {
                text = if (providerManager.hasCredentials(config.id)) {
                    getString(R.string.ai_provider_configured)
                } else {
                    getString(R.string.ai_provider_missing_key)
                }
                textSize = 12f
                setTextColor(getColor(if (providerManager.hasCredentials(config.id)) R.color.status_success else R.color.text_gray))
            }
            header.addView(title)
            header.addView(status)
            content.addView(header)
            content.addView(bodyText("${config.type.label}  ·  ${config.modelId}"))
            content.addView(bodyText(getString(R.string.ai_provider_key_masked)))
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            actions.addView(actionButton(getString(R.string.ai_test_connection)) {
                testSavedProvider(config.id, status)
            })
            actions.addView(actionButton(getString(R.string.ai_edit_provider)) { showEditor(config) })
            actions.addView(actionButton(getString(R.string.ai_delete_provider)) { confirmDelete(config) })
            content.addView(actions)
            card.addView(content)
            binding.providerList.addView(card)
        }
        val selected = providerManager.defaultProvider
        binding.defaultProviderButton.text = selected?.name ?: getString(R.string.ai_no_default_provider)
        binding.defaultModelButton.text = providerManager.defaultModelId
            ?: getString(R.string.ai_no_default_model)
        binding.defaultProviderButton.isEnabled = selected != null
        binding.defaultModelButton.isEnabled = selected != null
    }

    private fun chooseProviderType() {
        val types = AIProviderType.entries
        AlertDialog.Builder(this)
            .setTitle(R.string.ai_add_provider_title)
            .setItems(types.map { it.label }.toTypedArray()) { _, index ->
                showEditor(AIProviderManager.newProvider(types[index]))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseDefaultProvider() {
        val providers = providerManager.getProviders()
        if (providers.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.ai_default_provider_label)
            .setItems(providers.map { it.name }.toTypedArray()) { _, index ->
                providerManager.setDefaultProvider(providers[index].id)
                renderProviders()
            }
            .show()
    }

    private fun chooseDefaultModel() {
        val config = providerManager.defaultProvider ?: return
        val secrets = providerManager.getSecrets(config.id) ?: return
        binding.defaultModelButton.isEnabled = false
        binding.defaultModelButton.text = getString(R.string.ai_loading_models)
        activityScope.launch {
            try {
                val models = connectionTester.providerFor(config.type).listModels(config, secrets)
                showModelPicker(models) { model ->
                    providerManager.setDefaultModel(config.id, model.id)
                    renderProviders()
                }
            } catch (exception: Exception) {
                showMessage(exception.message ?: getString(R.string.ai_models_failed))
            } finally {
                renderProviders()
            }
        }
    }

    private fun showModelPicker(models: List<AIModel>, onSelected: (AIModel) -> Unit) {
        if (models.isEmpty()) {
            showMessage(getString(R.string.ai_models_empty))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.ai_select_model)
            .setItems(models.map { model ->
                listOfNotNull(model.name, model.id, model.description)
                    .distinct()
                    .joinToString("\n")
            }.toTypedArray()) { _, index ->
                onSelected(models[index])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showEditor(original: AIProviderConfig) {
        val previousSecrets = providerManager.getSecrets(original.id)
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val nameInput = addInput(fields, getString(R.string.ai_provider_name), original.name)
        val baseUrlInput = if (original.type == AIProviderType.CUSTOM_OPENAI) {
            addInput(fields, getString(R.string.ai_base_url), original.baseUrl)
        } else {
            null
        }
        val modelInput = addInput(fields, getString(R.string.ai_model_id), original.modelId)
        val keyLayout = TextInputLayout(this).apply {
            hint = getString(R.string.ai_api_key)
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            layoutParams = inputLayoutParams()
        }
        val keyInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            hint = if (previousSecrets != null) getString(R.string.ai_key_keep_existing) else null
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        keyLayout.addView(keyInput)
        fields.addView(keyLayout)
        val showKey = MaterialButton(this).apply {
            text = getString(R.string.ai_show_key)
            isAllCaps = false
            setOnClickListener {
                val visible = keyInput.inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD != 0
                keyInput.inputType = if (visible) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                text = getString(if (visible) R.string.ai_hide_key else R.string.ai_show_key)
                keyInput.setSelection(keyInput.text.length)
            }
        }
        fields.addView(showKey)
        val headersInput = if (original.type == AIProviderType.CUSTOM_OPENAI) {
            addInput(fields, getString(R.string.ai_custom_headers), "")
                .apply {
                    hint = getString(R.string.ai_headers_keep_existing)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    setSingleLine(false)
                    minLines = 2
                }
        } else {
            null
        }
        val loadModels = MaterialButton(this).apply {
            text = getString(R.string.ai_load_models)
            isAllCaps = false
        }
        loadModels.setOnClickListener {
            val config = try {
                readConfig(original, nameInput, baseUrlInput, modelInput)
            } catch (exception: Exception) {
                showMessage(exception.message ?: getString(R.string.ai_models_failed))
                return@setOnClickListener
            }
            val secrets = try {
                readSecrets(keyInput, headersInput, previousSecrets)
            } catch (exception: Exception) {
                showMessage(exception.message ?: getString(R.string.ai_models_failed))
                return@setOnClickListener
            }
            activityScope.launch {
                loadModels.isEnabled = false
                try {
                    val models = connectionTester.providerFor(config.type).listModels(config, secrets)
                    showModelPicker(models) { model -> modelInput.setText(model.id) }
                } catch (exception: Exception) {
                    showMessage(exception.message ?: getString(R.string.ai_models_failed))
                } finally {
                    loadModels.isEnabled = true
                }
            }
        }
        fields.addView(loadModels)
        val testResult = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.text_gray))
        }
        fields.addView(testResult)
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (previousSecrets == null) R.string.ai_add_provider_title else R.string.ai_edit_provider)
            .setView(fields)
            .setPositiveButton(R.string.ai_save_provider, null)
            .setNeutralButton(R.string.ai_test_connection, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val config = readConfig(original, nameInput, baseUrlInput, modelInput)
                    val secrets = readSecrets(keyInput, headersInput, previousSecrets)
                    providerManager.saveProvider(config, secrets)
                    keyInput.text?.clear()
                    dialog.dismiss()
                    renderProviders()
                } catch (exception: Exception) {
                    showMessage(exception.message ?: getString(R.string.ai_save_failed))
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val config = try {
                    readConfig(original, nameInput, baseUrlInput, modelInput)
                } catch (exception: Exception) {
                    testResult.text = exception.message
                    return@setOnClickListener
                }
                val secrets = try {
                    readSecrets(keyInput, headersInput, previousSecrets)
                } catch (exception: Exception) {
                    testResult.text = exception.message
                    return@setOnClickListener
                }
                testResult.text = getString(R.string.ai_testing_connection)
                activityScope.launch {
                    val result = connectionTester.providerFor(config.type).testConnection(config, secrets)
                    testResult.text = when (result) {
                        is AIConnectionResult.Success -> result.message
                        is AIConnectionResult.Failure -> result.message
                    }
                    testResult.setTextColor(
                        getColor(
                            if (result is AIConnectionResult.Success) R.color.status_success
                            else R.color.status_error,
                        ),
                    )
                }
            }
        }
        dialog.setOnDismissListener { keyInput.text?.clear() }
        dialog.show()
    }

    private fun readConfig(
        original: AIProviderConfig,
        name: EditText,
        baseUrl: EditText?,
        model: EditText,
    ): AIProviderConfig = original.copy(
        name = name.text.toString().trim(),
        baseUrl = baseUrl?.text?.toString()?.trim() ?: original.baseUrl,
        modelId = model.text.toString().trim(),
    )

    private fun readSecrets(
        keyInput: EditText,
        headersInput: EditText?,
        previous: AIProviderSecrets?,
    ): AIProviderSecrets {
        val key = keyInput.text.toString().takeIf(String::isNotBlank) ?: previous?.apiKey.orEmpty()
        val headersText = headersInput?.text?.toString().orEmpty().trim()
        val headers = if (headersText.isBlank()) {
            previous?.customHeaders.orEmpty()
        } else {
            val json = JSONObject(headersText)
            buildMap {
                val names = json.keys()
                while (names.hasNext()) {
                    val name = names.next()
                    put(name, json.getString(name))
                }
            }
        }
        return AIProviderSecrets(key, headers)
    }

    private fun testSavedProvider(providerId: String, status: TextView) {
        status.text = getString(R.string.ai_testing_connection)
        activityScope.launch {
            val result = connectionTester.test(providerId)
            status.text = when (result) {
                is AIConnectionResult.Success -> result.message
                is AIConnectionResult.Failure -> result.message
            }
            status.setTextColor(
                getColor(if (result is AIConnectionResult.Success) R.color.status_success else R.color.status_error),
            )
        }
    }

    private fun confirmDelete(config: AIProviderConfig) {
        AlertDialog.Builder(this)
            .setTitle(R.string.ai_delete_provider)
            .setMessage(getString(R.string.ai_delete_provider_confirmation, config.name))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.ai_delete_provider) { _, _ ->
                providerManager.deleteProvider(config.id)
                renderProviders()
            }
            .show()
    }

    private fun addInput(parent: LinearLayout, hintText: String, value: String): EditText {
        val layout = TextInputLayout(this).apply {
            hint = hintText
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            layoutParams = inputLayoutParams()
        }
        val input = EditText(this).apply {
            setText(value)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        layout.addView(input)
        parent.addView(layout)
        return input
    }

    private fun inputLayoutParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { bottomMargin = dp(8) }

    private fun bodyText(value: String) = TextView(this).apply {
        text = value
        textSize = 13f
        setTextColor(getColor(R.color.text_gray))
        setPadding(0, dp(8), 0, dp(2))
    }

    private fun actionButton(label: String, action: () -> Unit) = MaterialButton(
        this,
        null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        minHeight = dp(40)
        setPadding(dp(8))
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f,
        ).apply {
            marginEnd = dp(4)
        }
    }

    private fun showMessage(message: String) {
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
