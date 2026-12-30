package app.skydive.core

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    private fun cmd(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun cursor() = Cursor(720, 1600)
    private fun rejects(c: Cursor, json: String) =
        assertThrows(InvalidCommand::class.java) { c.decode(cmd(json)) }

    @Test fun tapMapsPixelsToFractions() {
        assertEquals(Action.Tap(Point(0.5, 0.5)), cursor().decode(cmd("""{"type":"computer.click","x":360,"y":800}""")))
    }

    @Test fun moveThenClickReusesPosition() {
        val c = cursor()
        assertEquals(Action.None, c.decode(cmd("""{"type":"computer.move","x":{"absolute":72},"y":160}""")))
        assertEquals(Action.Tap(Point(0.1, 0.1)), c.decode(cmd("""{"type":"computer.click"}""")))
    }

    @Test fun rejectsSystemBarsModifiersAndRightClicks() {
        rejects(cursor(), """{"type":"computer.click","x":360,"y":10}""")
        rejects(cursor(), """{"type":"computer.click","x":360,"y":1590}""")
        rejects(cursor(), """{"type":"computer.click","x":360,"y":800,"modifiers":["cmd"]}""")
        rejects(cursor(), """{"type":"computer.click","x":360,"y":800,"button":"right"}""")
        rejects(cursor(), """{"type":"computer.click","x":9999,"y":800}""")
    }

    @Test fun dragSpansMessages() {
        val c = cursor()
        val down = c.decode(cmd("""{"type":"computer.drag","from":{"x":360,"y":800}}"""))
        assertEquals(Action.TouchDown(Point(0.5, 0.5)), down)
        assertTrue(c.touching)
        assertTrue(c.decode(cmd("""{"type":"computer.move","x":360,"y":400}""")) is Action.TouchMove)
        rejects(c, """{"type":"computer.click","x":1,"y":800}""")
        assertEquals(Action.TouchUp(Point(0.5, 0.25)), c.decode(cmd("""{"type":"computer.release"}""")))
        assertFalse(c.touching)
    }

    @Test fun scrollStepsAreBounded() {
        fun travel(dy: Int): Double {
            val a = cursor().decode(cmd("""{"type":"computer.scroll","dy":$dy}""")) as Action.Swipe
            return a.from.y - a.to.y
        }
        assertEquals(0.08, travel(-2), 1e-9)
        assertEquals(0.25, travel(-8), 1e-9)
        assertEquals(-0.64, travel(20), 1e-9)
        rejects(cursor(), """{"type":"computer.scroll","dy":0}""")
    }

    @Test fun navigationKeysAndReservedLaunch() {
        assertEquals(Action.Home, cursor().decode(cmd("""{"type":"computer.press","key":"Home"}""")))
        assertEquals(Action.Back, cursor().decode(cmd("""{"type":"computer.hotkey","keys":["escape"]}""")))
        assertEquals(Action.OpenApp("Spotify"),
            cursor().decode(cmd("""{"type":"computer.text","text":"[[skydive:open:Spotify]]"}""")))
        rejects(cursor(), """{"type":"computer.text","text":"[[skydive:delete]]"}""")
        rejects(cursor(), """{"type":"computer.text","text":"line\nbreak"}""")
        rejects(cursor(), """{"type":"computer.press","key":"enter"}""")
    }

    @Test fun ownScreenAllowsOnlyLeaving() {
        assertTrue(permittedInsideOwnApp(Action.Home))
        assertFalse(permittedInsideOwnApp(Action.Tap(Point(0.5, 0.5))))
        assertFalse(permittedInsideOwnApp(Action.Type("x")))
    }

    @Test fun inkBecomesReplies() {
        val help = Note.ink(cmd("""{"type":"computer.ink","ink":{"tool":"text1","text":"[help] Which one?"}}"""))
        assertEquals(Note(NoteKind.HELP, "Which one?"), help)
        assertNull(Note.ink(cmd("""{"type":"computer.ink","tool":"pen","text":"x"}""")))
        assertEquals("Working", Note.label(cmd("""{"type":"computer.label.updated","title":"Working"}"""))?.text)
    }

    @Test fun staleCommandsAreRejected() {
        val f = NavigationFeedback()
        assertTrue(f.accepts(10, "computer.click"))
        f.began(100, scroll = false)
        assertFalse(f.accepts(110, "computer.click"))
        assertTrue(f.accepts(110, "computer.wait"))
        assertFalse(f.ready(captured = 200, previousCapture = 0, changed = 0.0))
        assertTrue(f.ready(captured = 500, previousCapture = 0, changed = 1.0))
        f.published(500)
        assertFalse(f.accepts(400, "computer.click"))
        assertTrue(f.accepts(600, "computer.click"))
    }

    @Test fun scrollWaitsForTheListToStop() {
        val f = NavigationFeedback()
        f.began(1000, scroll = true)
        assertFalse(f.ready(captured = 1400, previousCapture = 900, changed = 0.0))
        assertFalse(f.ready(captured = 1800, previousCapture = 1400, changed = 0.2))
        assertTrue(f.ready(captured = 2200, previousCapture = 1800, changed = 0.0))
        assertTrue(f.ready(captured = 3100, previousCapture = 2800, changed = 0.5))
    }

    @Test fun pixelConversion() {
        val y = ByteArray(4); val u = ByteArray(1); val v = ByteArray(1)
        argbToI420(IntArray(4) { -1 }, 2, 2, y, u, v)
        assertEquals(235, y[0].toInt() and 255)
        assertEquals(128, u[0].toInt() and 255)
        assertEquals(128, v[0].toInt() and 255)
        val black = IntArray(64) { 0 }
        assertEquals(0.0, changedFraction(black, black.copyOf(), 8, 8), 0.0)
        assertTrue(changedFraction(black, IntArray(64) { -1 }, 8, 8) > 0.9)
    }

    @Test fun requestAndAccountParsing() {
        val body = cmd(sessionRequest("v=0", 720, 1600, apps = true))
        assertEquals("v=0", body.obj("transport")!!.str("sdp"))
        assertTrue(body.obj("session")!!.str("context")!!.contains("[[skydive:open:"))
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", pkceChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        val token = "h." + base64Url("""{"https://api.openai.com/auth":{"chatgpt_account_id":"abc"}}""".toByteArray()) + ".s"
        assertEquals("abc", accountId(token))
        val usage = parseUsage("""{"rate_limit":{"primary_window":{"used_percent":12,"limit_window_seconds":18000,"reset_at":1}}}""")
        assertEquals("5 hour", usage.single().label)
    }

    @Test fun refusalsShowTheServersReason() {
        assertEquals("Server said: no_access: Not enabled",
            declineReason("""{"error":{"code":"no_access","message":"Not enabled"}}"""))
        assertEquals("Server said: Forbidden", declineReason("""{"detail":"Forbidden"}"""))
        assertTrue(declineReason("<html>challenge</html>").startsWith("A web protection page"))
        assertEquals("The server gave no reason.", declineReason(""))
    }
}
