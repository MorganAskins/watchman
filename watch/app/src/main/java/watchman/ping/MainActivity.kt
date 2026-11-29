package watchman.ping

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val TAG = "watchman"
private const val CLIP_TYPE = "audio/mp4"
private const val MAX_RECORDING_MS = 30_000L // the server also cuts clips at 30 s
// The activity is exported (launcher), so an id extra from another app is untrusted.
internal val MESSAGE_ID = Regex("[0-9a-f]{32}")

// The owner's palette: the only colours in the app, aside from blends of them. The launcher icon XML repeats them.
private object Palette {
    val Ink = Color(0xFF160B0C)
    val Orange = Color(0xFFC86236)
    val Plum = Color(0xFF864474)
    val Yellow = Color(0xFFF7D543)
    val Gold = Color(0xFFD2C16D)
}

private fun plumOnInk(alpha: Float) = Palette.Plum.copy(alpha = alpha).compositeOver(Palette.Ink)

// Plain plum is 2.84:1 on ink; lifted with gold to 4:1 so the sending ring and border clear 3:1.
private val PlumLight = Palette.Gold.copy(alpha = 0.25f).compositeOver(Palette.Plum)

// Ink background. Yellow records and labels, orange is the idle button and errors, plum is sending and playing,
// gold is secondary text. Every rendered pair passes WCAG AA.
private val WatchmanColors = ColorScheme(
    primary = Palette.Yellow,
    primaryDim = Palette.Gold,
    primaryContainer = Palette.Plum,
    onPrimary = Palette.Ink,
    onPrimaryContainer = Palette.Yellow,
    secondary = Palette.Orange,
    secondaryDim = Palette.Orange,
    secondaryContainer = Palette.Plum,
    onSecondary = Palette.Ink,
    onSecondaryContainer = Palette.Yellow,
    tertiary = PlumLight,
    tertiaryDim = PlumLight,
    tertiaryContainer = Palette.Plum,
    onTertiary = Palette.Ink,
    onTertiaryContainer = Palette.Yellow,
    surfaceContainerLow = plumOnInk(0.15f),
    surfaceContainer = plumOnInk(0.25f),
    surfaceContainerHigh = plumOnInk(0.35f),
    onSurface = Palette.Yellow,
    onSurfaceVariant = Palette.Gold,
    outline = Palette.Gold,
    outlineVariant = PlumLight,
    background = Palette.Ink,
    onBackground = Palette.Yellow,
    error = Palette.Orange,
    errorDim = Palette.Orange,
    errorContainer = plumOnInk(0.35f),
    onError = Palette.Ink,
    onErrorContainer = Palette.Yellow,
)

class MainActivity : ComponentActivity() {
    private val vm: TalkViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Debug builds only: `adb shell am start ... --es state <name>` shows a canned screen for screenshots.
        if (BuildConfig.DEBUG && savedInstanceState == null) intent.getStringExtra("state")?.let(vm::forceState)
        if (savedInstanceState == null) {
            if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) openMessage(intent) // not again from Recents
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent { MaterialTheme(colorScheme = WatchmanColors) { TalkScreen(vm) } }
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

    // A notification tap while the activity is already open (singleTop).
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openMessage(intent)
    }

    private fun openMessage(intent: Intent) =
        intent.getStringExtra("id")?.takeIf { it.matches(MESSAGE_ID) }?.let { vm.message(applicationContext, it) }
}

sealed interface Phase {
    data object Idle : Phase
    data class Recording(val since: Long) : Phase // SystemClock.elapsedRealtime() at start
    data object Sending : Phase
    data object Playing : Phase
    data object Done : Phase
    data object Error : Phase
}

// Outlives activity recreation (rotation etc.), so an in-flight talk or ping is neither lost nor re-sent.
class TalkViewModel : ViewModel() {
    var phase by mutableStateOf<Phase>(Phase.Idle)
        private set
    var result by mutableStateOf("" to "") // status to detail
        private set
    var transcript by mutableStateOf("")
        private set
    var pingResult by mutableStateOf<Triple<Boolean, String, String>?>(null) // ok, status, detail
        private set
    private var job: Job? = null
    private var recorder: MediaRecorder? = null
    private var limit: Job? = null
    private var waiting: String? = null // a message tapped mid-recording; fetched after that talk

