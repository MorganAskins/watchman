package watchman.ping

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.wear.compose.material3.AppScaffold
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import watchman.relay.Request
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val TAG = "watchman"
private const val CLIP_TYPE = "audio/mp4"
private const val MAX_RECORDING_MS = 30_000L // the server also cuts clips at 30 s
private const val CONFIRM_MS = 4_000L // the spoken yes/no after a hand-off summary; silence means no
// The activity is exported (launcher), so an id extra from another app is untrusted.
internal val MESSAGE_ID = Regex("[0-9a-f]{32}")

class MainActivity : ComponentActivity() {
    private val vm: TalkViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Debug builds only: `adb shell am start ... --es state <name>` shows a canned screen for screenshots.
        if (BuildConfig.DEBUG && savedInstanceState == null) intent.getStringExtra("state")?.let(vm::forceState)
        if (savedInstanceState == null) {
            if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) openMessage(intent) // not again from Recents
        }
        setContent { WatchTheme { WatchApp(vm) } }
    }

    // Every time the app comes forward, not only on a fresh onCreate: reopening a live activity skips onCreate.
    override fun onStart() {
        super.onStart()
        syncSettings(applicationContext) { // first: registration goes to the URL the phone set
            FirebaseMessaging.getInstance().token.addOnCompleteListener { t ->
                if (t.isSuccessful) thread { registerDevice(applicationContext, t.result) }
                else Log.w(TAG, "fcm token: ${t.exception}")
            }
        }
    }

    // Leaving the app (wrist down, crown) mid-recording throws the clip away rather than sending it.
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) vm.discard()
    }

    // A notification tap while the activity is already open (singleTop).
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openMessage(intent)
    }

    private fun openMessage(intent: Intent) =
        intent.getStringExtra("id")?.takeIf { it.matches(MESSAGE_ID) }?.let { vm.message(applicationContext, it) }
}

