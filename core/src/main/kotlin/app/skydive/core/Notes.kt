package app.skydive.core

enum class NoteKind { REPLY, HELP }

data class Note(val kind: NoteKind, val text: String) {
    companion object {
        fun of(raw: String?): Note? {
            val text = raw?.filter { !it.isISOControl() || it.isWhitespace() }?.trim()
            if (text.isNullOrEmpty()) return null
            return if (text.lowercase().startsWith("[help]")) {
                text.drop(6).trim().takeIf { it.isNotEmpty() }?.let { Note(NoteKind.HELP, it) }
            } else Note(NoteKind.REPLY, text)
        }
    }
}
