package watchman.ping

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import org.json.JSONObject
import watchman.relay.OGG_FIRST
import watchman.relay.RELAY_CAPABILITY
import watchman.relay.RELAY_PATH
import watchman.relay.RelayCall
import watchman.relay.Request
import watchman.relay.Response
import watchman.relay.Route
import watchman.relay.UNREACHABLE
import watchman.relay.mayFallBack
import watchman.relay.readResponse
import watchman.relay.readTimeoutMs
import watchman.relay.relayWaitMs
import watchman.relay.routes
import watchman.relay.writeRequest
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// How the watch reaches the server. Routes, tried in order (watchman.relay.routes):
// 1. phone: through the phone app over the Wearable Data Layer, when a phone with the app is nearby (Bluetooth, or
//    the same Wi-Fi). The phone forwards over the tailnet (or the home LAN) and asks for Ogg Opus replies.
//    Nearby only: a phone reached through Google's cloud is skipped, so audio stays off third-party relays.
// 2. wifi: the home-LAN URL bound to a connected Wi-Fi network (the Bluetooth proxy never returns data then).
// 3. bluetooth: otherwise the tailnet URL through the phone's system companion proxy.
// The phone route falls back to the next one when it fails, except for a talk that already reached the phone.

private class NoBluetoothLink : Exception("no Bluetooth network within 10s; is the phone connected?")

// The relay failed before the request reached the server (no channel, or the phone reached no server URL).
private class NotDelivered(cause: Throwable) : IOException("phone relay: $cause", cause)

// closeRelay() ended the request: no fallback, nobody is waiting for it.
private class RelayCancelled : IOException("phone relay cancelled")

internal class HttpError(val code: Int, body: String, val text: String = "") : IOException("HTTP $code $body")

// route label, where it went (URL, or the phone), the result; fellBack: why the phone route was skipped, if it was.
internal class Outcome(val route: String, val where: String, val result: Result<Response>, val fellBack: String? = null)