    private fun show(phase: Phase, status: String, detail: String = "") {
        this.phase = phase
        result = status to detail
        if (status.isNotEmpty()) Log.i(TAG, if (detail.isEmpty()) status else "$status: $detail")
    }

    fun ping(context: Context) {
        if (job?.isActive == true || recorder != null) return
        pingResult = Triple(true, "…", "")
        job = viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { pingServer(context) }
            pingResult = r
            val (_, status, detail) = r
            Log.i(TAG, if (detail.isEmpty()) status else "$status: $detail")
        }.apply { invokeOnCompletion { if (it is CancellationException) pingResult = null } } // cut short by a message tap
    }

    fun micDenied() = show(Phase.Error, "no mic permission")

    // True only if the mic is now recording.
    fun startRecording(context: Context): Boolean {
        if (job?.isActive == true || recorder != null) return false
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
            show(Phase.Error, "mic error", e.toString())
            return false
        }
        recorder = r
        transcript = ""
        show(Phase.Recording(SystemClock.elapsedRealtime()), "recording")
        limit = viewModelScope.launch { delay(MAX_RECORDING_MS); stopAndSend(context) }
        return true
    }

    fun stopAndSend(context: Context) {
        val r = recorder ?: return
        recorder = null
        limit?.cancel()
        val ok = try { r.stop(); true } catch (e: RuntimeException) { false } // throws if nothing was recorded
        r.release()
        if (!ok) { show(Phase.Error, "too short"); fetchWaiting(context); return }
        show(Phase.Sending, "sending")
        job = viewModelScope.launch {
            // Speech-to-text, Claude and text-to-speech all run before the first byte.
            reply(context, "/talk") { n, u -> post(n, u, CLIP_TYPE, clipFile(context).readBytes(), 60_000) {
                Triple(inputStream.use { it.readBytes() }, text("X-Transcript"), text("X-Answer")) } }
            fetchWaiting(context)
        }
    }

    // A pushed message, fetched and played like a talk reply. A tap means now: it cuts short a ping, fetch or
    // playback (play() releases its player on cancel), but a recording keeps going and the message follows its reply.
    fun message(context: Context, id: String) {
        if (recorder != null) { waiting = id; return }
        job?.cancel()
        transcript = ""
        show(Phase.Sending, "fetching")
        job = viewModelScope.launch { reply(context, "/message/$id") { n, u -> getMessage(n, u) } }
    }

    private fun fetchWaiting(context: Context) = waiting?.let { waiting = null; message(context, it) }

    // Fetches path over the routed network, then plays the reply with its text on screen.
    private suspend fun reply(context: Context, path: String, block: (Network, String) -> Triple<ByteArray, String, String>) {
        val (route, url, reply) = withContext(Dispatchers.IO) { routed(context, path, block) }
        try {
            val (audio, heard, answer) = reply.getOrThrow()
            val file = File(context.cacheDir, "reply.wav")
            withContext(Dispatchers.IO) { file.writeBytes(audio) }
            transcript = if (heard.isBlank()) "" else "“$heard”"
            show(Phase.Playing, "playing", answer)
            play(file)
            show(Phase.Done, "done · $route", answer)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val text = (e as? HttpError)?.text.orEmpty()
            // A message whose speech failed: show its text as the answer.
            if (text.isNotEmpty()) show(Phase.Done, "${errorStatus(e)} no audio · $route", text)
            else show(Phase.Error, "${errorStatus(e)} · $route", errorDetail(url, e))
        }
    }

    // Debug-only canned states, so every screen can be screenshotted without a server or a voice.
    fun forceState(state: String) {
        val heard = "“what's the weather tomorrow?”"
        val answer = "Mild and dry, around 14 degrees, with rain arriving after dark."
        when (state) {
            "idle" -> show(Phase.Idle, "")
            "recording" -> show(Phase.Recording(SystemClock.elapsedRealtime()), "recording")
            "sending" -> show(Phase.Sending, "sending")
            "playing" -> { transcript = heard; show(Phase.Playing, "playing", answer) }
            "answer" -> { transcript = heard; show(Phase.Done, "done · wifi", answer) }
            "error" -> show(Phase.Error, "timeout · bluetooth",
                "${BuildConfig.SERVER_URL}/talk\njava.net.SocketTimeoutException: timeout")
            "ping" -> pingResult = Triple(true, "200 ok · wifi", "${BuildConfig.HOME_URL}/ping")
        }
    }

    override fun onCleared() {
        recorder?.release()
    }
}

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


