package app.skydive.core

import kotlinx.serialization.json.*

/** Coordinates are fractions of the screen, origin top-left. */
data class Point(val x: Double, val y: Double)

sealed interface Action {
    data class Tap(val at: Point) : Action
    data class Swipe(val from: Point, val to: Point, val durationMs: Long, val scroll: Boolean = false) : Action
    data class Drag(val from: Point, val to: Point) : Action
    data class Type(val text: String) : Action
    data object Home : Action
    data object Back : Action
    data class OpenApp(val name: String) : Action
    data class Wait(val ms: Long) : Action
    data object EndSession : Action
}

class InvalidCommand(message: String) : Exception(message)

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

/** While Skydive itself is on screen, only requests that leave it (or do nothing) are allowed. */
fun permittedInsideOwnApp(action: Action) = when (action) {
    Action.Home, Action.EndSession, is Action.Wait, is Action.OpenApp -> true
    else -> false
}

/** Turns a model tool call into an action. Pixels refer to the screenshot the model was sent. */
fun toolAction(name: String, arguments: String, width: Int, height: Int): Action {
    val args = runCatching { Json.parseToJsonElement(arguments.ifBlank { "{}" }).jsonObject }.getOrNull()
        ?: throw InvalidCommand("Arguments are not valid JSON")

    fun point(xKey: String, yKey: String): Point {
        val x = args.num(xKey) ?: throw InvalidCommand("Missing $xKey")
        val y = args.num(yKey) ?: throw InvalidCommand("Missing $yKey")
        val p = Point(x / width, y / height)
        // The status bar and the system gesture area are off limits.
        if (p.x < 0 || p.x >= 1 || p.y < 0.04 || p.y > 0.96) throw InvalidCommand("Outside the app area")
        return p
    }
    fun text(key: String, limit: Int): String {
        val value = args.str(key)?.trimEnd('\n').orEmpty()
        if (value.isEmpty() || value.length > limit || value.any { it.isISOControl() }) throw InvalidCommand("Bad $key")
        return value
    }

    return when (name) {
        "tap" -> Action.Tap(point("x", "y"))
        "swipe" -> Action.Swipe(point("from_x", "from_y"), point("to_x", "to_y"), 350)
        "drag" -> Action.Drag(point("from_x", "from_y"), point("to_x", "to_y"))
        "scroll" -> {
            val distance = when (args.str("amount")) { "small" -> 0.1; "large" -> 0.6; else -> 0.3 }
            val (from, to) = when (args.str("direction")) {
                "down" -> Point(0.5, 0.5 + distance / 2) to Point(0.5, 0.5 - distance / 2)
                "up" -> Point(0.5, 0.5 - distance / 2) to Point(0.5, 0.5 + distance / 2)
                "right" -> Point(0.8, 0.5) to Point(0.2, 0.5)
                "left" -> Point(0.2, 0.5) to Point(0.8, 0.5)
                else -> throw InvalidCommand("Unknown direction")
            }
            Action.Swipe(from, to, 300, scroll = true)
        }
        "type_text" -> Action.Type(text("text", 500))
        "press" -> when (args.str("key")) {
            "home" -> Action.Home
            "back" -> Action.Back
            else -> throw InvalidCommand("Unknown key")
        }
        "open_app" -> Action.OpenApp(text("name", 60))
        "wait" -> Action.Wait(((args.num("seconds") ?: 1.0).coerceIn(0.0, 3.0) * 1000).toLong())
        "end_session" -> Action.EndSession
        else -> throw InvalidCommand("Unknown tool")
    }
}
