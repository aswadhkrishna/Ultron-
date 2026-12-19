package com.mobilerun.portal.ai

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

abstract class ProviderHttpClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build(),
) : AIProvider {
    protected suspend fun executeRequest(
        request: Request,
        parse: (String) -> Unit,
    ) = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, exception: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        AIProviderException("Could not reach the provider. Check your network and endpoint.", exception),
                    )
                }
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                try {
                    response.use {
                        val body = response.body?.string().orEmpty()
                        if (!response.isSuccessful) throw errorFor(response.code)
                        parse(body)
                    }
                    if (continuation.isActive) continuation.resume(Unit)
                } catch (exception: AIProviderException) {
                    if (continuation.isActive) continuation.resumeWithException(exception)
                } catch (exception: Exception) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            AIProviderException("The provider returned an invalid response.", exception),
                        )
                    }
                }
            }
        })
    }

    protected fun openAiRequest(
        url: String,
        secrets: AIProviderSecrets,
        body: JSONObject,
    ): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${secrets.apiKey}")
            .header("Content-Type", "application/json")
        secrets.customHeaders.forEach { (name, value) -> builder.header(name, value) }
        return builder.post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
    }

    protected fun buildOpenAiToolRequest(
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
        request: AIChatRequest,
        url: String,
    ): Request {
        require(secrets.apiKey.isNotBlank()) { "API key is required." }
        require(request.tools.isNotEmpty()) { "At least one action tool is required." }
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", request.prompt))
            .put(
                JSONObject().put(
                    "type",
                    "image_url",
                ).put(
                    "image_url",
                    JSONObject().put("url", "data:image/jpeg;base64,${request.screenshotBase64}"),
                ),
            )
        val messages = JSONArray()
            .put(
                JSONObject()
                    .put("role", "system")
                    .put("content", "Use exactly one provided function per response. Never invent device actions."),
            )
            .put(JSONObject().put("role", "user").put("content", content))
        val tools = JSONArray()
        request.tools.forEach { tool ->
            tools.put(
                JSONObject().put("type", "function").put(
                    "function",
                    JSONObject()
                        .put("name", tool.name)
                        .put("description", tool.description)
                        .put("parameters", tool.parameters as Any),
                ),
            )
        }
        val body = JSONObject()
            .put("model", config.modelId)
            .put("messages", messages)
            .put("tools", tools)
            .put("tool_choice", "required")
            .put("temperature", 0.1)
            .put("max_tokens", 256)
        return openAiRequest(url, secrets, body).build()
    }

    protected fun parseOpenAiToolResponse(body: String): AIChatResponse {
        val choice = JSONObject(body).optJSONArray("choices")?.optJSONObject(0)
            ?: throw AIProviderException("The provider returned no chat choice.")
        val message = choice.optJSONObject("message")
            ?: throw AIProviderException("The provider returned no assistant message.")
        val calls = message.optJSONArray("tool_calls") ?: JSONArray()
        val toolCalls = (0 until calls.length()).mapNotNull { index ->
            val call = calls.optJSONObject(index) ?: return@mapNotNull null
            val function = call.optJSONObject("function") ?: return@mapNotNull null
            val name = function.optString("name").takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            val rawArguments = function.opt("arguments")
            val args = when (rawArguments) {
                is JSONObject -> rawArguments
                is String -> JSONObject(rawArguments)
                else -> throw AIProviderException("The provider returned invalid action arguments.")
            }
            AIToolCall(name, args)
        }
        if (toolCalls.isEmpty()) throw AIProviderException(
            "The selected model did not return a supported tool call. Choose a tool-calling model.",
        )
        return AIChatResponse(message.optString("content").takeIf(String::isNotBlank), toolCalls)
    }

    protected suspend fun testOpenAiCompatible(
        url: String,
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
    ): AIConnectionResult {
        return try {
            require(secrets.apiKey.isNotBlank()) { "API key is required." }
            require(config.modelId.isNotBlank()) { "Model ID is required." }
            val body = JSONObject()
                .put("model", config.modelId)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with OK.")))
                .put("max_tokens", 4)
            val request = openAiRequest(url, secrets, body).build()
            executeRequest(request) { requireCompletion(it) }
            AIConnectionResult.Success("Connection successful.")
        } catch (exception: AIProviderException) {
            AIConnectionResult.Failure(exception.message ?: "Connection failed.")
        } catch (exception: IllegalArgumentException) {
            AIConnectionResult.Failure(exception.message ?: "Configuration is invalid.")
        }
    }

    protected fun openAiModels(body: String): List<AIModel> {
        val items = JSONObject(body).optJSONArray("data") ?: JSONArray()
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            AIModel(id, item.optString("name").takeIf(String::isNotBlank) ?: id, item.optString("description").takeIf(String::isNotBlank))
        }
    }

    protected fun requireCompletion(body: String) {
        val choices = JSONObject(body).optJSONArray("choices")
        val content = choices?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.opt("content")
        val hasContent = when (content) {
            is String -> content.isNotBlank()
            is JSONArray -> content.length() > 0
            else -> false
        }
        if (!hasContent) throw AIProviderException("The provider returned no completion for this model.")
    }

    private fun errorFor(code: Int): AIProviderException {
        val message = when (code) {
            401 -> "Authentication failed. Check the API key."
            403 -> "The provider denied access. Check the API key and account permissions."
            404 -> "Endpoint or model not found. Check the base URL and model ID."
            429 -> "Provider quota or rate limit exceeded. Check your plan and try again later."
            400 -> "The provider rejected the request. Verify the model supports tool calling and images, and check its configuration."
            in 500..599 -> "The provider is temporarily unavailable (HTTP $code)."
            else -> "Provider request failed (HTTP $code)."
        }
        return AIProviderException(message)
    }

    companion object {
        @JvmStatic
        protected val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

class GeminiProvider(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build(),
    private val apiBaseUrl: String = AIProviderManager.GEMINI_BASE_URL,
) : ProviderHttpClient(client) {
    override val type = AIProviderType.GEMINI

    override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets): List<AIModel> {
        require(secrets.apiKey.isNotBlank()) { "API key is required." }
        val request = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/v1beta/models")
            .header("x-goog-api-key", secrets.apiKey)
            .get()
            .build()
        var models: List<AIModel> = emptyList()
        executeRequest(request) { body ->
            val items = JSONObject(body).optJSONArray("models") ?: JSONArray()
            models = (0 until items.length()).mapNotNull { index ->
                val item = items.optJSONObject(index) ?: return@mapNotNull null
                val methods = item.optJSONArray("supportedGenerationMethods")
                if ((0 until (methods?.length() ?: 0)).none { methods?.optString(it) == "generateContent" }) {
                    return@mapNotNull null
                }
                val id = item.optString("name").removePrefix("models/")
                    .takeIf(String::isNotBlank) ?: return@mapNotNull null
                AIModel(
                    id = id,
                    name = item.optString("displayName").takeIf(String::isNotBlank) ?: id,
                    description = item.optString("description").takeIf(String::isNotBlank),
                )
            }
        }
        return models
    }

    override suspend fun testConnection(
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
    ): AIConnectionResult {
        return try {
            require(secrets.apiKey.isNotBlank()) { "API key is required." }
            require(config.modelId.isNotBlank()) { "Model ID is required." }
            val url = "${apiBaseUrl.trimEnd('/')}/v1beta/models/${encodePathSegment(config.modelId)}:generateContent"
            val body = JSONObject().put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", "Reply with OK.")),
                    ),
                ),
            ).put("generationConfig", JSONObject().put("maxOutputTokens", 4))
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", secrets.apiKey)
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeRequest(request) { response ->
                val parts = JSONObject(response).optJSONArray("candidates")
                    ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                if (parts?.optJSONObject(0)?.optString("text").isNullOrBlank()) {
                    throw AIProviderException("Gemini returned no generated content for this model.")
                }
            }
            AIConnectionResult.Success("Gemini connection successful.")
        } catch (exception: AIProviderException) {
            AIConnectionResult.Failure(exception.message ?: "Connection failed.")
        } catch (exception: IllegalArgumentException) {
            AIConnectionResult.Failure(exception.message ?: "Configuration is invalid.")
        }
    }

    override suspend fun completeWithTools(
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
        request: AIChatRequest,
    ): AIChatResponse {
        require(secrets.apiKey.isNotBlank()) { "API key is required." }
        require(request.tools.isNotEmpty()) { "At least one action tool is required." }
        val declarations = JSONArray()
        request.tools.forEach { tool ->
            declarations.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("parameters", toGeminiSchema(tool.parameters)),
            )
        }
        val parts = JSONArray().put(JSONObject().put("text", request.prompt))
        if (request.screenshotBase64.isNotBlank()) {
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", request.screenshotBase64),
                ),
            )
        }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", declarations)))
            .put(
                "toolConfig",
                JSONObject().put("functionCallingConfig", JSONObject().put("mode", "ANY")),
            )
            .put("generationConfig", JSONObject().put("temperature", 0.1).put("maxOutputTokens", 256))
        val call = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/v1beta/models/${encodePathSegment(config.modelId)}:generateContent")
            .header("x-goog-api-key", secrets.apiKey)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        var result: AIChatResponse? = null
        executeRequest(call) { response ->
            val candidate = JSONObject(response).optJSONArray("candidates")?.optJSONObject(0)
                ?: throw AIProviderException("Gemini returned no action candidate.")
            val responseParts = candidate.optJSONObject("content")?.optJSONArray("parts")
                ?: throw AIProviderException("Gemini returned no action parts.")
            val calls = (0 until responseParts.length()).mapNotNull { index ->
                val functionCall = responseParts.optJSONObject(index)?.optJSONObject("functionCall")
                    ?: return@mapNotNull null
                val name = functionCall.optString("name").takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
                AIToolCall(name, functionCall.optJSONObject("args") ?: JSONObject())
            }
            if (calls.isEmpty()) {
                throw AIProviderException(
                    "Gemini did not return a supported function call. Choose a tool-calling model.",
                )
            }
            result = AIChatResponse(
                text = responseParts.optJSONObject(0)?.optString("text")?.takeIf(String::isNotBlank),
                toolCalls = calls,
            )
        }
        return result ?: throw AIProviderException("Gemini returned no action response.")
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun toGeminiSchema(schema: JSONObject): JSONObject = JSONObject().apply {
        schema.optString("type").takeIf(String::isNotBlank)?.let {
            put("type", it.uppercase())
        }
        schema.optString("description").takeIf(String::isNotBlank)?.let { put("description", it) }
        schema.optJSONArray("required")?.let { put("required", it) }
        schema.optJSONArray("enum")?.let { put("enum", it) }
        schema.optJSONObject("properties")?.let { properties ->
            put("properties", JSONObject().apply {
                properties.keys().forEach { key ->
                    put(key, toGeminiSchema(properties.getJSONObject(key)))
                }
            })
        }
        schema.optJSONObject("items")?.let { put("items", toGeminiSchema(it)) }
    }
}

