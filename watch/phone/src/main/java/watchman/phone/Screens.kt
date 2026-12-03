package watchman.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import watchman.relay.Palette

// Every slot set, so no Material baseline colour leaks in. Ink background, yellow actions and text,
// gold secondary text and outlines, plum containers, orange problems (always also marked in words).
// Every pair passes WCAG AA (watchman.relay.PaletteTest).
private val Ink = Color(Palette.Ink)
private val Orange = Color(Palette.Orange)
private val Plum = Color(Palette.Plum)
private val Yellow = Color(Palette.Yellow)
private val Gold = Color(Palette.Gold)
private val PlumLight = Color(Palette.PlumLight)
private fun plumOnInk(alpha: Float) = Color(Palette.plumOnInk(alpha))
private val PhoneColors = darkColorScheme(
    primary = Yellow, onPrimary = Ink,
    primaryContainer = Plum, onPrimaryContainer = Yellow, inversePrimary = Plum,
    secondary = Gold, onSecondary = Ink,
    secondaryContainer = Plum, onSecondaryContainer = Yellow,
    tertiary = Orange, onTertiary = Ink,
    tertiaryContainer = Plum, onTertiaryContainer = Yellow,
    background = Ink, onBackground = Yellow,
    surface = Ink, onSurface = Yellow,
    surfaceVariant = plumOnInk(0.35f), onSurfaceVariant = Gold, surfaceTint = Plum,
    inverseSurface = Yellow, inverseOnSurface = Ink,
    error = Orange, onError = Ink, errorContainer = plumOnInk(0.35f), onErrorContainer = Yellow,
    outline = Gold, outlineVariant = PlumLight, scrim = Ink,
    surfaceBright = plumOnInk(0.45f), surfaceDim = Ink,
    surfaceContainerLowest = Ink, surfaceContainerLow = plumOnInk(0.15f), surfaceContainer = plumOnInk(0.25f),
    surfaceContainerHigh = plumOnInk(0.35f), surfaceContainerHighest = plumOnInk(0.45f),
    primaryFixed = Yellow, primaryFixedDim = Gold, onPrimaryFixed = Ink, onPrimaryFixedVariant = Ink,
    secondaryFixed = Gold, secondaryFixedDim = Gold, onSecondaryFixed = Ink, onSecondaryFixedVariant = Ink,
    tertiaryFixed = Orange, tertiaryFixedDim = Orange, onTertiaryFixed = Ink, onTertiaryFixedVariant = Ink,
)

@Composable
internal fun PhoneTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = PhoneColors, content = content)

internal enum class Dest { Setup, Home, Assistant, Connection }

// Health is always icon + words + colour. Bad texts start with "Problem:".
internal enum class Level { Ok, Warn, Bad }
internal data class Line(val level: Level, val text: String, val remedy: String = "")
internal data class Health(val level: Level, val title: String, val text: String, val remedy: String = "")
internal data class LastTalk(val agoS: Long, val stages: List<Pair<String, Long>>) // "stt" to 1003 ms
internal data class Home(val server: Health, val watch: Health, val relay: Health, val lastTalk: LastTalk?, val fix: Boolean)
internal data class AssistantConfig(val model: String, val turns: Int, val voice: String, val linear: Boolean)
internal data class Fields(val tailnet: String, val home: String, val token: String)

private val MODELS = listOf("haiku" to "Haiku", "sonnet" to "Sonnet", "opus" to "Opus")
private val STAGES = mapOf("convert" to "Convert audio", "stt" to "Speech to text", "llm" to "Claude", "tts" to "Voice",
    "encode" to "Compress")
private val STAGE_COLOURS = listOf(Yellow, Orange, Gold, PlumLight) // each at least 3:1 on ink

@Composable
internal fun PhoneScaffold(dest: Dest, onDest: (Dest) -> Unit, snackbar: SnackbarHostState, content: @Composable (PaddingValues) -> Unit) =
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (dest != Dest.Setup) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                listOf(Triple(Dest.Home, Icons.Filled.Home, "Home"), Triple(Dest.Assistant, Icons.Filled.Face, "Assistant"),
                    Triple(Dest.Connection, Icons.Filled.Settings, "Connection")).forEach { (d, icon, label) ->
                    NavigationBarItem(selected = dest == d, onClick = { onDest(d) }, icon = { Icon(icon, null) }, label = { Text(label) })
                }
            }
        },
        content = content,
    )

// A scrolling form column; imePadding since edge-to-edge turns off adjustResize.
@Composable
private fun Page(title: String, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
) {
    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
    content()
}

