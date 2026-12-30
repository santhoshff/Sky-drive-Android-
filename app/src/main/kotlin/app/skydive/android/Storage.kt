package app.skydive.android

import android.content.Context
import app.skydive.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import java.io.File

object Prefs {
    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun openApps(c: Context) = prefs(c).getBoolean("openApps", true)
    fun hidePreviews(c: Context) = prefs(c).getBoolean("hidePreviews", false)
    fun consented(c: Context) = prefs(c).getBoolean("consent", false)
    fun set(c: Context, key: String, value: Boolean) = prefs(c).edit().putBoolean(key, value).apply()
}

data class SavedReply(val date: Long, val note: Note)

/** The latest 30 replies, in storage that is excluded from backups. */
object Replies {
    val items = MutableStateFlow<List<SavedReply>>(emptyList())
    private fun file(c: Context) = File(c.noBackupFilesDir, "replies.json")

    fun load(c: Context) {
        items.value = runCatching {
            Json.parseToJsonElement(file(c).readText()).jsonArray.map {
                val o = it.jsonObject
                SavedReply(o.num("date")!!.toLong(), Note(NoteKind.valueOf(o.str("kind")!!), o.str("text")!!))
            }
        }.getOrDefault(emptyList())
    }

    private fun save(c: Context, next: List<SavedReply>) {
        items.value = next
        val json = JsonArray(next.map {
            buildJsonObject { put("date", it.date); put("kind", it.note.kind.name); put("text", it.note.text) }
        })
        runCatching { file(c).writeText(json.toString()) }
    }

    fun add(c: Context, note: Note) {
        if (items.value.isEmpty()) load(c)
        save(c, (listOf(SavedReply(System.currentTimeMillis(), note)) + items.value).take(30))
    }

    fun delete(c: Context, reply: SavedReply) = save(c, items.value - reply)
    fun clear(c: Context) = save(c, emptyList())
}
