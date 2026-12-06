package watchman.relay

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

// The watch → phone → server relay. The watch opens a Wearable Data Layer channel to the phone app at RELAY_PATH,
// writes one Request, reads one Response. Channels rather than MessageClient: messages are capped near 100 KB,
// and clips and replies can be larger. Length-prefixed frames, so neither side needs end-of-stream.

/** Channel path the watch opens on the phone app. */
const val RELAY_PATH = "/watchman/relay"
/** Declared by the phone app (res/values/wear.xml) so the watch can find it. */
const val RELAY_CAPABILITY = "watchman_relay"
/** Response code when nothing reached the server (no URL connected, a refused path, a bad frame): the watch tries its own route. */
const val UNREACHABLE = 0
/** Accept header for relayed requests: Ogg Opus is ~10x smaller than WAV over Bluetooth; the server falls back to WAV. */
const val OGG_FIRST = "audio/ogg, audio/wav;q=0.5"
internal const val VERSION = 1
/** Largest body either side accepts. */
const val MAX_BODY_BYTES = 4 * 1024 * 1024 // a 512 KiB clip limit on the server; 30 s of WAV reply is ~1.3 MB

/** Header names are kept lower-case. */
class Request(val method: String, val path: String, headers: Map<String, String>, val body: ByteArray) {
    val headers = headers.mapKeys { it.key.lowercase() }
    fun header(name: String) = headers[name.lowercase()]
}

class Response(val code: Int, headers: Map<String, String>, val body: ByteArray) {
    val headers = headers.mapKeys { it.key.lowercase() }
    fun header(name: String) = headers[name.lowercase()]
}

fun writeRequest(out: OutputStream, r: Request) = DataOutputStream(out).run {
    writeInt(VERSION); writeUTF(r.method); writeUTF(r.path); writeHeaders(r.headers); writeBody(r.body); flush()
}

fun readRequest(input: InputStream): Request = DataInputStream(input).run {
    checkVersion()
    Request(readUTF(), readUTF(), readHeaders(), readBody())
}

fun writeResponse(out: OutputStream, r: Response) = DataOutputStream(out).run {
    writeInt(VERSION); writeInt(r.code); writeHeaders(r.headers); writeBody(r.body); flush()
}

fun readResponse(input: InputStream): Response = DataInputStream(input).run {
    checkVersion()
    Response(readInt(), readHeaders(), readBody())
}

private fun DataInputStream.checkVersion() = readInt().let { if (it != VERSION) throw IOException("relay version $it, want $VERSION") }

private fun DataOutputStream.writeHeaders(h: Map<String, String>) {
    writeInt(h.size)
    h.forEach { (k, v) -> writeUTF(k); writeUTF(v) }
}

private fun DataInputStream.readHeaders(): Map<String, String> {
    val n = readInt()
    if (n !in 0..32) throw IOException("relay: $n headers")
    return (1..n).associate { readUTF() to readUTF() }
}

private fun DataOutputStream.writeBody(b: ByteArray) { writeInt(b.size); write(b) }

private fun DataInputStream.readBody(): ByteArray {
    val n = readInt()
    if (n !in 0..MAX_BODY_BYTES) throw IOException("relay: body of $n bytes")
    return ByteArray(n).also { readFully(it) } // EOFException (an IOException) if the stream ends early
}

private val MESSAGE = Regex("/message/[0-9a-f]{32}")

/** The watch's own requests, and nothing else: the phone never relays to /config, /status or /notify. */
fun relayable(method: String, path: String) = when (method) {
    "GET" -> path == "/ping" || MESSAGE.matches(path)
    "POST" -> path == "/talk" || path == "/device"
    else -> false
}

private val REQUEST_HEADERS = setOf("content-type", "accept", "authorization")
private val RESPONSE_HEADERS = setOf("content-type", "x-transcript", "x-answer", "x-text", "x-confirm", "server-timing")

fun forwardRequestHeaders(h: Map<String, String>) = h.mapKeys { it.key.lowercase() }.filterKeys { it in REQUEST_HEADERS }
fun forwardResponseHeaders(h: Map<String, String>) = h.mapKeys { it.key.lowercase() }.filterKeys { it in RESPONSE_HEADERS }

/** Server read timeout per path; the watch waits a little longer for the relay. Speech-to-text, Claude and TTS run first. */
fun readTimeoutMs(path: String) = when {
    path == "/talk" -> 60_000
    path.startsWith("/message/") -> 30_000 // Piper runs before the first byte
    else -> 10_000
}

/** The phone's connect timeout per server URL; it tries two. */
const val CONNECT_TIMEOUT_MS = 5_000

/** How long the watch waits for the reply once its request is written: the phone's worst case, plus Bluetooth slack. */
fun relayWaitMs(path: String) = readTimeoutMs(path) + 2L * CONNECT_TIMEOUT_MS + 15_000L

enum class Route(val label: String) { PHONE("phone"), WIFI("wifi"), BLUETOOTH("bluetooth") }

/** The phone app first when it is nearby; then the direct route: home LAN on Wi-Fi, else the phone's Bluetooth proxy. */
fun routes(phoneNearby: Boolean, wifi: Boolean): List<Route> =
    listOfNotNull(Route.PHONE.takeIf { phoneNearby }, if (wifi) Route.WIFI else Route.BLUETOOTH)

/** After a failed relay: a talk that reached the phone may already be answered, so it is not sent twice.
 *  A cancelled request is never retried: nobody is waiting for it. */
fun mayFallBack(method: String, path: String, delivered: Boolean, cancelled: Boolean = false) =
    !cancelled && (!delivered || !(method == "POST" && path == "/talk"))

/** One relayed request, cancellable from its first moment: a cancel before the channel opens is kept, and the
 *  channel is closed as soon as it is attached. Thread-safe. */
class RelayCall {
    private var close: (() -> Unit)? = null
    var cancelled = false
        @Synchronized get
        private set

    /** Hands over the open channel's close; false (and closed at once) if the call was already cancelled. */
    @Synchronized fun attach(close: () -> Unit): Boolean {
        if (cancelled) { close(); return false }
        this.close = close
        return true
    }

    @Synchronized fun cancel() {
        if (cancelled) return
        cancelled = true
        close?.invoke()
    }
}
