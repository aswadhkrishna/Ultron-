package com.mobilerun.portal.ai

sealed class FastPathRoute {
    data class Action(val action: LocalAgentAction, val summary: String) : FastPathRoute()
    object Cancel : FastPathRoute()
    object None : FastPathRoute()
}

/**
 * Zero-API-call local intent router for direct single-step commands.
 * Runs before invoking any LLM to save tokens and reduce latency.
 */
object LocalFastPathRouter {
    private val openAppRegex = Regex("""^(?:open|launch|start)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val scrollRegex = Regex("""^scroll\s+(up|down|left|right)$""", RegexOption.IGNORE_CASE)

    fun route(rawPrompt: String, installedApps: List<InstalledApp> = emptyList()): FastPathRoute {
        val cleaned = VoiceCommandParser.normalizeCommand(rawPrompt).trim()
        if (cleaned.isEmpty()) return FastPathRoute.None

        // Cancel / stop commands
        if (VoiceCommandParser.isCancelPhrase(cleaned)) {
            return FastPathRoute.Cancel
        }

        val lower = cleaned.lowercase().trimEnd('.', '!', '?')

        // Home
        if (lower in setOf("go home", "home", "home screen", "go to home", "go to home screen")) {
            return FastPathRoute.Action(LocalAgentAction.Home, "Navigated to Home screen.")
        }

        // Back
        if (lower in setOf("go back", "back", "press back", "navigate back")) {
            return FastPathRoute.Action(LocalAgentAction.Back, "Navigated back.")
        }

        // Scroll
        scrollRegex.matchEntire(lower)?.let { match ->
            val direction = match.groupValues[1].uppercase()
            return FastPathRoute.Action(LocalAgentAction.Scroll(direction), "Scrolled $direction.")
        }

        // Single-step "open <app>" (skip multi-step phrases containing "and", "then", ",", etc.)
        openAppRegex.matchEntire(lower)?.let { match ->
            val target = match.groupValues[1].trim()
            val isMultiStep = target.contains(" and ") ||
                target.contains(" then ") ||
                target.contains(',') ||
                target.contains(" to ") ||
                target.contains(" search ") ||
                target.contains(" message ") ||
                target.contains(" send ")
            if (target.isNotEmpty() && !isMultiStep) {
                val resolved = if (installedApps.isNotEmpty()) {
                    when (val res = AppLaunchResolver.resolve(target, installedApps)) {
                        is AppResolution.Found -> res.app
                        else -> null
                    }
                } else {
                    null
                }
                val action = LocalAgentAction.OpenApp(
                    appQuery = resolved?.label ?: target,
                    packageName = resolved?.packageName,
                )
                return FastPathRoute.Action(action, "Opened ${resolved?.label ?: target}.")
            }
        }

        return FastPathRoute.None
    }
}
