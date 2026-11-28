package watchman.ping

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { PingScreen() } }
    }
}

@androidx.compose.runtime.Composable
fun PingScreen() {
    var result by rememberSaveable { mutableStateOf(BuildConfig.SERVER_URL) }
    val scope = rememberCoroutineScope()
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Button(enabled = result != "…", onClick = {
            result = "…"
            scope.launch { result = withContext(Dispatchers.IO) { ping() } }
        }) { Text("Ping") }
        Text(result, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall)
    }
}

fun ping(): String = try {
    val conn = URL(BuildConfig.SERVER_URL + "/ping").openConnection() as HttpURLConnection
    conn.connectTimeout = 10_000
    conn.readTimeout = 10_000
    try {
        val stream = if (conn.responseCode < 400) conn.inputStream else conn.errorStream
        "${conn.responseCode}: ${stream?.bufferedReader()?.readText().orEmpty()}"
    } finally {
        conn.disconnect()
    }
} catch (e: Exception) {
    e.toString() + (e.cause?.let { "\ncause: $it" } ?: "")
}