@Composable
private fun Heading(text: String) = Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
    color = MaterialTheme.colorScheme.primary)

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun LevelIcon(level: Level) {
    val (icon, tint, words) = when (level) {
        Level.Ok -> Triple(Icons.Filled.CheckCircle, Yellow, "OK")
        Level.Warn -> Triple(Icons.Filled.Info, Gold, "Note")
        Level.Bad -> Triple(Icons.Filled.Warning, Orange, "Problem")
    }
    Icon(icon, words, Modifier.size(24.dp), tint = tint)
}

private fun levelColour(level: Level) = when (level) { Level.Ok -> Yellow; Level.Warn -> Gold; Level.Bad -> Orange }

// A result: icon, the words, and the remedy under them.
@Composable
private fun LineView(line: Line?) {
    if (line == null) return
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        LevelIcon(line.level)
        Column {
            Text(line.text, color = levelColour(line.level), style = MaterialTheme.typography.bodyLarge)
            if (line.remedy.isNotEmpty()) Note(line.remedy)
        }
    }
}

@Composable
private fun Busy(text: String) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
    Text(text, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun UrlField(label: String, value: String, onChange: (String) -> Unit) {
    val bad = value.isNotBlank() && cleanUrl(value) == null
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        isError = bad, supportingText = if (bad) { { Text("Must start with http:// or https://") } } else null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
}

// what: "token" or "watch token", for the show/hide button's description.
@Composable
private fun TokenField(label: String, what: String, value: String, note: String, onChange: (String) -> Unit) {
    var shown by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        supportingText = { Text(note) },
        trailingIcon = {
            IconButton(onClick = { shown = !shown }) {
                Icon(painterResource(if (shown) R.drawable.ic_eye_off else R.drawable.ic_eye),
                    if (shown) "Hide $what" else "Show $what")
            }
        },
    )
}

@Composable
private fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
    Switch(checked = checked, onCheckedChange = null)
}

// --- Home ---

@Composable
internal fun HomeScreen(home: Home?, refreshing: Boolean, onRefresh: () -> Unit, onFix: () -> Unit) =
    PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
        Page("Watchman") {
            if (home == null) { Busy("Checking the server…"); return@Page }
            HealthRow(home.server)
            if (home.fix) Button(onClick = onFix) { Text("Fix connection") }
            HealthRow(home.watch)
            HealthRow(home.relay)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            val talk = home.lastTalk
            if (talk == null) Note("No talk since the server started.")
            else {
                Heading("Last talk · ${ago(talk.agoS * 1000)} ago")
                StageBar(talk.stages)
                talk.stages.forEachIndexed { i, (name, ms) ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(12.dp).clip(RoundedCornerShape(3.dp)).background(STAGE_COLOURS[i % STAGE_COLOURS.size]))
                        Text("${STAGES[name] ?: name} $ms ms", color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }

@Composable
private fun HealthRow(h: Health) = Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.semantics(mergeDescendants = true) {}) {
    LevelIcon(h.level)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(h.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        Text(h.text, color = if (h.level == Level.Bad) Orange else MaterialTheme.colorScheme.onSurface)
        if (h.remedy.isNotEmpty()) Note(h.remedy)
    }
}

// Each stage's share of the talk, as a bar; the legend under it carries the names and times in words.
@Composable
private fun StageBar(stages: List<Pair<String, Long>>) = Row(
    Modifier.fillMaxWidth().height(16.dp).clip(RoundedCornerShape(4.dp)), horizontalArrangement = Arrangement.spacedBy(2.dp),
) {
    stages.forEachIndexed { i, (_, ms) ->
        if (ms > 0) Box(Modifier.weight(ms.toFloat()).fillMaxSize().background(STAGE_COLOURS[i % STAGE_COLOURS.size]))
    }
}

// --- Assistant ---

@Composable
internal fun AssistantScreen(config: AssistantConfig?, problem: Line?, saving: Boolean, onSave: (AssistantConfig) -> Unit, onFix: () -> Unit) =
    Page("Assistant") {
        if (config == null) {
            if (problem == null) Busy("Loading the assistant's settings…")
            else { LineView(problem); Button(onClick = onFix) { Text("Go to Connection") } }
            return@Page
        }
        var model by remember(config) { mutableStateOf(config.model) }
        var turns by remember(config) { mutableFloatStateOf(config.turns.toFloat()) }
        var voice by remember(config) { mutableStateOf(config.voice) }
        var linear by remember(config) { mutableStateOf(config.linear) }
        Heading("Model")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MODELS.forEach { (m, name) -> FilterChip(selected = model == m, onClick = { model = m }, label = { Text(name) }) }
        }
        Note("Haiku is fastest; Opus is the most capable.")
        Heading("Memory: ${turns.toInt()} answers")
        Note("How many answers it remembers for follow-ups")
        Slider(value = turns, onValueChange = { turns = it }, valueRange = 1f..20f, steps = 18,
            colors = SliderDefaults.colors(inactiveTrackColor = PlumLight, inactiveTickColor = Yellow))
        OutlinedTextField(value = voice, onValueChange = { voice = it }, label = { Text("Voice") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), supportingText = { Text("Voice file on the server, like en_US-lessac-medium") })
        SwitchRow("Look things up in Linear", linear) { linear = it }
        Button(onClick = { onSave(AssistantConfig(model, turns.toInt(), voice.trim(), linear)) }, enabled = !saving) { Text("Save") }
        if (saving) Busy("Saving…") else LineView(problem)
    }

