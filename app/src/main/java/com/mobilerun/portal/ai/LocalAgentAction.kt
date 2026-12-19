package com.mobilerun.portal.ai

import org.json.JSONObject

sealed class LocalAgentAction {
    data class Tap(val x: Int, val y: Int) : LocalAgentAction()
    data class Swipe(val startX: Int, val startY: Int, val endX: Int, val endY: Int, val durationMs: Int) :
        LocalAgentAction()
    data class TypeText(val text: String, val clear: Boolean) : LocalAgentAction()
    data class PressKey(val key: String) : LocalAgentAction()
    data class Finish(val summary: String) : LocalAgentAction()
}

object LocalAgentActionParser {
    const val MAX_TEXT_LENGTH = 2_000
    const val MIN_SWIPE_DURATION_MS = 50
    const val MAX_SWIPE_DURATION_MS = 3_000

    fun parse(name: String, args: JSONObject, screenWidth: Int, screenHeight: Int): LocalAgentAction {
        require(screenWidth > 0 && screenHeight > 0) { "Screen dimensions are unavailable." }
        return when (name) {
            "tap" -> {
                requireKeys(args, "x", "y")
                val x = intArg(args, "x")
                val y = intArg(args, "y")
                require(x in 0 until screenWidth && y in 0 until screenHeight) {
                    "Tap coordinates are outside the screen."
                }
                LocalAgentAction.Tap(x, y)
            }

            "swipe" -> {
                requireKeys(args, "startX", "startY", "endX", "endY", "durationMs")
                val startX = intArg(args, "startX")
                val startY = intArg(args, "startY")
                val endX = intArg(args, "endX")
                val endY = intArg(args, "endY")
                val duration = intArg(args, "durationMs")
                require(
                    startX in 0 until screenWidth && endX in 0 until screenWidth &&
                        startY in 0 until screenHeight && endY in 0 until screenHeight,
                ) { "Swipe coordinates are outside the screen." }
                require(duration in MIN_SWIPE_DURATION_MS..MAX_SWIPE_DURATION_MS) {
                    "Swipe duration is outside the allowed range."
                }
                LocalAgentAction.Swipe(startX, startY, endX, endY, duration)
            }

            "type_text" -> {
                requireKeys(args, "text", "clear")
                val text = args.opt("text") as? String
                    ?: throw IllegalArgumentException("Text must be a string.")
                require(text.isNotBlank() && text.length <= MAX_TEXT_LENGTH) {
                    "Text must contain 1-$MAX_TEXT_LENGTH characters."
                }
                val clear = args.opt("clear")
                require(clear is Boolean) { "The clear argument must be a boolean." }
                LocalAgentAction.TypeText(text, clear)
            }

            "press_key" -> {
                requireKeys(args, "key")
                val key = (args.opt("key") as? String)?.uppercase()
                    ?: throw IllegalArgumentException("Key must be a string.")
                require(key in ALLOWED_KEYS) { "Unsupported key action." }
                LocalAgentAction.PressKey(key)
            }

            "finish" -> {
                requireKeys(args, "summary")
                val summary = (args.opt("summary") as? String)?.trim()
                    ?: throw IllegalArgumentException("Summary must be a string.")
                require(summary.length <= 1_000) { "Completion summary is too long." }
                LocalAgentAction.Finish(summary)
            }

            else -> throw IllegalArgumentException("Unsupported local agent action.")
        }
    }

    private fun intArg(args: JSONObject, name: String): Int {
        val value = args.opt(name)
        require(value is Number) { "Action parameter '$name' must be an integer." }
        val number = value.toDouble()
        require(number % 1.0 == 0.0 && number in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
            "Action parameter '$name' must be an integer."
        }
        return number.toInt()
    }

    private fun requireKeys(args: JSONObject, vararg expected: String) {
        require(args.keys().asSequence().toSet() == expected.toSet()) {
            "Action arguments do not match the supported schema."
        }
    }

    private val ALLOWED_KEYS = setOf("BACK", "HOME", "RECENTS", "ENTER", "TAB", "DELETE")
}

object LocalAgentTools {
    val definitions = listOf(
        AIToolDefinition(
            name = "tap",
            description = "Tap a screen coordinate. Coordinates must be within the current screen.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("x", JSONObject().put("type", "integer"))
                    .put("y", JSONObject().put("type", "integer")))
                .put("required", org.json.JSONArray().put("x").put("y"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "swipe",
            description = "Swipe between two screen coordinates; durationMs must be 50-3000.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("startX", JSONObject().put("type", "integer"))
                    .put("startY", JSONObject().put("type", "integer"))
                    .put("endX", JSONObject().put("type", "integer"))
                    .put("endY", JSONObject().put("type", "integer"))
                    .put("durationMs", JSONObject().put("type", "integer")))
                .put("required", org.json.JSONArray()
                    .put("startX").put("startY").put("endX").put("endY").put("durationMs"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "type_text",
            description = "Type text into the currently focused field, optionally replacing its contents.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put(
                        "text",
                        JSONObject().put("type", "string")
                            .put("maxLength", LocalAgentActionParser.MAX_TEXT_LENGTH),
                    )
                    .put("clear", JSONObject().put("type", "boolean")))
                .put("required", org.json.JSONArray().put("text").put("clear"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "press_key",
            description = "Press one navigation or editing key.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put(
                    "key",
                    JSONObject().put("type", "string").put(
                        "enum",
                        org.json.JSONArray().put("BACK").put("HOME").put("RECENTS")
                            .put("ENTER").put("TAB").put("DELETE"),
                    ),
                ))
                .put("required", org.json.JSONArray().put("key"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "finish",
            description = "Finish the task only when its goal has been achieved or cannot be achieved.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("summary", JSONObject().put("type", "string")))
                .put("required", org.json.JSONArray().put("summary"))
                .put("additionalProperties", false),
        ),
    )
}
