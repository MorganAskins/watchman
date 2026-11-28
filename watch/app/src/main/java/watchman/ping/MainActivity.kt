package watchman.ping

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "watchman"
private const val CLIP_TYPE = "audio/mp4"
private const val MAX_RECORDING_MS = 30_000L // the server also cuts clips at 30 s

class MainActivity : ComponentActivity() {
    private val vm: TalkViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { TalkScreen(vm) } }
    }
}

// Outlives activity recreation (rotation etc.), so an in-flight talk or ping is neither lost nor re-sent.
class TalkViewModel : ViewModel() {
    var result by mutableStateOf("hold to talk" to "${BuildConfig.SERVER_URL}\n${BuildConfig.HOME_URL}") // status to detail
        private set
    private var job: Job? = null
    private var recorder: MediaRecorder? = null
    private var limit: Job? = null

    private fun show(status: String, detail: String = "") {
        result = status to detail
        Log.i(TAG, if (detail.isEmpty()) status else "$status: $detail")
    }

    fun ping(context: Context) {
        if (job?.isActive == true || recorder != null) return
        show("…")
        job = viewModelScope.launch {
            val (status, detail) = withContext(Dispatchers.IO) { pingServer(context) }
            show(status, detail)
        }
    }

    fun micDenied() = show("no mic permission")

    fun startRecording(context: Context) {
        if (job?.isActive == true || recorder != null) return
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
            show("mic error", e.toString())
            return
        }
        recorder = r
        show("recording")
        limit = viewModelScope.launch { delay(MAX_RECORDING_MS); stopAndSend(context) }
    }

    fun stopAndSend(context: Context) {
        val r = recorder ?: return
        recorder = null
        limit?.cancel()
        val ok = try { r.stop(); true } catch (e: RuntimeException) { false } // throws if nothing was recorded
        r.release()
        if (!ok) return show("too short")
        show("sending")
        job = viewModelScope.launch { talk(context) }
    }

    // Uploads the recorded clip over the routed network, then plays the reply with its text on screen.
    private suspend fun talk(context: Context) {
        val (route, url, reply) = withContext(Dispatchers.IO) {
            routed(context, "/talk") { network, url -> post(network, url, clipFile(context).readBytes()) }
        }
        try {
            val (audio, text) = reply.getOrThrow()
            val file = File(context.cacheDir, "reply.wav")
            withContext(Dispatchers.IO) { file.writeBytes(audio) }
            show("playing", text)
            play(file)
            show("done · $route", text)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            show("${errorStatus(e)} · $route", errorDetail(url, e))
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

@androidx.compose.runtime.Composable
fun TalkScreen(vm: TalkViewModel) {
    val context = LocalContext.current.applicationContext
    val result = vm.result
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) vm.micDenied()
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Hold to record, release to send. A Box, since Button's click handling swallows press/release.
        Box(
            Modifier.size(96.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown()
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                            != PackageManager.PERMISSION_GRANTED
                        ) {
                            askMic.launch(Manifest.permission.RECORD_AUDIO)
                            return@awaitEachGesture
                        }
                        vm.startRecording(context)
                        try {
                            // Consume moves so the scrolling Column can't take over the hold.
                            do {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                            } while (event.changes.any { it.pressed })
                        } finally {
                            vm.stopAndSend(context) // also on cancel (e.g. recreation), so the mic is freed
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) { Text("Hold to talk", color = MaterialTheme.colorScheme.onPrimary, textAlign = TextAlign.Center) }
        Text(result.first, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
        CompactButton(onClick = { vm.ping(context) }) { Text("Ping") }
        // Round screen: keep long text ~12% in from each edge.
        Text(result.second, Modifier.fillMaxWidth(0.76f), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall)
    }
}

private class NoBluetoothLink : Exception("no Bluetooth network within 10s; is the phone connected?")

private class HttpError(val code: Int, body: String) : IOException("HTTP $code $body")

// Picks the route and runs block on it: route name, full URL, and the result or failure.
// On Wi-Fi, call the LAN address over Wi-Fi: the Bluetooth proxy connects but never answers then.
// Otherwise force the phone's Bluetooth proxy, the only path to the tailnet host.
private fun <T> routed(context: Context, path: String, block: (Network, String) -> T): Triple<String, String, Result<T>> {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val wifi = cm.activeNetwork?.takeIf {
        cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
    val (route, url) = if (wifi != null) "wifi" to BuildConfig.HOME_URL + path else "bluetooth" to BuildConfig.SERVER_URL + path
    val result = runCatching { if (wifi != null) block(wifi, url) else viaBluetooth(cm) { block(it, url) } }
    return Triple(route, url, result)
}

private fun errorStatus(e: Throwable) = when (e) {
    is NoBluetoothLink, is TimeoutException -> "no Bluetooth link"
    is SocketTimeoutException -> "timeout"
    is HttpError -> "${e.code}"
    else -> e.javaClass.simpleName
}

private fun errorDetail(url: String, e: Throwable) = "$url\n$e" + (e.cause?.let { "\ncause: $it" } ?: "")

private fun pingServer(context: Context): Pair<String, String> {
    val (route, url, result) = routed(context, "/ping", ::get)
    return result.fold({ "$it · $route" to url }, { "${errorStatus(it)} · $route" to errorDetail(url, it) })
}

private fun get(network: Network, url: String): String {
    val conn = network.openConnection(URL(url)) as HttpURLConnection
    conn.connectTimeout = 10_000
    conn.readTimeout = 10_000
    try {
        val stream = if (conn.responseCode < 400) conn.inputStream else conn.errorStream
        return "${conn.responseCode} ${stream?.bufferedReader()?.readText().orEmpty().trim()}"
    } finally {
        conn.disconnect()
    }
}

// POSTs the clip; returns the reply audio and "transcript\n\nanswer", or throws HttpError on a non-2xx status.
private fun post(network: Network, url: String, clip: ByteArray): Pair<ByteArray, String> {
    val conn = network.openConnection(URL(url)) as HttpURLConnection
    conn.connectTimeout = 10_000
    conn.readTimeout = 60_000 // speech-to-text, Claude and text-to-speech all run before the first byte
    try {
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", CLIP_TYPE)
        conn.setFixedLengthStreamingMode(clip.size)
        conn.outputStream.use { it.write(clip) }
        if (conn.responseCode !in 200..299) {
            // The server's reason is one short line; cap anything else (e.g. a proxy's HTML page).
            val reason = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().trim().take(300)
            throw HttpError(conn.responseCode, reason)
        }
        // The server percent-encodes both texts (headers are ASCII only).
        fun header(name: String) = URLDecoder.decode(conn.getHeaderField(name).orEmpty(), "UTF-8")
        val text = "\u201c${header("X-Transcript")}\u201d\n\n${header("X-Answer")}"
        return conn.inputStream.use { it.readBytes() } to text
    } finally {
        conn.disconnect()
    }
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