@Composable
fun TalkScreen(vm: TalkViewModel) {
    val context = LocalContext.current.applicationContext
    val haptic = LocalHapticFeedback.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val phase = vm.phase
    val (status, detail) = vm.result
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) vm.micDenied()
    }
    val listState = rememberTransformingLazyColumnState()
    val spec = rememberTransformationSpec()
    AppScaffold {
        ScreenScaffold(scrollState = listState) { contentPadding ->
            TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
                item {
                    // Hold to record, release to send. A Box, since Button's click handling swallows press/release.
                    TalkButton(phase, Modifier, Modifier.pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown()
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                                != PackageManager.PERMISSION_GRANTED
                            ) {
                                askMic.launch(Manifest.permission.RECORD_AUDIO)
                                return@awaitEachGesture
                            }
                            val started = vm.startRecording(context)
                            if (started) haptic.performHapticFeedback(HapticFeedbackType.VirtualKey)
                            try {
                                // Consume moves so the scrolling list can't take over the hold.
                                do {
                                    val event = awaitPointerEvent()
                                    event.changes.forEach { it.consume() }
                                } while (event.changes.any { it.pressed })
                            } finally {
                                vm.stopAndSend(context) // also on cancel (e.g. recreation), so the mic is freed
                                if (started) haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                            }
                        }
                    })
                }
                if (phase == Phase.Error && status.isNotEmpty()) {
                    item { Text("error · $status", edgeText(spec), colors.error, textAlign = TextAlign.Center, style = type.titleMedium) }
                    if (detail.isNotEmpty()) item {
                        Text(detail, edgeText(spec), colors.onSurfaceVariant, textAlign = TextAlign.Center,
                            style = type.bodySmall)
                    }
                }
                if ((phase == Phase.Playing || phase == Phase.Done) && vm.transcript.isNotEmpty()) item {
                    Text(vm.transcript, edgeText(spec), colors.onSurfaceVariant, textAlign = TextAlign.Center,
                        style = type.bodyMedium)
                }
                if ((phase == Phase.Playing || phase == Phase.Done) && detail.isNotEmpty()) item {
                    Text(detail, edgeText(spec), colors.onSurface, textAlign = TextAlign.Center, style = type.bodyLarge)
                }
                if (phase == Phase.Done) item {
                    Text(status, edgeText(spec), colors.onSurfaceVariant, textAlign = TextAlign.Center,
                        style = type.labelSmall)
                }
                item {
                    CompactButton(
                        onClick = { vm.ping(context) },
                        modifier = Modifier.transformedHeight(this, spec),
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        transformation = SurfaceTransformation(spec),
                    ) { Text("Ping") }
                }
                val ping = vm.pingResult
                if (ping != null && ping.second.isNotBlank()) item {
                    Text(ping.second, edgeText(spec), if (ping.first) colors.onSurface else colors.error,
                        textAlign = TextAlign.Center, style = type.labelMedium)
                }
                item {
                    Text(ping?.third?.takeIf { it.isNotEmpty() } ?: "${serverUrl(context)}\n${homeUrl(context)}",
                        edgeText(spec), colors.onSurfaceVariant, textAlign = TextAlign.Center, style = type.bodyExtraSmall)
                }
            }
        }
    }
}

// Text that shrinks and fades at the round screen's top and bottom edges like the list's other items.
private fun TransformingLazyColumnItemScope.edgeText(spec: TransformationSpec) =
    Modifier.transformedHeight(this, spec)
        .graphicsLayer { with(spec) { applyContainerTransformation(scrollProgress) } }
        .fillMaxWidth().padding(horizontal = 8.dp)