// Sends req over the first route that works. Blocking: call off the main thread.
internal fun exchange(context: Context, req: Request): Outcome {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    // Any connected Wi-Fi, not only the default: with the phone near, Wear keeps the Bluetooth proxy as the
    // default network while Wi-Fi is also up, and the tailnet route through the phone may be down.
    @Suppress("DEPRECATION")
    val wifi = cm.allNetworks.firstOrNull {
        cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
    // Sent as a bearer when the phone set one (the server doesn't check it yet: TODO step 5).
    val token = watchToken(context)
    val r = if (token.isEmpty()) req else Request(req.method, req.path, req.headers + ("authorization" to "Bearer $token"), req.body)
    // One relayed request at a time: the phone serves them in turn, so a second one (a message tapped during a
    // talk) would wait behind the first. It takes the direct route instead.
    val phone = if (inFlight.get() != null) null else try {
        nearbyPhone(context)
    } catch (e: Exception) {
        Log.w(TAG, "relay: no capability info: $e")
        null
    }
    var skipped: String? = null
    for (route in routes(phone != null, wifi != null)) when (route) {
        Route.PHONE -> {
            val where = "via ${phone!!.displayName} (phone)"
            val result = runCatching { relay(context, phone.id, r) }
            val failure = result.exceptionOrNull()
            if (failure == null ||
                !mayFallBack(r.method, r.path, delivered = failure !is NotDelivered, cancelled = failure is RelayCancelled))
                return Outcome(route.label, where, result)
            skipped = "phone: ${errorStatus(failure)}: ${failure.message}"
            Log.w(TAG, "relay: ${r.method} ${r.path} falls back: $failure")
        }
        Route.WIFI -> {
            val url = homeUrl(context) + r.path
            return Outcome(route.label, url, runCatching { http(wifi!!, url, r) }, skipped)
        }
        Route.BLUETOOTH -> {
            val url = serverUrl(context) + r.path
            return Outcome(route.label, url, runCatching { viaBluetooth(cm) { http(it, url, r) } }, skipped)
        }
    }
    error("routes() always ends with a direct route")
}

// A nearby node running the phone app (it declares RELAY_CAPABILITY), or null.
private fun nearbyPhone(context: Context): Node? =
    Tasks.await(Wearable.getCapabilityClient(context).getCapability(RELAY_CAPABILITY, CapabilityClient.FILTER_REACHABLE),
        5, TimeUnit.SECONDS).nodes.firstOrNull { it.isNearby }

// The relay request in flight, from before its channel opens, so a cancel (closeRelay) can end it at once.
private val inFlight = AtomicReference<RelayCall?>(null)

// Cancels the relay request in flight, if any: an open channel is closed (its read fails), one still opening is
// closed when it opens, and the request does not fall back to a direct route. The next request may use the phone.
internal fun closeRelay() {
    inFlight.getAndSet(null)?.cancel()
}

private val watchdog = Executors.newSingleThreadScheduledExecutor { Thread(it, "relay-watchdog").apply { isDaemon = true } }

// One request and its reply over a channel to the phone app (watchman.relay has the frames).
private fun relay(context: Context, node: String, req: Request): Response {
    val cc = Wearable.getChannelClient(context)
    val call = RelayCall()
    inFlight.set(call)
    val channel = try {
        Tasks.await(cc.openChannel(node, RELAY_PATH), 10, TimeUnit.SECONDS)
    } catch (e: Exception) {
        inFlight.compareAndSet(call, null)
        throw if (call.cancelled) RelayCancelled() else NotDelivered(e)
    }
    var timer: ScheduledFuture<*>? = null
    try {
        if (!call.attach { cc.close(channel) }) throw RelayCancelled()
        try {
            writeRequest(Tasks.await(cc.getOutputStream(channel), 10, TimeUnit.SECONDS), req.withAccept())
        } catch (e: Exception) {
            throw if (call.cancelled) RelayCancelled() else NotDelivered(e)
        }
        // Channel reads have no timeout of their own: closing the channel ends a read that waits too long.
        // Started once the request is written, so a slow clip upload doesn't eat into the server's time.
        val waitMs = relayWaitMs(req.path)
        val timedOut = AtomicBoolean(false)
        timer = watchdog.schedule({ timedOut.set(true); cc.close(channel) }, waitMs, TimeUnit.MILLISECONDS)
        val resp = try {
            readResponse(Tasks.await(cc.getInputStream(channel), 10, TimeUnit.SECONDS))
        } catch (e: Exception) {
            if (call.cancelled) throw RelayCancelled()
            if (timedOut.get() || e is TimeoutException) throw SocketTimeoutException("no reply from the phone in ${waitMs / 1000} s")
            throw e
        }
        if (resp.code == UNREACHABLE) throw NotDelivered(IOException(String(resp.body)))
        return resp
    } finally {
        timer?.cancel(false)
        inFlight.compareAndSet(call, null)
        cc.close(channel)
    }
}

// Over the relay, audio comes back as Ogg Opus (~10x smaller than WAV); the server sends WAV if it can't encode.
private fun Request.withAccept() = if (path == "/talk" || path.startsWith("/message/"))
    Request(method, path, headers + ("accept" to OGG_FIRST), body) else this

private fun http(network: Network, url: String, req: Request): Response {
    val conn = network.openConnection(URL(url)) as HttpURLConnection
    conn.connectTimeout = 10_000
    conn.readTimeout = readTimeoutMs(req.path)
    try {
        conn.requestMethod = req.method
        req.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (req.method == "POST") {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(req.body.size)
            conn.outputStream.use { it.write(req.body) }
        }
        val code = conn.responseCode
        val body = (if (code < 400) conn.inputStream else conn.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        return Response(code, conn.headerFields.filterKeys { it != null }.mapValues { it.value.joinToString(", ") }, body)
    } finally {
        conn.disconnect()
    }
}

// The response if 2xx, else HttpError; the server's reason is one short line, so cap anything else (a proxy's HTML page).
internal fun Response.orThrow(): Response {
    if (code !in 200..299) throw HttpError(code, String(body).trim().take(300), text("X-Text"))
    return this
}

// The server percent-encodes texts in headers (ASCII only).
internal fun Response.text(name: String): String = URLDecoder.decode(header(name).orEmpty(), "UTF-8")

internal fun errorStatus(e: Throwable) = when (e) {
    is NoBluetoothLink, is TimeoutException -> "no Bluetooth link"
    is SocketTimeoutException -> "timeout"
    is HttpError -> "${e.code}"
    else -> e.javaClass.simpleName
}

// The failure in plain words with its remedy, for the talk screen; the raw detail goes to the Connection page.
internal fun problemFor(e: Throwable, path: String): TalkUi.Problem = when {
    e is SocketTimeoutException -> TalkUi.Problem("The server took too long", "Try again in a moment.")
    e is HttpError && (e.code == 401 || e.code == 403) ->
        TalkUi.Problem("The server turned the watch away", "Send the settings again from the phone app.")
    e is HttpError && e.code == 404 && path.startsWith("/message/") ->
        TalkUi.Problem("That message is gone", "The server keeps messages only until it restarts.", canRetry = false)
    e is HttpError && e.code == 404 -> TalkUi.Problem("The server address looks wrong", "Check the addresses in the phone app.")
    e is HttpError && e.code == 413 -> TalkUi.Problem("That was too long", "Keep it under 30 seconds.", canRetry = false)
    e is HttpError && e.code >= 500 -> TalkUi.Problem("The server had a problem", "Try again. If it keeps failing, check the server.")
    e is HttpError -> TalkUi.Problem("Something went wrong", "Try again. Details are on the Connection page.")
    e is NoBluetoothLink || e is TimeoutException || e is IOException ->
        TalkUi.Problem("Can't reach the server", "Check the phone is nearby, or connect the watch to Wi-Fi.")
    else -> TalkUi.Problem("Something went wrong", "Try again. Details are on the Connection page.")
}

internal fun errorDetail(where: String, e: Throwable) = "$where\n$e" + (e.cause?.let { "\ncause: $it" } ?: "")

// ok, status, detail
internal fun pingServer(context: Context): Triple<Boolean, String, String> {
    val out = exchange(context, Request("GET", "/ping", emptyMap(), ByteArray(0)))
    val note = out.fellBack?.let { "\n$it" }.orEmpty()
    return out.result.fold(
        { Triple(it.code in 200..299, "${it.code} ${String(it.body).trim()} · ${out.route}", out.where + note) },
        { Triple(false, "${errorStatus(it)} · ${out.route}", errorDetail(out.where, it) + note) },
    )
}

// Sends the push token to the server. Blocking: call off the main thread.
// Retries with backoff (2, 4, 8 s): at app start the link to the server is often not up yet.
fun registerDevice(context: Context, token: String) {
    val body = JSONObject().put("token", token).toString().toByteArray()
    for (attempt in 1..4) {
        val out = exchange(context, Request("POST", "/device", mapOf("Content-Type" to "application/json"), body))
        val r = out.result.mapCatching { it.orThrow() }
        r.onSuccess { Log.i(TAG, "device registered · ${out.route}"); return }
        r.onFailure { Log.w(TAG, "device: attempt $attempt failed: ${errorStatus(it)} · ${out.route}\n${errorDetail(out.where, it)}") }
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
