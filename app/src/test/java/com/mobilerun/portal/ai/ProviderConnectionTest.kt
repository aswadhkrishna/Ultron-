package com.mobilerun.portal.ai

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket

class ProviderConnectionTest {
    @Test
    fun geminiConnectionRequiresGeneratedContentAndFiltersModels() {
        var apiKeyHeader: String? = null
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path?.substringBefore('?')) {
                    "/v1beta/models" -> {
                        apiKeyHeader = request.getHeader("x-goog-api-key")
                        jsonResponse(
                            200,
                            """{"models":[{"name":"models/gemini-test","displayName":"Gemini Test","description":"Example","supportedGenerationMethods":["generateContent"]},{"name":"models/embedding","supportedGenerationMethods":["embedContent"]}]}""",
                        )
                    }
                    "/v1beta/models/gemini-test:generateContent" -> {
                        apiKeyHeader = request.getHeader("x-goog-api-key")
                        jsonResponse(
                            200,
                            """{"candidates":[{"content":{"parts":[{"text":"OK"}]}}]}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val config = AIProviderManager.newProvider(
                AIProviderType.GEMINI,
                modelId = "gemini-test",
            )
            val provider = GeminiProvider(apiBaseUrl = "http://127.0.0.1:${server.port}")
            val models = runBlocking {
                provider.listModels(config, AIProviderSecrets("gemini-secret"))
            }
            assertEquals(1, models.size)
            assertEquals("gemini-test", models.single().id)
            assertEquals("Gemini Test", models.single().name)
            assertEquals("Example", models.single().description)
            val result = runBlocking {
                provider.testConnection(config, AIProviderSecrets("gemini-secret"))
            }
            assertTrue(result is AIConnectionResult.Success)
            assertEquals("gemini-secret", apiKeyHeader)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun openRouterLoadsModelsFromItsConfiguredApiBase() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path?.substringBefore('?')) {
                    "/api/v1/models" -> jsonResponse(
                        200,
                        """{"data":[{"id":"provider/model","name":"Model Display Name","description":"Available model"}]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val config = AIProviderManager.newProvider(
                AIProviderType.OPENROUTER,
                modelId = "provider/model",
                baseUrl = "http://127.0.0.1:${server.port}/api/v1",
            )
            val models = runBlocking {
                OpenRouterProvider().listModels(config, AIProviderSecrets("router-key"))
            }
            assertEquals(
                AIModel("provider/model", "Model Display Name", "Available model"),
                models.single(),
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun customProviderValidatesRealCompletionAndSendsConfiguredModel() {
        var authorization: String? = null
        var customHeader: String? = null
        var requestModel: String? = null
        val server = server { request ->
            authorization = request.getHeader("Authorization")
            customHeader = request.getHeader("X-Client")
            requestModel = JSONObject(request.body.readUtf8()).getString("model")
            jsonResponse(200, """{"choices":[{"message":{"content":"OK"}}]}""")
        }
        try {
            val config = config(server)
            val result = runBlocking {
                CustomOpenAIProvider().testConnection(
                    config,
                    AIProviderSecrets("private-key", mapOf("X-Client" to "ultron")),
                )
            }
            assertTrue(result is AIConnectionResult.Success)
            assertEquals("Bearer private-key", authorization)
            assertEquals("ultron", customHeader)
            assertEquals("test-model", requestModel)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun authenticationAndQuotaResponsesAreFailuresWithoutEchoingCredentials() {
        listOf(
            401 to "Authentication failed",
            429 to "quota or rate limit",
        ).forEach { (code, expected) ->
            val secret = "sensitive-test-token"
            val server = server {
                jsonResponse(code, """{"error":{"message":"token $secret rejected"}}""")
            }
            try {
                val result = runBlocking {
                    CustomOpenAIProvider().testConnection(config(server), AIProviderSecrets(secret))
                }
                assertTrue(result is AIConnectionResult.Failure)
                val message = (result as AIConnectionResult.Failure).message
                assertTrue(message.contains(expected, ignoreCase = true))
                assertFalse(message.contains(secret))
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun openAiCompatibleProviderSendsStructuredToolsAndParsesActionCalls() {
        var auth: String? = null
        var toolSchemaType: String? = null
        var imageUrl: String? = null
        val server = server { request ->
            auth = request.getHeader("Authorization")
            val requestBody = JSONObject(request.body.readUtf8())
            val userParts = requestBody.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
            imageUrl = userParts.getJSONObject(1).getJSONObject("image_url").getString("url")
            toolSchemaType = requestBody.getJSONArray("tools")
                .getJSONObject(0).getJSONObject("function").getJSONObject("parameters").getString("type")
            jsonResponse(
                200,
                """{"choices":[{"message":{"tool_calls":[{"id":"call-1","type":"function","function":{"name":"tap","arguments":"{\"x\":10,\"y\":20}"}}]}}]}""",
            )
        }
        try {
            val config = config(server)
            val response = runBlocking {
                CustomOpenAIProvider().completeWithTools(
                    config,
                    AIProviderSecrets("private-key"),
                    AIChatRequest("Tap", "encoded-screen", LocalAgentTools.definitions, includeImage = true),
                )
            }
            assertEquals("Bearer private-key", auth)
            assertEquals("object", toolSchemaType)
            assertTrue(imageUrl.orEmpty().startsWith("data:image/jpeg;base64,"))
            assertEquals("tap", response.toolCalls.single().name)
            assertEquals(10, response.toolCalls.single().arguments.getInt("x"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun geminiUsesItsFunctionSchemaAndParsesFunctionCalls() {
        var apiKeyHeader: String? = null
        var schemaType: String? = null
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path?.substringBefore('?')) {
                    "/v1beta/models/gemini-test:generateContent" -> {
                        apiKeyHeader = request.getHeader("x-goog-api-key")
                        val requestBody = JSONObject(request.body.readUtf8())
                        schemaType = requestBody.getJSONArray("tools")
                            .getJSONObject(0).getJSONArray("functionDeclarations")
                            .getJSONObject(0).getJSONObject("parameters").getString("type")
                        jsonResponse(
                            200,
                            """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"finish","args":{"summary":"Done"}}}]}}]}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val provider = GeminiProvider(apiBaseUrl = "http://127.0.0.1:${server.port}")
            val response = runBlocking {
                provider.completeWithTools(
                    AIProviderManager.newProvider(AIProviderType.GEMINI, modelId = "gemini-test"),
                    AIProviderSecrets("gemini-secret"),
                    AIChatRequest("Finish", "screen", LocalAgentTools.definitions),
                )
            }
            assertEquals("gemini-secret", apiKeyHeader)
            assertEquals("OBJECT", schemaType)
            assertEquals("finish", response.toolCalls.single().name)
            assertEquals("Done", response.toolCalls.single().arguments.getString("summary"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun invalidCompletionAndNetworkFailureAreNotReportedAsSuccess() {
        val server = server {
            jsonResponse(200, """{"choices":[]}""")
        }
        try {
            val result = runBlocking {
                CustomOpenAIProvider().testConnection(config(server), AIProviderSecrets("key"))
            }
            assertTrue(result is AIConnectionResult.Failure)
            assertTrue((result as AIConnectionResult.Failure).message.contains("no completion"))
        } finally {
            server.shutdown()
        }

        val closedPort = ServerSocket(0).use { it.localPort }
        val config = AIProviderManager.newProvider(
            AIProviderType.CUSTOM_OPENAI,
            baseUrl = "http://127.0.0.1:$closedPort/v1",
            modelId = "test-model",
        )
        val failed = runBlocking {
            CustomOpenAIProvider().testConnection(config, AIProviderSecrets("key"))
        }
        assertTrue(failed is AIConnectionResult.Failure)
        assertTrue((failed as AIConnectionResult.Failure).message.contains("Could not reach"))
    }

    @Test
    fun textOnlyRequestOmitsImageAndVisionErrorSurfacesClearMessage() {
        var userContentIsString = false
        val textServer = server { request ->
            val requestBody = JSONObject(request.body.readUtf8())
            val userContent = requestBody.getJSONArray("messages").getJSONObject(1).get("content")
            userContentIsString = userContent is String
            jsonResponse(
                200,
                """{"choices":[{"message":{"tool_calls":[{"id":"call-1","type":"function","function":{"name":"open_app","arguments":"{\"appName\":\"Instagram\"}"}}]}}]}""",
            )
        }
        try {
            val response = runBlocking {
                CustomOpenAIProvider().completeWithTools(
                    config(textServer),
                    AIProviderSecrets("private-key"),
                    AIChatRequest("Open Instagram", "", LocalAgentTools.definitions, includeImage = false),
                )
            }
            assertTrue(userContentIsString)
            assertEquals("open_app", response.toolCalls.single().name)
        } finally {
            textServer.shutdown()
        }

        val rejectServer = server {
            jsonResponse(400, """{"error":{"message":"Model does not support image input"}}""")
        }
        try {
            var caught: Throwable? = null
            try {
                runBlocking {
                    CustomOpenAIProvider().completeWithTools(
                        config(rejectServer),
                        AIProviderSecrets("secret-do-not-leak"),
                        AIChatRequest("Open Instagram", "b64", LocalAgentTools.definitions, includeImage = true),
                    )
                }
            } catch (e: Throwable) {
                caught = e
            }
            assertTrue(caught is VisionUnsupportedException)
            assertTrue(caught?.message.orEmpty().contains("vision-capable", ignoreCase = true))
            assertFalse(caught?.message.orEmpty().contains("secret-do-not-leak"))
        } finally {
            rejectServer.shutdown()
        }
    }

    private fun config(server: MockWebServer) = AIProviderManager.newProvider(
        AIProviderType.CUSTOM_OPENAI,
        baseUrl = "http://127.0.0.1:${server.port}/v1",
        modelId = "test-model",
    )

    private fun server(handler: (RecordedRequest) -> MockResponse): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path?.substringBefore('?') == "/v1/chat/completions") {
                    handler(request)
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        return server
    }

    private fun jsonResponse(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .addHeader("Content-Type", "application/json")
        .setBody(body)
}
