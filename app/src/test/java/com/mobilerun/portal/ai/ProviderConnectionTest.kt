package com.mobilerun.portal.ai

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets

class ProviderConnectionTest {
    @Test
    fun geminiConnectionRequiresGeneratedContentAndFiltersModels() {
        var apiKeyHeader: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1beta/models") { exchange ->
            apiKeyHeader = exchange.requestHeaders.getFirst("x-goog-api-key")
            respond(
                exchange,
                200,
                """{"models":[{"name":"models/gemini-test","displayName":"Gemini Test","description":"Example","supportedGenerationMethods":["generateContent"]},{"name":"models/embedding","supportedGenerationMethods":["embedContent"]}]}""",
            )
        }
        server.createContext("/v1beta/models/gemini-test:generateContent") { exchange ->
            apiKeyHeader = exchange.requestHeaders.getFirst("x-goog-api-key")
            respond(
                exchange,
                200,
                """{"candidates":[{"content":{"parts":[{"text":"OK"}]}}]}""",
            )
        }
        server.start()
        try {
            val config = AIProviderManager.newProvider(
                AIProviderType.GEMINI,
                modelId = "gemini-test",
            )
            val provider = GeminiProvider(apiBaseUrl = "http://127.0.0.1:${server.address.port}")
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
            server.stop(0)
        }
    }

    @Test
    fun openRouterLoadsModelsFromItsConfiguredApiBase() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/models") { exchange ->
            respond(
                exchange,
                200,
                """{"data":[{"id":"provider/model","name":"Model Display Name","description":"Available model"}]}""",
            )
        }
        server.start()
        try {
            val config = AIProviderManager.newProvider(
                AIProviderType.OPENROUTER,
                modelId = "provider/model",
                baseUrl = "http://127.0.0.1:${server.address.port}/api/v1",
            )
            val models = runBlocking {
                OpenRouterProvider().listModels(config, AIProviderSecrets("router-key"))
            }
            assertEquals(
                AIModel("provider/model", "Model Display Name", "Available model"),
                models.single(),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun customProviderValidatesRealCompletionAndSendsConfiguredModel() {
        var authorization: String? = null
        var customHeader: String? = null
        var requestModel: String? = null
        val server = server { exchange ->
            authorization = exchange.requestHeaders.getFirst("Authorization")
            customHeader = exchange.requestHeaders.getFirst("X-Client")
            requestModel = JSONObject(
                String(exchange.requestBody.readBytes(), StandardCharsets.UTF_8),
            ).getString("model")
            respond(exchange, 200, """{"choices":[{"message":{"content":"OK"}}]}""")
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
            server.stop(0)
        }
    }

    @Test
    fun authenticationAndQuotaResponsesAreFailuresWithoutEchoingCredentials() {
        listOf(
            401 to "Authentication failed",
            429 to "quota or rate limit",
        ).forEach { (code, expected) ->
            val secret = "sensitive-test-token"
            val server = server { exchange ->
                respond(exchange, code, """{"error":{"message":"token $secret rejected"}}""")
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
                server.stop(0)
            }
        }
    }

    @Test
    fun openAiCompatibleProviderSendsStructuredToolsAndParsesActionCalls() {
        var auth: String? = null
        var toolSchemaType: String? = null
        var imageUrl: String? = null
        val server = server { exchange ->
            auth = exchange.requestHeaders.getFirst("Authorization")
            val requestBody = JSONObject(String(exchange.requestBody.readBytes(), StandardCharsets.UTF_8))
            val userParts = requestBody.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
            imageUrl = userParts.getJSONObject(1).getJSONObject("image_url").getString("url")
            toolSchemaType = requestBody.getJSONArray("tools")
                .getJSONObject(0).getJSONObject("function").getJSONObject("parameters").getString("type")
            respond(
                exchange,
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
                    AIChatRequest("Tap", "encoded-screen", LocalAgentTools.definitions),
                )
            }
            assertEquals("Bearer private-key", auth)
            assertEquals("OBJECT", toolSchemaType)
            assertTrue(imageUrl.orEmpty().startsWith("data:image/jpeg;base64,"))
            assertEquals("tap", response.toolCalls.single().name)
            assertEquals(10, response.toolCalls.single().arguments.getInt("x"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun geminiUsesItsFunctionSchemaAndParsesFunctionCalls() {
        var apiKeyHeader: String? = null
        var schemaType: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1beta/models/gemini-test:generateContent") { exchange ->
            apiKeyHeader = exchange.requestHeaders.getFirst("x-goog-api-key")
            val requestBody = JSONObject(String(exchange.requestBody.readBytes(), StandardCharsets.UTF_8))
            schemaType = requestBody.getJSONArray("tools")
                .getJSONObject(0).getJSONArray("functionDeclarations")
                .getJSONObject(0).getJSONObject("parameters").getString("type")
            respond(
                exchange,
                200,
                """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"finish","args":{"summary":"Done"}}}]}}]}""",
            )
        }
        server.start()
        try {
            val provider = GeminiProvider(apiBaseUrl = "http://127.0.0.1:${server.address.port}")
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
            server.stop(0)
        }
    }

    @Test
    fun invalidCompletionAndNetworkFailureAreNotReportedAsSuccess() {
        val server = server { exchange ->
            respond(exchange, 200, """{"choices":[]}""")
        }
        try {
            val result = runBlocking {
                CustomOpenAIProvider().testConnection(config(server), AIProviderSecrets("key"))
            }
            assertTrue(result is AIConnectionResult.Failure)
            assertTrue((result as AIConnectionResult.Failure).message.contains("no completion"))
        } finally {
            server.stop(0)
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

    private fun config(server: HttpServer) = AIProviderManager.newProvider(
        AIProviderType.CUSTOM_OPENAI,
        baseUrl = "http://127.0.0.1:${server.address.port}/v1",
        modelId = "test-model",
    )

    private fun server(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange -> handler(exchange) }
        server.start()
        return server
    }

    private fun respond(exchange: com.sun.net.httpserver.HttpExchange, code: Int, body: String) {
        exchange.requestBody.use { it.readBytes() }
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
