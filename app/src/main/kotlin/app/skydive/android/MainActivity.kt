package app.skydive.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.skydive.core.UsageWindow
import kotlinx.coroutines.*
import kotlin.math.sqrt

private enum class Screen { HOME, SETTINGS, REPLIES }

class MainActivity : ComponentActivity() {
    private val account by lazy { Account.get(this) }
    private var screen by mutableStateOf(Screen.HOME)
    private var consent by mutableStateOf(false)
    private var disclosure by mutableStateOf(false)
    private var problem by mutableStateOf("")
    private var code by mutableStateOf("")
    private var login by mutableStateOf<Job?>(null)
    private val scope = MainScope()

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasMic()) SessionService.send(this, SessionService.START)
        else problem = "Allow microphone access in Settings."
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Replies.load(this)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF2359E0))) {
                Surface(Modifier.fillMaxSize(), color = Color(0xFFF2F7FF)) {
                    BackHandler(screen != Screen.HOME) { screen = Screen.HOME }
                    Box(Modifier.safeDrawingPadding()) {
                        when (screen) {
                            Screen.HOME -> Home()
                            Screen.SETTINGS -> SettingsScreen()
                            Screen.REPLIES -> RepliesScreen()
                        }
                    }
                    Dialogs()
                }
            }
        }
        // Only on a real launch, so recreation never restarts sharing.
        if (savedInstanceState == null) fromTile(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); fromTile(intent) }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun fromTile(intent: Intent) {
        // The activity is exported, so this extra only goes through the normal start checks.
        if (intent.getBooleanExtra("start", false)) {
            intent.removeExtra("start")
            begin()
        }
    }

    private fun begin() {
        problem = ""
        if (LiveSession.state.value.phase != Phase.IDLE) return
        when {
            !account.signedIn.value -> signIn(useCode = false)
            PhoneControl.instance.value == null -> disclosure = true
            !Prefs.consented(this) -> consent = true
            else -> start()
        }
    }

    private fun start() {
        val wanted = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isEmpty()) SessionService.send(this, SessionService.START)
        else permissions.launch(wanted.toTypedArray())
    }

    private fun browse(url: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    private fun signIn(useCode: Boolean) {
        if (login?.isActive == true) return
        problem = ""
        login = scope.launch {
            try {
                if (useCode) account.codeLogin { code = it } else account.browserLogin { browse(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.message ?: "Sign-in failed."
            } finally {
                code = ""
                login = null
            }
        }
    }

    @Composable
    private fun Dialogs() {
        if (disclosure) AlertDialog(
            onDismissRequest = { disclosure = false },
            title = { Text("Turn on phone control") },
            text = {
                Text(
                    "Skydive uses Android’s Accessibility service to take screenshots and to tap, swipe and type for you. " +
                        "During a session those screenshots, including visible notifications, are sent to OpenAI.\n\n" +
                        "In the next screen choose Skydive and turn it on. If Android says the setting is restricted, open " +
                        "App info for Skydive, tap the ⋮ menu, choose Allow restricted settings, then try again.",
                )
            },
            confirmButton = {
                TextButton({ disclosure = false; startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                    Text("Open settings")
                }
            },
            dismissButton = {
                TextButton({
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }) { Text("App info") }
            },
        )
        if (consent) AlertDialog(
            onDismissRequest = { consent = false },
            title = { Text("Share screen and microphone?") },
            text = {
                Text(
                    "Your screen and microphone, including visible notifications, will stream to OpenAI until you " +
                        "pause or stop.",
                )
            },
            confirmButton = {
                TextButton({ consent = false; Prefs.set(this, "consent", true); start() }) { Text("Start listening") }
            },
            dismissButton = { TextButton({ consent = false }) { Text("Cancel") } },
        )
    }

    @Composable
    private fun Home() {
        val state by LiveSession.state.collectAsState()
        val signedIn by account.signedIn.collectAsState()
        val phone by PhoneControl.instance.collectAsState()
        val active = state.phase != Phase.IDLE
        val busy = login != null

        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                TextButton({ screen = Screen.REPLIES }) { Text("Replies") }
                TextButton({ screen = Screen.SETTINGS }, enabled = !active && !busy) { Text("Settings") }
            }
            Spacer(Modifier.height(32.dp))
            Orb(state.phase == Phase.LISTENING)
            Spacer(Modifier.height(32.dp))
            Text(
                when {
                    state.phase == Phase.CONNECTING -> "Connecting…"
                    state.phase == Phase.PAUSED -> "Paused"
                    state.note != null -> "Skydive"
                    state.phase == Phase.LISTENING -> "Listening"
                    busy -> "Approve on OpenAI"
                    !signedIn -> "Talk to your phone"
                    phone == null -> "Set up phone control"
                    else -> "Ready to dive?"
                },
                fontSize = 30.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                state.note?.text ?: if (active) state.message else "Use your voice to navigate apps.",
                textAlign = TextAlign.Center,
            )
            if (code.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text(code, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Button({
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("code", code))
                    browse("https://auth.openai.com/codex/device")
                }) { Text("Copy code and open OpenAI") }
            }
            val message = problem.ifEmpty { if (active) "" else state.message }
            if (message.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text(message, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(32.dp))
            if (state.phase == Phase.LISTENING || state.phase == Phase.PAUSED) {
                OutlinedButton({
                    SessionService.send(
                        this@MainActivity,
                        if (state.phase == Phase.PAUSED) SessionService.RESUME else SessionService.PAUSE,
                    )
                }) { Text(if (state.phase == Phase.PAUSED) "Resume" else "Pause") }
                Spacer(Modifier.height(12.dp))
            }
            Button(
                {
                    when {
                        active -> SessionService.send(this@MainActivity, SessionService.STOP)
                        busy -> login?.cancel()
                        else -> begin()
                    }
                },
                Modifier.fillMaxWidth().height(60.dp),
                colors = if (active) ButtonDefaults.buttonColors(containerColor = Color(0xFFC0172B))
                else ButtonDefaults.buttonColors(),
            ) {
                Text(
                    when {
                        active -> "Stop session"
                        busy -> "Cancel sign-in"
                        !signedIn -> "Connect ChatGPT"
                        phone == null -> "Set up phone control"
                        else -> "Start session"
                    },
                )
            }
            if (!signedIn && !busy) TextButton({ signIn(useCode = true) }) { Text("Sign in with a code instead") }
            if (state.phase == Phase.LISTENING) Text("Sharing screen and microphone with OpenAI", fontSize = 13.sp)
            Text("An unofficial client. Not affiliated with OpenAI.", fontSize = 12.sp, color = Color.Gray)
        }
    }

    @Composable
    private fun Orb(listening: Boolean) {
        val pulse by rememberInfiniteTransition(label = "orb").animateFloat(
            0.9f, 1f, infiniteRepeatable(tween(1100), RepeatMode.Reverse), label = "pulse",
        )
        Canvas(Modifier.size(164.dp)) {
            val scale = if (listening) pulse else 0.9f
            drawCircle(Color(0x332359E0), radius = size.minDimension / 2 * scale)
            drawCircle(Color(0xFF2359E0), radius = size.minDimension / 3 * scale)
        }
    }

    @Composable
    private fun SettingsScreen() {
        val phone by PhoneControl.instance.collectAsState()
        val signedIn by account.signedIn.collectAsState()
        var openApps by remember { mutableStateOf(Prefs.openApps(this)) }
        var hide by remember { mutableStateOf(Prefs.hidePreviews(this)) }
        var usage by remember { mutableStateOf<List<UsageWindow>?>(null) }
        var microphone by remember { mutableStateOf("") }
        val ui = rememberCoroutineScope()
        LaunchedEffect(signedIn) { if (signedIn) usage = account.usage() }

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp)) {
            TextButton({ screen = Screen.HOME }) { Text("Done") }
            Text("Settings", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            Text("Phone control: " + if (phone != null) "On" else "Off")
            TextButton({ startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                Text("Accessibility settings")
            }
            Toggle("Open apps directly", openApps) { openApps = it; Prefs.set(this@MainActivity, "openApps", it) }
            Toggle("Hide reply previews", hide) { hide = it; Prefs.set(this@MainActivity, "hidePreviews", it) }
            TextButton({
                if (!hasMic()) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
                else ui.launch { microphone = "Say something…"; microphone = testMicrophone() }
            }) { Text("Test microphone") }
            if (microphone.isNotEmpty()) Text(microphone)
            TextButton({ Prefs.set(this@MainActivity, "consent", false) }) { Text("Ask before sharing next time") }
            if (signedIn) {
                Spacer(Modifier.height(16.dp))
                Text("Account usage", fontWeight = FontWeight.Bold)
                val windows = usage
                if (windows == null) Text("Checking…")
                else if (windows.isEmpty()) Text("Account limits unavailable.")
                else windows.forEach {
                    Text("${it.label}: ${(100 - it.usedPercent).toInt()}% left")
                    LinearProgressIndicator(progress = { (it.usedPercent / 100).toFloat() }, Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(24.dp))
                TextButton({
                    account.signOut()
                    Prefs.set(this@MainActivity, "consent", false)
                    Replies.clear(this@MainActivity)
                    screen = Screen.HOME
                }) { Text("Sign out", color = MaterialTheme.colorScheme.error) }
            }
            Spacer(Modifier.height(16.dp))
            Text("Tip: add the Start Skydive tile to Quick Settings.", color = Color.Gray)
        }
    }

    @Composable
    private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(label)
            Switch(value, onChange)
        }
    }

    /** Listens locally for three seconds. Nothing is stored or sent. */
    @Suppress("MissingPermission")
    private suspend fun testMicrophone(): String = withContext(Dispatchers.IO) {
        val rate = 16_000
        val size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size * 2,
        )
        try {
            recorder.startRecording()
            val samples = ShortArray(1600)
            var peak = 0.0
            repeat(30) {
                val read = recorder.read(samples, 0, samples.size)
                if (read > 0) peak = maxOf(peak, sqrt((0 until read).sumOf { i -> samples[i].toDouble() * samples[i] } / read))
            }
            if (peak > 300) "Your microphone is working." else "No sound detected."
        } catch (e: Exception) {
            "Couldn’t open the microphone."
        } finally {
            recorder.release()
        }
    }

    @Composable
    private fun RepliesScreen() {
        val items by Replies.items.collectAsState()
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                TextButton({ screen = Screen.HOME }) { Text("Done") }
                if (items.isNotEmpty()) TextButton({ Replies.clear(this@MainActivity) }) { Text("Clear all") }
            }
            Text("Replies", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            if (items.isEmpty()) Text("No replies yet.")
            items.forEach { reply ->
                Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(DateFormat.format("d MMM, h:mm a", reply.date).toString(), fontSize = 12.sp)
                        Text(reply.note.text)
                        Row {
                            TextButton({
                                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, reply.note.text)
                                startActivity(Intent.createChooser(send, null))
                            }) { Text("Share") }
                            TextButton({ Replies.delete(this@MainActivity, reply) }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }
}
