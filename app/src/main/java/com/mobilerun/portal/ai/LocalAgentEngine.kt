package com.mobilerun.portal.ai

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

enum class ExecutionPhase(val label: String) {
    IDLE("IDLE"),
    OBSERVING("OBSERVING"),
    PLANNING("PLANNING"),
    ACTING("ACTING"),
    VERIFYING("VERIFYING"),
    AWAITING_CONFIRMATION("CONFIRM"),
    COMPLETED("DONE"),
    FAILED("ERROR"),
    CANCELLED("STOPPED"),
}

data class ExecutionStepRecord(
    val step: Int,
    val actionName: String,
    val detail: String,
    val verified: Boolean,
    val message: String,
    val screenPackage: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
)

sealed class LocalAgentRunState {
    object Idle : LocalAgentRunState()
    data class Running(
        val taskId: String,
        val step: Int,
        val maxSteps: Int,
        val message: String,
        val phase: ExecutionPhase = ExecutionPhase.OBSERVING,
        val currentAction: String = "",
        val history: List<ExecutionStepRecord> = emptyList(),
        val visionMode: VisionSupport = VisionSupport.UNKNOWN,
        val notice: String? = null,
    ) : LocalAgentRunState()
    data class AwaitingConfirmation(
        val taskId: String,
        val step: Int,
        val maxSteps: Int,
        val actionLabel: String,
        val reason: String,
        val history: List<ExecutionStepRecord> = emptyList(),
    ) : LocalAgentRunState()
    data class Completed(
        val taskId: String,
        val summary: String,
        val history: List<ExecutionStepRecord> = emptyList(),
    ) : LocalAgentRunState()
    data class Failed(
        val taskId: String,
        val message: String,
        val history: List<ExecutionStepRecord> = emptyList(),
    ) : LocalAgentRunState()
    data class Cancelled(
        val taskId: String,
        val history: List<ExecutionStepRecord> = emptyList(),
    ) : LocalAgentRunState()
}

/**
 * Flags consequential actions (purchases, payments, account deletion, outbound messages)
 * so the orchestrator pauses for explicit user approval before executing them.
 */
object SafetyGuard {
    private val highRiskKeywords = listOf(
        "purchase", "buy now", "pay now", "place order", "checkout", "confirm payment",
        "transfer money", "send money", "delete account", "remove account", "factory reset",
        "change password", "uninstall", "wire transfer", "authorize payment",
    )

    fun requiresConfirmation(
        action: LocalAgentAction,
        screenContext: ScreenContext?,
        userPrompt: String,
    ): String? {
        if (action is LocalAgentAction.Tap && screenContext != null) {
            val hit = screenContext.elements.firstOrNull { el ->
                el.clickable &&
                    action.x in el.left..el.right &&
                    action.y in el.top..el.bottom
            }
            if (hit != null) {
                val targetText = "${hit.text} ${hit.contentDescription}".lowercase()
                highRiskKeywords.firstOrNull { targetText.contains(it) }?.let { kw ->
                    return "Target button \"${hit.displayLabel.take(40)}\" looks consequential ($kw). Confirm?"
                }
            }
        }
        if (action is LocalAgentAction.TypeText) {
            val promptLower = userPrompt.lowercase()
            if (promptLower.contains("password") && screenContext?.containsSensitiveContent == true) {
                return "Typing into a sensitive/password field requires your confirmation."
            }
        }
        return null
    }
}

