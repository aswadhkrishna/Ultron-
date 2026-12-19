package com.mobilerun.portal.ai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalAgentActionTest {
    @Test
    fun parsesScreenBoundedTapLongPressScrollOpenAppAndNavigationActions() {
        assertEquals(
            LocalAgentAction.Tap(20, 40),
            LocalAgentActionParser.parse("tap", JSONObject("""{"x":20,"y":40}"""), 100, 200),
        )
        assertEquals(
            LocalAgentAction.LongPress(20, 40, 700),
            LocalAgentActionParser.parse("long_press", JSONObject("""{"x":20,"y":40,"durationMs":700}"""), 100, 200),
        )
        assertEquals(
            LocalAgentAction.Scroll("DOWN"),
            LocalAgentActionParser.parse("scroll", JSONObject("""{"direction":"down"}"""), 100, 200),
        )
        assertEquals(
            LocalAgentAction.OpenApp("Instagram", "com.instagram.android"),
            LocalAgentActionParser.parse(
                "open_app",
                JSONObject("""{"appName":"Instagram","packageName":"com.instagram.android"}"""),
                100,
                200,
            ),
        )
        assertEquals(LocalAgentAction.Back, LocalAgentActionParser.parse("back", JSONObject(), 100, 200))
        assertEquals(LocalAgentAction.Home, LocalAgentActionParser.parse("home", JSONObject(), 100, 200))
        assertEquals(
            LocalAgentAction.PressKey("BACK"),
            LocalAgentActionParser.parse("press_key", JSONObject("""{"key":"back"}"""), 100, 200),
        )
        assertEquals(
            LocalAgentAction.AskUser("Which account?"),
            LocalAgentActionParser.parse("ask_user", JSONObject("""{"question":"Which account?"}"""), 100, 200),
        )
        assertEquals(
            LocalAgentAction.Finish("Not installed", success = false),
            LocalAgentActionParser.parse("finish", JSONObject("""{"summary":"Not installed","success":false}"""), 100, 200),
        )
        assertEquals(
            LocalAgentAction.ClickNode(3),
            LocalAgentActionParser.parse("click_node", JSONObject("""{"index":3}"""), 100, 200),
        )
        assertEquals(
            LocalAgentAction.SetTextNode(2, "hello"),
            LocalAgentActionParser.parse("set_text_node", JSONObject("""{"index":2,"text":"hello"}"""), 100, 200),
        )
    }

    @Test
    fun rejectsOutOfBoundsUnknownAndMalformedActions() {
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentActionParser.parse("tap", JSONObject("""{"x":100,"y":0}"""), 100, 200)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentActionParser.parse("delete_everything", JSONObject(), 100, 200)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentActionParser.parse("open_app", JSONObject(), 100, 200)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentActionParser.parse("scroll", JSONObject("""{"direction":"DIAGONAL"}"""), 100, 200)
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
