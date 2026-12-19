package com.mobilerun.portal.ai

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Pure-Kotlin visual & accessibility perception models and privacy sanitizer
 * for Ultron 2.0. Never persists screenshots or leaks sensitive input values.
 */
data class UIElementSummary(
    val index: Int,
    val className: String,
    val text: String,
    val contentDescription: String,
    val resourceId: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean = false,
    val enabled: Boolean = true,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val checked: Boolean = false,
    val isPassword: Boolean = false,
    val isDialog: Boolean = false,
    val isSensitive: Boolean = false,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    val displayLabel: String
        get() = when {
            isPassword -> "[REDACTED_PASSWORD]"
            text.isNotBlank() -> text
            contentDescription.isNotBlank() -> contentDescription
            resourceId.isNotBlank() -> resourceId.substringAfterLast('/')
            else -> className.substringAfterLast('.')
        }

    val isActionable: Boolean
        get() = clickable || editable || scrollable || isDialog ||
            text.isNotBlank() || contentDescription.isNotBlank()
}

data class ScreenContext(
    val packageName: String,
    val appName: String,
    val activityName: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val keyboardVisible: Boolean,
    val elements: List<UIElementSummary>,
    val extractedTexts: List<String>,
    val containsSensitiveContent: Boolean,
    val captureSource: CaptureSource,
    val secureWindowBlocked: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
) {
    val signature: String
        get() = ScreenPerceptionParser.computeSignature(this)

    fun formatForPrompt(maxChars: Int = DEFAULT_MAX_PROMPT_CHARS): String = buildString {
        appendLine("Foreground app: ${appName.ifBlank { "unknown" }} ($packageName)")
        if (activityName.isNotBlank()) appendLine("Activity: $activityName")
        appendLine("Screen size: ${screenWidth}x${screenHeight} | Keyboard: $keyboardVisible | Source: $captureSource")
        if (secureWindowBlocked) {
            appendLine("Notice: Protected/secure window detected — visual screenshot withheld for privacy.")
        }
        if (containsSensitiveContent) {
            appendLine("Notice: Sensitive field(s) detected and redacted for privacy.")
        }
        val prioritized = elements
            .filter { it.width > 0 && it.height > 0 && it.isActionable }
            .sortedByDescending { elementPriority(it) }
        appendLine("Visible UI elements (${prioritized.size} actionable of ${elements.size} total):")
        for (el in prioritized) {
            val flags = buildList {
                if (el.clickable) add("click")
                if (!el.enabled) add("disabled")
                if (el.scrollable) add("scroll")
                if (el.editable) add("edit")
                if (el.checked) add("checked")
                if (el.isDialog) add("dialog")
                if (el.isPassword || el.isSensitive) add("redacted")
            }.joinToString(",")
            val shortClass = el.className.substringAfterLast('.').ifBlank { "View" }
            val safeLabel = el.displayLabel.replace('\n', ' ').take(MAX_ELEMENT_LABEL_CHARS)
            val idSuffix = if (el.resourceId.isNotBlank()) " id=${el.resourceId.substringAfterLast('/')}" else ""
            val line = "#${el.index} [$shortClass] \"$safeLabel\" @(${el.centerX},${el.centerY}) " +
                "[${el.left},${el.top},${el.right},${el.bottom}]" +
                (if (flags.isNotEmpty()) " {$flags}" else "") + idSuffix
            if (length + line.length + 2 > maxChars) {
                appendLine("... (additional elements omitted)")
                break
            }
            appendLine(line)
        }
    }.trimEnd()

    private fun elementPriority(el: UIElementSummary): Int {
        var score = 0
        if (el.isDialog) score += 50
        if (el.editable) score += 40
        if (el.clickable) score += 30
        if (el.scrollable) score += 20
        if (el.text.isNotBlank()) score += 15
        if (el.contentDescription.isNotBlank()) score += 10
        if (el.resourceId.isNotBlank()) score += 5
        if (!el.enabled) score -= 5
        return score
    }

    companion object {
        const val DEFAULT_MAX_PROMPT_CHARS = 12_000
        private const val MAX_ELEMENT_LABEL_CHARS = 90
    }
}

enum class CaptureSource {
    MEDIA_PROJECTION,
    ACCESSIBILITY_API30,
    ACCESSIBILITY_TREE_ONLY,
    NONE,
}

sealed class ScreenCaptureState {
    object NotGranted : ScreenCaptureState()
    object Active : ScreenCaptureState()
    data class Revoked(val reason: String = "Screen capture permission was revoked.") : ScreenCaptureState()
    data class Error(val message: String) : ScreenCaptureState()
}

