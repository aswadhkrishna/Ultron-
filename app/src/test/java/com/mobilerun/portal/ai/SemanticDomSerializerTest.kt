package com.mobilerun.portal.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticDomSerializerTest {
    @Test
    fun formatsCompactIndexedNodesAndSkipsMeaninglessContainers() {
        val nodes = listOf(
            SemanticDomNode(
                index = 1,
                className = "android.widget.Button",
                text = "Search",
                contentDescription = "",
                resourceId = "btn_search",
                left = 216,
                top = 2140,
                right = 432,
                bottom = 2280,
                clickable = true,
            ),
            SemanticDomNode(
                index = 2,
                className = "android.widget.FrameLayout",
                text = "",
                contentDescription = "",
                resourceId = "",
                left = 0,
                top = 0,
                right = 1080,
                bottom = 2400,
                clickable = false,
            ),
            SemanticDomNode(
                index = 3,
                className = "android.widget.EditText",
                text = "",
                contentDescription = "Message",
                resourceId = "input_msg",
                left = 40,
                top = 1800,
                right = 900,
                bottom = 1920,
                clickable = true,
                editable = true,
            ),
        )

        val formatted = SemanticDomSerializer.format(nodes)
        val lines = formatted.lines()
        assertEquals(2, lines.size)
        assertEquals("[1] Button \"Search\" (216,2140,432,2280)", lines[0])
        assertEquals("[3] EditText \"Message\" (40,1800,900,1920) {edit}", lines[1])
    }

    @Test
    fun redactsPasswordNodeLabels() {
        val node = SemanticDomNode(
            index = 1,
            className = "android.widget.EditText",
            text = "super-secret",
            contentDescription = "",
            resourceId = "pwd",
            left = 10,
            top = 20,
            right = 200,
            bottom = 80,
            editable = true,
            isPassword = true,
            isSensitive = true,
        )
        val line = SemanticDomSerializer.formatLine(node)
        assertFalse(line.contains("super-secret"))
        assertTrue(line.contains("[REDACTED_PASSWORD]"))
        assertTrue(line.contains("redacted"))
    }

    @Test
    fun ocrFallbackTriggersForSparseTreeOrStuckScreenUnlessSecure() {
        assertTrue(
            OcrFallbackPolicy.shouldTriggerOcr(
                meaningfulNodeCount = 2,
                previousSignature = "aaa",
                currentSignature = "bbb",
                screenStuck = false,
                isSecureWindow = false,
            ),
        )
        assertTrue(
            OcrFallbackPolicy.shouldTriggerOcr(
                meaningfulNodeCount = 15,
                previousSignature = "same",
                currentSignature = "same",
                screenStuck = true,
                isSecureWindow = false,
            ),
        )
        assertFalse(
            OcrFallbackPolicy.shouldTriggerOcr(
                meaningfulNodeCount = 15,
                previousSignature = "aaa",
                currentSignature = "bbb",
                screenStuck = false,
                isSecureWindow = false,
            ),
        )
        assertFalse(
            OcrFallbackPolicy.shouldTriggerOcr(
                meaningfulNodeCount = 0,
                previousSignature = "same",
                currentSignature = "same",
                screenStuck = true,
                isSecureWindow = true,
            ),
        )
    }

    @Test
    fun formatsOcrLinesCompactly() {
        val text = OcrResultFormatter.format(
            listOf(OcrTextItem("Play", 100, 200, 240, 260)),
        )
        assertTrue(text.contains("[O1] \"Play\" (100,200,240,260)"))
    }
}
