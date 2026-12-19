package com.mobilerun.portal.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandParserTest {
    @Test
    fun stripsWakePrefixAndNormalizesWhitespace() {
        assertEquals("open Instagram", VoiceCommandParser.normalizeCommand("Ultron, open Instagram"))
        assertEquals("open Settings", VoiceCommandParser.normalizeCommand("Hey Ultron  open   Settings"))
        assertEquals("scroll down", VoiceCommandParser.normalizeCommand("ok ultron: scroll down"))
        assertEquals("open YouTube", VoiceCommandParser.normalizeCommand("open YouTube"))
    }

    @Test
    fun detectsCancelPhrases() {
        assertTrue(VoiceCommandParser.isCancelPhrase("cancel"))
        assertTrue(VoiceCommandParser.isCancelPhrase("Ultron, stop"))
        assertFalse(VoiceCommandParser.isCancelPhrase("open Instagram"))
    }
}
