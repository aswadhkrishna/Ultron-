package com.mobilerun.portal.ai

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

data class SemanticDomNode(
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
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val enabled: Boolean = true,
    val isPassword: Boolean = false,
    val isSensitive: Boolean = false,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    val shortClass: String
        get() = className.substringAfterLast('.').ifBlank { "View" }

    val label: String
        get() = when {
            isPassword -> "[REDACTED_PASSWORD]"
            text.isNotBlank() -> text.replace('\n', ' ').trim()
            contentDescription.isNotBlank() -> contentDescription.replace('\n', ' ').trim()
            resourceId.isNotBlank() -> resourceId.substringAfterLast('/')
            else -> ""
        }

    val isMeaningful: Boolean
        get() = width > 0 && height > 0 &&
            (clickable || editable || scrollable || text.isNotBlank() || contentDescription.isNotBlank())
}

data class SemanticDomSnapshot(
    val nodes: List<SemanticDomNode>,
    val formattedText: String,
    val liveNodeRefs: Map<Int, AccessibilityNodeInfo> = emptyMap(),
) {
    fun nodeByIndex(index: Int): SemanticDomNode? = nodes.firstOrNull { it.index == index }

    fun liveNodeByIndex(index: Int): AccessibilityNodeInfo? = liveNodeRefs[index]
}

object SemanticDomSerializer {
    const val DEFAULT_MAX_CHARS = 8_000
    const val MAX_NODES = 180
    private const val MAX_LABEL_CHARS = 80

    fun formatLine(node: SemanticDomNode): String {
        val safeLabel = node.label.take(MAX_LABEL_CHARS)
        val quotedLabel = if (safeLabel.isNotEmpty()) " \"$safeLabel\"" else ""
        val flags = buildList {
            if (node.editable) add("edit")
            if (node.scrollable) add("scroll")
            if (!node.enabled) add("disabled")
            if (node.isPassword || node.isSensitive) add("redacted")
        }.joinToString(",")
        val flagSuffix = if (flags.isNotEmpty()) " {$flags}" else ""
        return "[${node.index}] ${node.shortClass}$quotedLabel (${node.left},${node.top},${node.right},${node.bottom})$flagSuffix"
    }

    fun format(nodes: List<SemanticDomNode>, maxChars: Int = DEFAULT_MAX_CHARS): String = buildString {
        for (node in nodes) {
            if (!node.isMeaningful) continue
            val line = formatLine(node)
            if (length + line.length + 1 > maxChars) {
                appendLine("... (additional nodes omitted)")
                break
            }
            appendLine(line)
        }
    }.trimEnd()

    fun fromElements(elements: List<UIElementSummary>): List<SemanticDomNode> {
        var nextIndex = 1
        return elements.mapNotNull { el ->
            val node = SemanticDomNode(
                index = if (el.index > 0) el.index else nextIndex,
                className = el.className,
                text = el.text,
                contentDescription = el.contentDescription,
                resourceId = el.resourceId,
                left = el.left,
                top = el.top,
                right = el.right,
                bottom = el.bottom,
                clickable = el.clickable,
                editable = el.editable,
                scrollable = el.scrollable,
                enabled = el.enabled,
                isPassword = el.isPassword,
                isSensitive = el.isSensitive,
            )
            if (!node.isMeaningful) return@mapNotNull null
            nextIndex++
            node
        }.take(MAX_NODES)
    }

    fun captureFromRoot(
        root: AccessibilityNodeInfo?,
        maxChars: Int = DEFAULT_MAX_CHARS,
    ): SemanticDomSnapshot {
        if (root == null) return SemanticDomSnapshot(emptyList(), "", emptyMap())
        val nodes = mutableListOf<SemanticDomNode>()
        val refs = linkedMapOf<Int, AccessibilityNodeInfo>()
        var nextIndex = 1

        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null || nodes.size >= MAX_NODES) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val className = node.className?.toString().orEmpty()
            val resourceId = node.viewIdResourceName?.toString().orEmpty()
            val rawText = node.text?.toString().orEmpty()
            val rawDesc = node.contentDescription?.toString().orEmpty()
            val isPassword = node.isPassword || className.contains("Password", ignoreCase = true)
            val clickable = node.isClickable
            val editable = node.isEditable || className.contains("EditText", ignoreCase = true)
            val scrollable = node.isScrollable
            val enabled = node.isEnabled
            val sensitive = PrivacyRedactor.isSensitiveField(className, resourceId, rawDesc, rawText, isPassword)
            val safeText = PrivacyRedactor.redactText(rawText, isPassword, "$resourceId $rawDesc")
            val safeDesc = PrivacyRedactor.redactText(rawDesc, isPassword, resourceId)

            val semantic = SemanticDomNode(
                index = nextIndex,
                className = className,
                text = safeText,
                contentDescription = safeDesc,
                resourceId = resourceId,
                left = rect.left,
                top = rect.top,
                right = rect.right,
                bottom = rect.bottom,
                clickable = clickable,
                editable = editable,
                scrollable = scrollable,
                enabled = enabled,
                isPassword = isPassword,
                isSensitive = sensitive,
            )
            if (node.isVisibleToUser && semantic.isMeaningful) {
                nodes += semantic
                refs[nextIndex] = node
                nextIndex++
            }
            for (i in 0 until node.childCount) {
                if (nodes.size >= MAX_NODES) break
                visit(node.getChild(i))
            }
        }

        visit(root)
        return SemanticDomSnapshot(
            nodes = nodes,
            formattedText = format(nodes, maxChars),
            liveNodeRefs = refs,
        )
    }
}

object OcrFallbackPolicy {
    const val MIN_MEANINGFUL_NODES = 3

    fun shouldTriggerOcr(
        meaningfulNodeCount: Int,
        previousSignature: String,
        currentSignature: String,
        screenStuck: Boolean,
        isSecureWindow: Boolean,
    ): Boolean {
        if (isSecureWindow) return false
        if (meaningfulNodeCount <= MIN_MEANINGFUL_NODES) return true
        if (screenStuck && previousSignature.isNotBlank() && currentSignature == previousSignature) {
            return true
        }
        return false
    }
}
