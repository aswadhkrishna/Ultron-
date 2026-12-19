package com.mobilerun.portal.ai

import org.json.JSONArray
import org.json.JSONObject

sealed class LocalAgentAction {
    data class Tap(val x: Int, val y: Int) : LocalAgentAction()
    data class LongPress(val x: Int, val y: Int, val durationMs: Int = VirtualTouchGeometry.DEFAULT_LONG_PRESS_MS) :
        LocalAgentAction()
    data class Swipe(val startX: Int, val startY: Int, val endX: Int, val endY: Int, val durationMs: Int) :
        LocalAgentAction()
    data class Scroll(val direction: String) : LocalAgentAction()
    data class TypeText(val text: String, val clear: Boolean) : LocalAgentAction()
    data class PressKey(val key: String) : LocalAgentAction()
    data class OpenApp(val appQuery: String, val packageName: String? = null) : LocalAgentAction()
    object Back : LocalAgentAction()
    object Home : LocalAgentAction()
    data class ClickNode(val index: Int) : LocalAgentAction()
    data class SetTextNode(val index: Int, val text: String) : LocalAgentAction()
    data class AskUser(val question: String) : LocalAgentAction()
    data class Finish(
        val summary: String,
        val success: Boolean = true,
        val displayText: String = summary,
        val spokenText: String = summary,
    ) : LocalAgentAction()

    fun humanLabel(): String = when (this) {
        is Tap -> "TAP ($x, $y)"
        is LongPress -> "LONG_PRESS ($x, $y, ${durationMs}ms)"
        is Swipe -> "SWIPE ($startX,$startY)->($endX,$endY)"
        is Scroll -> "SCROLL $direction"
        is TypeText -> "TYPE \"${text.take(24)}${if (text.length > 24) "…" else ""}\""
        is PressKey -> "KEY $key"
        is OpenApp -> "OPEN_APP ${packageName ?: appQuery}"
        Back -> "BACK"
        Home -> "HOME"
        is ClickNode -> "CLICK_NODE #$index"
        is SetTextNode -> "SET_TEXT #$index \"${text.take(24)}${if (text.length > 24) "…" else ""}\""
        is AskUser -> "ASK_USER"
        is Finish -> if (success) "FINISH" else "FINISH (failed)"
    }
}

object LocalAgentActionParser {
    const val MAX_TEXT_LENGTH = 2_000
    const val MIN_SWIPE_DURATION_MS = 50
    const val MAX_SWIPE_DURATION_MS = 3_000