class LocalAgentEngine(
    private val provider: AIProvider,
    private val deviceControl: LocalAgentDeviceControl,
    private val maxSteps: Int = DEFAULT_MAX_STEPS,
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
    private val maxRepeatedActions: Int = DEFAULT_MAX_REPEATED_ACTIONS,
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    private val confirmationHandler: (suspend (actionLabel: String, reason: String) -> Boolean)? = null,
) {
    init {
        require(maxSteps in 1..MAX_ALLOWED_STEPS)
        require(maxConsecutiveFailures in 1..10)
        require(maxRepeatedActions in 2..10)
    }

    suspend fun run(
        taskId: String,
        prompt: String,
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
        onProgress: (LocalAgentRunState.Running) -> Unit,
    ): String = runWithHistory(taskId, prompt, config, secrets, onProgress).first

    suspend fun runWithHistory(
        taskId: String,
        prompt: String,
        config: AIProviderConfig,
        secrets: AIProviderSecrets,
        onProgress: (LocalAgentRunState.Running) -> Unit,
    ): Pair<String, List<ExecutionStepRecord>> {
        require(prompt.isNotBlank()) { "Task prompt is required." }
        val history = mutableListOf<ExecutionStepRecord>()
        var visionSupport = VisionCapabilityDetector.detectByModelId(config.type, config.modelId)
        var sendImages = visionSupport != VisionSupport.TEXT_ONLY
        var notice: String? = if (!sendImages) {
            "Text-only model selected — visual automation requires a vision-capable model. Using accessibility tree."
        } else {
            null
        }
        var consecutiveFailures = 0
        var lastActionKey = ""
        var repeatedCount = 0

        repeat(maxSteps) { stepIndex ->
            val step = stepIndex + 1
            currentCoroutineContext().ensureActive()

            // 1. OBSERVE
            onProgress(
                LocalAgentRunState.Running(
                    taskId = taskId,
                    step = step,
                    maxSteps = maxSteps,
                    message = "Observing screen…",
                    phase = ExecutionPhase.OBSERVING,
                    history = history.toList(),
                    visionMode = visionSupport,
                    notice = notice,
                ),
            )
            val observation = deviceControl.observe(includeScreenshot = sendImages)
            val beforePkg = observation.screenContext?.packageName.orEmpty()
            val beforeSig = observation.screenContext?.signature.orEmpty()
            currentCoroutineContext().ensureActive()

            // 2. PLAN
            onProgress(
                LocalAgentRunState.Running(
                    taskId = taskId,
                    step = step,
                    maxSteps = maxSteps,
                    message = "Planning next action with ${config.name}…",
                    phase = ExecutionPhase.PLANNING,
                    history = history.toList(),
                    visionMode = visionSupport,
                    notice = notice,
                ),
            )
            val request = AIChatRequest(
                prompt = buildPrompt(prompt, observation, history, step, maxSteps, sendImages),
                screenshotBase64 = if (sendImages) observation.screenshotJpegBase64 else "",
                tools = LocalAgentTools.definitions,
                includeImage = sendImages && observation.screenshotJpegBase64.isNotBlank(),
            )
            val response = try {
                provider.completeWithTools(config, secrets, request)
            } catch (e: VisionUnsupportedException) {
                if (sendImages) {
                    sendImages = false
                    visionSupport = VisionSupport.TEXT_ONLY
                    notice = e.message
                    // Retry this step without image payload so text-only models degrade clearly
                    provider.completeWithTools(
                        config,
                        secrets,
                        request.copy(screenshotBase64 = "", includeImage = false),
                    )
                } else {
                    throw e
                }
            }
            currentCoroutineContext().ensureActive()

            if (response.toolCalls.size != 1) {
                consecutiveFailures++
                history += ExecutionStepRecord(
                    step = step,
                    actionName = "plan_error",
                    detail = "returned ${response.toolCalls.size} tool calls",
                    verified = false,
                    message = "Model must return exactly one device action at a time.",
                    screenPackage = beforePkg,
                )
                if (consecutiveFailures >= maxConsecutiveFailures) {
                    throw AIProviderException("The model must return exactly one device action at a time.")
                }
                return@repeat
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

            if (action is LocalAgentAction.Finish) {
                val summary = action.summary.ifBlank { if (action.success) "Task completed." else "Task could not be completed." }
                history += ExecutionStepRecord(
                    step = step,
                    actionName = action.humanLabel(),
                    detail = summary,
                    verified = action.success,
                    message = summary,
                    screenPackage = beforePkg,
                )
                if (!action.success) {
                    throw AIProviderException(summary)
                }
                return summary to history.toList()
            }

            if (action is LocalAgentAction.AskUser) {
                return "Waiting for user input: ${action.question}" to history.toList()
            }

            // Guard against stuck infinite loops
            val actionKey = "${toolCall.name}:${toolCall.arguments}"
            if (actionKey == lastActionKey) {
                repeatedCount++
                if (repeatedCount >= maxRepeatedActions) {
                    throw AIProviderException(
                        "Stopped to avoid an infinite loop after repeating '${action.humanLabel()}' $repeatedCount times with no progress.",
                    )
                }
            } else {
                lastActionKey = actionKey
                repeatedCount = 1
            }

            // Safety confirmation gate for consequential actions
            val confirmReason = SafetyGuard.requiresConfirmation(action, observation.screenContext, prompt)
            if (confirmReason != null) {
                val handler = confirmationHandler
                val approved = handler?.invoke(action.humanLabel(), confirmReason) ?: false
                if (!approved) {
                    throw AIProviderException("Action '${action.humanLabel()}' stopped pending user confirmation: $confirmReason")
                }
            }

            // 3. ACT
            onProgress(
                LocalAgentRunState.Running(
                    taskId = taskId,
                    step = step,
                    maxSteps = maxSteps,
                    message = "Executing ${action.humanLabel()}…",
                    phase = ExecutionPhase.ACTING,
                    currentAction = action.humanLabel(),
                    history = history.toList(),
                    visionMode = visionSupport,
                    notice = notice,
                ),
            )
            currentCoroutineContext().ensureActive()
            val outcome = deviceControl.executeWithOutcome(action)

            if (outcome.targetAppNotInstalled) {
                history += ExecutionStepRecord(
                    step = step,
                    actionName = action.humanLabel(),
                    detail = outcome.message,
                    verified = false,
                    message = outcome.message,
                    screenPackage = beforePkg,
                )
                throw AIProviderException(outcome.message)
            }

            // 4. VERIFY
            onProgress(
                LocalAgentRunState.Running(
                    taskId = taskId,
                    step = step,
                    maxSteps = maxSteps,
                    message = "Verifying result of ${action.humanLabel()}…",
                    phase = ExecutionPhase.VERIFYING,
                    currentAction = action.humanLabel(),
                    history = history.toList(),
                    visionMode = visionSupport,
                    notice = notice,
                ),
            )
            if (settleDelayMs > 0L) delay(settleDelayMs)
            currentCoroutineContext().ensureActive()

            val postCheck = runCatching { deviceControl.observe(includeScreenshot = false) }.getOrNull()
            val afterPkg = postCheck?.screenContext?.packageName.orEmpty()
            val afterSig = postCheck?.screenContext?.signature.orEmpty()
            val screenChanged = afterSig.isNotBlank() && afterSig != beforeSig

            val verified = when (action) {
                is LocalAgentAction.OpenApp -> outcome.success
                is LocalAgentAction.TypeText -> outcome.success
                is LocalAgentAction.Back, is LocalAgentAction.Home -> outcome.success && (screenChanged || afterPkg != beforePkg)
                else -> outcome.success && (screenChanged || postCheck == null)
            }

            val verifyMessage = when {
                !outcome.success -> outcome.message
                action is LocalAgentAction.OpenApp -> outcome.message
                screenChanged -> "${outcome.message} Screen updated ($afterPkg)."
                else -> "${outcome.message} Screen appeared unchanged — consider a different target or action."
            }

            history += ExecutionStepRecord(
                step = step,
                actionName = action.humanLabel(),
                detail = if (afterPkg.isNotBlank()) "→ $afterPkg" else "",
                verified = verified,
                message = verifyMessage,
                screenPackage = afterPkg.ifBlank { beforePkg },
            )

            if (!outcome.success) {
                consecutiveFailures++
                if (consecutiveFailures >= maxConsecutiveFailures) {
                    throw AIProviderException(
                        "Stopped after $consecutiveFailures consecutive failed actions. Last error: ${outcome.message}",
                    )
                }
            } else {
                consecutiveFailures = 0
                if (screenChanged) repeatedCount = 0
            }
        }
        throw AIProviderException("Local agent reached its $maxSteps-step limit before completing the task.")
    }

    private fun buildPrompt(
        task: String,
        observation: LocalAgentObservation,
        history: List<ExecutionStepRecord>,
        step: Int,
        limit: Int,
        includeImage: Boolean,
    ): String = buildString {
        appendLine("You are Ultron, an autonomous Android device agent.")
        appendLine("Rules:")
        appendLine("- Return exactly ONE tool call per turn.")
        appendLine("- To open an app, ALWAYS call open_app with its packageName or appName instead of navigating the app drawer manually.")
        appendLine("- Verify the foreground app matches the goal before calling finish.")
        appendLine("- If an app is not installed or an action cannot succeed, call finish with success=false and explain clearly.")
        appendLine("- If an action did not change the screen, choose a different action.")
        appendLine("- Ask the user via ask_user if the command is ambiguous or risky.")
        if (!includeImage) {
            appendLine("- No screenshot is attached (text-only mode). Rely on the structured UI elements below.")
        }
        appendLine()
        appendLine("User command: $task")
        appendLine("Step: $step of $limit")
        appendLine("Screen dimensions: ${observation.screenWidth}x${observation.screenHeight}")
        if (observation.installedApps.isNotEmpty()) {
            appendLine("Installed launchable apps: ${AppLaunchResolver.formatCompactAppList(observation.installedApps)}")
        }
        appendLine()
        appendLine(observation.accessibilityJson)
        if (history.isNotEmpty()) {
            appendLine()
            appendLine("Recent execution history:")
            history.takeLast(MAX_HISTORY_ENTRIES).forEach { rec ->
                val mark = if (rec.verified) "OK" else "UNVERIFIED"
                appendLine("Step ${rec.step} [$mark] ${rec.actionName}: ${rec.message}")
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_STEPS = 25
        const val MAX_ALLOWED_STEPS = 60
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 3
        const val DEFAULT_MAX_REPEATED_ACTIONS = 3
        const val DEFAULT_SETTLE_DELAY_MS = 450L
        private const val MAX_HISTORY_ENTRIES = 8
    }
}
