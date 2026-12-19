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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAgentEngineTest {
    private val config = AIProviderManager.newProvider(
        AIProviderType.OPENROUTER,
        modelId = "openai/gpt-4o",
    )
    private val secrets = AIProviderSecrets("private-key")
    private val launcherContext = ScreenContext(
        packageName = "com.android.launcher3",
        appName = "Home",
        activityName = "Launcher",
        screenWidth = 1080,
        screenHeight = 2400,
        keyboardVisible = false,
        elements = emptyList(),
        extractedTexts = emptyList(),
        containsSensitiveContent = false,
        captureSource = CaptureSource.MEDIA_PROJECTION,
    )
    private val instagramContext = launcherContext.copy(
        packageName = "com.instagram.android",
        appName = "Instagram",
        activityName = "MainActivity",
    )
    private val observationLauncher = LocalAgentObservation(
        accessibilityJson = launcherContext.formatForPrompt(),
        screenshotJpegBase64 = "screen-b64",
        screenWidth = 1080,
        screenHeight = 2400,
        screenContext = launcherContext,
        installedApps = listOf(
            InstalledApp("com.instagram.android", "Instagram"),
            InstalledApp("com.android.settings", "Settings"),
        ),
    )
    private val observationInstagram = observationLauncher.copy(
        accessibilityJson = instagramContext.formatForPrompt(),
        screenContext = instagramContext,
    )

    @Test
    fun openInstagramAcceptanceFlowLaunchesViaFastPathWithZeroApiCalls() = runBlocking {
        val device = mockk<LocalAgentDeviceControl>()
        every { device.getInstalledApps() } returns listOf(
            InstalledApp("com.instagram.android", "Instagram"),
            InstalledApp("com.android.settings", "Settings"),
        )
        every {
            device.executeWithOutcome(LocalAgentAction.OpenApp("Instagram", "com.instagram.android"))
        } returns ActionExecutionOutcome(true, "Opened Instagram (com.instagram.android) and verified it is in the foreground.")

        var apiCalls = 0
        val provider = FakeProvider {
            apiCalls++
            AIChatResponse(null, listOf(AIToolCall("finish", JSONObject("""{"summary":"done"}"""))))
        }

        val (summary, history) = LocalAgentEngine(provider, device, settleDelayMs = 0L, stepPacingDelayMs = 0L)
            .runWithHistory("t1", "Open Instagram", config, secrets) {}

        assertEquals(0, apiCalls)
        assertTrue(summary.contains("Instagram"))
        assertEquals(1, history.size)
        assertTrue(history.first().verified)
    }

    @Test
    fun openInstagramReportsAccuratelyWhenNotInstalled() = runBlocking {
        val device = mockk<LocalAgentDeviceControl>()
        every { device.getInstalledApps() } returns emptyList()
        every { device.observe(any(), any(), any()) } returns observationLauncher
        every { device.executeWithOutcome(any()) } returns ActionExecutionOutcome(
            success = false,
            message = "'Instagram' is not installed on this device.",
            targetAppNotInstalled = true,
        )
        val provider = FakeProvider {
            AIChatResponse(
                text = null,
                toolCalls = listOf(AIToolCall("open_app", JSONObject("""{"appName":"Instagram"}"""))),
            )
        }

        val error = assertThrows(AIProviderException::class.java) {
            runBlocking {
                LocalAgentEngine(provider, device, settleDelayMs = 0L, stepPacingDelayMs = 0L)
                    .run("t2", "Open Instagram", config, secrets) {}
            }
        }
        assertTrue(error.message.orEmpty().contains("not installed", ignoreCase = true))
    }

    @Test
    fun completesMultiStepSettingsScrollHomeFlow() = runBlocking {
        val settingsCtx = launcherContext.copy(packageName = "com.android.settings", appName = "Settings")
        val settingsObs = observationLauncher.copy(screenContext = settingsCtx)
        val device = mockk<LocalAgentDeviceControl>()
        every { device.getInstalledApps() } returns emptyList()
        every { device.observe(any(), any(), any()) } returnsMany listOf(
            observationLauncher,
            settingsObs,
            settingsObs,
            settingsObs.copy(screenContext = settingsCtx.copy(extractedTexts = listOf("Battery"))),
            settingsObs,
            observationLauncher,
            observationLauncher,
        )
        every { device.executeWithOutcome(any()) } returns ActionExecutionOutcome(true, "Action confirmed.")

        val actions = listOf(
            AIToolCall("open_app", JSONObject("""{"appName":"Settings"}""")),
            AIToolCall("scroll", JSONObject("""{"direction":"DOWN"}""")),
            AIToolCall("home", JSONObject()),
            AIToolCall("finish", JSONObject("""{"summary":"Opened Settings, scrolled, and returned Home."}""")),
        )
        var i = 0
        val provider = FakeProvider { AIChatResponse(null, listOf(actions[i++])) }

        val (summary, history) = LocalAgentEngine(provider, device, settleDelayMs = 0L, stepPacingDelayMs = 0L)
            .runWithHistory("t3", "Open Settings, scroll, and go home", config, secrets) {}

        assertTrue(summary.contains("Settings"))
        assertEquals(4, history.size)
        verify(exactly = 3) { device.executeWithOutcome(any()) }
    }

    @Test
    fun pausesForConfirmationOnConsequentialPayButton() = runBlocking {
        val payScreen = launcherContext.copy(
            elements = listOf(
                UIElementSummary(
                    index = 1,
                    className = "Button",
                    text = "Pay Now",
                    contentDescription = "",
                    resourceId = "btn_pay",
                    left = 100,
                    top = 500,
                    right = 500,
                    bottom = 600,
                    clickable = true,
                ),
            ),
        )
        val device = mockk<LocalAgentDeviceControl>()
        every { device.getInstalledApps() } returns emptyList()
        every { device.observe(any(), any(), any()) } returns observationLauncher.copy(screenContext = payScreen)
        val provider = FakeProvider {
            AIChatResponse(null, listOf(AIToolCall("tap", JSONObject("""{"x":300,"y":550}"""))))
        }

        var asked = false
        val error = assertThrows(AIProviderException::class.java) {
            runBlocking {
                LocalAgentEngine(
                    provider = provider,
                    deviceControl = device,
                    settleDelayMs = 0L,
                    stepPacingDelayMs = 0L,
                    confirmationHandler = { _, _ ->
                        asked = true
                        false
                    },
                ).run("pay", "Buy it", config, secrets) {}
            }
        }
        assertTrue(asked)
        assertTrue(error.message.orEmpty().contains("confirmation", ignoreCase = true))
        verify(exactly = 0) { device.executeWithOutcome(any()) }
    }

    @Test
    fun fallsBackToTextOnlyWhenModelRejectsImagePayload() = runBlocking {
        val device = mockk<LocalAgentDeviceControl>()
        every { device.getInstalledApps() } returns emptyList()
        every { device.observe(any(), any(), any()) } returns observationLauncher
        val seenIncludeImage = mutableListOf<Boolean>()
        val provider = object : AIProvider {
            override val type = AIProviderType.OPENROUTER
            override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets) = emptyList<AIModel>()
            override suspend fun testConnection(config: AIProviderConfig, secrets: AIProviderSecrets) =
                AIConnectionResult.Success("ok")

            override suspend fun completeWithTools(
                config: AIProviderConfig,
                secrets: AIProviderSecrets,
                request: AIChatRequest,
            ): AIChatResponse {
                seenIncludeImage += request.includeImage
                if (request.includeImage) throw VisionUnsupportedException()
                return AIChatResponse(null, listOf(AIToolCall("finish", JSONObject("""{"summary":"Done text-only"}"""))))
            }
        }

        val summary = LocalAgentEngine(
            provider,
            device,
            settleDelayMs = 0L,
            stepPacingDelayMs = 0L,
            defaultIncludeImage = true,
        ).run("txt", "Finish", config, secrets) {}

        assertEquals("Done text-only", summary)
        assertEquals(listOf(true, false), seenIncludeImage)
    }

    @Test
    fun rejectsUnsupportedActionPreventsInfiniteLoopsAndPropagatesCancel() = runBlocking {
        val device = mockk<LocalAgentDeviceControl>()
        every { device.getInstalledApps() } returns emptyList()
        every { device.observe(any(), any(), any()) } returns observationLauncher
        every { device.executeWithOutcome(any()) } returns ActionExecutionOutcome(true, "Tapped.")

        val badProvider = FakeProvider {
            AIChatResponse(null, listOf(AIToolCall("delete_data", JSONObject())))
        }
        val badError = assertThrows(AIProviderException::class.java) {
            runBlocking { LocalAgentEngine(badProvider, device, settleDelayMs = 0L, stepPacingDelayMs = 0L).run("bad", "Clean", config, secrets) {} }
        }
        assertTrue(badError.message.orEmpty().contains("invalid action"))
        verify(exactly = 0) { device.executeWithOutcome(any()) }

        // Repeated identical action with unchanged screen stops before step limit
        val repeatProvider = FakeProvider {
            AIChatResponse(null, listOf(AIToolCall("tap", JSONObject("""{"x":10,"y":10}"""))))
        }
        val loopError = assertThrows(AIProviderException::class.java) {
            runBlocking {
                LocalAgentEngine(repeatProvider, device, maxSteps = 10, maxRepeatedActions = 3, settleDelayMs = 0L, stepPacingDelayMs = 0L)
                    .run("loop", "Tap", config, secrets) {}
            }
        }
        assertTrue(loopError.message.orEmpty().contains("infinite loop", ignoreCase = true))

        // Cancellation propagation
        val enteredProvider = CompletableDeferred<Unit>()
        val waitingProvider = FakeProvider {
            enteredProvider.complete(Unit)
            awaitCancellation()
        }
        val job = async {
            LocalAgentEngine(waitingProvider, device, settleDelayMs = 0L, stepPacingDelayMs = 0L).run("id", "task", config, secrets) {}
        }
        enteredProvider.await()
        job.cancelAndJoin()
        assertFalse(job.isActive)
        assertTrue(job.isCancelled)
    }

    private class FakeProvider(
        private val response: suspend () -> AIChatResponse,
    ) : AIProvider {
        override val type = AIProviderType.OPENROUTER

        override suspend fun listModels(config: AIProviderConfig, secrets: AIProviderSecrets): List<AIModel> = emptyList()

        override suspend fun testConnection(config: AIProviderConfig, secrets: AIProviderSecrets): AIConnectionResult =
            AIConnectionResult.Success("test")

        override suspend fun completeWithTools(
            config: AIProviderConfig,
            secrets: AIProviderSecrets,
            request: AIChatRequest,
        ): AIChatResponse = response()
    }
}
