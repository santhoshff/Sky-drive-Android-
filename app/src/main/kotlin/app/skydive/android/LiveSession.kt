// Voice session over the OpenAI Realtime API, with phone actions as tools.
package app.skydive.android

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import app.skydive.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

private const val MAX_STEPS = 25

enum class Phase { IDLE, CONNECTING, LISTENING, PAUSED }
data class LiveState(val phase: Phase = Phase.IDLE, val message: String = "", val note: Note? = null)

/** One voice session. Everything except WebRTC callbacks and pixel work runs on the main thread. */
class LiveSession(
    private val context: Context,
    private val account: Account,
    private val onEnded: () -> Unit,
) {
    companion object {
        val state = MutableStateFlow(LiveState())
        val tokens = MutableStateFlow(0L)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val events = Channel<JsonObject>(Channel.UNLIMITED)
    private val responding = MutableStateFlow(false)
    private var response: CompletableDeferred<Reply>? = null
    private var turn: Job? = null

    private var audio: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private var audioSource: AudioSource? = null
    private var mic: AudioTrack? = null

    private var width = 540
    private var height = 1200
    private var messageLimit = 65536
    private var screens = 0
    private var lastScreen: String? = null
    private var paused = false
    private var ended = false
    private var noteExpiry: Job? = null

    private fun now() = SystemClock.elapsedRealtime()

    fun start() {
        state.value = LiveState(Phase.CONNECTING, "Connecting…")
        tokens.value = 0
        scope.launch {
            try { connect() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { stop(e.message ?: "Couldn’t connect.") }
        }
    }

    private fun control() = PhoneControl.instance.value ?: error("Turn on Skydive phone control in Settings.")

    private suspend fun connect() {
        control()
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
        )
        val device = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule().also { audio = it }
        val rtc = PeerConnectionFactory.builder()
            .setAudioDeviceModule(device)
            .createPeerConnectionFactory().also { factory = it }

        val gathered = CompletableDeferred<Unit>()
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val pc = rtc.createPeerConnection(config, observer(gathered)) ?: error("WebRTC could not start.")
        peer = pc
        val source = rtc.createAudioSource(MediaConstraints()).also { audioSource = it }
        val micTrack = rtc.createAudioTrack("mic", source).also { mic = it }
        pc.addTrack(micTrack, listOf("skydive"))
        val data = pc.createDataChannel(EVENTS_CHANNEL, DataChannel.Init()) ?: error("No event channel.")
        channel = data
        val open = CompletableDeferred<Unit>()
        data.registerObserver(dataObserver(data, open))

        val offer = awaitSdp { pc.createOffer(it, MediaConstraints()) }
        awaitSet { pc.setLocalDescription(it, offer) }
        withTimeoutOrNull(3000) { gathered.await() }
        val answer = account.answer(pc.localDescription?.description ?: offer.description, Prefs.openApps(context))
        messageLimit = maxMessageSize(answer)
        awaitSet { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
        withTimeoutOrNull(15_000) { open.await() } ?: error("Could not open the event channel.")

        state.value = LiveState(Phase.LISTENING, "What would you like to do?")
        scope.launch { for (event in events) handle(event) }
    }

    // ---- Events from the service ----

    private fun handle(event: JsonObject) {
        when (event.str("type")) {
            "input_audio_buffer.speech_started" -> turn?.cancel()
            "input_audio_buffer.committed" -> if (!paused) {
                val previous = turn
                turn = scope.launch {
                    previous?.cancelAndJoin()
                    try { answerRequest() }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { stop(e.message ?: "Something went wrong.") }
                }
            }
            "response.created" -> responding.value = true
            "response.done" -> {
                val reply = parseResponse(event)
                tokens.update { it + reply.tokens }
                responding.value = false
                response?.complete(reply)
                response = null
            }
            "error" -> {
                val error = event.obj("error")
                // Most errors are harmless races. These end the session.
                if (error?.str("code") in setOf("session_expired", "insufficient_quota", "invalid_api_key")) {
                    stop(error?.str("message") ?: "The service returned an error.")
                }
            }
        }
    }

    private fun send(event: String) {
        if (ended) return
        if (channel?.send(DataChannel.Buffer(ByteBuffer.wrap(event.toByteArray()), false)) != true) {
            stop("Couldn’t send to OpenAI.")
        }
    }

    /** Answers one spoken request, looking at the screen again after every action. */
    private suspend fun answerRequest() {
        repeat(MAX_STEPS) {
            withTimeoutOrNull(5000) { responding.first { busy -> !busy } }
            sendScreen()
            val waiting = CompletableDeferred<Reply>()
            response = waiting
            responding.value = true
            send(responseCreate())
            val reply = withTimeoutOrNull(45_000) { waiting.await() } ?: error("OpenAI took too long to answer.")
            reply.failure?.let { return stop(it) }
            Note.of(reply.text)?.let(::publish)
            val call = reply.calls.firstOrNull() ?: return
            var output = "interrupted"
            try {
                output = perform(call)
            } finally {
                // Every call needs an answer, even if new speech interrupted it.
                if (!ended) {
                    send(functionOutput(call.callId, output))
                    reply.calls.drop(1).forEach { send(functionOutput(it.callId, "skipped: one action at a time")) }
                }
            }
        }
        publish(Note(NoteKind.HELP, "I stopped after $MAX_STEPS steps."))
    }

    private suspend fun perform(call: ToolCall): String {
        val action = try { toolAction(call.name, call.arguments, width, height) }
            catch (e: InvalidCommand) { return "failed: ${e.message}" }
        val phone = PhoneControl.instance.value ?: return "failed: phone control is off"
        if (action == Action.EndSession) { stop(""); return "ended" }
        if (phone.inOwnApp && !permittedInsideOwnApp(action)) return "failed: leave the Skydive app first"
        if (phone.onProtectedScreen && action != Action.Home && action != Action.Back && action !is Action.Wait) {
            publish(Note(NoteKind.HELP, "Android needs you to decide this one."))
            return "failed: the user must decide this"
        }
        val ok = when (action) {
            is Action.Tap -> phone.tap(action.at)
            is Action.Swipe -> phone.swipe(action.from, action.to, action.durationMs, action.scroll)
            is Action.Drag -> try {
                phone.touchDown(action.from) && phone.touchMove(action.to, 500) && phone.touchUp(action.to)
            } finally {
                // Never leave a finger down.
                withContext(NonCancellable) { phone.releaseAll() }
            }
            is Action.Type -> phone.type(action.text)
            Action.Home -> phone.home()
            Action.Back -> phone.back()
            is Action.OpenApp -> phone.openApp(action.name)
            is Action.Wait -> { delay(action.ms); true }
            Action.EndSession -> true
        }
        return if (ok) "done" else "failed"
    }

    // ---- Screenshots ----

    private suspend fun capture(): Bitmap {
        repeat(5) {
            control().screenshot()?.let { return it }
            delay(350)
        }
        error("Couldn’t capture the screen.")
    }

    private fun pixels(bitmap: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(bitmap, 135, 300, true)
        return IntArray(135 * 300).also { small.getPixels(it, 0, 135, 0, 0, 135, 300) }
    }

    /** Waits for the screen to stop moving, for at most about three seconds. */
    private suspend fun settled(): Bitmap {
        delay(400)
        var shot = capture()
        var last = pixels(shot)
        val deadline = now() + 2500
        while (now() < deadline) {
            delay(350)
            shot = capture()
            val next = pixels(shot)
            if (changedFraction(last, next, 135, 300) <= 0.01) break
            last = next
        }
        return shot
    }

    private fun encode(shot: Bitmap): String {
        var scale = 540
        var quality = 65
        while (true) {
            width = scale
            height = (scale.toDouble() * shot.height / shot.width).roundToInt()
            val bytes = ByteArrayOutputStream()
            Bitmap.createScaledBitmap(shot, width, height, true).compress(Bitmap.CompressFormat.JPEG, quality, bytes)
            val text = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            if (text.length < messageLimit - 1000 || scale <= 270) return text
            if (quality > 40) quality -= 15 else scale = scale * 3 / 4
        }
    }

    /** Only the newest screenshot stays in the conversation, which keeps cost down. */
    private suspend fun sendScreen() {
        val shot = settled()
        val image = withContext(Dispatchers.Default) { encode(shot) }
        lastScreen?.let { send(deleteItem(it)) }
        val id = "screen_${++screens}"
        send(screenItem(id, image, width, height))
        lastScreen = id
    }

    private fun publish(note: Note) {
        if (ended || paused) return
        noteExpiry?.cancel()
        state.update { it.copy(note = note) }
        noteExpiry = scope.launch {
            delay(24_000)
            state.update { it.copy(note = null) }
        }
        Replies.add(context, note)
        SessionService.notifyReply(context, note)
    }

    // ---- Controls ----

    fun pause() {
        if (state.value.phase != Phase.LISTENING) return
        paused = true
        turn?.cancel()
        mic?.setEnabled(false)
        peer?.setAudioRecording(false)
        noteExpiry?.cancel()
        state.value = LiveState(Phase.PAUSED, "Your screen and microphone are off.")
    }

    fun resume() {
        if (state.value.phase != Phase.PAUSED) return
        peer?.setAudioRecording(true)
        mic?.setEnabled(true)
        paused = false
        state.value = LiveState(Phase.LISTENING, "What would you like to do?")
    }

    fun stop(reason: String) {
        if (ended) return
        ended = true
        scope.cancel()
        events.close()
        channel?.unregisterObserver()
        channel?.close()
        channel?.dispose()
        channel = null
        peer?.dispose()
        peer = null
        mic?.dispose()
        audioSource?.dispose()
        factory?.dispose()
        audio?.release()
        state.value = LiveState(Phase.IDLE, reason)
        onEnded()
    }

    // ---- WebRTC plumbing ----

    private fun dataObserver(data: DataChannel, open: CompletableDeferred<Unit>) = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            when (data.state()) {
                DataChannel.State.OPEN -> open.complete(Unit)
                DataChannel.State.CLOSED -> scope.launch { stop("Channel closed.") }
                else -> {}
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            // The buffer is only valid during this callback.
            val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
            val event = runCatching { Json.parseToJsonElement(String(bytes)).jsonObject }.getOrNull() ?: return
            events.trySend(event)
        }
    }

    private fun observer(gathered: CompletableDeferred<Unit>) = object : PeerConnection.Observer {
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            if (newState == PeerConnection.PeerConnectionState.FAILED) scope.launch { stop("The connection failed.") }
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceCandidate(candidate: IceCandidate) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String) {}
        override fun onSetFailure(error: String) {}
    }

    private suspend fun awaitSdp(create: (SdpObserver) -> Unit): SessionDescription =
        suspendCancellableCoroutine { done ->
            create(object : Sdp() {
                override fun onCreateSuccess(description: SessionDescription) = done.resume(description)
                override fun onCreateFailure(error: String) = done.resumeWithException(IllegalStateException(error))
            })
        }

    private suspend fun awaitSet(set: (SdpObserver) -> Unit): Unit =
        suspendCancellableCoroutine { done ->
            set(object : Sdp() {
                override fun onSetSuccess() = done.resume(Unit)
                override fun onSetFailure(error: String) = done.resumeWithException(IllegalStateException(error))
            })
        }
}
