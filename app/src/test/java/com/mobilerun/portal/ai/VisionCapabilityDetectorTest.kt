package com.mobilerun.portal.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionCapabilityDetectorTest {
    @Test
    fun detectsVisionAndTextOnlyModels() {
        assertEquals(VisionSupport.SUPPORTED, VisionCapabilityDetector.detectByModelId(AIProviderType.GEMINI, "gemini-2.0-flash"))
        assertEquals(VisionSupport.SUPPORTED, VisionCapabilityDetector.detectByModelId(AIProviderType.OPENROUTER, "openai/gpt-4o"))
        assertEquals(VisionSupport.SUPPORTED, VisionCapabilityDetector.detectByModelId(AIProviderType.CUSTOM_OPENAI, "qwen2.5-vl-7b"))
        assertEquals(VisionSupport.TEXT_ONLY, VisionCapabilityDetector.detectByModelId(AIProviderType.CUSTOM_OPENAI, "deepseek-coder-v2"))
        assertEquals(VisionSupport.TEXT_ONLY, VisionCapabilityDetector.detectByModelId(AIProviderType.OPENROUTER, "openai/gpt-3.5-turbo"))
    }

    @Test
    fun parsesOpenRouterArchitectureMetadataAndVisionErrors() {
        val visionJson = JSONObject().put(
            "architecture",
            JSONObject().put("input_modalities", JSONArray().put("text").put("image")),
        )
        val textJson = JSONObject().put(
            "architecture",
            JSONObject().put("modality", "text->text"),
        )
        assertEquals(true, VisionCapabilityDetector.parseOpenRouterVisionFlag(visionJson))
        assertEquals(false, VisionCapabilityDetector.parseOpenRouterVisionFlag(textJson))

        assertTrue(VisionCapabilityDetector.isVisionRejectionError("Model does not support image input"))
        assertFalse(VisionCapabilityDetector.isVisionRejectionError("Rate limit exceeded"))
    }
}