class OpenRouterProvider(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build(),
) : ProviderHttpClient(client) {
    override val type = AIProviderType.OPENROUTER

    override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets): List<AIModel> {
        require(secrets.apiKey.isNotBlank()) { "API key is required." }
        val url = "${config.baseUrl.trimEnd('/')}/models"
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer ${secrets.apiKey}")
            .get().build()
        var models: List<AIModel> = emptyList()
        executeRequest(request) { models = openAiModels(it) }
        return models
    }

    override suspend fun testConnection(config: AIProviderConfig, secrets: AIProviderSecrets): AIConnectionResult =
        testOpenAiCompatible("${config.baseUrl.trimEnd('/')}/chat/completions", config, secrets)

    override suspend fun completeWithTools(
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
        request: AIChatRequest,
    ): AIChatResponse {
        val httpRequest = buildOpenAiToolRequest(
            config,
            secrets,
            request,
            "${config.baseUrl.trimEnd('/')}/chat/completions",
        )
        var result: AIChatResponse? = null
        executeRequest(httpRequest) { result = parseOpenAiToolResponse(it) }
        return result ?: throw AIProviderException("OpenRouter returned no action response.")
    }
}

class CustomOpenAIProvider(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build(),
) : ProviderHttpClient(client) {
    override val type = AIProviderType.CUSTOM_OPENAI

    override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets): List<AIModel> {
        require(secrets.apiKey.isNotBlank()) { "API key is required." }
        val request = Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/models")
            .header("Authorization", "Bearer ${secrets.apiKey}")
            .apply { secrets.customHeaders.forEach { (name, value) -> header(name, value) } }
            .get().build()
        var models: List<AIModel> = emptyList()
        executeRequest(request) { models = openAiModels(it) }
        return models
    }

    override suspend fun testConnection(
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
    ): AIConnectionResult = testOpenAiCompatible(
        "${config.baseUrl.trimEnd('/')}/chat/completions",
        config,
        secrets,
    )

    override suspend fun completeWithTools(
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
        request: AIChatRequest,
    ): AIChatResponse {
        val httpRequest = buildOpenAiToolRequest(
            config,
            secrets,
            request,
            "${config.baseUrl.trimEnd('/')}/chat/completions",
        )
        var result: AIChatResponse? = null
        executeRequest(httpRequest) { result = parseOpenAiToolResponse(it) }
        return result ?: throw AIProviderException("The provider returned no action response.")
    }
}
