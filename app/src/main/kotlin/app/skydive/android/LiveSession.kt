// Session flow after GlideLive.swift in skydive-ios (Apache-2.0). Modified for Android.
package app.skydive.android

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import app.skydive.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

enum class Phase { IDLE, CONNECTING, LISTENING, PAUSED }
data class LiveState(val phase: Phase = Phase.IDLE, val message: String = "", val note: Note? = null)

/** One voice session. Everything except WebRTC callbacks and pixel work runs on the main thread. */
class LiveSession(
    private val context: Context,
    private val account: Account,
    private val onEnded: () -> Unit,
) {
    companion object { val state = MutableStateFlow(LiveState()) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ordered = Channel<Pair<JsonObject, Long>>(128)
    private val fast = Channel<Pair<JsonObject, Long>>(256)
    private val frameTime = MutableStateFlow(0L)
    private val feedback = NavigationFeedback()
    private val receipts = HashMap<String, JsonObject>()
    private lateinit var cursor: Cursor

    private var egl: EglBase? = null
    private var audio: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private var audioSource: AudioSource? = null
    private var videoSource: VideoSource? = null
    private var mic: AudioTrack? = null
    private var screen: VideoTrack? = null

    private var width = 720
    private var height = 1600
    private var origin = 0L
    private var lastAction = 0L
    private var paused = false
    private var checking = false
    private var ended = false
    private var noteExpiry: Job? = null
    private var contactTimeout: Job? = null

    private fun now() = SystemClock.elapsedRealtime()

    fun start() {
        state.value = LiveState(Phase.CONNECTING, "Connecting…")
        scope.launch {
            try { connect() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { stop(e.message ?: "Couldn’t connect.") }
        }
    }

    private fun control() = PhoneControl.instance.value ?: error("Turn on Skydive phone control in Settings.")

    private suspend fun connect() {
        val first = control().screenshot() ?: error("Couldn’t capture the screen. Try again.")
        check(first.height > first.width) { "Hold your phone upright and try again." }
        height = 2 * (360.0 * first.height / first.width).roundToInt()
        cursor = Cursor(width, height)
        origin = now()

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
        )
        val base = EglBase.create().also { egl = it }
        val device = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule().also { audio = it }
        val rtc = PeerConnectionFactory.builder()
            .setAudioDeviceModule(device)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(base.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(base.eglBaseContext))
            .createPeerConnectionFactory().also { factory = it }

        val gathered = CompletableDeferred<Unit>()
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val pc = rtc.createPeerConnection(config, observer(gathered)) ?: error("WebRTC could not start.")
        peer = pc
        val source = rtc.createAudioSource(MediaConstraints()).also { audioSource = it }
        val micTrack = rtc.createAudioTrack("mic", source).also { mic = it }
        pc.addTrack(micTrack, listOf("glide"))
        val video = rtc.createVideoSource(true).also { videoSource = it }
        val screenTrack = rtc.createVideoTrack("screen", video).also { screen = it }
        val transceiver = pc.addTransceiver(
            screenTrack,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY),
        )
        val data = pc.createDataChannel("", DataChannel.Init().apply { negotiated = true; id = 0; ordered = true })
            ?: error("No command channel.")
        channel = data
        val open = CompletableDeferred<Unit>()
        data.registerObserver(dataObserver(data, open))

        val offer = awaitSdp { pc.createOffer(it, MediaConstraints()) }
        awaitSet { pc.setLocalDescription(it, offer) }
        withTimeoutOrNull(3000) { gathered.await() }
        val answer = account.answer(pc.localDescription?.description ?: offer.description, width, height, Prefs.openApps(context))
        awaitSet { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
        withTimeoutOrNull(15_000) { open.await() } ?: error("Could not open Skydive’s command channel.")

        val parameters = transceiver.sender.parameters
        parameters.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        transceiver.sender.setParameters(parameters)
        video.capturerObserver.onCapturerStarted(true)
        state.value = LiveState(Phase.LISTENING, "What would you like to do?")

        scope.launch { captureLoop(video) }
        scope.launch { for ((event, arrival) in fast) feedbackEvent(event, arrival) }
        scope.launch {
            try { for ((event, arrival) in ordered) commandEvent(event, arrival) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { stop("Couldn’t handle a command. Check your screen before restarting.") }
        }
    }

    private suspend fun captureLoop(video: VideoSource) {
        var previous = IntArray(0)
        var previousTime = 0L
        var sentTime = 0L
        while (currentCoroutineContext().isActive) {
            val started = now()
            if (!paused) {
                val shot = PhoneControl.instance.value?.screenshot()
                if (PhoneControl.instance.value == null) return stop("Phone control was turned off.")
                if (shot != null && shot.height > shot.width && !paused) {
                    val pixels = withContext(Dispatchers.Default) { scaled(shot) }
                    val changed = changedFraction(previous, pixels, width, height)
                    val ready = feedback.ready(started, previousTime, changed)
                    previous = pixels
                    previousTime = started
                    // Skip identical idle frames, but keep one a second flowing.
                    val idle = feedback.pendingSince == null && changed == 0.0 && started - sentTime < 1000
                    if (ready && !idle && !paused && !ended) {
                        val buffer = withContext(Dispatchers.Default) { i420(pixels) }
                        if (ended) { buffer.release(); return }
                        val frame = VideoFrame(buffer, 0, System.nanoTime())
                        video.capturerObserver.onFrameCaptured(frame)
                        frame.release()
                        sentTime = started
                        frameTime.value = started
                        feedback.published(now())
                    }
                }
            }
            delay((350 - (now() - started)).coerceAtLeast(20))
        }
    }

    private fun scaled(shot: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(shot, width, height, true)
        return IntArray(width * height).also { small.getPixels(it, 0, width, 0, 0, width, height) }
    }

    private fun i420(pixels: IntArray): JavaI420Buffer {
        val y = ByteArray(width * height)
        val u = ByteArray(width * height / 4)
        val v = ByteArray(width * height / 4)
        argbToI420(pixels, width, height, y, u, v)
        val buffer = JavaI420Buffer.allocate(width, height)
        fun copy(from: ByteArray, to: ByteBuffer, stride: Int, w: Int, h: Int) {
            for (row in 0 until h) { to.position(row * stride); to.put(from, row * w, w) }
        }
        copy(y, buffer.dataY, buffer.strideY, width, height)
        copy(u, buffer.dataU, buffer.strideU, width / 2, height / 2)
        copy(v, buffer.dataV, buffer.strideV, width / 2, height / 2)
        return buffer
    }

    // ---- Events from the service ----

    private fun show(note: Note?) {
        if (ended || paused) return
        val current = state.value.note
        if (note?.kind == NoteKind.DONE) return
        if (note?.kind == NoteKind.PROGRESS && current?.needsAlert == true) return
        noteExpiry?.cancel()
        state.update { it.copy(note = note) }
        if (note == null) return
        noteExpiry = scope.launch {
            delay(if (note.kind == NoteKind.PROGRESS) 5_000 else 24_000)
            state.update { it.copy(note = null) }
        }
    }

    private fun reply(note: Note) {
        show(note)
        Replies.add(context, note)
        SessionService.notifyReply(context, note)
    }

    private fun isInk(type: String?) = type == "computer.ink" || type == "computer.annotations.clear"

    private fun readyCommands(event: JsonObject): List<Pair<String, JsonObject>> =
        event.arr("updates").orEmpty().mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            if (item.str("op") != "ready") return@mapNotNull null
            val id = item.str("command_id")
            val body = item.obj("command")
            require(!id.isNullOrEmpty() && body != null) { "Invalid command." }
            id to body
        }

    /** Labels and reply-only batches skip the queue so they never wait behind a gesture. */
    private fun isFeedback(event: JsonObject): Boolean = when (event.str("type")) {
        "computer.label.updated" -> true
        "computer.commands" -> runCatching {
            val commands = readyCommands(event)
            commands.isNotEmpty() && commands.all { isInk(it.second.str("type")) }
        }.getOrDefault(false)
        else -> false
    }

    private fun feedbackEvent(event: JsonObject, arrival: Long) {
        if (event.str("type") == "computer.label.updated") {
            if (!checking) Note.label(event)?.let(::show)
            return
        }
        acknowledge(readyCommands(event).map { (id, body) -> receipts[id] ?: ink(id, body) })
    }

    private fun ink(id: String, body: JsonObject): JsonObject {
        val note = Note.ink(body)
        val clear = body.str("type") == "computer.annotations.clear"
        val handled = !paused && (note != null || clear)
        if (handled) {
            if (note != null && note.kind != NoteKind.DONE) reply(note)
            else if (clear && state.value.note?.needsAlert != true) show(null)
        }
        return result(id, handled, micros()).also { receipts[id] = it }
    }

    private fun micros() = (now() - origin) * 1000

    private suspend fun commandEvent(event: JsonObject, arrival: Long) {
        when (event.str("type")) {
            "computer.safety.started" -> { release(); checking = true }
            "computer.safety.finished" ->
                if (event.str("outcome") == "blocked") stop("OpenAI blocked the action.") else checking = false
            "error" -> stop("The service returned an error. Check the last action before starting again.")
            "session.closed" -> stop("Skydive ended the session.")
            "computer.commands" -> {
                val results = mutableListOf<JsonObject>()
                for ((id, body) in readyCommands(event)) {
                    if (ended) return
                    val type = body.str("type")
                    val known = receipts[id]
                    when {
                        known != null -> results += known
                        isInk(type) -> results += ink(id, body)
                        type == "computer.confirm" -> return stop("Stopped for a request that needs your confirmation.")
                        type == "computer.hangup" -> return stop("")
                        else -> {
                            val ok = try { execute(body, arrival) }
                                catch (e: InvalidCommand) { release(); false }
                            results += result(id, ok, micros()).also { receipts[id] = it }
                        }
                    }
                }
                acknowledge(results)
            }
        }
    }

    private suspend fun execute(body: JsonObject, arrival: Long): Boolean {
        if (paused || checking || !feedback.accepts(arrival, body.str("type"))) return false
        // Let a screen newer than the last input reach the service first.
        withTimeoutOrNull(1200) { frameTime.first { it > lastAction } } ?: return false
        val phone = PhoneControl.instance.value ?: return false
        val action = cursor.decode(body)
        if (paused) return false
        if (phone.inOwnApp && !permittedInsideOwnApp(action)) { cursor.reset(); return false }
        if (phone.onProtectedScreen && action !is Action.Home && action !is Action.Back &&
            action !is Action.Wait && action !is Action.Inspect
        ) {
            release()
            show(Note(NoteKind.HELP, "Android needs you to decide this one."))
            return false
        }
        var moved = false
        var scroll = false
        val ok = when (action) {
            is Action.Tap -> phone.tap(action.at).also { moved = it }
            is Action.Swipe -> {
                scroll = action.scroll
                phone.swipe(action.from, action.to, action.durationMs, action.scroll).also { moved = it }
            }
            is Action.TouchDown -> phone.touchDown(action.at).also { holdTimeout() }
            is Action.TouchMove -> phone.touchMove(action.to, action.durationMs).also { holdTimeout() }
            is Action.TouchUp -> { contactTimeout?.cancel(); phone.touchUp(action.at).also { moved = it } }
            is Action.Type -> phone.type(action.text).also { moved = it }
            Action.Home -> phone.home().also { moved = it }
            Action.Back -> phone.back().also { moved = it }
            is Action.OpenApp -> phone.openApp(action.name).also { moved = it }
            is Action.Wait -> { delay(action.ms); true }
            Action.Inspect, Action.None -> true
        }
        if (moved) {
            lastAction = now()
            feedback.began(lastAction, scroll)
            if (action !is Action.Type) cursor.reset()
            if (state.value.note?.kind == NoteKind.HELP) show(null)
            // Acknowledge only after a settled screenshot has been sent.
            withTimeoutOrNull(3000) { frameTime.first { it > lastAction } }
        }
        return ok
    }

    private fun holdTimeout() {
        contactTimeout?.cancel()
        contactTimeout = scope.launch { delay(6000); release() }
    }

    private suspend fun release() {
        cursor.reset()
        PhoneControl.instance.value?.releaseAll()
    }

    private fun acknowledge(results: List<JsonObject>) {
        if (results.isEmpty() || ended) return
        val bytes = commandResults(UUID.randomUUID().toString(), results).toByteArray()
        if (channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) != true) {
            stop("Could not acknowledge a command.")
        }
    }

    // ---- Controls ----

    fun pause() {
        if (state.value.phase != Phase.LISTENING) return
        paused = true
        mic?.setEnabled(false)
        peer?.setAudioRecording(false)
        noteExpiry?.cancel()
        scope.launch { release() }
        state.value = LiveState(Phase.PAUSED, "Your screen and microphone are off.")
    }

    fun resume() {
        if (state.value.phase != Phase.PAUSED) return
        feedback.reset()
        lastAction = now()
        peer?.setAudioRecording(true)
        mic?.setEnabled(true)
        paused = false
        state.value = LiveState(Phase.LISTENING, "What would you like to do?")
    }

    fun stop(reason: String) {
        if (ended) return
        ended = true
        val phone = PhoneControl.instance.value
        CoroutineScope(Dispatchers.Main).launch { phone?.releaseAll() }
        scope.cancel()
        ordered.close()
        fast.close()
        channel?.unregisterObserver()
        channel?.close()
        channel?.dispose()
        channel = null
        peer?.dispose()
        peer = null
        mic?.dispose()
        screen?.dispose()
        audioSource?.dispose()
        videoSource?.dispose()
        factory?.dispose()
        audio?.release()
        egl?.release()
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
            val arrival = now()
            val event = runCatching { Json.parseToJsonElement(String(bytes)).jsonObject }.getOrNull() ?: return
            val target = if (isFeedback(event)) fast else ordered
            if (target.trySend(event to arrival).isFailure) scope.launch { stop("Too many commands arrived at once.") }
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
