package com.mobilerun.portal.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AIProviderStorageTest {
    @Test
    fun secretsAreEncryptedPersistedAndProviderSelectionSurvivesReload() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = AIProviderManager(context)
        val gemini = AIProviderManager.newProvider(
            AIProviderType.GEMINI,
            modelId = "gemini-2.0-flash",
        ).copy(id = UUID.randomUUID().toString())
        val openRouter = AIProviderManager.newProvider(
            AIProviderType.OPENROUTER,
            modelId = "openai/gpt-4o-mini",
        ).copy(id = UUID.randomUUID().toString())
        val apiKey = "credential-${UUID.randomUUID()}"

        try {
            val missing = runBlocking {
                AIConnectionTester(manager).test(UUID.randomUUID().toString())
            }
            assertTrue(missing is AIConnectionResult.Failure)
            assertTrue((missing as AIConnectionResult.Failure).message.contains("missing"))
            manager.saveProvider(
                gemini,
                AIProviderSecrets(apiKey, mapOf("X-Test-Header" to "encrypted-too")),
            )
            manager.saveProvider(openRouter, AIProviderSecrets("second-key"))
            manager.setDefaultProvider(openRouter.id)
            manager.setDefaultModel(openRouter.id, "openai/gpt-4.1-mini")

            val reopened = AIProviderManager(context)
            assertEquals(openRouter.id, reopened.defaultProviderId)
            assertEquals("openai/gpt-4.1-mini", reopened.defaultModelId)
            assertEquals("openai/gpt-4.1-mini", reopened.defaultProvider?.modelId)
            assertEquals(
                AIProviderSecrets(apiKey, mapOf("X-Test-Header" to "encrypted-too")),
                reopened.getSecrets(gemini.id),
            )

            val secretPreferences = context.getSharedPreferences("mobilerun_ai_secrets", 0)
            val persistedSecret = secretPreferences.getString(gemini.id, "").orEmpty()
            assertFalse(persistedSecret.contains(apiKey))
            val configPreferences = context.getSharedPreferences("mobilerun_ai_providers", 0)
            assertFalse(configPreferences.all.toString().contains(apiKey))

            val secureStorage = SecureApiKeyStorage(context)
            val firstCiphertext = secretPreferences.getString(gemini.id, null)
            secureStorage.save(gemini.id, AIProviderSecrets(apiKey))
            assertNotEquals(firstCiphertext, secretPreferences.getString(gemini.id, null))
        } finally {
            manager.deleteProvider(gemini.id)
            manager.deleteProvider(openRouter.id)
        }
        assertFalse(manager.hasCredentials(gemini.id))
        assertTrue(manager.getProviders().none { it.id == gemini.id || it.id == openRouter.id })
    }
}
