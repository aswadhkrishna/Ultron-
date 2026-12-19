package com.mobilerun.portal.ai

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

sealed class LocalAgentRunState {
    object Idle : LocalAgentRunState()
    data class Running(val taskId: String, val step: Int, val maxSteps: Int, val message: String) :
        LocalAgentRunState()
    data class Completed(val taskId: String, val summary: String) : LocalAgentRunState()
    data class Failed(val taskId: String, val message: String) : LocalAgentRunState()
    data class Cancelled(val taskId: String) : LocalAgentRunState()
}

class LocalAgentEngine(
    private val provider: AIProvider,
    private val deviceControl: LocalAgentDeviceControl,
    private val maxSteps: Int = DEFAULT_MAX_STEPS,
) {
    init {
        require(maxSteps in 1..MAX_ALLOWED_STEPS)
    }

    suspend fun run(
        taskId: String,
        prompt: String,
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
        onProgress: (LocalAgentRunState.Running) -> Unit,
    ): String {
        require(prompt.isNotBlank()) { "Task prompt is required." }
        val history = mutableListOf<String>()
        repeat(maxSteps) { stepIndex ->
            currentCoroutineContext().ensureActive()
            onProgress(
                LocalAgentRunState.Running(
                    taskId = taskId,
                    step = stepIndex + 1,
                    maxSteps = maxSteps,
                    message = "Inspecting the current screen…",
                ),
            )
            val observation = deviceControl.observe()
            currentCoroutineContext().ensureActive()
            val request = AIChatRequest(
                prompt = buildPrompt(prompt, observation, history, stepIndex + 1, maxSteps),
                screenshotBase64 = observation.screenshotJpegBase64,
                tools = LocalAgentTools.definitions,
            )
            onProgress(
                LocalAgentRunState.Running(
                    taskId = taskId,
                    step = stepIndex + 1,
                    maxSteps = maxSteps,
                    message = "Asking ${config.name} for the next action…",
                ),
            )
            val response = provider.completeWithTools(config, secrets, request)
            currentCoroutineContext().ensureActive()
            if (response.toolCalls.size != 1) {
                throw AIProviderException("The model must return exactly one device action at a time.")
            }
            val toolCall = response.toolCalls.single()
            val action = try {
                LocalAgentActionParser.parse(
                    toolCall.name,
                    toolCall.arguments,
                    observation.screenWidth,
                    observation.screenHeight,
                )
            } catch (exception: IllegalArgumentException) {
                throw AIProviderException("The model returned an invalid action: ${exception.message}", exception)
            }
            if (action is LocalAgentAction.Finish) return action.summary

            val actionName = toolCall.name
            onProgress(
                LocalAgentRunState.Running(
                    taskId = taskId,
                    step = stepIndex + 1,
                    maxSteps = maxSteps,
                    message = "Executing $actionName…",
                ),
            )
            currentCoroutineContext().ensureActive()
            val result = deviceControl.execute(action)
            history += "Step ${stepIndex + 1}: $actionName -> $result"
        }
        throw AIProviderException("Local agent reached its $maxSteps-step limit before completing the task.")
    }

    private fun buildPrompt(
        task: String,
        observation: LocalAgentObservation,
        history: List<String>,
        step: Int,
        limit: Int,
    ): String = buildString {
        appendLine(
            "You are controlling an Android device for one user task. Use only the available functions. " +
                "Inspect the supplied screenshot and accessibility tree. Make one safe action, then wait for a new observation. " +
                "Do not repeat actions that did not work. Call finish only when done or unable to proceed.",
        )
        appendLine("Task: $task")
        appendLine("Current step: $step of $limit")
        appendLine("Screen dimensions: ${observation.screenWidth}x${observation.screenHeight}")
        appendLine("Accessibility state JSON (may be truncated):")
        appendLine(observation.accessibilityJson)
        if (history.isNotEmpty()) {
            appendLine("Recent completed actions:")
            history.takeLast(MAX_HISTORY_ENTRIES).forEach { appendLine(it) }
        }
    }

    companion object {
        const val DEFAULT_MAX_STEPS = 30
        const val MAX_ALLOWED_STEPS = 60
        private const val MAX_HISTORY_ENTRIES = 10
    }
}
