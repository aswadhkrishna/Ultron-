package com.mobilerun.portal.ai

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAgentEngineTest {
    private val config = AIProviderManager.newProvider(
        AIProviderType.OPENROUTER,
        modelId = "test/tool-model",
    )
    private val secrets = AIProviderSecrets("private-key")
    private val observation = LocalAgentObservation("""{"elements":[]}""", "screen", 200, 400)

    @Test
    fun completesFromSelectedProviderToolCallWithoutExecutingFinishAsDeviceAction() = runBlocking {
        val device = mockk<LocalAgentDeviceControl>()
        every { device.observe() } returns observation
        val provider = FakeProvider {
            AIChatResponse(
                text = null,
                toolCalls = listOf(AIToolCall("finish", JSONObject("""{"summary":"Done"}"""))),
            )
        }

        val summary = LocalAgentEngine(provider, device).run("task", "Open the app", config, secrets) {}

        assertEquals("Done", summary)
        verify(exactly = 0) { device.execute(any()) }
        assertEquals(config.type, provider.lastConfig?.type)
        assertEquals(secrets, provider.lastSecrets)
    }

    @Test
    fun rejectsUnsupportedActionInsteadOfCallingDeviceControl() = runBlocking {
        val device = mockk<LocalAgentDeviceControl>()
        every { device.observe() } returns observation
        val provider = FakeProvider {
            AIChatResponse(
                text = null,
                toolCalls = listOf(AIToolCall("delete_data", JSONObject())),
            )
        }

        val error = assertThrows(AIProviderException::class.java) {
            runBlocking { LocalAgentEngine(provider, device).run("task", "Clean up", config, secrets) {} }
        }

        assertTrue(error.message.orEmpty().contains("invalid action"))
        verify(exactly = 0) { device.execute(any()) }
    }

    @Test
    fun enforcesStepLimitAndPropagatesCancellation() = runBlocking {
        val device = mockk<LocalAgentDeviceControl>()
        every { device.observe() } returns observation
        every { device.execute(any()) } returns "Action completed."
        val tapProvider = FakeProvider {
            AIChatResponse(
                text = null,
                toolCalls = listOf(AIToolCall("tap", JSONObject("""{"x":1,"y":1}"""))),
            )
        }

        val limitError = assertThrows(AIProviderException::class.java) {
            runBlocking { LocalAgentEngine(tapProvider, device, maxSteps = 2).run("id", "task", config, secrets) {} }
        }
        assertTrue(limitError.message.orEmpty().contains("2-step limit"))
        verify(exactly = 2) { device.execute(any()) }

        val enteredProvider = CompletableDeferred<Unit>()
        val waitingProvider = FakeProvider {
            enteredProvider.complete(Unit)
            awaitCancellation()
        }
        val job = async {
            LocalAgentEngine(waitingProvider, device).run("id", "task", config, secrets) {}
        }
        enteredProvider.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    private class FakeProvider(
        private val response: suspend () -> AIChatResponse,
    ) : AIProvider {
        override val type = AIProviderType.OPENROUTER
        var lastConfig: AIProviderConfig? = null
        var lastSecrets: AIProviderSecrets? = null

        override suspend fun listModels(
            config: AIProviderConfig,
            secrets: AIProviderSecrets,
        ): List<AIModel> = emptyList()

        override suspend fun testConnection(
            config: AIProviderConfig,
            secrets: AIProviderSecrets,
        ): AIConnectionResult = AIConnectionResult.Success("test")

        override suspend fun completeWithTools(
            config: AIProviderConfig,
            secrets: AIProviderSecrets,
            request: AIChatRequest,
        ): AIChatResponse {
            lastConfig = config
            lastSecrets = secrets
            return response()
        }
    }
}