// --- Connection ---

@Composable
internal fun ConnectionScreen(
    phone: Fields, watch: Fields, sameAsPhone: Boolean, phoneResult: Line?, watchResult: Line?, testing: Boolean,
    onSaveAndTest: (Fields) -> Unit, onSendToWatch: (Fields, Boolean) -> Unit,
) = Page("Connection") {
    var tailnet by rememberSaveable { mutableStateOf(phone.tailnet) }
    var home by rememberSaveable { mutableStateOf(phone.home) }
    var token by rememberSaveable { mutableStateOf(phone.token) }
    Heading("This phone")
    Note("The phone tries the Tailscale address first, then the home one.")
    UrlField("Server address (Tailscale)", tailnet) { tailnet = it }
    UrlField("Home network address", home) { home = it }
    TokenField("Access token", "token", token, "The admin token set on the server") { token = it }
    // Disabled while testing; the state is said in full-contrast words under it, not in the dimmed button.
    Button(onClick = { onSaveAndTest(Fields(tailnet, home, token)) }, enabled = !testing) { Text("Save and test") }
    if (testing) Busy("Testing…") else LineView(phoneResult)

    var same by rememberSaveable { mutableStateOf(sameAsPhone) }
    var wTailnet by rememberSaveable { mutableStateOf(watch.tailnet) }
    var wHome by rememberSaveable { mutableStateOf(watch.home) }
    var wToken by rememberSaveable { mutableStateOf(watch.token) }
    Spacer(Modifier.height(8.dp))
    Heading("Watch")
    Note("The watch talks through this phone when it's nearby; it uses these when it isn't.")
    SwitchRow("Same addresses as this phone", same) { same = it }
    if (!same) {
        UrlField("Watch server address (Tailscale)", wTailnet) { wTailnet = it }
        UrlField("Watch home network address", wHome) { wHome = it }
    }
    TokenField("Watch token (optional)", "watch token", wToken, "Not the admin token. The server doesn't check it yet.") { wToken = it }
    OutlinedButton(onClick = { onSendToWatch(Fields(wTailnet, wHome, wToken), same) }) { Text("Send to watch") }
    LineView(watchResult)
}

// --- First-run setup ---

@Composable
internal fun SetupScreen(
    step: Int, fields: Fields, result: Line?, testing: Boolean,
    onNext: (Fields) -> Unit, onBack: () -> Unit, onRetry: () -> Unit, onSend: () -> Unit, onSkip: () -> Unit, onDone: () -> Unit,
) = Page("Set up Watchman") {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Step $step of 3", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = onSkip) { Text("Skip") }
    }
    LinearProgressIndicator(progress = { step / 3f }, modifier = Modifier.fillMaxWidth(), trackColor = MaterialTheme.colorScheme.surfaceContainerHighest)
    var tailnet by rememberSaveable { mutableStateOf(fields.tailnet) }
    var home by rememberSaveable { mutableStateOf(fields.home) }
    var token by rememberSaveable { mutableStateOf(fields.token) }
    when (step) {
        1 -> {
            Heading("Connect to your server")
            Note("Enter your Watchman server's address and access token. The phone tries the Tailscale address first, then the home one.")
            UrlField("Server address (Tailscale)", tailnet) { tailnet = it }
            UrlField("Home network address (optional)", home) { home = it }
            TokenField("Access token", "token", token, "The admin token set on the server") { token = it }
            LineView(result)
            Button(onClick = { onNext(Fields(tailnet, home, token)) }) { Text("Next") }
        }
        2 -> {
            Heading("Test the connection")
            if (testing) Busy("Testing…") else LineView(result)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack) { Text("Back") }
                if (!testing && result?.level == Level.Bad) OutlinedButton(onClick = onRetry) { Text("Try again") }
                Button(onClick = { onNext(Fields(tailnet, home, token)) }) { Text("Next") }
            }
        }
        else -> {
            Heading("Send settings to your watch")
            Note("The watch talks through this phone when it's nearby. When it isn't, it uses these addresses on its own.")
            OutlinedButton(onClick = onSend) { Text("Send to watch") }
            LineView(result)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack) { Text("Back") }
                Button(onClick = onDone) { Text("Done") }
            }
        }
    }
}
