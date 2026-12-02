package watchman.phone

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetSocketAddress

private const val TOKEN = "s3cret"

// The phone app's screens against a fake watchman server (JDK HttpServer on localhost), on the JVM under Robolectric.
@RunWith(RobolectricTestRunner::class)
class PhoneUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private class Seen(val method: String, val path: String, val auth: String?, val type: String?, val body: String)
    private val seen = mutableListOf<Seen>()
    private val replies = mutableMapOf(
        "GET /ping" to "pong",
        "GET /status" to """{"version":"0.3.1","uptime_s":3725,"last_talk":{"ago_s":12,"timing":"convert;dur=60, stt;dur=1003"}}""",
        "GET /config" to """{"model":"haiku","memory_turns":6,"voice":"en_US-lessac-medium","linear":true}""",
        "PUT /config" to "",
    )
    // Answers like the server: 401 without the admin token, 404 for anything it doesn't know.
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val key = "${ex.requestMethod} ${ex.requestURI.path}"
            val auth = ex.requestHeaders.getFirst("Authorization")
            synchronized(seen) {
                seen += Seen(ex.requestMethod, ex.requestURI.path, auth, ex.requestHeaders.getFirst("Content-Type"),
                    ex.requestBody.readBytes().decodeToString())
            }
            val body = replies[key]
            val (code, text) = when {
                body == null -> 404 to "not found"
                auth != "Bearer $TOKEN" -> 401 to "unauthorized"
                else -> 200 to body
            }
            val bytes = text.toByteArray()
            ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    private var scenario: ActivityScenario<MainActivity>? = null

    @After fun tearDown() {
        scenario?.close()
        server.stop(0)
    }

    // Saved connection settings, then the app opened on them. home "" so nothing waits on the build's placeholder.
    private fun open(tailnet: String = base, home: String = "", token: String = TOKEN) {
        connectionPrefs(ApplicationProvider.getApplicationContext()).edit()
            .putString("tailnet", tailnet).putString("home", home).putString("token", token).commit()
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))
    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun tab(title: String) = compose.onNodeWithText(title).performClick()

    // Waits for the IO call to come back with a line containing text.
    private fun shows(text: String): SemanticsNodeInteraction {
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNode(hasText(text, substring = true))
    }

    @Test fun saveAndTestConnects() {
        open()
        click("Save and test")
        shows("saved · connected to $base in")
        shows("· tailnet")
        assertEquals("Bearer $TOKEN", seen.single { it.path == "/status" }.auth)
    }

    @Test fun saveAndTestNamesAWrongToken() {
        open(token = "wrong")
        click("Save and test")
        shows("saved · error · 401 wrong or missing token · tailnet")
    }

    @Test fun saveAndTestRefusesANonHttpUrl() {
        open()
        field("Tailnet URL").performTextReplacement("ftp://grizzly")
        click("Save and test")
        shows("error · URLs must start with http:// or https://")
        assertEquals(0, seen.size)
    }

    @Test fun saveAndTestFallsBackToTheHomeUrl() {
        // Port 1 on localhost refuses at once: the tailnet route fails to connect, the home route answers.
        open(tailnet = "http://127.0.0.1:1", home = base)
        click("Save and test")
        shows("saved · connected to $base in")
        shows("· home")
    }

    @Test fun statusShowsPingVersionUptimeAndStageTimes() {
        open()
        tab("Status")
        shows("pong · ")
        shows("version 0.3.1\nup 1 h 2 min\nlast talk 12 s ago:\n  convert 60 ms\n  stt 1003 ms")
        shows("none yet") // no relayed request
    }

    @Test fun settingsSavesTheChosenModel() {
        open()
        tab("Settings")
        shows("Model (Claude Code CLI)")
        click("sonnet")
        click("Save")
        shows("saved · applies from the next question")
        val put = synchronized(seen) { seen.single { it.method == "PUT" } }
        assertEquals("/config", put.path)
        assertEquals("Bearer $TOKEN", put.auth)
        assertEquals("application/json", put.type)
        val sent = JSONObject(put.body)
        assertEquals("sonnet", sent.getString("model"))
        assertEquals(6, sent.getInt("memory_turns"))
        assertEquals("en_US-lessac-medium", sent.getString("voice"))
        assertEquals(true, sent.getBoolean("linear"))
    }

    @Test fun settingsShowsALoadError() {
        open(token = "wrong")
        tab("Settings")
        shows("error · 401 wrong or missing token")
    }

    @Test fun watchTabRefusesANonHttpUrl() {
        open()
        tab("Watch")
        field("Home-LAN URL (fallback on Wi-Fi)").performTextReplacement("grizzly:8080")
        click("Send to watch")
        shows("error · URLs must start with http:// or https://")
    }
}