// Outlives activity recreation (rotation etc.), so an in-flight talk or ping is neither lost nor re-sent.
// The network, the player and the ping come in as parameters so tests can pass fakes; the defaults are the real ones.
internal class TalkViewModel(
    private val send: suspend (Context, Request) -> Outcome = { c, r -> withContext(Dispatchers.IO) { exchange(c, r) } },
    private val player: suspend (File) -> Unit = ::play,
    private val pinger: suspend (Context) -> Triple<Boolean, String, String> = { withContext(Dispatchers.IO) { pingServer(it) } },
) : ViewModel() {
    var ui by mutableStateOf<TalkUi>(TalkUi.Ready)
        private set
    var showConnection by mutableStateOf(false) // the diagnostics page
    var lastProblem by mutableStateOf("") // raw detail of the last failure, for the Connection page only
        private set
    var pingResult by mutableStateOf<Triple<Boolean, String, String>?>(null) // ok, status, detail
        private set
    private var job: Job? = null // the talk, message, replay or ping in flight
    private var pingJob: Job? = null
    private var playJob: Job? = null
    private var tick: Job? = null
    private var recorder: MediaRecorder? = null
    private var limit: Job? = null
    private var waiting: String? = null // a message tapped mid-recording; fetched after that talk
    private var lastReply: Reply? = null
    private var lastFile: File? = null
    private var lastRequest: Request? = null // for Try again; null when the problem was the mic

    private val busy get() = job?.isActive == true || recorder != null

    private fun problem(p: TalkUi.Problem, raw: String) {
        ui = p
        lastProblem = raw
        Log.i(TAG, "${p.title}: $raw")
    }

    fun ping(context: Context) {
        if (busy) return
        pingResult = Triple(true, "…", "")
        job = viewModelScope.launch {
            val r = pinger(context)
            pingResult = r
            val (_, status, detail) = r
            Log.i(TAG, if (detail.isEmpty()) status else "$status: $detail")
        }.apply { invokeOnCompletion { if (it is CancellationException) pingResult = null } } // cut short by a talk or message tap
            .also { pingJob = it }
    }

    fun askMic() { ui = TalkUi.AskMic }
    fun ready() { ui = TalkUi.Ready }
    fun micDenied() {
        lastRequest = null
        problem(TalkUi.Problem("Watchman can't use the microphone", "Allow it in Settings › Apps › Watchman › Permissions."),
            "no mic permission")
    }

    // True only if the mic is now recording.
    fun start(context: Context): Boolean {
        if (pingJob?.isActive == true) { pingJob?.cancel(); closeRelay() } // a talk outranks a ping, as a message tap does
        if (busy) return false
        return record(context, MAX_RECORDING_MS)
    }

    // Starts the mic without the busy check, so a reply can open the yes/no recording from inside its own job.
    private fun record(context: Context, maxMs: Long): Boolean {
        lastRequest = null
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context)
            else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(16_000)
            r.setAudioEncodingBitRate(32_000)
            r.setOutputFile(clipFile(context))
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release()
            problem(TalkUi.Problem("The microphone isn't working", "Close other apps using it, then try again."), "mic error\n$e")
            return false
        }
        recorder = r
        val since = SystemClock.elapsedRealtime()
        ui = TalkUi.Listening(0)
        tick = viewModelScope.launch {
            while (true) {
                delay(1000)
                ui = TalkUi.Listening(((SystemClock.elapsedRealtime() - since) / 1000).toInt().coerceAtMost(30))
            }
        }
        limit = viewModelScope.launch { delay(maxMs); stop(context) }
        return true
    }

    fun stop(context: Context) {
        val r = recorder ?: return
        recorder = null
        limit?.cancel()
        tick?.cancel()
        val ok = try { r.stop(); true } catch (e: RuntimeException) { false } // throws if nothing was recorded
        r.release()
        if (!ok) {
            problem(TalkUi.Problem("Didn't hear anything", "Hold while you speak, or tap once to start and again to stop."),
                "too short: nothing was recorded")
            fetchWaiting(context)
            return
        }
        ui = TalkUi.Thinking()
        job = viewModelScope.launch {
            val clip = withContext(Dispatchers.IO) { clipFile(context).readBytes() }
            reply(context, Request("POST", "/talk", mapOf("Content-Type" to CLIP_TYPE), clip))
            fetchWaiting(context)
        }
    }

    // Drops a recording without sending it. A message tapped meanwhile still waits for the next talk.
    fun discard() {
        val r = recorder ?: return
        recorder = null
        limit?.cancel()
        tick?.cancel()
        runCatching { r.stop() }
        r.release()
        ui = TalkUi.Ready
    }

    // A pushed message, fetched and played like a talk reply. A tap means now: it cuts short a ping, fetch or
    // playback (play() releases its player on cancel), but a recording keeps going and the message follows its reply.
    fun message(context: Context, id: String) {
        if (recorder != null) { waiting = id; return }
        job?.cancel()
        closeRelay() // the cancelled request's blocking read ends now, not at its timeout
        ui = TalkUi.Thinking(fetching = true)
        job = viewModelScope.launch { reply(context, Request("GET", "/message/$id", emptyMap(), ByteArray(0))) }
    }

    private fun fetchWaiting(context: Context) = waiting?.let { waiting = null; message(context, it) }

    fun stopPlayback() { playJob?.cancel() } // play() releases the player on cancel

    fun replay() {
        val (r, f) = (lastReply ?: return) to (lastFile ?: return)
        if (busy) return
        job = viewModelScope.launch { speak(f, r) }
    }

    // Sends the last request again; false if there is none (the problem was the mic), and the caller starts a talk.
    fun retry(context: Context): Boolean {
        val req = lastRequest ?: return false
        if (busy) return true
        ui = TalkUi.Thinking(fetching = req.path.startsWith("/message/"))
        job = viewModelScope.launch { reply(context, req) }
        return true
    }

    // Sends req over the first route that works (see exchange), then plays the reply with its text on screen.
    // A talk reply carries X-Transcript and X-Answer, a pushed message X-Text.
    private suspend fun reply(context: Context, req: Request) {
        lastRequest = req
        val out = send(context, req)
        try {
            val resp = out.result.getOrThrow().orThrow()
            val heard = resp.text("X-Transcript")
            val answer = resp.text("X-Answer").ifEmpty { resp.text("X-Text") }
            // Ogg Opus from the phone relay, WAV on the direct routes; MediaPlayer plays either.
            val file = File(context.cacheDir, if (resp.header("Content-Type").orEmpty().startsWith("audio/ogg")) "reply.ogg" else "reply.wav")
            withContext(Dispatchers.IO) { file.writeBytes(resp.body) }
            val r = Reply(answer, heard.trim(), out.route, message = req.path.startsWith("/message/"),
                confirm = resp.header("X-Confirm") == "1")
            lastReply = r
            lastFile = file
            Log.i(TAG, "reply · ${out.route}")
            speak(file, r)
            // A hand-off summary: listen for the yes/no straight away (not if playback was cut short by a newer state).
            if (r.confirm && (ui as? TalkUi.Answer)?.reply === r && recorder == null &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) record(context, CONFIRM_MS)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val text = (e as? HttpError)?.text.orEmpty()
            // A message whose speech failed: show its text as the answer.
            if (text.isNotEmpty()) {
                lastProblem = "${errorStatus(e)} no audio · ${out.route}"
                lastReply = null // nothing to replay: this message has no audio
                lastFile = null
                ui = TalkUi.Answer(Reply(text, "", out.route, message = true, audio = false))
            } else problem(problemFor(e, req.path), "${errorStatus(e)} · ${out.route}\n${errorDetail(out.where, e)}")
        }
    }

    // Plays the reply while showing it, then shows it as the answer, also when stopped or when the player fails.
    private suspend fun speak(file: File, r: Reply) = coroutineScope {
        val speaking = TalkUi.Speaking(r)
        ui = speaking
        playJob = launch {
            try {
                player(file)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastProblem = "player error\n$e"
            }
        }
        playJob?.join()
        if (ui === speaking) ui = TalkUi.Answer(r) // not over a newer state (a message tap already showed Thinking)
    }

    // Debug-only canned states, so every screen can be screenshotted without a server or a voice. Placeholder data
    // only, never BuildConfig, so no real address reaches a screenshot.
    fun forceState(state: String) {
        val trouble = TalkUi.Problem("Can't reach the server", "Check the phone is nearby, or connect the watch to Wi-Fi.")
        when (state) {
            "idle", "ready" -> ui = TalkUi.Ready
            "askmic" -> ui = TalkUi.AskMic
            "recording", "listening" -> ui = TalkUi.Listening(12)
            "sending", "thinking" -> ui = TalkUi.Thinking()
            "fetching" -> ui = TalkUi.Thinking(fetching = true)
            "playing", "speaking" -> ui = TalkUi.Speaking(CANNED_REPLY)
            "answer" -> ui = TalkUi.Answer(CANNED_REPLY)
            "message" -> ui = TalkUi.Answer(CANNED_MESSAGE)
            "error", "problem" -> problem(trouble,
                "timeout · bluetooth\nhttp://10.0.2.2:8080/talk\njava.net.SocketTimeoutException: timeout")
            "silence" -> problem(TalkUi.Problem("Didn't hear anything",
                "Hold while you speak, or tap once to start and again to stop."), "too short: nothing was recorded")
            "micdenied" -> micDenied()
            "ping", "connection" -> {
                showConnection = true
                pingResult = Triple(true, "200 pong · phone", "via Pixel 9 (phone)")
            }
        }
    }

    override fun onCleared() {
        recorder?.release()
    }
}

