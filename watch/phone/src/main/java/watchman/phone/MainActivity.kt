package watchman.phone

import android.content.SharedPreferences
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

// From the build (watch/build.gradle.kts), as for the watch.
private val DEFAULT_TAILNET = BuildConfig.SERVER_URL
private val DEFAULT_HOME = BuildConfig.HOME_URL
// The watch reads this Data Layer item (watch app, Settings.kt).
private const val WATCH_SETTINGS_PATH = "/watch-settings"
private val MODELS = listOf("haiku", "sonnet", "opus")

// The owner's palette: the only colours in the app, aside from blends of them (as in the watch app).
private object Palette {
    val Ink = Color(0xFF160B0C)
    val Orange = Color(0xFFC86236)
    val Plum = Color(0xFF864474)
    val Yellow = Color(0xFFF7D543)
    val Gold = Color(0xFFD2C16D)
}

private fun plumOnInk(alpha: Float) = Palette.Plum.copy(alpha = alpha).compositeOver(Palette.Ink)

// As in the watch app: plain plum is 2.84:1 on ink, lifted with gold to 4:1 so outlines and tracks clear 3:1.
private val PlumLight = Palette.Gold.copy(alpha = 0.25f).compositeOver(Palette.Plum)

// Every slot set, so no Material baseline colour leaks in. Ink background, yellow actions and text,
// gold secondary text and outlines, plum containers, orange errors (always also marked in words).
private val PhoneColors = darkColorScheme(
    primary = Palette.Yellow, onPrimary = Palette.Ink,
    primaryContainer = Palette.Plum, onPrimaryContainer = Palette.Yellow, inversePrimary = Palette.Plum,
    secondary = Palette.Gold, onSecondary = Palette.Ink,
    secondaryContainer = Palette.Plum, onSecondaryContainer = Palette.Yellow,
    tertiary = Palette.Orange, onTertiary = Palette.Ink,
    tertiaryContainer = Palette.Plum, onTertiaryContainer = Palette.Yellow,
    background = Palette.Ink, onBackground = Palette.Yellow,
    surface = Palette.Ink, onSurface = Palette.Yellow,
    surfaceVariant = plumOnInk(0.35f), onSurfaceVariant = Palette.Gold, surfaceTint = Palette.Plum,
    inverseSurface = Palette.Yellow, inverseOnSurface = Palette.Ink,
    error = Palette.Orange, onError = Palette.Ink, errorContainer = plumOnInk(0.35f), onErrorContainer = Palette.Yellow,
    outline = Palette.Gold, outlineVariant = PlumLight, scrim = Palette.Ink,
    surfaceBright = plumOnInk(0.45f), surfaceDim = Palette.Ink,
    surfaceContainerLowest = Palette.Ink, surfaceContainerLow = plumOnInk(0.15f), surfaceContainer = plumOnInk(0.25f),
    surfaceContainerHigh = plumOnInk(0.35f), surfaceContainerHighest = plumOnInk(0.45f),
    primaryFixed = Palette.Yellow, primaryFixedDim = Palette.Gold, onPrimaryFixed = Palette.Ink, onPrimaryFixedVariant = Palette.Ink,
    secondaryFixed = Palette.Gold, secondaryFixedDim = Palette.Gold, onSecondaryFixed = Palette.Ink, onSecondaryFixedVariant = Palette.Ink,
    tertiaryFixed = Palette.Orange, tertiaryFixedDim = Palette.Orange, onTertiaryFixed = Palette.Ink, onTertiaryFixedVariant = Palette.Ink,
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = connectionPrefs(this)
        setContent { MaterialTheme(colorScheme = PhoneColors) { App(prefs) } }
    }
}

@Composable
private fun App(prefs: SharedPreferences) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            PrimaryTabRow(selectedTabIndex = tab, modifier = Modifier.statusBarsPadding()) {
                listOf("Server", "Status", "Settings", "Watch").forEachIndexed { i, title ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title) })
                }
            }
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (tab) {
                0 -> ConnectionScreen(prefs)
                1 -> StatusScreen(prefs)
                2 -> ConfigScreen(prefs)
                else -> WatchScreen(prefs)
            }
        }
    }
}

// --- HTTP to the watchman server ---

// route: "tailnet" or "home", shown after a status as the watch shows its routes.
private class Reply(val code: Int, val body: String, val ms: Long, val url: String, val route: String) {
    val ok get() = code in 200..299
    // Errors are marked in words as well as in orange.
    fun error() = "error · $code ${if (code == 401) "wrong or missing token" else body.take(300)} · $route"
}

