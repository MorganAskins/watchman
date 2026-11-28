package watchman.ping

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { PingScreen() } }
    }
}

@androidx.compose.runtime.Composable
fun PingScreen() {
    val context = LocalContext.current.applicationContext
    var result by remember { mutableStateOf("" to BuildConfig.SERVER_URL) } // status to detail
    val scope = rememberCoroutineScope()
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Button(enabled = result.first != "…", onClick = {
            result = "…" to ""
            scope.launch { result = withContext(Dispatchers.IO) { ping(context) } }
        }) { Text("Ping") }
        Text(result.first, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
        // Round screen: keep long text ~12% in from each edge.
        Text(result.second, Modifier.fillMaxWidth(0.76f), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall)
    }
}

private val PING_URL = BuildConfig.SERVER_URL + "/ping"

private class NoBluetoothLink : Exception("no Bluetooth network within 10s; is the phone connected?")

// Force the phone's Bluetooth proxy: the Wi-Fi default route can't reach the tailnet host.
fun ping(context: Context): Pair<String, String> = try {
    val cm = context.getSystemService(ConnectivityManager::class.java)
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
        val network = found.get(15, TimeUnit.SECONDS) ?: throw NoBluetoothLink()
        val conn = network.openConnection(URL(PING_URL)) as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        try {
            val stream = if (conn.responseCode < 400) conn.inputStream else conn.errorStream
            "${conn.responseCode} ${stream?.bufferedReader()?.readText().orEmpty().trim()}" to PING_URL
        } finally {
            conn.disconnect()
        }
    } finally {
        cm.unregisterNetworkCallback(callback) // safe after a timeout, per docs
    }
} catch (e: Exception) {
    when (e) {
        is NoBluetoothLink, is TimeoutException -> "no Bluetooth link"
        is SocketTimeoutException -> "timeout"
        else -> e.javaClass.simpleName
    } to "$PING_URL\n$e" + (e.cause?.let { "\ncause: $it" } ?: "")
}
