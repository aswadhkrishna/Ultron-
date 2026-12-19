package com.mobilerun.portal.ai

import org.json.JSONObject

enum class AIProviderType(val label: String) {
    GEMINI("Google Gemini"),
    OPENROUTER("OpenRouter"),
    CUSTOM_OPENAI("Custom OpenAI-compatible"),
}

enum class VisionSupport(val label: String) {
    SUPPORTED("VISION"),
    TEXT_ONLY("TEXT ONLY"),
    UNKNOWN("AUTO"),
}

data class AIProviderConfig(
    val id: String,
    val type: AIProviderType,
    val name: String,
    val baseUrl: String,
    val modelId: String,
)

data class AIProviderSecrets(
    val apiKey: String,
    val customHeaders: Map<String, String> = emptyMap(),
)

data class AIModel(
    val id: String,
    val name: String = id,
    val description: String? = null,
    val supportsVision: Boolean? = null,
    val supportsTools: Boolean? = null,
)

data class AIToolDefinition(
    val name: String,
    val description: String,
    val parameters: JSONObject,
)

data class AIChatRequest(
    val prompt: String,
    val screenshotBase64: String,
    val tools: List<AIToolDefinition>,
    val includeImage: Boolean = false,
)

data class AIToolCall(
    val name: String,
    val arguments: JSONObject,
)

data class AIChatResponse(
    val text: String?,
    val toolCalls: List<AIToolCall>,
)

sealed class AIConnectionResult {
    data class Success(val message: String) : AIConnectionResult()
    data class Failure(val message: String) : AIConnectionResult()
}

open class AIProviderException(message: String, cause: Throwable? = null) : Exception(message, cause)

class HttpStatusException(
    val statusCode: Int,
    message: String,
    cause: Throwable? = null,
) : AIProviderException(message, cause) {
    val isRateLimited: Boolean get() = statusCode == 429
    val isTransientServerError: Boolean get() = statusCode in 500..599
    val isFailoverEligible: Boolean get() = isRateLimited || isTransientServerError
}

data class AIProviderTarget(
    val provider: AIProvider,
    val config: AIProviderConfig,
    val secrets: AIProviderSecrets,
)

/**
 * Prevents rapid retries of HTTP 429 against the same provider and automatically
 * fails over to a backup provider/model on 429 or transient 5xx errors.
 */
object AIProviderFailoverRunner {
    suspend fun completeWithFailover(
        primary: AIProviderTarget,
        backup: AIProviderTarget?,
        request: AIChatRequest,
        onFailover: ((reason: String, targetName: String) -> Unit)? = null,
    ): Pair<AIChatResponse, AIProviderConfig> {
        return try {
            val response = primary.provider.completeWithTools(primary.config, primary.secrets, request)
            response to primary.config
        } catch (error: HttpStatusException) {
            if (backup != null && error.isFailoverEligible && backup.config.id != primary.config.id) {
                val reason = if (error.isRateLimited) {
                    "HTTP 429 rate limit on ${primary.config.name}"
                } else {
                    "HTTP ${error.statusCode} transient error on ${primary.config.name}"
                }
                onFailover?.invoke(reason, backup.config.name)
                val response = backup.provider.completeWithTools(backup.config, backup.secrets, request)
                response to backup.config
            } else {
                throw error
            }
        }
    }
}

class VisionUnsupportedException(
    message: String = "Visual automation requires a vision-capable model. The selected model rejected image input.",
    cause: Throwable? = null,
) : AIProviderException(message, cause)

/**
 * Pure-Kotlin detector for model image/vision input capability across Gemini,
 * OpenRouter, and custom OpenAI-compatible endpoints.
 */
object VisionCapabilityDetector {
    private val knownVisionTokens = listOf(
        "gpt-4o", "gpt-4.1", "gpt-4-turbo", "gpt-4-vision", "gpt-5",
        "o1-", "o3-", "o4-mini",
        "claude-3", "claude-4", "claude-sonnet", "claude-opus", "claude-haiku",
        "gemini-1.5", "gemini-2", "gemini-2.5", "gemini-3", "gemini-pro-vision", "gemini-flash",
        "qwen-vl", "qwen2-vl", "qwen2.5-vl", "qwen3-vl", "qvq",
        "llama-3.2-11b-vision", "llama-3.2-90b-vision", "llama-4",
        "pixtral", "llava", "gemma-3", "phi-4-multimodal",
        "grok-2-vision", "grok-4", "internvl", "minicpm-v", "glm-4v", "kimi-vl",
        "vision", "vl-", "-vl", "multimodal",
    )

    private val knownTextOnlyTokens = listOf(
        "text-embedding", "embedding", "embed", "whisper", "tts", "dall-e", "imagen",
        "deepseek-coder", "deepseek-r1-distill", "codestral", "codegemma", "starcoder",
        "text-bison", "text-davinci", "gpt-3.5", "babbage", "davinci",
    )

    fun detectForModel(type: AIProviderType, model: AIModel): VisionSupport {
        model.supportsVision?.let { return if (it) VisionSupport.SUPPORTED else VisionSupport.TEXT_ONLY }
        return detectByModelId(type, model.id)
    }

    fun detectByModelId(type: AIProviderType, modelId: String): VisionSupport {
        val lower = modelId.trim().lowercase()
        if (lower.isEmpty()) return VisionSupport.UNKNOWN
        if (knownTextOnlyTokens.any { lower.contains(it) }) return VisionSupport.TEXT_ONLY
        if (knownVisionTokens.any { lower.contains(it) }) return VisionSupport.SUPPORTED
        // Only treat explicitly named Gemini generative models as vision-capable by default
        if (type == AIProviderType.GEMINI && lower.startsWith("gemini-") && !lower.contains("aqa")) {
            return VisionSupport.SUPPORTED
        }
        return VisionSupport.UNKNOWN
    }

    fun parseOpenRouterVisionFlag(modelJson: JSONObject): Boolean? {
        val arch = modelJson.optJSONObject("architecture") ?: return null
        val inputModalities = arch.optJSONArray("input_modalities")
        if (inputModalities != null && inputModalities.length() > 0) {
            return (0 until inputModalities.length()).any {
                inputModalities.optString(it).equals("image", ignoreCase = true)
            }
        }
        val modality = arch.optString("modality", "")
        if (modality.isNotBlank()) {
            val inputPart = modality.substringBefore("->", modality).lowercase()
            return inputPart.contains("image")
        }
        return null
    }

    fun isVisionRejectionError(errorBody: String): Boolean {
        val lower = errorBody.lowercase()
        val hasImageRef = lower.contains("image") || lower.contains("vision") ||
            lower.contains("multimodal") || lower.contains("inline_data") || lower.contains("image_url")
        val hasRejectRef = lower.contains("not support") || lower.contains("unsupported") ||
            lower.contains("does not accept") || lower.contains("only text") ||
            lower.contains("text-only") || lower.contains("invalid content") ||
            lower.contains("cannot process") || lower.contains("expected string")
        return hasImageRef && hasRejectRef
    }
}
