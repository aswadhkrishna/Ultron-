package com.mobilerun.portal.ai

import org.json.JSONObject

enum class AIProviderType(val label: String) {
    GEMINI("Google Gemini"),
    OPENROUTER("OpenRouter"),
    CUSTOM_OPENAI("Custom OpenAI-compatible"),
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

class AIProviderException(message: String, cause: Throwable? = null) : Exception(message, cause)
