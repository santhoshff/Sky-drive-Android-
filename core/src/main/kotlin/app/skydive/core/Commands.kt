// Ported to Kotlin from GlideCommands.swift in skydive-ios (Apache-2.0). Modified for Android.
package app.skydive.core

import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.math.hypot

/** All coordinates are fractions of the screen, origin top-left. */
data class Point(val x: Double, val y: Double)

sealed interface Action {
    data class Tap(val at: Point) : Action
    data class Swipe(val from: Point, val to: Point, val durationMs: Long, val scroll: Boolean = false) : Action
    data class TouchDown(val at: Point) : Action
    data class TouchMove(val to: Point, val durationMs: Long) : Action
    data class TouchUp(val at: Point) : Action
    data class Type(val text: String) : Action
    data object Home : Action
    data object Back : Action
    data class OpenApp(val name: String) : Action
    data class Wait(val ms: Long) : Action
    data object Inspect : Action
    /** Cursor bookkeeping only; nothing reaches the phone. */
    data object None : Action
}

class InvalidCommand(message: String) : Exception(message)

private const val TOP = 0.055
private const val BOTTOM = 0.95
private const val OPEN_PREFIX = "[[skydive:open:"

class Cursor(val width: Int, val height: Int) {
    private var x: Double? = null
    private var y: Double? = null
    private var dragStart: Point? = null
    val touching get() = dragStart != null

    fun reset() { x = null; y = null; dragStart = null }

    private fun bad(why: String = "Unsupported control request"): Nothing = throw InvalidCommand(why)

