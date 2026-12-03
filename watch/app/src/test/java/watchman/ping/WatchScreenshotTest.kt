package watchman.ping

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ActivityScenario
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.TimeSource
import androidx.wear.compose.material3.TimeText
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// Golden screenshots of every watch state on a large round watch (454 px). Record: ./gradlew :app:recordRoborazziDebug
// (with the placeholder -P URLs, see README); the gate runs :app:verifyRoborazziDebug.
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = RobolectricDeviceQualifiers.WearOSLargeRound)
class WatchScreenshotTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After fun tearDown() { scenario?.close() }

    private object TenTen : TimeSource {
        @Composable override fun currentTime() = "10:10"
    }

    // Clipped to the round screen, so anything the bezel would cut shows as cut. Fixed time, frozen clock.
    private fun shot(name: String, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        scenario = host {
            WatchTheme {
                Box(Modifier.fillMaxSize().clip(CircleShape)) {
                    AppScaffold(timeText = { TimeText(timeSource = TenTen) }) { content() }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onRoot().captureRoboImage("src/test/screenshots/$name.png")
    }

    private fun talk(name: String, state: String) {
        val vm = TalkViewModel().apply { forceState(state) }
        shot(name) { TalkScreen(vm.ui) {} }
    }

    private fun connection(name: String, state: String) {
        val vm = TalkViewModel().apply { forceState(state) }
        shot(name) { ConnectionScreen(Diag(PH, PH, vm.pingResult, vm.lastProblem), {}, {}) }
    }

    @Test fun ready() = talk("watch_ready", "ready")
    @Test fun askMic() = talk("watch_askmic", "askmic")
    @Test fun listening() = talk("watch_listening", "listening")
    @Test fun thinking() = talk("watch_thinking", "thinking")
    @Test fun fetching() = talk("watch_fetching", "fetching")
    @Test fun speaking() = talk("watch_speaking", "speaking")
    @Test fun answer() = talk("watch_answer", "answer")
    @Test fun message() = talk("watch_message", "message")
    @Test fun problem() = talk("watch_problem", "problem")
    @Test fun silence() = talk("watch_silence", "silence")
    @Test fun micDenied() = talk("watch_micdenied", "micdenied")
    @Test fun connection() = connection("watch_connection", "connection")
    @Test fun connectionAfterAProblem() = connection("watch_connection_problem", "problem")
}
