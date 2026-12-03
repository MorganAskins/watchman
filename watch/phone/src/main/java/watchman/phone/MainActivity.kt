package watchman.phone

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import watchman.relay.Palette
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

// From the build (watch/build.gradle.kts), as for the watch.
private val DEFAULT_TAILNET = BuildConfig.SERVER_URL
private val DEFAULT_HOME = BuildConfig.HOME_URL
// The watch reads this Data Layer item (watch app, Settings.kt).
private const val WATCH_SETTINGS_PATH = "/watch-settings"
private const val REFRESH_MS = 15_000L // Home refreshes this often while it is on screen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ink = Palette.Ink.toInt()
        enableEdgeToEdge(SystemBarStyle.dark(ink), SystemBarStyle.dark(ink))
        val prefs = connectionPrefs(this)
        // Debug builds only: `adb shell am start ... --es screen setup|home|assistant|connection` opens that screen.
        val start = if (BuildConfig.DEBUG) Dest.entries.firstOrNull { it.name.equals(intent.getStringExtra("screen"), true) } else null
        setContent { PhoneTheme { App(prefs, start) } }
    }
}

// A fresh install: never set up, and no token from an older version's Save and test.
internal fun firstRun(prefs: SharedPreferences) = !prefs.contains("setup_done") && !prefs.contains("token")

@Composable
private fun App(prefs: SharedPreferences, start: Dest?) {
    var dest by rememberSaveable { mutableStateOf(start ?: if (firstRun(prefs)) Dest.Setup else Dest.Home) }
    val snackbar = remember { SnackbarHostState() }
    val fix = { dest = Dest.Connection }
    PhoneScaffold(dest, { dest = it }, snackbar) { pad ->
        Box(Modifier.padding(pad).consumeWindowInsets(pad)) {
            when (dest) {
                Dest.Setup -> SetupRoute(prefs) { dest = Dest.Home }
                Dest.Home -> HomeRoute(prefs, fix)
                Dest.Assistant -> AssistantRoute(prefs, snackbar, fix)
                Dest.Connection -> ConnectionRoute(prefs)
            }
        }
    }
}

// --- Routes: state and calls; the screens (Screens.kt) only draw ---

