package com.mobilerun.portal.ai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class DualChannelAndTtsTest {
    @Test
    fun parsesDualChannelFinishDisplayAndSpokenText() {
        val action = LocalAgentActionParser.parse(
            "finish",
            JSONObject(
                """{"summary":"Opened Instagram","display_text":"Instagram is now open.","spoken_text":"ബ്രോ, Instagram open ആക്കിയിട്ടുണ്ട്.","success":true}""",
            ),
            1080,
            2400,
        ) as LocalAgentAction.Finish

        assertEquals("Opened Instagram", action.summary)
        assertEquals("Instagram is now open.", action.displayText)
        assertEquals("ബ്രോ, Instagram open ആക്കിയിട്ടുണ്ട്.", action.spokenText)
        assertTrue(action.success)
    }

    @Test
    fun fallsBackToSummaryWhenDualChannelFieldsOmitted() {
        val action = LocalAgentActionParser.parse(
            "finish",
            JSONObject("""{"summary":"Settings opened."}"""),
            1080,
            2400,
        ) as LocalAgentAction.Finish

        assertEquals("Settings opened.", action.summary)
        assertEquals("Settings opened.", action.displayText)
        assertEquals("Settings opened.", action.spokenText)
        assertTrue(action.success)
    }

    @Test
    fun selectsManglishLocaleWithGracefulFallbackToEnglishIndia() {
        val mlChoice = TtsLocaleSelector.select(
            manglishEnabled = true,
            mlInAvailable = true,
            enInAvailable = true,
            defaultLocale = Locale.US,
        )
        assertEquals("ml", mlChoice.locale.language)
        assertEquals("IN", mlChoice.locale.country)
        assertFalse(mlChoice.missingMalayalamData)

        val fallbackChoice = TtsLocaleSelector.select(
            manglishEnabled = true,
            mlInAvailable = false,
            enInAvailable = true,
            defaultLocale = Locale.US,
        )
        assertEquals("en", fallbackChoice.locale.language)
        assertEquals("IN", fallbackChoice.locale.country)
        assertTrue(fallbackChoice.missingMalayalamData)

        val defaultChoice = TtsLocaleSelector.select(
            manglishEnabled = false,
            mlInAvailable = true,
            enInAvailable = true,
            defaultLocale = Locale.US,
        )
        assertEquals(Locale.US, defaultChoice.locale)
        assertFalse(defaultChoice.missingMalayalamData)
    }
}
