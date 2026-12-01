package watchman.phone

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import watchman.relay.MAX_BODY_BYTES
import watchman.relay.RELAY_PATH
import watchman.relay.Request
import watchman.relay.Response
import watchman.relay.UNREACHABLE
import watchman.relay.forwardRequestHeaders
import watchman.relay.forwardResponseHeaders
import watchman.relay.readRequest
import watchman.relay.readTimeoutMs
import watchman.relay.relayable
import watchman.relay.writeResponse
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

private const val TAG = "watchman"

// Woken by Play Services when the watch opens a channel at RELAY_PATH, so the app need not be open. Forwards the
// watch's request to the server (tailnet URL, then home-LAN URL: the phone's Server tab) and writes the reply back.
// Callbacks run on a background thread; one request per channel, handled to the end here.
class RelayService : WearableListenerService() {
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != RELAY_PATH) return
        val cc = Wearable.getChannelClient(this)
        val start = SystemClock.elapsedRealtime()
        var what = "?"
        try {
            val req = readRequest(Tasks.await(cc.getInputStream(channel), 10, TimeUnit.SECONDS))
            what = "${req.method} ${req.path}"
            val (resp, route) = if (relayable(req.method, req.path)) forward(connectionPrefs(this), req)
                else Response(403, emptyMap(), "not relayed".toByteArray()) to "refused"
            Tasks.await(cc.getOutputStream(channel), 10, TimeUnit.SECONDS).use { writeResponse(it, resp) }
            record(this, "$what · ${if (resp.code == UNREACHABLE) "unreachable" else resp.code} · ${SystemClock.elapsedRealtime() - start} ms · $route")
            // The watch closes the channel once it has read the reply.
        } catch (e: Exception) {
            Log.w(TAG, "relay: $what failed: $e")
            record(this, "error · $what · ${e.javaClass.simpleName}")
            cc.close(channel)
        }
    }
}

internal fun connectionPrefs(c: Context): SharedPreferences = c.getSharedPreferences("connection", Context.MODE_PRIVATE)

// The last relayed request, for the Status tab: "<when>\t<summary>".
private fun record(c: Context, summary: String) {
    Log.i(TAG, "relay: $summary")
    c.getSharedPreferences("relay", Context.MODE_PRIVATE).edit()
        .putString("last", "${System.currentTimeMillis()}\t$summary").apply()
}

internal fun lastRelay(c: Context): Pair<Long, String>? =
    c.getSharedPreferences("relay", Context.MODE_PRIVATE).getString("last", null)?.split('\t', limit = 2)
        ?.takeIf { it.size == 2 }?.let { (at, s) -> (at.toLongOrNull() ?: 0L) to s }

// Tries each base URL in turn, but only while it can't connect: once a request is sent it is not repeated
// (a talk would be asked twice). No URL connects → UNREACHABLE, and the watch tries its own route.
// The phone's admin token is never sent; the watch's own Authorization header passes through.
private fun forward(prefs: SharedPreferences, req: Request): Pair<Response, String> {
    var failure = "set a server URL in the phone app"
    for ((route, base) in bases(prefs)) {
        val conn = URL(base + req.path).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 5_000
            conn.readTimeout = readTimeoutMs(req.path)
            conn.requestMethod = req.method
            forwardRequestHeaders(req.headers).forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (req.method == "POST") {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(req.body.size)
            }
            try {
                conn.connect()
            } catch (e: IOException) {
                failure = "$route: $e"
                continue
            }
            if (req.method == "POST") conn.outputStream.use { it.write(req.body) }
            val code = conn.responseCode
            val body = (if (code < 400) conn.inputStream else conn.errorStream)?.use { readCapped(it) } ?: ByteArray(0)
            val headers = conn.headerFields.filterKeys { it != null }.mapValues { it.value.joinToString(", ") }
            return Response(code, forwardResponseHeaders(headers), body) to route
        } finally {
            conn.disconnect()
        }
    }
    return Response(UNREACHABLE, emptyMap(), failure.toByteArray()) to "unreachable"
}

private fun readCapped(input: java.io.InputStream): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n < 0) return out.toByteArray()
        out.write(buf, 0, n)
        if (out.size() > MAX_BODY_BYTES) throw IOException("reply over $MAX_BODY_BYTES bytes")
    }
}