// Runs block off the main thread; its message, or the failure marked as an error.
private suspend fun io(block: () -> String): String =
    withContext(Dispatchers.IO) { runCatching(block).getOrElse { "error · ${it.message ?: it.javaClass.simpleName}" } }

// Route name to base URL: the tailnet URL first (the phone runs Tailscale), then the home-LAN URL. Also the relay's.
internal fun bases(prefs: SharedPreferences) =
    listOf("tailnet" to prefs.str("tailnet", DEFAULT_TAILNET), "home" to prefs.str("home", DEFAULT_HOME)).filter { it.second.isNotEmpty() }

// Each base in turn while one fails. Blocking.
private fun call(prefs: SharedPreferences, method: String, path: String, body: String? = null): Reply {
    var failure: IOException = IOException("set a server URL first")
    for ((route, base) in bases(prefs)) {
        try {
            return request(base + path, route, method, prefs.str("token", ""), body)
        } catch (e: IOException) {
            failure = e
        }
    }
    throw failure
}

private fun request(url: String, route: String, method: String, token: String, body: String?): Reply {
    val start = SystemClock.elapsedRealtime()
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.connectTimeout = 5_000
    conn.readTimeout = 10_000
    try {
        conn.requestMethod = method
        if (token.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = conn.responseCode
        val text = (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        return Reply(code, text.trim(), SystemClock.elapsedRealtime() - start, url, route)
    } finally {
        conn.disconnect()
    }
}

private fun SharedPreferences.str(key: String, default: String) = getString(key, null) ?: default

// "" for blank; otherwise an http(s) URL without the trailing slash, or null when it isn't one.
private fun cleanUrl(s: String): String? = s.trim().trimEnd('/').let {
    if (it.isEmpty() || it.startsWith("http://") || it.startsWith("https://")) it else null
}

// --- Screens ---

@Composable
private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Result(text: String) {
    if (text.isNotEmpty())
        Text(text, color = if (text.startsWith("error") || text.contains(" error · ")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun Field(label: String, value: String, secret: Boolean = false, onChange: (String) -> Unit) = OutlinedTextField(
    value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
    visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
    keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri),
)

@Composable
private fun ConnectionScreen(prefs: SharedPreferences) {
    var tailnet by remember { mutableStateOf(prefs.str("tailnet", DEFAULT_TAILNET)) }
    var home by remember { mutableStateOf(prefs.str("home", DEFAULT_HOME)) }
    var token by remember { mutableStateOf(prefs.str("token", "")) }
    var result by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Heading("Server connection")
    Note("The phone tries the tailnet URL first, then the home-LAN URL. The token is the server's WATCHMAN_ADMIN_TOKEN.")
    Field("Tailnet URL", tailnet) { tailnet = it }
    Field("Home-LAN URL", home) { home = it }
    Field("Admin token", token, secret = true) { token = it }
    Button(onClick = {
        val (t, h) = cleanUrl(tailnet) to cleanUrl(home)
        if (t == null || h == null) { result = "error · URLs must start with http:// or https://"; return@Button }
        prefs.edit().putString("tailnet", t).putString("home", h).putString("token", token.trim()).apply()
        scope.launch {
            result = io {
                val r = call(prefs, "GET", "/status")
                if (r.ok) "saved · connected to ${r.url.removeSuffix("/status")} in ${r.ms} ms · ${r.route}" else "saved · ${r.error()}"
            }
        }
    }) { Text("Save and test") }
    Result(result)
}

@Composable
private fun StatusScreen(prefs: SharedPreferences) {
    var ping by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var refreshes by remember { mutableIntStateOf(0) }
    LaunchedEffect(refreshes) {
        ping = "…"
        ping = io { call(prefs, "GET", "/ping").let { if (it.ok) "${it.body} · ${it.ms} ms · ${it.route}\n${it.url}" else it.error() } }
        status = io {
            val r = call(prefs, "GET", "/status")
            if (!r.ok) return@io r.error()
            val v = JSONObject(r.body)
            val up = v.getLong("uptime_s")
            val last = v.optJSONObject("last_talk")?.let { t ->
                // "convert;dur=60, stt;dur=1003, …" → "convert 60 ms, stt 1003 ms, …"
                val stages = t.getString("timing").split(", ").joinToString("\n  ") { it.replace(";dur=", " ") + " ms" }
                "last talk ${t.getLong("ago_s")} s ago:\n  $stages"
            } ?: "no talk since the server started"
            "version ${v.getString("version")}\nup ${up / 3600} h ${up / 60 % 60} min\n$last"
        }
    }
    val context = LocalContext.current
    val relay = remember(refreshes) { lastRelay(context) }
    Heading("Server status")
    Note("Ping")
    Result(ping)
    Note("Status")
    Result(status)
    Note("Watch relay (last request the watch sent through this phone)")
    Result(relay?.let { (at, s) -> "$s\n${(System.currentTimeMillis() - at) / 1000} s ago" } ?: "none yet")
    Button(onClick = { refreshes++ }) { Text("Refresh") }
}

@Composable
private fun ConfigScreen(prefs: SharedPreferences) {
    var loaded by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf("haiku") }
    var turns by remember { mutableFloatStateOf(6f) }
    var voice by remember { mutableStateOf("") }
    var linear by remember { mutableStateOf(true) }
    var result by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun show(v: JSONObject) {
        model = v.getString("model"); turns = v.getInt("memory_turns").toFloat()
        voice = v.getString("voice"); linear = v.getBoolean("linear"); loaded = true
    }
    LaunchedEffect(Unit) {
        var body = ""
        result = io { call(prefs, "GET", "/config").let { if (it.ok) { body = it.body; "" } else it.error() } }
        if (body.isNotEmpty()) runCatching { show(JSONObject(body)) }.onFailure { result = "error · unexpected config: ${it.message}" }
    }
    Heading("Server settings")
    if (!loaded) { Result(result.ifEmpty { "loading…" }); return }
    Note("Model (Claude Code CLI)")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MODELS.forEach { m -> FilterChip(selected = model == m, onClick = { model = m }, label = { Text(m) }) }
    }
    Note("Conversation memory: ${turns.toInt()} answers")
    Slider(value = turns, onValueChange = { turns = it }, valueRange = 1f..20f, steps = 18,
        colors = SliderDefaults.colors(inactiveTrackColor = PlumLight, inactiveTickColor = Palette.Yellow))
    Field("Piper voice", voice) { voice = it }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Linear lookups", Modifier.weight(1f))
        Switch(checked = linear, onCheckedChange = { linear = it })
    }
    Button(onClick = {
        val body = JSONObject().put("model", model).put("memory_turns", turns.toInt()).put("voice", voice.trim()).put("linear", linear)
        scope.launch {
            result = io {
                val r = call(prefs, "PUT", "/config", body.toString())
                if (r.ok) "saved · applies from the next question" else r.error()
            }
        }
    }) { Text("Save") }
    Result(result)
}

@Composable
private fun WatchScreen(prefs: SharedPreferences) {
    val context = LocalContext.current
    var tailnet by remember { mutableStateOf(prefs.str("watch_tailnet", prefs.str("tailnet", DEFAULT_TAILNET))) }
    var home by remember { mutableStateOf(prefs.str("watch_home", prefs.str("home", DEFAULT_HOME))) }
    var token by remember { mutableStateOf(prefs.str("watch_token", "")) }
    var result by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Heading("Watch settings")
    Note("The watch sends its requests through this phone when it is nearby (route phone); these URLs are its fallback " +
        "when the phone can't be reached. Sent over the Wearable Data Layer; the watch uses them the next time Watchman " +
        "opens. Blank fields fall back to the watch build's defaults. An http host must be the build's serverUrl or homeUrl.")
    Field("Tailnet URL (fallback over Bluetooth)", tailnet) { tailnet = it }
    Field("Home-LAN URL (fallback on Wi-Fi)", home) { home = it }
    Field("Watch token (sent as bearer; not checked by the server yet)", token, secret = true) { token = it }
    Button(onClick = {
        val (t, h) = cleanUrl(tailnet) to cleanUrl(home)
        if (t == null || h == null) { result = "error · URLs must start with http:// or https://"; return@Button }
        prefs.edit().putString("watch_tailnet", t).putString("watch_home", h).putString("watch_token", token.trim()).apply()
        scope.launch {
            result = io {
                val req = PutDataMapRequest.create(WATCH_SETTINGS_PATH).apply {
                    dataMap.putString("server_url", t)
                    dataMap.putString("home_url", h)
                    dataMap.putString("token", token.trim())
                    dataMap.putLong("sent_at", System.currentTimeMillis()) // a re-send is a change, so it syncs
                }.asPutDataRequest().setUrgent()
                Tasks.await(Wearable.getDataClient(context).putDataItem(req))
                val watches = Tasks.await(Wearable.getNodeClient(context).connectedNodes)
                if (watches.isEmpty()) "saved · no watch connected; it syncs when the watch connects"
                else "sent to ${watches.joinToString { it.displayName }}"
            }
        }
    }) { Text("Send to watch") }
    Result(result)
}