@Composable
private fun TalkButton(phase: Phase, modifier: Modifier, touch: Modifier) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(Modifier.size(132.dp), contentAlignment = Alignment.Center) {
            when (phase) {
                is Phase.Recording -> PulseRing(colors.primary, 600)
                Phase.Playing -> PulseRing(colors.primary.copy(alpha = 0.6f), 1800)
                Phase.Sending -> CircularProgressIndicator(
                    Modifier.fillMaxSize(),
                    colors = ProgressIndicatorDefaults.colors(indicatorColor = colors.tertiary),
                    strokeWidth = 4.dp,
                )
                else -> {}
            }
            val fill = when (phase) {
                is Phase.Recording -> colors.primary
                Phase.Sending -> colors.surfaceContainerHigh
                Phase.Playing -> colors.primaryContainer
                else -> colors.secondary
            }
            Box(
                Modifier.size(108.dp).clip(CircleShape).background(fill)
                    .border(2.dp, if (phase == Phase.Sending) colors.outlineVariant else colors.primary, CircleShape)
                    .then(touch), // only the disc records, so swipes beside it still scroll
                contentAlignment = Alignment.Center,
            ) {
                when (phase) {
                    is Phase.Recording -> {
                        val secs by produceState(0L, phase) {
                            while (true) {
                                value = (SystemClock.elapsedRealtime() - phase.since) / 1000
                                delay(250)
                            }
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("${secs}s", color = colors.onPrimary, style = type.numeralSmall)
                            Text("release", color = colors.onPrimary, style = type.labelMedium)
                        }
                    }
                    Phase.Sending -> Text("Sending", color = colors.onSurface, style = type.titleMedium)
                    Phase.Playing -> Text("Playing", color = colors.onPrimaryContainer, style = type.titleMedium)
                    else -> Text("Hold\nto talk", color = colors.onSecondary, textAlign = TextAlign.Center,
                        style = type.titleMedium)
                }
            }
        }
    }
}

