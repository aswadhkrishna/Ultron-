package com.mobilerun.portal.ai

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class AIProviderManager(
    context: Context,
    private val secrets: SecureApiKeyStorage = SecureApiKeyStorage(context),
    private val preferences: SharedPreferences = context.applicationContext.getSharedPreferences(
        CONFIG_PREFERENCES,
        Context.MODE_PRIVATE,
    ),
) {
    @Synchronized
    fun getProviders(): List<AIProviderConfig> {
        val json = preferences.getString(KEY_PROVIDERS, null) ?: return emptyList()
        val array = JSONArray(json)
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            AIProviderConfig(
                id = item.getString("id"),
                type = AIProviderType.valueOf(item.getString("type")),
                name = item.getString("name"),
                baseUrl = item.getString("baseUrl"),
                modelId = item.getString("modelId"),
            )
        }
    }

    @Synchronized
    fun saveProvider(
        config: AIProviderConfig,
        providerSecrets: AIProviderSecrets,
    ): AIProviderConfig {
        validate(config, providerSecrets)
        val current = getProviders().toMutableList()
        val normalized = config.copy(
            name = config.name.trim(),
            baseUrl = normalizeBaseUrl(config.type, config.baseUrl),
            modelId = config.modelId.trim(),
        )
        val previousSecrets = secrets.get(config.id)
        secrets.save(config.id, providerSecrets)
        val index = current.indexOfFirst { it.id == config.id }
        if (index >= 0) current[index] = normalized else current.add(normalized)
        if (!preferences.edit().putString(KEY_PROVIDERS, encode(current)).commit()) {
            if (previousSecrets == null) secrets.delete(config.id) else secrets.save(config.id, previousSecrets)
            throw IllegalStateException("Could not save provider configuration")
        }
        if (defaultProviderId == null) {
            preferences.edit {
                putString(KEY_DEFAULT_PROVIDER, config.id)
                putString(KEY_DEFAULT_MODEL, normalized.modelId)
            }
        } else if (preferences.getString(KEY_DEFAULT_PROVIDER, null) == config.id) {
            preferences.edit { putString(KEY_DEFAULT_MODEL, normalized.modelId) }
        }
        return normalized
    }

    @Synchronized
    fun deleteProvider(providerId: String) {
        val wasDefault = preferences.getString(KEY_DEFAULT_PROVIDER, null) == providerId
        val remaining = getProviders().filterNot { it.id == providerId }
        check(preferences.edit().putString(KEY_PROVIDERS, encode(remaining)).commit()) {
            "Could not delete provider configuration"
        }
        secrets.delete(providerId)
        if (wasDefault) {
            preferences.edit {
                if (remaining.isEmpty()) {
                    remove(KEY_DEFAULT_PROVIDER)
                    remove(KEY_DEFAULT_MODEL)
                } else {
                    putString(KEY_DEFAULT_PROVIDER, remaining.first().id)
                    putString(KEY_DEFAULT_MODEL, remaining.first().modelId)
                }
            }
        }
        if (preferences.getString(KEY_BACKUP_PROVIDER, null) == providerId) {
            preferences.edit { remove(KEY_BACKUP_PROVIDER) }
        }
    }

    @Synchronized
    fun clearAll() {
        check(preferences.edit().clear().commit()) { "Could not clear provider configuration" }
        secrets.clearAll()
    }

    @Synchronized
    fun setDefaultProvider(providerId: String) {
        val provider = getProviders().firstOrNull { it.id == providerId }
            ?: throw IllegalArgumentException("Provider does not exist")
        check(preferences.edit()
            .putString(KEY_DEFAULT_PROVIDER, providerId)
            .putString(KEY_DEFAULT_MODEL, provider.modelId)
            .commit()) {
            "Could not save default provider"
        }
    }

    @Synchronized
    fun setDefaultModel(providerId: String, modelId: String) {
        require(modelId.isNotBlank()) { "Model ID is required" }
        require(defaultProviderId == providerId) { "Select this provider before changing its default model" }
        val current = getProviders().toMutableList()
        val index = current.indexOfFirst { it.id == providerId }
        require(index >= 0) { "Provider does not exist" }
        current[index] = current[index].copy(modelId = modelId.trim())
        check(preferences.edit()
            .putString(KEY_PROVIDERS, encode(current))
            .putString(KEY_DEFAULT_MODEL, modelId.trim())
            .commit()) {
            "Could not save default model"
        }
    }

    val defaultProviderId: String?
        get() = preferences.getString(KEY_DEFAULT_PROVIDER, null)
            ?.takeIf { id -> getProviders().any { it.id == id } }

    val defaultProvider: AIProviderConfig?
        get() = getProviders().firstOrNull { it.id == defaultProviderId }

    val defaultModelId: String?
        get() = defaultProvider?.let { preferences.getString(KEY_DEFAULT_MODEL, it.modelId) ?: it.modelId }

    val backupProviderId: String?
        get() = preferences.getString(KEY_BACKUP_PROVIDER, null)
            ?.takeIf { id -> id != defaultProviderId && getProviders().any { it.id == id } }

    val backupProvider: AIProviderConfig?
        get() = backupProviderId?.let { id -> getProviders().firstOrNull { it.id == id } }

    @Synchronized
    fun setBackupProvider(providerId: String?) {
        if (providerId == null) {
            preferences.edit { remove(KEY_BACKUP_PROVIDER) }
            return
        }
        require(getProviders().any { it.id == providerId }) { "Backup provider does not exist" }
        preferences.edit { putString(KEY_BACKUP_PROVIDER, providerId) }
    }

    var isVisionFallbackEnabled: Boolean
        get() = preferences.getBoolean(KEY_VISION_FALLBACK_ENABLED, false)
        set(value) = preferences.edit { putBoolean(KEY_VISION_FALLBACK_ENABLED, value) }

    fun getSecrets(providerId: String): AIProviderSecrets? = secrets.get(providerId)

    fun hasCredentials(providerId: String): Boolean = secrets.contains(providerId)

    private fun validate(config: AIProviderConfig, providerSecrets: AIProviderSecrets) {
        require(config.id.isNotBlank())
        require(config.name.isNotBlank()) { "Provider name is required" }
        require(config.modelId.isNotBlank()) { "Model ID is required" }
        require(providerSecrets.apiKey.isNotBlank()) { "API key is required" }
        require(providerSecrets.customHeaders.keys.all { it.isNotBlank() && '\n' !in it && '\r' !in it }) {
            "Custom header names are invalid"
        }
        require(providerSecrets.customHeaders.values.none { '\n' in it || '\r' in it }) {
            "Custom header values are invalid"
        }
        require(providerSecrets.customHeaders.keys.none {
            it.equals("x-goog-api-key", ignoreCase = true) ||
                it.equals("authorization", ignoreCase = true)
        }) {
            "Custom headers cannot replace provider authentication"
        }
        normalizeBaseUrl(config.type, config.baseUrl)
    }

    private fun normalizeBaseUrl(type: AIProviderType, baseUrl: String): String {
        val value = when (type) {
            AIProviderType.GEMINI -> GEMINI_BASE_URL
            AIProviderType.OPENROUTER -> OPENROUTER_BASE_URL
            AIProviderType.CUSTOM_OPENAI -> baseUrl.trim().trimEnd('/')
        }
        require(value.isNotBlank()) { "Base URL is required" }
        val uri = java.net.URI(value)
        require(uri.scheme == "https" || (uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1"))) {
            "Base URL must use HTTPS"
        }
        require(uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null) {
            "Base URL is invalid"
        }
        return value
    }

    private fun encode(configs: List<AIProviderConfig>): String = JSONArray().apply {
        configs.forEach { config ->
            put(
                JSONObject().apply {
                    put("id", config.id)
                    put("type", config.type.name)
                    put("name", config.name)
                    put("baseUrl", config.baseUrl)
                    put("modelId", config.modelId)
                },
            )
        }
    }.toString()

    companion object {
        private const val CONFIG_PREFERENCES = "mobilerun_ai_providers"
        private const val KEY_PROVIDERS = "providers"
        private const val KEY_DEFAULT_PROVIDER = "default_provider"
        private const val KEY_DEFAULT_MODEL = "default_model"
        private const val KEY_BACKUP_PROVIDER = "backup_provider"
        private const val KEY_VISION_FALLBACK_ENABLED = "vision_fallback_enabled"
        const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com"
        const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"

        fun newProvider(
            type: AIProviderType,
            name: String = type.label,
            baseUrl: String = when (type) {
                AIProviderType.GEMINI -> GEMINI_BASE_URL
                AIProviderType.OPENROUTER -> OPENROUTER_BASE_URL
                AIProviderType.CUSTOM_OPENAI -> ""
            },
            modelId: String = "",
        ) = AIProviderConfig(UUID.randomUUID().toString(), type, name, baseUrl, modelId)
    }
}