    fun parse(name: String, args: JSONObject, screenWidth: Int, screenHeight: Int): LocalAgentAction {
        require(screenWidth > 0 && screenHeight > 0) { "Screen dimensions are unavailable." }
        return when (name.lowercase()) {
            "tap" -> {
                requireKeys(args, "x", "y")
                val x = intArg(args, "x")
                val y = intArg(args, "y")
                VirtualTouchGeometry.validatePoint(x, y, screenWidth, screenHeight)?.let {
                    throw IllegalArgumentException(it)
                }
                LocalAgentAction.Tap(x, y)
            }

            "long_press" -> {
                val allowed = setOf("x", "y", "durationMs")
                val keys = args.keys().asSequence().toSet()
                require("x" in keys && "y" in keys && keys.all { it in allowed }) {
                    "Action arguments do not match the supported schema."
                }
                val x = intArg(args, "x")
                val y = intArg(args, "y")
                val duration = if (args.has("durationMs")) {
                    intArg(args, "durationMs")
                } else {
                    VirtualTouchGeometry.DEFAULT_LONG_PRESS_MS
                }
                VirtualTouchGeometry.validatePoint(x, y, screenWidth, screenHeight)?.let {
                    throw IllegalArgumentException(it)
                }
                require(duration in VirtualTouchGeometry.MIN_LONG_PRESS_MS..VirtualTouchGeometry.MAX_LONG_PRESS_MS) {
                    "Long press duration must be ${VirtualTouchGeometry.MIN_LONG_PRESS_MS}-${VirtualTouchGeometry.MAX_LONG_PRESS_MS}ms."
                }
                LocalAgentAction.LongPress(x, y, duration)
            }

            "swipe" -> {
                requireKeys(args, "startX", "startY", "endX", "endY", "durationMs")
                val startX = intArg(args, "startX")
                val startY = intArg(args, "startY")
                val endX = intArg(args, "endX")
                val endY = intArg(args, "endY")
                val duration = intArg(args, "durationMs")
                VirtualTouchGeometry.validatePoint(startX, startY, screenWidth, screenHeight)?.let {
                    throw IllegalArgumentException(it)
                }
                VirtualTouchGeometry.validatePoint(endX, endY, screenWidth, screenHeight)?.let {
                    throw IllegalArgumentException(it)
                }
                require(duration in MIN_SWIPE_DURATION_MS..MAX_SWIPE_DURATION_MS) {
                    "Swipe duration is outside the allowed range."
                }
                LocalAgentAction.Swipe(startX, startY, endX, endY, duration)
            }

            "scroll" -> {
                requireKeys(args, "direction")
                val direction = (args.opt("direction") as? String)?.trim()?.uppercase()
                    ?: throw IllegalArgumentException("Direction must be a string.")
                require(direction in ALLOWED_SCROLL_DIRECTIONS) {
                    "Direction must be UP, DOWN, LEFT, or RIGHT."
                }
                LocalAgentAction.Scroll(direction)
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

            "back" -> {
                require(args.length() == 0) { "Action 'back' takes no arguments." }
                LocalAgentAction.Back
            }

            "home" -> {
                require(args.length() == 0) { "Action 'home' takes no arguments." }
                LocalAgentAction.Home
            }

            "open_app" -> {
                val keys = args.keys().asSequence().toSet()
                val allowed = setOf("packageName", "appName")
                require(keys.isNotEmpty() && keys.all { it in allowed }) {
                    "open_app requires 'packageName' and/or 'appName'."
                }
                val pkg = (args.opt("packageName") as? String)?.trim()?.takeIf(String::isNotBlank)
                val appName = (args.opt("appName") as? String)?.trim()?.takeIf(String::isNotBlank)
                require(pkg != null || appName != null) {
                    "open_app requires a non-blank packageName or appName."
                }
                LocalAgentAction.OpenApp(appQuery = appName ?: pkg!!, packageName = pkg)
            }

            "click_node" -> {
                requireKeys(args, "index")
                val index = intArg(args, "index")
                require(index > 0) { "Node index must be a positive integer." }
                LocalAgentAction.ClickNode(index)
            }

            "set_text_node" -> {
                requireKeys(args, "index", "text")
                val index = intArg(args, "index")
                require(index > 0) { "Node index must be a positive integer." }
                val text = args.opt("text") as? String
                    ?: throw IllegalArgumentException("Text must be a string.")
                require(text.length <= MAX_TEXT_LENGTH) {
                    "Text must contain 0-$MAX_TEXT_LENGTH characters."
                }
                LocalAgentAction.SetTextNode(index, text)
            }

            "ask_user" -> {
                requireKeys(args, "question")
                val question = (args.opt("question") as? String)?.trim()
                    ?: throw IllegalArgumentException("Question must be a string.")
                require(question.isNotBlank() && question.length <= 500) {
                    "Question must be 1-500 characters."
                }
                LocalAgentAction.AskUser(question)
            }

            "finish" -> {
                val keys = args.keys().asSequence().toSet()
                val allowed = setOf("summary", "success", "display_text", "spoken_text")
                require(("summary" in keys || "display_text" in keys) && keys.all { it in allowed }) {
                    "Action arguments do not match the supported schema."
                }
                val rawSummary = (args.opt("summary") as? String)?.trim()
                val rawDisplay = (args.opt("display_text") as? String)?.trim()
                val rawSpoken = (args.opt("spoken_text") as? String)?.trim()
                val displayText = rawDisplay?.takeIf(String::isNotBlank)
                    ?: rawSummary
                    ?: throw IllegalArgumentException("Summary or display_text must be a string.")
                val summary = rawSummary?.takeIf(String::isNotBlank) ?: displayText
                val spokenText = rawSpoken?.takeIf(String::isNotBlank) ?: displayText
                require(summary.length <= 1_000 && displayText.length <= 1_000 && spokenText.length <= 1_000) {
                    "Completion summary is too long."
                }
                val success = if (args.has("success")) {
                    args.opt("success") as? Boolean
                        ?: throw IllegalArgumentException("The success argument must be a boolean.")
                } else {
                    true
                }
                LocalAgentAction.Finish(
                    summary = summary,
                    success = success,
                    displayText = displayText,
                    spokenText = spokenText,
                )
            }

            else -> throw IllegalArgumentException("Unsupported local agent action: $name")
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
    private val ALLOWED_SCROLL_DIRECTIONS = setOf("UP", "DOWN", "LEFT", "RIGHT")
}

object LocalAgentTools {
    val definitions = listOf(
        AIToolDefinition(
            name = "open_app",
            description = "Launch an installed Android app directly by packageName (preferred) or appName (e.g., Instagram, Settings, YouTube). Always prefer open_app over hunting in the app drawer.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("packageName", JSONObject().put("type", "string").put("description", "Android package name, e.g. com.instagram.android"))
                        .put("appName", JSONObject().put("type", "string").put("description", "Human-readable app name, e.g. Instagram")),
                )
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "tap",
            description = "Tap a screen coordinate. Coordinates must be within the current screen.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("x", JSONObject().put("type", "integer"))
                    .put("y", JSONObject().put("type", "integer")))
                .put("required", JSONArray().put("x").put("y"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "long_press",
            description = "Press and hold at a screen coordinate. durationMs must be 300-2000.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("x", JSONObject().put("type", "integer"))
                    .put("y", JSONObject().put("type", "integer"))
                    .put("durationMs", JSONObject().put("type", "integer")))
                .put("required", JSONArray().put("x").put("y"))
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
                .put("required", JSONArray()
                    .put("startX").put("startY").put("endX").put("endY").put("durationMs"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "scroll",
            description = "Scroll the current screen in a direction: UP, DOWN, LEFT, or RIGHT.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "direction",
                        JSONObject().put("type", "string").put(
                            "enum",
                            JSONArray().put("UP").put("DOWN").put("LEFT").put("RIGHT"),
                        ),
                    ),
                )
                .put("required", JSONArray().put("direction"))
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
                .put("required", JSONArray().put("text").put("clear"))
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
                        JSONArray().put("BACK").put("HOME").put("RECENTS")
                            .put("ENTER").put("TAB").put("DELETE"),
                    ),
                ))
                .put("required", JSONArray().put("key"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "back",
            description = "Navigate back using Android's global Back action.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject())
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "home",
            description = "Return to the Android Home screen.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject())
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "click_node",
            description = "Click an indexed UI element directly by its [index] from the Semantic DOM (preferred over coordinate tap).",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("index", JSONObject().put("type", "integer")))
                .put("required", JSONArray().put("index"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "set_text_node",
            description = "Set text directly inside an editable UI element by its [index] from the Semantic DOM.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("index", JSONObject().put("type", "integer"))
                        .put(
                            "text",
                            JSONObject().put("type", "string")
                                .put("maxLength", LocalAgentActionParser.MAX_TEXT_LENGTH),
                        ),
                )
                .put("required", JSONArray().put("index").put("text"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "ask_user",
            description = "Pause and ask the user for clarification or confirmation before continuing.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("question", JSONObject().put("type", "string")))
                .put("required", JSONArray().put("question"))
                .put("additionalProperties", false),
        ),
        AIToolDefinition(
            name = "finish",
            description = "Finish the task only after verifying its goal is achieved, or report clearly why it cannot be completed. Provide display_text (concise English for screen) and spoken_text (natural Manglish in Malayalam Unicode mixed with English tech words when Manglish mode is ON, else English).",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("summary", JSONObject().put("type", "string"))
                        .put("display_text", JSONObject().put("type", "string"))
                        .put("spoken_text", JSONObject().put("type", "string"))
                        .put("success", JSONObject().put("type", "boolean")),
                )
                .put("required", JSONArray().put("summary"))
                .put("additionalProperties", false),
        ),
    )
}
