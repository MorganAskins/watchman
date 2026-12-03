package watchman.ping

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows.shadowOf

internal const val PH = "http://10.0.2.2:8080" // placeholder address: nothing real in a test or a golden

// Content in a bare ComponentActivity, registered here rather than through ui-test-manifest (whose compose-ui needs a
// newer compileSdk). Not MainActivity: its onStart calls Firebase and the Data Layer. Pair with createEmptyComposeRule().
internal fun host(content: @Composable () -> Unit): ActivityScenario<ComponentActivity> {
    val app = ApplicationProvider.getApplicationContext<Application>()
    shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
    return ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { content() } }
}