@Composable
private fun PulseRing(color: Color, periodMs: Int) {
    val t by rememberInfiniteTransition(label = "pulse").animateFloat(
        0f, 1f, infiniteRepeatable(tween(periodMs, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "t",
    )
    Canvas(Modifier.fillMaxSize()) {
        drawCircle(color.copy(alpha = color.alpha * (1 - 0.7f * t)), radius = (57 + 6 * t).dp.toPx(),
            style = Stroke(4.dp.toPx()))
    }
}

private class NoBluetoothLink : Exception("no Bluetooth network within 10s; is the phone connected?")

private class HttpError(val code: Int, body: String, val text: String = "") : IOException("HTTP $code $body")

// Picks the route and runs block on it: route name, full URL, and the result or failure.
// On Wi-Fi, call the LAN address over Wi-Fi: the Bluetooth proxy connects but never answers then.
// Otherwise force the phone's Bluetooth proxy, the only path to the tailnet host.
private fun <T> routed(context: Context, path: String, block: (Network, String) -> T): Triple<String, String, Result<T>> {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    // Any connected Wi-Fi, not only the default: with the phone near, Wear keeps the Bluetooth proxy as the
    // default network while Wi-Fi is also up, and the tailnet route through the phone may be down.
    @Suppress("DEPRECATION")
    val wifi = cm.allNetworks.firstOrNull {
        cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
    val (route, url) = if (wifi != null) "wifi" to homeUrl(context) + path else "bluetooth" to serverUrl(context) + path
    token = watchToken(context)
    val result = runCatching { if (wifi != null) block(wifi, url) else viaBluetooth(cm) { block(it, url) } }
    return Triple(route, url, result)
}

// Sent as a bearer on every request when the phone set one (the server doesn't check it yet: TODO step 5).
@Volatile private var token = ""

private fun open(network: Network, url: String): HttpURLConnection {
    val conn = network.openConnection(URL(url)) as HttpURLConnection
    if (token.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $token")
    return conn
}

private fun errorStatus(e: Throwable) = when (e) {
    is NoBluetoothLink, is TimeoutException -> "no Bluetooth link"
    is SocketTimeoutException -> "timeout"
    is HttpError -> "${e.code}"
    else -> e.javaClass.simpleName
}

private fun errorDetail(url: String, e: Throwable) = "$url\n$e" + (e.cause?.let { "\ncause: $it" } ?: "")

// ok, status, detail
private fun pingServer(context: Context): Triple<Boolean, String, String> {
    val (route, url, result) = routed(context, "/ping", ::get)
    return result.fold({ Triple(it.substringBefore(' ').toIntOrNull() in 200..299, "$it · $route", url) }, { Triple(false, "${errorStatus(it)} · $route", errorDetail(url, it)) })
}

private fun get(network: Network, url: String): String {
    val conn = open(network, url)
    conn.connectTimeout = 10_000
    conn.readTimeout = 10_000
    try {
        val stream = if (conn.responseCode < 400) conn.inputStream else conn.errorStream
        return "${conn.responseCode} ${stream?.bufferedReader()?.readText().orEmpty().trim()}"
    } finally {
        conn.disconnect()
    }
}

// POSTs body; runs read on a 2xx response, else throws HttpError.
private fun <T> post(network: Network, url: String, type: String, body: ByteArray, readMs: Int,
                     read: HttpURLConnection.() -> T): T {
    val conn = open(network, url)
    conn.connectTimeout = 10_000
    conn.readTimeout = readMs
    try {
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", type)
        conn.setFixedLengthStreamingMode(body.size)
        conn.outputStream.use { it.write(body) }
        conn.check()
        return conn.read()
    } finally {
        conn.disconnect()
    }
}

// Throws HttpError on a non-2xx status; the server's reason is one short line, so cap anything else (e.g. a proxy's HTML page).
private fun HttpURLConnection.check(text: String = "") {
    if (responseCode !in 200..299)
        throw HttpError(responseCode, errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().trim().take(300), text)
}

// The server percent-encodes texts in headers (ASCII only).
private fun HttpURLConnection.text(name: String) = URLDecoder.decode(getHeaderField(name).orEmpty(), "UTF-8")

// GETs a pushed message: WAV, no transcript, and the text from X-Text.
private fun getMessage(network: Network, url: String): Triple<ByteArray, String, String> {
    val conn = open(network, url)
    conn.connectTimeout = 10_000
    conn.readTimeout = 30_000 // Piper runs before the first byte
    try {
        val text = conn.text("X-Text") // before check(): a TTS failure (500) still carries the text
        conn.check(text)
        return Triple(conn.inputStream.use { it.readBytes() }, "", text)
    } finally {
        conn.disconnect()
    }
}

// Sends the push token to the server over the routed network. Blocking: call off the main thread.
// Retries with backoff (2, 4, 8 s): at app start the link to the server is often not up yet.
fun registerDevice(context: Context, token: String) {
    for (attempt in 1..4) {
        val (route, url, r) = routed(context, "/device") { n, u -> post(n, u, "application/json", JSONObject().put("token", token).toString().toByteArray(), 10_000) {} }
        r.onSuccess { Log.i(TAG, "device registered · $route"); return }
        r.onFailure { Log.w(TAG, "device: attempt $attempt failed: ${errorStatus(it)} · $route\n${errorDetail(url, it)}") }
        if (attempt < 4) Thread.sleep(1000L shl attempt)
    }
    Log.e(TAG, "device: not registered, gave up after 4 attempts")
}

private fun <T> viaBluetooth(cm: ConnectivityManager, block: (Network) -> T): T {
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM)
                removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED)
        }
        .build()
    val found = CompletableFuture<Network?>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { found.complete(network) } // repeats are no-ops
        override fun onUnavailable() { found.complete(null) }
    }
    cm.requestNetwork(request, callback, 10_000)
    try {
        // 15s > the 10s request timeout: a safety net if onUnavailable never fires.
        return block(found.get(15, TimeUnit.SECONDS) ?: throw NoBluetoothLink())
    } finally {
        cm.unregisterNetworkCallback(callback) // safe after a timeout, per docs
    }
}
