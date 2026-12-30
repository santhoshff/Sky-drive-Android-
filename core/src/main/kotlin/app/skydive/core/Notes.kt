// Ported to Kotlin from skydive-ios (Apache-2.0). Modified for Android.
package app.skydive.core

import kotlinx.serialization.json.*

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

enum class NoteKind { PROGRESS, REPLY, HELP, DONE }

data class Note(val kind: NoteKind, val text: String) {
    val needsAlert get() = kind == NoteKind.REPLY || kind == NoteKind.HELP

    fun appending(next: Note) = if (next.text == text) this else copy(text = text + "\n" + next.text)

    companion object {
        fun of(kind: NoteKind, raw: String?): Note? {
            val clean = raw?.filter { !it.isISOControl() || it.isWhitespace() }?.trim()
            if (clean.isNullOrEmpty()) return null
            return Note(kind, if (kind == NoteKind.PROGRESS) clean.take(120) else clean)
        }

        /** A text reply arrives as a computer.ink command using the text1 tool. */
        fun ink(command: JsonObject): Note? {
            if (command.str("type") != "computer.ink") return null
            val ink = command.obj("ink") ?: command
            val tool = (ink.str("tool") ?: command.str("tool"))?.lowercase()
            if (tool != "text1" && tool != "text") return null
            val reply = of(NoteKind.REPLY, ink.str("text") ?: command.str("text")) ?: return null
            for ((prefix, kind) in listOf("[done]" to NoteKind.DONE, "[help]" to NoteKind.HELP)) {
                if (reply.text.lowercase().startsWith(prefix)) return of(kind, reply.text.drop(prefix.length))
            }
            return reply
        }

        fun label(event: JsonObject): Note? =
            if (event.str("type") == "computer.label.updated") of(NoteKind.PROGRESS, event.str("title")) else null
    }
}
