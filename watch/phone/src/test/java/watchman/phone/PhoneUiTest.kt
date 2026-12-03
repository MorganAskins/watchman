package watchman.phone

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
import org.junit.Assert.assertTrue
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

    private val prefs get() = connectionPrefs(ApplicationProvider.getApplicationContext())

    // Saved connection settings (so no first-run setup), then the app opened on Home.
    // home "" so nothing waits on the build's placeholder.
    private fun open(tailnet: String = base, home: String = "", token: String = TOKEN) {
        prefs.edit().putString("tailnet", tailnet).putString("home", home).putString("token", token).commit()
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    // A fresh install: nothing saved.
    private fun openFresh() {
        prefs.edit().clear().commit()
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))
    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun tab(title: String) = compose.onNode(isSelectable() and hasText(title)).performClick()

    // Waits for the IO call to come back with a line containing text. 10 s: Home also waits up to 2 s on the watch check.
    private fun shows(text: String): SemanticsNodeInteraction {
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNode(hasText(text, substring = true))
    }

    @Test fun saveAndTestConnects() {
        open()
        tab("Connection")
        click("Save and test")
        shows("Connected to $base in")
        shows("via Tailscale")
        assertTrue(synchronized(seen) { seen.filter { it.path == "/status" }.all { it.auth == "Bearer $TOKEN" } })
    }

    @Test fun saveAndTestNamesAWrongToken() {
        open(token = "wrong")
        tab("Connection")
        click("Save and test")
        shows("Problem: the server refused the access token")
    }

    @Test fun saveAndTestRefusesANonHttpUrl() {
        open()
        shows("Connected · version")
        tab("Connection")
        val n = synchronized(seen) { seen.size }
        field("Server address (Tailscale)").performTextReplacement("ftp://grizzly")
        shows("Must start with http:// or https://")
        click("Save and test")
        shows("Problem: addresses must start with http://")
        assertEquals(n, synchronized(seen) { seen.size })
    }

    @Test fun saveAndTestFallsBackToTheHomeUrl() {
        // Port 1 on localhost refuses at once: the tailnet route fails to connect, the home route answers.
        open(tailnet = "http://127.0.0.1:1", home = base)
        tab("Connection")
        click("Save and test")
        shows("Connected to $base in")
        shows("via home network")
    }

    @Test fun aMalformedAddressFallsBackInsteadOfCrashing() {
        // Port out of range: the JDK throws IllegalArgumentException, not IOException. Home's auto-refresh was the crash.
        open(tailnet = "http://127.0.0.1:99999", home = base)
        shows("Connected · version")
        tab("Connection")
        click("Save and test")
        shows("via home network")
    }

    @Test fun homeShowsServerHealthAndStageTimes() {
        open()
        shows("version 0.3.1")
        shows("up 1 h 2 min")
        shows("Last talk · 12 s ago")
        shows("Speech to text 1003 ms")
        shows("Convert audio 60 ms")
        shows("No requests from the watch yet")
    }

    @Test fun homeOffersAFixForAWrongToken() {
        open(token = "wrong")
        shows("Problem: the server refused the access token")
        click("Fix connection")
        shows("Save and test")
    }

    @Test fun assistantSavesTheChosenModel() {
        open()
        tab("Assistant")
        shows("Haiku is fastest")
        click("Sonnet")
        click("Save")
        shows("Saved. Applies from the next question.")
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

    @Test fun assistantNamesAWrongTokenAndOffersAFix() {
        open(token = "wrong")
        tab("Assistant")
        shows("Problem: the server refused the access token")
        click("Go to Connection")
        shows("Save and test")
    }

    @Test fun connectionRefusesANonHttpWatchUrl() {
        open()
        tab("Connection")
        click("Same addresses as this phone")
        field("Watch home network address").performTextReplacement("grizzly:8080")
        click("Send to watch")
        shows("Problem: addresses must start with http://")
    }

    @Test fun tokenCanBeRevealed() {
        open()
        tab("Connection")
        compose.onNodeWithContentDescription("Show token").performClick()
        compose.onNode(hasContentDescription("Hide token")).assertExists()
    }

    @Test fun firstRunShowsSetupAndCanBeSkipped() {
        openFresh()
        shows("Step 1 of 3")
        click("Skip")
        compose.onNode(isSelectable() and hasText("Home")).assertExists()
        assertTrue(prefs.getBoolean("setup_done", false))
    }

    @Test fun firstRunTestsTheConnection() {
        openFresh()
        field("Server address (Tailscale)").performTextReplacement(base)
        field("Home network address (optional)").performTextReplacement("")
        field("Access token").performTextReplacement(TOKEN)
        click("Next")
        shows("Step 2 of 3")
        shows("Connected to $base in")
        shows("Server version 0.3.1")
        click("Next")
        shows("Send settings to your watch")
        click("Done")
        compose.onNode(isSelectable() and hasText("Home")).assertExists()
        assertTrue(prefs.getBoolean("setup_done", false))
    }

    @Test fun firstRunNamesAWrongToken() {
        openFresh()
        field("Server address (Tailscale)").performTextReplacement(base)
        field("Home network address (optional)").performTextReplacement("")
        field("Access token").performTextReplacement("wrong")
        click("Next")
        shows("Problem: the server refused the access token")
        shows("Try again")
    }
}
