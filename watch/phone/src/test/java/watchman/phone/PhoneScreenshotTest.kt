package watchman.phone

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val PH = "http://10.0.2.2:8080" // placeholder address: nothing real in a golden

// Golden screenshots of every phone screen and state on a Pixel 9, from fixed placeholder data.
// Record: ./gradlew :phone:recordRoborazziDebug (with the placeholder -P URLs, see README); the gate verifies.
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = RobolectricDeviceQualifiers.Pixel9)
class PhoneScreenshotTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After fun tearDown() { scenario?.close() }

    // A bare host activity, registered here rather than through ui-test-manifest (whose compose-ui needs a newer compileSdk).
    private fun shot(name: String, dest: Dest, content: @Composable () -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        compose.mainClock.autoAdvance = false
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { PhoneTheme { PhoneScaffold(dest, {}, SnackbarHostState()) { pad -> Box(Modifier.padding(pad)) { content() } } } }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onRoot().captureRoboImage("src/test/screenshots/$name.png")
    }

    private val fields = Fields(PH, PH, "s3cret")
    private val connected = Line(Level.Ok, "Saved. Connected to $PH in 48 ms via Tailscale.")
    private val refused = Line(Level.Bad, "Problem: the server refused the access token.", "Check it matches the admin token set on the server.")
    private val unreachable = Line(Level.Bad, "Problem: can't reach the server at either address.",
        "Check Tailscale is on, or that you're on your home network.")
    private val home = Home(
        Health(Level.Ok, "Server", "Connected · version 0.3.1 · up 1 h 2 min · 48 ms via Tailscale"),
        Health(Level.Ok, "Watch", "Galaxy Watch6 connected · settings sent 3 min ago"),
        Health(Level.Ok, "Relay", "Last request from the watch: GET /ping · 200 · 85 ms via Tailscale · 2 min ago"),
        LastTalk(12, listOf("convert" to 60L, "stt" to 1003L, "llm" to 640L, "tts" to 410L)),
        fix = false,
    )
    private val homeError = Home(
        Health(Level.Bad, "Server", "Problem: the server refused the access token.", "Enter the server's admin token on the Connection page."),
        Health(Level.Warn, "Watch", "No watch connected.", "Open the Galaxy Wearable app and check the watch is paired."),
        Health(Level.Warn, "Relay", "No requests from the watch yet."),
        null,
        fix = true,
    )
    private val config = AssistantConfig("haiku", 6, "en_US-lessac-medium", true)

    private fun setup(name: String, step: Int, result: Line? = null, testing: Boolean = false) =
        shot(name, Dest.Setup) { SetupScreen(step, fields, result, testing, {}, {}, {}, {}, {}, {}) }

    private fun connection(name: String, phone: Fields = fields, result: Line? = null, testing: Boolean = false) =
        shot(name, Dest.Connection) { ConnectionScreen(phone, Fields(PH, PH, ""), true, result, null, testing, {}, { _, _ -> }) }

    @Test fun setup1() = setup("phone_setup_1", 1)
    @Test fun setup2Testing() = setup("phone_setup_2_testing", 2, testing = true)
    @Test fun setup2Pass() = setup("phone_setup_2_pass", 2, Line(Level.Ok, "Saved. Connected to $PH in 48 ms via Tailscale. Server version 0.3.1."))
    @Test fun setup2Fail() = setup("phone_setup_2_fail", 2, refused)
    @Test fun setup3() = setup("phone_setup_3", 3, Line(Level.Ok, "Sent to Galaxy Watch6."))
    @Test fun homeLoading() = shot("phone_home_loading", Dest.Home) { HomeScreen(null, false, {}, {}) }
    @Test fun homeLoaded() = shot("phone_home", Dest.Home) { HomeScreen(home, false, {}, {}) }
    @Test fun homeError() = shot("phone_home_error", Dest.Home) { HomeScreen(homeError, false, {}, {}) }
    @Test fun assistantLoading() = shot("phone_assistant_loading", Dest.Assistant) { AssistantScreen(null, null, false, {}, {}) }
    @Test fun assistantLoaded() = shot("phone_assistant", Dest.Assistant) { AssistantScreen(config, null, false, {}, {}) }
    @Test fun assistantError() = shot("phone_assistant_error", Dest.Assistant) { AssistantScreen(null, unreachable, false, {}, {}) }
    @Test fun connectionLoaded() = connection("phone_connection", result = connected)
    @Test fun connectionTesting() = connection("phone_connection_testing", testing = true)
    @Test fun connectionError() = connection("phone_connection_error", Fields("ftp://grizzly", PH, "s3cret"),
        Line(Level.Bad, "Problem: addresses must start with http:// or https://."))
}
