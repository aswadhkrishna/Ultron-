package com.mobilerun.portal.ai

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderFailoverTest {
    private val primaryCfg = AIProviderConfig("p1", AIProviderType.GEMINI, "Gemini", "https://example.com", "gemini-2.5-flash-lite")
    private val backupCfg = AIProviderConfig("p2", AIProviderType.OPENROUTER, "OpenRouter", "https://openrouter.ai/api/v1", "meta-llama/llama-3.3-70b-instruct")
    private val request = AIChatRequest("Open Settings", "", emptyList(), includeImage = false)
    private val okResponse = AIChatResponse("ok", listOf(AIToolCall("home", JSONObject())))

    @Test
    fun failsOverImmediatelyOnHttp429WithoutRetryingPrimary() = runBlocking {
        var primaryCalls = 0
        var backupCalls = 0
        var notified = false

        val primary = object : AIProvider {
            override val type = AIProviderType.GEMINI
            override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets) = emptyList<AIModel>()
            override suspend fun testConnection(config: AIProviderConfig, secrets: AIProviderSecrets) = AIConnectionResult.Success("ok")
            override suspend fun completeWithTools(config: AIProviderConfig, secrets: AIProviderSecrets, request: AIChatRequest): AIChatResponse {
                primaryCalls++
                throw HttpStatusException(429, "Quota exceeded")
            }
        }
        val backup = object : AIProvider {
            override val type = AIProviderType.OPENROUTER
            override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets) = emptyList<AIModel>()
            override suspend fun testConnection(config: AIProviderConfig, secrets: AIProviderSecrets) = AIConnectionResult.Success("ok")
            override suspend fun completeWithTools(config: AIProviderConfig, secrets: AIProviderSecrets, request: AIChatRequest): AIChatResponse {
                backupCalls++
                return okResponse
            }
        }

        val (response, usedConfig) = AIProviderFailoverRunner.completeWithFailover(
            primary = AIProviderTarget(primary, primaryCfg, AIProviderSecrets("k1")),
            backup = AIProviderTarget(backup, backupCfg, AIProviderSecrets("k2")),
            request = request,
            onFailover = { _, _ -> notified = true },
        )

        assertEquals(1, primaryCalls)
        assertEquals(1, backupCalls)
        assertTrue(notified)
        assertEquals(backupCfg.id, usedConfig.id)
        assertEquals(okResponse, response)
    }

    @Test
    fun failsOverOnTransient503Error() = runBlocking {
        val primary = object : AIProvider {
            override val type = AIProviderType.GEMINI
            override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets) = emptyList<AIModel>()
            override suspend fun testConnection(config: AIProviderConfig, secrets: AIProviderSecrets) = AIConnectionResult.Success("ok")
            override suspend fun completeWithTools(config: AIProviderConfig, secrets: AIProviderSecrets, request: AIChatRequest): AIChatResponse {
                throw HttpStatusException(503, "Service unavailable")
            }
        }
        val backup = object : AIProvider {
            override val type = AIProviderType.OPENROUTER
            override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets) = emptyList<AIModel>()
            override suspend fun testConnection(config: AIProviderConfig, secrets: AIProviderSecrets) = AIConnectionResult.Success("ok")
            override suspend fun completeWithTools(config: AIProviderConfig, secrets: AIProviderSecrets, request: AIChatRequest): AIChatResponse {
                return okResponse
            }
        }

        val (_, usedConfig) = AIProviderFailoverRunner.completeWithFailover(
            primary = AIProviderTarget(primary, primaryCfg, AIProviderSecrets("k1")),
            backup = AIProviderTarget(backup, backupCfg, AIProviderSecrets("k2")),
            request = request,
        )
        assertEquals(backupCfg.id, usedConfig.id)
    }

    @Test
    fun doesNotFailOverOnHttp401AuthError() {
        var backupCalls = 0
        val primary = object : AIProvider {
            override val type = AIProviderType.GEMINI
            override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets) = emptyList<AIModel>()
            override suspend fun testConnection(config: AIProviderConfig, secrets: AIProviderSecrets) = AIConnectionResult.Success("ok")
            override suspend fun completeWithTools(config: AIProviderConfig, secrets: AIProviderSecrets, request: AIChatRequest): AIChatResponse {
                throw HttpStatusException(401, "Unauthorized")
            }
        }
        val backup = object : AIProvider {
            override val type = AIProviderType.OPENROUTER
            override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets) = emptyList<AIModel>()
            override suspend fun testConnection(config: AIProviderConfig, secrets: AIProviderSecrets) = AIConnectionResult.Success("ok")
            override suspend fun completeWithTools(config: AIProviderConfig, secrets: AIProviderSecrets, request: AIChatRequest): AIChatResponse {
                backupCalls++
                return okResponse
            }
        }

        val error = assertThrows(HttpStatusException::class.java) {
            runBlocking {
                AIProviderFailoverRunner.completeWithFailover(
                    primary = AIProviderTarget(primary, primaryCfg, AIProviderSecrets("k1")),
                    backup = AIProviderTarget(backup, backupCfg, AIProviderSecrets("k2")),
                    request = request,
                )
            }
        }
        assertEquals(401, error.statusCode)
        assertEquals(0, backupCalls)
    }
}
