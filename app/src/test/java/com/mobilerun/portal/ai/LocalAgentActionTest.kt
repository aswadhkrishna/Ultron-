package com.mobilerun.portal.ai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalAgentActionTest {
    @Test
    fun parsesScreenBoundedTapAndWhitelistedKeys() {
        assertEquals(
            LocalAgentAction.Tap(20, 40),
            LocalAgentActionParser.parse("tap", JSONObject("""{"x":20,"y":40}"""), 100, 200),
        )
        assertEquals(
            LocalAgentAction.PressKey("BACK"),
            LocalAgentActionParser.parse("press_key", JSONObject("""{"key":"back"}"""), 100, 200),
        )
    }

    @Test
    fun rejectsOutOfBoundsUnknownAndMalformedActions() {
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentActionParser.parse("tap", JSONObject("""{"x":100,"y":0}"""), 100, 200)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentActionParser.parse("launch_app", JSONObject(), 100, 200)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentActionParser.parse("press_key", JSONObject("""{"key":"POWER"}"""), 100, 200)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentActionParser.parse("swipe", JSONObject("""{"startX":0,"startY":0}"""), 100, 200)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentActionParser.parse("tap", JSONObject("""{"x":1,"y":1,"package":"arbitrary"}"""), 100, 200)
        }
    }
}