@Composable
private fun HomeRoute(prefs: SharedPreferences, onFix: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var home by remember { mutableStateOf<Home?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // Every refresh, the loop's and a pull's, runs in this one job, so an older load can't overwrite a newer one.
    val loop = remember { arrayOfNulls<Job>(1) }
    fun restart(pull: Boolean) {
        loop[0]?.cancel()
        loop[0] = scope.launch {
            refreshing = pull
            while (true) {
                home = withContext(Dispatchers.IO) { loadHome(context, prefs) }
                refreshing = false
                delay(REFRESH_MS)
            }
        }
    }
    // While visible: now, then every REFRESH_MS; stops when the app goes to the background.
    LifecycleResumeEffect(Unit) {
        restart(false)
        onPauseOrDispose { loop[0]?.cancel() }
    }
    HomeScreen(home, refreshing, onRefresh = { restart(true) }, onFix = onFix)
}

@Composable
private fun AssistantRoute(prefs: SharedPreferences, snackbar: SnackbarHostState, onFix: () -> Unit) {
    var config by remember { mutableStateOf<AssistantConfig?>(null) }
    var problem by remember { mutableStateOf<Line?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        val (c, p) = withContext(Dispatchers.IO) { loadConfig(prefs) }
        config = c
        problem = p
    }
    AssistantScreen(config, problem, saving, onFix = onFix, onSave = { c ->
        scope.launch {
            saving = true
            problem = withContext(Dispatchers.IO) { saveConfig(prefs, c) }
            saving = false
            if (problem == null) snackbar.showSnackbar("Saved. Applies from the next question.")
        }
    })
}

@Composable
private fun ConnectionRoute(prefs: SharedPreferences) {
    val context = LocalContext.current.applicationContext
    var phoneResult by remember { mutableStateOf<Line?>(null) }
    var watchResult by remember { mutableStateOf<Line?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val phone = remember { phoneFields(prefs) }
    val watch = remember { Fields(prefs.str("watch_tailnet", phone.tailnet), prefs.str("watch_home", phone.home), prefs.str("watch_token", "")) }
    // No key of its own: the watch's URLs are "same as phone" when never set or equal to the phone's.
    val same = remember { !prefs.contains("watch_tailnet") || (watch.tailnet == phone.tailnet && watch.home == phone.home) }
    ConnectionScreen(phone, watch, same, phoneResult, watchResult, testing,
        onSaveAndTest = { f ->
            val refused = saveConnection(prefs, f)
            if (refused != null) phoneResult = refused
            else scope.launch {
                testing = true
                phoneResult = withContext(Dispatchers.IO) { testConnection(prefs) }
                testing = false
            }
        },
        onSendToWatch = { f, sameAsPhone -> scope.launch { watchResult = sendToWatch(context, prefs, f, sameAsPhone) } },
    )
}

@Composable
private fun SetupRoute(prefs: SharedPreferences, onDone: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var step by rememberSaveable { mutableIntStateOf(1) }
    var result by remember { mutableStateOf<Line?>(null) }
    var testing by remember { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val fields = remember { phoneFields(prefs) }
    LaunchedEffect(step, tries) {
        if (step != 2) return@LaunchedEffect
        testing = true
        result = withContext(Dispatchers.IO) { testConnection(prefs, setup = true) }
        testing = false
    }
    fun finish() {
        prefs.edit().putBoolean("setup_done", true).apply()
        onDone()
    }
    SetupScreen(step, fields, result, testing,
        onNext = { f ->
            if (step == 1) {
                result = saveConnection(prefs, f)
                if (result == null) step = 2
            } else { result = null; step = 3 }
        },
        onBack = { result = null; step-- },
        onRetry = { tries++ },
        onSend = { scope.launch { result = sendToWatch(context, prefs, Fields("", "", prefs.str("watch_token", "")), sameAsPhone = true) } },
        onSkip = ::finish,
        onDone = ::finish,
    )
}

// --- Loaders: blocking unless suspend; every failure is a Line or Health in plain words with its remedy ---

private fun phoneFields(prefs: SharedPreferences) =
    Fields(prefs.str("tailnet", DEFAULT_TAILNET), prefs.str("home", DEFAULT_HOME), prefs.str("token", ""))

private fun routeWords(route: String) = if (route == "tailnet") "Tailscale" else "home network"

// 12 s, 3 min, 2 h.
internal fun ago(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return when { s < 60 -> "$s s"; s < 3600 -> "${s / 60} min"; else -> "${s / 3600} h" }
}

private val UNREACHABLE = Line(Level.Bad, "Problem: can't reach the server at either address.",
    "Check Tailscale is on, or that you're on your home network.")
private val BAD_URL = Line(Level.Bad, "Problem: addresses must start with http:// or https://.")

// A server answer that isn't 2xx.
private fun describe(r: Reply): Line = when (r.code) {
    401 -> Line(Level.Bad, "Problem: the server refused the access token.", "Check it matches the admin token set on the server.")
    404 -> Line(Level.Bad, "Problem: that address isn't a Watchman server (404).", "Check the address and port.")
    else -> Line(Level.Bad, "Problem: the server answered ${r.code}: ${r.body.take(300)}.", "Check the server's log.")
}

// Checks and saves the phone's connection; a Line if refused (then nothing is saved or sent).
private fun saveConnection(prefs: SharedPreferences, f: Fields): Line? {
    val (t, h) = cleanUrl(f.tailnet) to cleanUrl(f.home)
    if (t == null || h == null) return BAD_URL
    if (t.isEmpty() && h.isEmpty()) return Line(Level.Bad, "Problem: enter at least one server address.")
    prefs.edit().putString("tailnet", t).putString("home", h).putString("token", f.token.trim()).apply()
    return null
}

private fun testConnection(prefs: SharedPreferences, setup: Boolean = false): Line = try {
    val r = call(prefs, "GET", "/status")
    if (!r.ok) describe(r)
    else {
        val version = runCatching { JSONObject(r.body).getString("version") }.getOrNull()
        Line(Level.Ok, "Saved. Connected to ${r.url.removeSuffix("/status")} in ${r.ms} ms via ${routeWords(r.route)}." +
            if (setup && version != null) " Server version $version." else "")
    }
} catch (e: IOException) {
    UNREACHABLE
}

private fun loadHome(context: Context, prefs: SharedPreferences, now: Long = System.currentTimeMillis()): Home {
    var lastTalk: LastTalk? = null
    val server = try {
        val r = call(prefs, "GET", "/status")
        if (r.code == 401) Health(Level.Bad, "Server", "Problem: the server refused the access token.",
            "Enter the server's admin token on the Connection page.")
        else if (!r.ok) describe(r).let { Health(it.level, "Server", it.text, it.remedy) }
        else try {
            val v = JSONObject(r.body)
            // timing: "convert;dur=60, stt;dur=1003, …"
            lastTalk = v.optJSONObject("last_talk")?.let { t ->
                LastTalk(t.getLong("ago_s"), t.getString("timing").split(", ").mapNotNull { stage ->
                    stage.split(";dur=").takeIf { it.size == 2 }?.let { (name, ms) -> name to (ms.toDoubleOrNull()?.toLong() ?: 0L) }
                })
            }
            val up = v.getLong("uptime_s")
            Health(Level.Ok, "Server", "Connected · version ${v.getString("version")} · up ${up / 3600} h ${up / 60 % 60} min · " +
                "${r.ms} ms via ${routeWords(r.route)}")
        } catch (e: JSONException) {
            Health(Level.Bad, "Server", "Problem: the server sent something unexpected.", "Check the server is up to date.")
        }
    } catch (e: IOException) {
        Health(Level.Bad, "Server", "Problem: can't reach the server.", "Check Tailscale is on, or that you're on your home network.")
    }
    val watch = try {
        val nodes = Tasks.await(Wearable.getNodeClient(context).connectedNodes, 2, TimeUnit.SECONDS)
        val sent = prefs.getLong("watch_sent_at", 0L)
        if (nodes.isEmpty()) Health(Level.Warn, "Watch", "No watch connected.", "Open the Galaxy Wearable app and check the watch is paired.")
        else Health(Level.Ok, "Watch", "${nodes.joinToString { it.displayName }} connected · " +
            if (sent == 0L) "settings not sent yet" else "settings sent ${ago(now - sent)} ago")
    } catch (e: Exception) {
        Health(Level.Warn, "Watch", "Can't check the watch right now.")
    }
    // RelayService's summary: "GET /ping · 200 · 85 ms · tailnet", or "error · …" when it failed.
    val relay = lastRelay(context)?.let { (at, s) ->
        val failed = s.startsWith("error") || s.contains("unreachable")
        val words = s.replace(" · tailnet", " via Tailscale").replace(" · home", " via home network")
        Health(if (failed) Level.Bad else Level.Ok, "Relay",
            (if (failed) "Problem: the last request from the watch failed: " else "Last request from the watch: ") +
                "$words · ${ago(now - at)} ago")
    } ?: Health(Level.Warn, "Relay", "No requests from the watch yet.")
    return Home(server, watch, relay, lastTalk, fix = server.level == Level.Bad)
}

// The assistant's settings, or why they couldn't be loaded.
private fun loadConfig(prefs: SharedPreferences): Pair<AssistantConfig?, Line?> = try {
    val r = call(prefs, "GET", "/config")
    if (!r.ok) null to describe(r)
    else try {
        val v = JSONObject(r.body)
        AssistantConfig(v.getString("model"), v.getInt("memory_turns"), v.getString("voice"), v.getBoolean("linear")) to null
    } catch (e: JSONException) {
        null to Line(Level.Bad, "Problem: the server sent settings this app doesn't understand.", "Check the server is up to date.")
    }
} catch (e: IOException) {
    null to UNREACHABLE
}

// null when saved.
private fun saveConfig(prefs: SharedPreferences, c: AssistantConfig): Line? = try {
    val body = JSONObject().put("model", c.model).put("memory_turns", c.turns).put("voice", c.voice).put("linear", c.linear)
    call(prefs, "PUT", "/config", body.toString()).let { if (it.ok) null else describe(it) }
} catch (e: IOException) {
    UNREACHABLE
}

// Saves the watch's URLs and token and sends them over the Wearable Data Layer; the watch reads them when it next opens.
// The phone's admin token is never sent.
private suspend fun sendToWatch(context: Context, prefs: SharedPreferences, f: Fields, sameAsPhone: Boolean): Line {
    val t = if (sameAsPhone) prefs.str("tailnet", DEFAULT_TAILNET) else cleanUrl(f.tailnet) ?: return BAD_URL
    val h = if (sameAsPhone) prefs.str("home", DEFAULT_HOME) else cleanUrl(f.home) ?: return BAD_URL
    val token = f.token.trim()
    prefs.edit().putString("watch_tailnet", t).putString("watch_home", h).putString("watch_token", token).apply()
    return withContext(Dispatchers.IO) {
        try {
            val req = PutDataMapRequest.create(WATCH_SETTINGS_PATH).apply {
                dataMap.putString("server_url", t)
                dataMap.putString("home_url", h)
                dataMap.putString("token", token)
                dataMap.putLong("sent_at", System.currentTimeMillis()) // a re-send is a change, so it syncs
            }.asPutDataRequest().setUrgent()
            Tasks.await(Wearable.getDataClient(context).putDataItem(req), 10, TimeUnit.SECONDS)
            val watches = Tasks.await(Wearable.getNodeClient(context).connectedNodes, 10, TimeUnit.SECONDS)
            if (watches.isEmpty()) Line(Level.Warn, "Saved. No watch connected; it gets the settings when it connects.")
            else {
                prefs.edit().putLong("watch_sent_at", System.currentTimeMillis()).apply()
                Line(Level.Ok, "Sent to ${watches.joinToString { it.displayName }}.")
            }
        } catch (e: Exception) {
            Line(Level.Bad, "Problem: couldn't send to the watch.", "Check the Galaxy Wearable app is installed and up to date.")
        }
    }
}

// --- HTTP to the watchman server ---

// route: "tailnet" or "home".
private class Reply(val code: Int, val body: String, val ms: Long, val url: String, val route: String) {
    val ok get() = code in 200..299
}

// Route name to base URL: the tailnet URL first (the phone runs Tailscale), then the home-LAN URL. Also the relay's.
internal fun bases(prefs: SharedPreferences) =
    listOf("tailnet" to prefs.str("tailnet", DEFAULT_TAILNET), "home" to prefs.str("home", DEFAULT_HOME)).filter { it.second.isNotEmpty() }

// Each base in turn while one fails. Blocking.
private fun call(prefs: SharedPreferences, method: String, path: String, body: String? = null): Reply {
    var failure: IOException = IOException("set a server URL first")
    for ((route, base) in bases(prefs)) {
        try {
            return request(base + path, route, method, prefs.str("token", ""), body)
        } catch (e: Exception) { // a malformed address (port out of range) throws IllegalArgumentException, not IOException
            failure = e as? IOException ?: IOException(e)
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
internal fun cleanUrl(s: String): String? = s.trim().trimEnd('/').let {
    if (it.isEmpty() || it.startsWith("http://") || it.startsWith("https://")) it else null
}