object PrivacyRedactor {
    private const val REDACTED_PASSWORD = "[REDACTED_PASSWORD]"
    private const val REDACTED_OTP = "[REDACTED_OTP]"
    private const val REDACTED_SECRET = "[REDACTED_SECRET]"
    private const val REDACTED_CARD = "[REDACTED_CARD]"

    private val apiKeyRegex = Regex(
        """\b(sk-[A-Za-z0-9_\-]{12,}|AIza[0-9A-Za-z_\-]{20,}|gsk_[A-Za-z0-9_\-]{12,}|Bearer\s+[A-Za-z0-9._\-]{12,})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val cardNumberRegex = Regex("""\b(?:\d[ -]*?){13,19}\b""")
    private val otpContextRegex = Regex(
        """(?i)(otp|one[\s-]?time|verification\s*code|security\s*code|passcode|2fa|auth(?:entication)?\s*code|pin\s*(?:is|:))\D{0,20}(\d{4,8})\b""",
    )
    private val sensitiveLabelRegex = Regex(
        """(?i)\b(password|passwd|pwd|passcode|pin\s*code|cvv|cvc|otp|one[\s-]?time\s*code|verification\s*code|secret\s*key|api\s*key)\b""",
    )
    private val sensitivePackageHints = listOf(
        "password", "keychain", "keepass", "bitwarden", "1password", "lastpass",
        "authenticator", "authy", "wallet", "banking", "bank", "upi", "paytm", "phonepe",
    )

    fun redactText(raw: String, isPasswordField: Boolean = false, contextHint: String = ""): String {
        if (isPasswordField) return REDACTED_PASSWORD
        if (raw.isBlank()) return raw
        var result = raw
        if (sensitiveLabelRegex.containsMatchIn(contextHint) && result.any(Char::isDigit) && result.length <= 24) {
            return REDACTED_SECRET
        }
        result = apiKeyRegex.replace(result, REDACTED_SECRET)
        result = otpContextRegex.replace(result) { match ->
            "${match.groupValues[1]} $REDACTED_OTP"
        }
        result = cardNumberRegex.replace(result) { match ->
            val digits = match.value.count(Char::isDigit)
            if (digits in 13..19) REDACTED_CARD else match.value
        }
        return result
    }

    fun isSensitiveField(
        className: String,
        resourceId: String,
        contentDescription: String,
        text: String,
        isPassword: Boolean,
    ): Boolean {
        if (isPassword) return true
        val combined = "$resourceId $contentDescription $className"
        if (sensitiveLabelRegex.containsMatchIn(combined)) return true
        if (otpContextRegex.containsMatchIn(text)) return true
        if (apiKeyRegex.containsMatchIn(text)) return true
        val digitMatches = cardNumberRegex.findAll(text).any { it.value.count(Char::isDigit) in 13..19 }
        return digitMatches
    }

    fun isLikelySensitiveApp(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return sensitivePackageHints.any { lower.contains(it) }
    }

    fun redactSecretsFromMessage(message: String, knownSecret: String? = null): String {
        var sanitized = apiKeyRegex.replace(message, REDACTED_SECRET)
        if (!knownSecret.isNullOrBlank() && knownSecret.length >= 4) {
            sanitized = sanitized.replace(knownSecret, REDACTED_SECRET)
        }
        return sanitized
    }
}

object ScreenPerceptionParser {
    private const val MAX_EXTRACTED_TEXTS = 120
    private val boundsRegex = Regex("""(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)""")

    fun parseStateJson(
        stateJson: String,
        screenWidth: Int,
        screenHeight: Int,
        captureSource: CaptureSource,
        secureWindowBlocked: Boolean = false,
    ): ScreenContext {
        val root = runCatching { JSONObject(stateJson) }.getOrElse { JSONObject() }
        val phoneState = root.optJSONObject("phone_state") ?: JSONObject()
        val packageName = phoneState.optString("packageName", "").takeUnless { it == "null" }.orEmpty()
        val appName = phoneState.optString("currentApp", "").takeUnless { it == "null" }.orEmpty()
        val activityName = phoneState.optString("activityName", "").takeUnless { it == "null" }.orEmpty()
        val keyboardVisible = phoneState.optBoolean("keyboardVisible", false)

        val elements = mutableListOf<UIElementSummary>()
        var containsSensitive = PrivacyRedactor.isLikelySensitiveApp(packageName)

        val tree = root.opt("a11y_tree")
        when (tree) {
            is JSONObject -> collectFromNode(tree, elements) { containsSensitive = true }
            is JSONArray -> {
                for (i in 0 until tree.length()) {
                    tree.optJSONObject(i)?.let { node ->
                        collectFromNode(node, elements) { containsSensitive = true }
                    }
                }
            }
        }

        val extractedTexts = elements
            .asSequence()
            .filter { !it.isPassword && !it.isSensitive }
            .map { it.text.ifBlank { it.contentDescription }.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(MAX_EXTRACTED_TEXTS)
            .toList()

        return ScreenContext(
            packageName = packageName,
            appName = appName,
            activityName = activityName,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            keyboardVisible = keyboardVisible,
            elements = elements,
            extractedTexts = extractedTexts,
            containsSensitiveContent = containsSensitive,
            captureSource = captureSource,
            secureWindowBlocked = secureWindowBlocked,
        )
    }

    private fun collectFromNode(
        node: JSONObject,
        output: MutableList<UIElementSummary>,
        onSensitiveDetected: () -> Unit,
    ) {
        val className = node.optString("className", "")
        val resourceId = node.optString("resourceId", node.optString("viewIdResourceName", ""))
        val rawText = node.optString("text", "").takeUnless { it == "null" }.orEmpty()
        val rawDesc = node.optString("contentDescription", "").takeUnless { it == "null" }.orEmpty()
        val isPassword = node.optBoolean("isPassword", false) ||
            node.optBoolean("password", false) ||
            className.contains("Password", ignoreCase = true)
        val clickable = node.optBoolean("isClickable", node.optBoolean("clickable", false))
        val enabled = node.optBoolean("isEnabled", node.optBoolean("enabled", true))
        val scrollable = node.optBoolean("isScrollable", node.optBoolean("scrollable", false))
        val editable = node.optBoolean("isEditable", node.optBoolean("editable", false)) ||
            className.contains("EditText", ignoreCase = true)
        val checked = node.optBoolean("isChecked", node.optBoolean("checked", false))
        val isDialog = className.contains("Dialog", ignoreCase = true) ||
            className.contains("AlertDialog", ignoreCase = true)

        val sensitive = PrivacyRedactor.isSensitiveField(className, resourceId, rawDesc, rawText, isPassword)
        if (sensitive) onSensitiveDetected()

        val safeText = PrivacyRedactor.redactText(rawText, isPassword, "$resourceId $rawDesc")
        val safeDesc = PrivacyRedactor.redactText(rawDesc, isPassword, resourceId)

        val bounds = parseBounds(node.opt("bounds") ?: node.opt("boundsInScreen"))
        if (bounds != null && (bounds.third > bounds.first && bounds.fourth > bounds.second)) {
            val index = node.optInt("index", output.size + 1)
            output.add(
                UIElementSummary(
                    index = index,
                    className = className,
                    text = safeText,
                    contentDescription = safeDesc,
                    resourceId = resourceId,
                    left = bounds.first,
                    top = bounds.second,
                    right = bounds.third,
                    bottom = bounds.fourth,
                    clickable = clickable,
                    enabled = enabled,
                    scrollable = scrollable,
                    editable = editable,
                    checked = checked,
                    isPassword = isPassword,
                    isDialog = isDialog,
                    isSensitive = sensitive,
                ),
            )
        }

        val children = node.optJSONArray("children") ?: return
        for (i in 0 until children.length()) {
            children.optJSONObject(i)?.let { collectFromNode(it, output, onSensitiveDetected) }
        }
    }

    private data class Quad(val first: Int, val second: Int, val third: Int, val fourth: Int)

    private fun parseBounds(raw: Any?): Quad? {
        return when (raw) {
            is String -> {
                val match = boundsRegex.find(raw) ?: return null
                val vals = match.groupValues.drop(1).mapNotNull { it.toIntOrNull() }
                if (vals.size == 4) Quad(vals[0], vals[1], vals[2], vals[3]) else null
            }
            is JSONObject -> {
                val left = raw.optInt("left", Int.MIN_VALUE)
                val top = raw.optInt("top", Int.MIN_VALUE)
                val right = raw.optInt("right", Int.MIN_VALUE)
                val bottom = raw.optInt("bottom", Int.MIN_VALUE)
                if (left != Int.MIN_VALUE && top != Int.MIN_VALUE && right != Int.MIN_VALUE && bottom != Int.MIN_VALUE) {
                    Quad(left, top, right, bottom)
                } else {
                    null
                }
            }
            else -> null
        }
    }

    fun computeSignature(context: ScreenContext): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val payload = buildString {
            append(context.packageName).append('|')
            append(context.activityName).append('|')
            append(context.keyboardVisible).append('|')
            context.elements.take(60).forEach { el ->
                append(el.displayLabel).append('@')
                    .append(el.left).append(',').append(el.top).append(';')
            }
        }
        return digest.digest(payload.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
    }

    fun isSecureWindowError(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("secure window") ||
            lower.contains("secure_window") ||
            lower.contains("flag_secure") ||
            lower.contains("protected content")
    }
}
