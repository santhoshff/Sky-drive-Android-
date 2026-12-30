package app.skydive.core

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun action(name: String, args: String) = toolAction(name, args, 540, 1200)
    private fun rejects(name: String, args: String) =
        assertThrows(InvalidCommand::class.java) { action(name, args) }

    @Test fun tapMapsPixelsToFractions() {
        assertEquals(Action.Tap(Point(0.5, 0.5)), action("tap", """{"x":270,"y":600}"""))
    }

    @Test fun rejectsBadInput() {
        rejects("tap", """{"x":270,"y":5}""")
        rejects("tap", """{"x":9999,"y":600}""")
        rejects("tap", "not json")
        rejects("type_text", """{"text":"a\nb"}""")
        rejects("press", """{"key":"power"}""")
        rejects("format_disk", "{}")
    }

    @Test fun toolsMapToActions() {
        val down = action("scroll", """{"direction":"down","amount":"medium"}""") as Action.Swipe
        assertEquals(0.3, down.from.y - down.to.y, 1e-9)
        assertEquals(Action.OpenApp("Spotify"), action("open_app", """{"name":"Spotify"}"""))
        assertEquals(Action.Back, action("press", """{"key":"back"}"""))
        assertEquals(Action.EndSession, action("end_session", ""))
        assertFalse(permittedInsideOwnApp(action("tap", """{"x":270,"y":600}""")))
    }

    @Test fun sessionWaitsForTheScreenshot() {
        val session = obj(sessionConfig(apps = false))
        assertEquals(MODEL, session.str("model"))
        val vad = session.obj("audio")!!.obj("input")!!.obj("turn_detection")!!
        assertEquals("false", vad["create_response"].toString())
        assertTrue(session.arr("tools")!!.none { (it as JsonObject).str("name") == "open_app" })
    }

    @Test fun responsesAreParsed() {
        val done = """{"response":{"status":"completed","usage":{"total_tokens":42},"output":[
            {"type":"function_call","call_id":"c1","name":"tap","arguments":"{}"},
            {"type":"message","content":[{"type":"output_text","text":"Hello"}]}]}}"""
        val reply = parseResponse(obj(done))
        assertEquals(ToolCall("c1", "tap", "{}"), reply.calls.single())
        assertEquals("Hello", reply.text)
        assertEquals(42L, reply.tokens)
        assertTrue(parseResponse(obj(done.replace("completed", "cancelled"))).calls.isEmpty())
    }

    @Test fun limitsRefusalsAndReplies() {
        assertEquals(262144, maxMessageSize("v=0\r\na=max-message-size:262144\r\n"))
        assertEquals(65536, maxMessageSize("v=0"))
        assertEquals("Server said: Bad key", declineReason("""{"error":{"message":"Bad key"}}"""))
        assertEquals(Note(NoteKind.HELP, "Which one?"), Note.of("[help] Which one?"))
        assertNull(Note.of("  "))
        val black = IntArray(64)
        assertEquals(0.0, changedFraction(black, black.copyOf(), 8, 8), 0.0)
    }
}