// Long on purpose, so the canned answer exercises scrolling.
internal val CANNED_REPLY = Reply("Mild and dry, around 14 degrees, with rain arriving after dark. Take a light jacket if " +
    "you're out late; the wind picks up from the west around nine.", "what's the weather tomorrow?", "phone", false)
internal val CANNED_MESSAGE = Reply("Build finished: all 42 tests passed on main.", "", "phone", true)

private fun clipFile(context: Context) = File(context.cacheDir, "clip.m4a")

// Suspends until playback ends; created on the main thread so its callbacks have a Looper.
private suspend fun play(file: File) = suspendCancellableCoroutine { cont ->
    val player = MediaPlayer()
    cont.invokeOnCancellation { player.release() }
    player.setOnCompletionListener { it.release(); cont.resume(Unit) }
    player.setOnErrorListener { p, what, extra ->
        p.release(); cont.resumeWithException(IOException("player error $what/$extra")); true
    }
    try {
        player.setDataSource(file.path)
        player.prepare()
        player.start()
    } catch (e: Exception) {
        player.release()
        throw e
    }
}


// The talk screen or the Connection page, with the permissions asked in context: the microphone on the first talk
// (after an explainer), notifications once after the first answer, or on the next open after a push arrived without
// the permission. Never cold at launch.
@Composable
internal fun WatchApp(vm: TalkViewModel) {
    val ctx = LocalContext.current.applicationContext
    // After a grant, back to Ready: recording never starts without a fresh tap.
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) vm.ready() else vm.micDenied() }
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    fun start() { if (granted(Manifest.permission.RECORD_AUDIO)) vm.start(ctx) else vm.askMic() }
    val answered = vm.ui is TalkUi.Answer
    LaunchedEffect(answered) {
        if ((answered || pushMissed(ctx)) && Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS) && firstNotificationAsk(ctx))
            askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    BackHandler(vm.showConnection) { vm.showConnection = false }
    AppScaffold {
        if (vm.showConnection) ConnectionScreen(Diag(serverUrl(ctx), homeUrl(ctx), vm.pingResult, vm.lastProblem),
            onPing = { vm.ping(ctx) }, onBack = { vm.showConnection = false })
        else TalkScreen(vm.ui) { e ->
            when (e) {
                TalkEvent.Start -> start()
                TalkEvent.Stop -> vm.stop(ctx)
                TalkEvent.StopPlayback -> vm.stopPlayback()
                TalkEvent.Replay -> vm.replay()
                TalkEvent.Retry -> if (!vm.retry(ctx)) start()
                TalkEvent.AllowMic -> askMic.launch(Manifest.permission.RECORD_AUDIO)
                TalkEvent.NotNow -> vm.ready()
                TalkEvent.OpenConnection -> vm.showConnection = true
            }
        }
    }
}
