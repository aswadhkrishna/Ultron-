package com.mobilerun.portal.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenPerceptionTest {
    @Test
    fun redactsPasswordsOtpsCardsAndApiKeys() {
        assertEquals("[REDACTED_PASSWORD]", PrivacyRedactor.redactText("MySecret123", isPasswordField = true))
        assertEquals("[REDACTED_SECRET]", PrivacyRedactor.redactText("849201", contextHint = "Enter OTP code"))
        assertTrue(PrivacyRedactor.redactText("Your verification code is 482913").contains("[REDACTED_OTP]"))
        assertTrue(PrivacyRedactor.redactText("Card 4111 1111 1111 1111").contains("[REDACTED_CARD]"))
        assertTrue(PrivacyRedactor.redactText("Key sk-1234567890abcdef123456").contains("[REDACTED_SECRET]"))
        assertFalse(PrivacyRedactor.redactSecretsFromMessage("bad key my-private-key-99", "my-private-key-99").contains("my-private-key-99"))
    }

    @Test
    fun parsesElementsRedactsSensitiveAndComputesSignature() {
        val stateJson = """
            {
              "phone_state": {
                "currentApp": "Example",
                "packageName": "com.example.app",
                "activityName": "MainActivity",
                "keyboardVisible": false
              },
              "a11y_tree": {
                "className": "FrameLayout",
                "bounds": "0, 0, 1080, 2400",
                "children": [
                  {
                    "index": 1,
                    "className": "Button",
                    "text": "Continue",
                    "isClickable": true,
                    "isEnabled": true,
                    "bounds": "100, 500, 980, 620"
                  },
                  {
                    "index": 2,
                    "className": "EditText",
                    "resourceId": "com.example.app:id/password_input",
                    "text": "hunter2",
                    "isPassword": true,
                    "isEditable": true,
                    "bounds": "100, 300, 980, 420"
                  }
                ]
              }
            }
        """.trimIndent()

        val ctx = ScreenPerceptionParser.parseStateJson(
            stateJson = stateJson,
            screenWidth = 1080,
            screenHeight = 2400,
            captureSource = CaptureSource.MEDIA_PROJECTION,
        )

        assertEquals("com.example.app", ctx.packageName)
        assertTrue(ctx.containsSensitiveContent)
        assertEquals(listOf("Continue"), ctx.extractedTexts)
        val prompt = ctx.formatForPrompt()
        assertFalse(prompt.contains("hunter2"))
        assertTrue(prompt.contains("[REDACTED_PASSWORD]"))
        assertTrue(prompt.contains("Continue"))

        val changed = ctx.copy(packageName = "com.instagram.android")
        assertNotEquals(ctx.signature, changed.signature)
    }

    @Test
    fun detectsSecureWindowErrors() {
        assertTrue(ScreenPerceptionParser.isSecureWindowError("Screenshot failed: Secure window cannot be captured"))
        assertTrue(ScreenPerceptionParser.isSecureWindowError("ERROR_TAKE_SCREENSHOT_SECURE_WINDOW"))
        assertFalse(ScreenPerceptionParser.isSecureWindowError("Screenshot timeout"))
    }
}
