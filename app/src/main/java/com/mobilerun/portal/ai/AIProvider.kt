package com.mobilerun.portal.ai

import kotlinx.coroutines.CancellationException

interface AIProvider {
    val type: AIProviderType

    suspend fun listModels(
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
    ): List<AIModel>

    suspend fun testConnection(
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
    ): AIConnectionResult

    suspend fun completeWithTools(
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
        request: AIChatRequest,
    ): AIChatResponse = throw AIProviderException("This provider does not support tool calling.")
}

class AIConnectionTester(
    private val manager: AIProviderManager,
    private val providers: List<AIProvider> = listOf(
        GeminiProvider(),
        OpenRouterProvider(),
        CustomOpenAIProvider(),
    ),
) {
    suspend fun test(providerId: String): AIConnectionResult {
        return try {
            val config = manager.getProviders().firstOrNull { it.id == providerId }
                ?: return AIConnectionResult.Failure("Provider configuration is missing.")
            val secrets = manager.getSecrets(providerId)
                ?: return AIConnectionResult.Failure("API key is missing.")
            val provider = providers.firstOrNull { it.type == config.type }
                ?: return AIConnectionResult.Failure("This provider type is not supported.")
            provider.testConnection(config, secrets)
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            AIConnectionResult.Failure("Could not read saved provider settings. Re-enter the API key and try again.")
        }
    }

    fun providerFor(type: AIProviderType): AIProvider =
        providers.firstOrNull { it.type == type }
            ?: throw IllegalArgumentException("Unsupported provider type")
}