    private fun axis(value: JsonElement?, previous: Double?, limit: Int): Double? {
        if (value == null || value is JsonNull) return previous
        var n = (value as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
        if (value is JsonObject) {
            n = value.num("absolute")
            val delta = value.num("relative")
            if (delta != null && previous != null) n = previous + delta
        }
        if (n == null || !n.isFinite() || n < 0 || n >= limit) bad("Coordinate out of range")
        return n
    }

    private fun point(px: Double?, py: Double?): Point {
        if (px == null || py == null) bad("Missing coordinates")
        val p = Point(px / width, py / height)
        if (p.x !in 0.0..1.0 || p.y !in TOP..BOTTOM) bad("Outside the app area")
        return p
    }

    private fun swipe(from: Point, to: Point): Action {
        if (from == to) bad("Empty swipe")
        return Action.Swipe(from, to, 350)
    }

    fun decode(command: JsonObject): Action {
        val type = command.str("type")
        if (!command.arr("modifiers").isNullOrEmpty()) bad("Keyboard modifiers are not supported")
        requestsNavigation(command)?.let { dragStart = null; return it }
        // A drag can span several messages, so keep the finger down between them.
        if (dragStart != null) return continueContact(type, command)
        return when (type) {
            "computer.move", "computer.click" -> {
                val a = axis(command["x"], x, width)
                val b = axis(command["y"], y, height)
                x = a; y = b
                if (type == "computer.move") return Action.None
                val count = command.num("count") ?: command.num("clicks") ?: 1.0
                if ((command.str("button") ?: "left") != "left" || count != 1.0) bad()
                Action.Tap(point(a, b))
            }
            "computer.drag", "computer.hold" -> {
                val button = command.str("button") ?: command.str("key")
                if (button != "left" && !(button == null && type == "computer.drag")) bad()
                val from = command.obj("from")
                val a = axis(from?.get("x"), x, width)
                val b = axis(from?.get("y"), y, height)
                if (a == null || b == null) bad("Missing drag start")
                val start = point(a, b)
                val end = command.obj("to") ?: command
                if (end["x"] == null && end["y"] == null) {
                    dragStart = start; x = a; y = b
                    return Action.TouchDown(start)
                }
                val c = axis(end["x"], a, width)
                val d = axis(end["y"], b, height)
                x = c; y = d
                swipe(start, point(c, d))
            }
            "computer.scroll" -> scroll(command)
            "computer.hotkey" -> {
                if (command.str("name") != "spotlight") bad()
                // Android has no Spotlight: open the app drawer instead.
                Action.Swipe(Point(0.5, 0.75), Point(0.5, 0.25), 300)
            }
            "computer.press" -> {
                val c = command.str("character")
                if (c == null || c.length != 1) bad()
                Action.Type(validText(c))
            }
            "computer.text" -> {
                val text = command.str("text") ?: ""
                if (text.lowercase().startsWith("[[skydive:")) {
                    if (!text.startsWith(OPEN_PREFIX) || !text.endsWith("]]")) bad("Unknown reserved command")
                    val name = text.removePrefix(OPEN_PREFIX).removeSuffix("]]").trim()
                    if (name.isEmpty() || name.length > 60) bad("Bad app name")
                    Action.OpenApp(name)
                } else Action.Type(validText(text))
            }
            "computer.wait", "computer.sleep" -> {
                val seconds = command.num("duration") ?: command.num("seconds")
                    ?: ((command.num("ms") ?: 250.0) / 1000)
                Action.Wait((seconds.coerceIn(0.0, 2.0) * 1000).toLong())
            }
            "computer.inspect" -> Action.Inspect
            else -> bad()
        }
    }

    private fun continueContact(type: String?, command: JsonObject): Action = when (type) {
        "computer.move" -> {
            val a = point(x, y)
            val nx = axis(command["x"], x, width)
            val ny = axis(command["y"], y, height)
            val b = point(nx, ny)
            x = nx; y = ny
            Action.TouchMove(b, (hypot(b.x - a.x, b.y - a.y) * 600).toLong().coerceIn(20, 400))
        }
        "computer.release" -> {
            val p = point(axis(command["x"], x, width), axis(command["y"], y, height))
            dragStart = null
            Action.TouchUp(p)
        }
        "computer.wait", "computer.sleep" ->
            Action.Wait(((command.num("duration") ?: command.num("seconds") ?: 0.25).coerceIn(0.0, 2.0) * 1000).toLong())
        "computer.inspect" -> Action.Inspect
        else -> bad("Invalid touch sequence")
    }

    private fun scroll(command: JsonObject): Action {
        val dx = command.num("dx") ?: command.num("delta_x") ?: 0.0
        val dy = command.num("dy") ?: command.num("delta_y") ?: command.num("y") ?: 0.0
        if (!dx.isFinite() || !dy.isFinite()) bad()
        if (abs(dx) > abs(dy)) {
            val start = if (dx < 0) 0.8 else 0.2
            return Action.Swipe(Point(start, 0.5), Point(1 - start, 0.5), 350, scroll = true)
        }
        if (dy == 0.0) bad("Empty scroll")
        val distance = when { abs(dy) <= 3 -> 0.08; abs(dy) <= 12 -> 0.25; else -> 0.64 }
        val start = 0.5 + (if (dy < 0) distance else -distance) / 2
        return Action.Swipe(Point(0.5, start), Point(0.5, 1 - start), if (distance < 0.4) 230 else 300, scroll = true)
    }

    private fun validText(text: String): String {
        if (text.isEmpty() || text.length > 200 || text.any { it.isISOControl() }) bad("Unsupported text")
        return text
    }

    companion object {
        /** Home and Back. These are the only key presses that leave an app. */
        fun requestsNavigation(command: JsonObject): Action? {
            if (!command.arr("modifiers").isNullOrEmpty()) return null
            val name = when (command.str("type")) {
                "computer.press" -> command.str("key")
                "computer.hotkey" -> {
                    val keys = command.arr("keys")
                    if (keys != null && keys.size != 1) return null
                    command.str("name") ?: (keys?.firstOrNull() as? JsonPrimitive)?.content
                }
                else -> null
            }?.lowercase()
            return when (name) {
                "home", "show_desktop" -> Action.Home
                "back", "escape" -> Action.Back
                else -> null
            }
        }
    }
}

/** While Skydive itself is on screen, only requests that leave it (or do nothing) are allowed. */
fun permittedInsideOwnApp(action: Action) = when (action) {
    Action.Home, Action.Inspect, Action.None, is Action.Wait, is Action.OpenApp -> true
    else -> false
}
