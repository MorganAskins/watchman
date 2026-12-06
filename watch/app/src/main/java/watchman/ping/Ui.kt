package watchman.ping

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MailOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import watchman.relay.Palette

// Ink background. Yellow listens and labels, orange is the talk disc and problems, plum is thinking and speaking,
// gold is secondary text. Every rendered pair passes WCAG AA (watchman.relay.PaletteTest).
private val PlumLight = Color(Palette.PlumLight)
private fun plumOnInk(alpha: Float) = Color(Palette.plumOnInk(alpha))
private val WatchmanColors = ColorScheme(
    primary = Color(Palette.Yellow),
    primaryDim = Color(Palette.Gold),
    primaryContainer = Color(Palette.Plum),
    onPrimary = Color(Palette.Ink),
    onPrimaryContainer = Color(Palette.Yellow),
    secondary = Color(Palette.Orange),
    secondaryDim = Color(Palette.Orange),
    secondaryContainer = Color(Palette.Plum),
    onSecondary = Color(Palette.Ink),
    onSecondaryContainer = Color(Palette.Yellow),
    tertiary = PlumLight,
    tertiaryDim = PlumLight,
    tertiaryContainer = Color(Palette.Plum),
    onTertiary = Color(Palette.Ink),
    onTertiaryContainer = Color(Palette.Yellow),
    surfaceContainerLow = plumOnInk(0.15f),
    surfaceContainer = plumOnInk(0.25f),
    surfaceContainerHigh = plumOnInk(0.35f),
    onSurface = Color(Palette.Yellow),
    onSurfaceVariant = Color(Palette.Gold),
    outline = Color(Palette.Gold),
    outlineVariant = PlumLight,
    background = Color(Palette.Ink),
    onBackground = Color(Palette.Yellow),
    error = Color(Palette.Orange),
    errorDim = Color(Palette.Orange),
    errorContainer = plumOnInk(0.35f),
    onError = Color(Palette.Ink),
    onErrorContainer = Color(Palette.Yellow),
)

@Composable
fun WatchTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = WatchmanColors, content = content)

// A spoken reply. message: a pushed message (heard is then empty). route: phone, wifi or bluetooth.
// audio: false for a message whose speech failed (nothing to replay). confirm: a hand-off summary awaiting a spoken yes/no.
data class Reply(val text: String, val heard: String, val route: String, val message: Boolean, val audio: Boolean = true,
                 val confirm: Boolean = false)

// Everything the talk screen shows. Each state has its own shape or icon, word and colour (never colour alone).
sealed interface TalkUi {
    data object Ready : TalkUi
    data object AskMic : TalkUi // explains the microphone before the system asks
    data class Listening(val seconds: Int) : TalkUi // 0..30: the ring fills to the server's 30 s limit
    data class Thinking(val fetching: Boolean = false) : TalkUi // fetching: a pushed message
    data class Speaking(val reply: Reply) : TalkUi
    data class Answer(val reply: Reply) : TalkUi
    data class Problem(val title: String, val remedy: String, val canRetry: Boolean = true) : TalkUi
}

enum class TalkEvent { Start, Stop, StopPlayback, Replay, Retry, AllowMic, NotNow, OpenConnection }

// For the Connection page: the URLs in use, the last ping (ok, status, detail) and the last problem's raw detail.
data class Diag(val serverUrl: String, val homeUrl: String, val ping: Triple<Boolean, String, String>?, val lastProblem: String)

private const val TAP_MS = 400L // a press shorter than this is a tap (tap to start, tap again to send)
private const val LIMIT_S = 30f

@Composable
fun TalkScreen(ui: TalkUi, onEvent: (TalkEvent) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val haptic = LocalHapticFeedback.current
    val skip = remember { booleanArrayOf(true) } // no buzz for the state the screen opens in
    LaunchedEffect(ui::class) {
        if (skip[0]) { skip[0] = false; return@LaunchedEffect }
        when (ui) {
            is TalkUi.Listening -> HapticFeedbackType.GestureThresholdActivate
            is TalkUi.Thinking -> HapticFeedbackType.GestureEnd
            is TalkUi.Answer -> HapticFeedbackType.Confirm
            is TalkUi.Problem -> HapticFeedbackType.Reject
            else -> null
        }?.let(haptic::performHapticFeedback)
    }
    val listState = rememberTransformingLazyColumnState()
    val spec = rememberTransformationSpec()
    // A hold that started on the Talk button keeps that button (not the disc) under the finger until release.
    var heldFromPill by remember { mutableStateOf(false) }
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
            // One call site, so the button keeps its gesture as it moves from Answer or Problem to Listening.
            fun talkButton(label: String) = item(key = "talk") { TalkButton(label, ui, onEvent, spec) { heldFromPill = it } }
            when (ui) {
                is TalkUi.Answer -> {
                    val r = ui.reply
                    item { Header(if (r.message) Icons.Filled.MailOutline else Icons.Filled.Check,
                        if (r.message) "New message" else "Answer", colors.onSurfaceVariant, type.labelMedium, spec) }
                    item { AnswerText(r.text) }
                    if (r.heard.isNotBlank()) item { Said(r.heard, spec) }
                    item { RoutePill(r.route, spec) }
                    talkButton(if (r.message) "Answer" else "Talk")
                    if (r.audio) item {
                        FilledTonalButton(onClick = { onEvent(TalkEvent.Replay) }, Modifier.transformedHeight(this, spec),
                            icon = { Icon(ImageVector.vectorResource(R.drawable.ic_replay), null) },
                            transformation = SurfaceTransformation(spec)) { Text("Replay") }
                    }
                }
                is TalkUi.Problem -> {
                    item { Header(Icons.Filled.Warning, ui.title, colors.error, type.titleMedium, spec) }
                    item { Text(ui.remedy, edgeText(spec), colors.onSurface, textAlign = TextAlign.Center, style = type.bodyMedium) }
                    if (ui.canRetry) item {
                        FilledTonalButton(onClick = { onEvent(TalkEvent.Retry) }, Modifier.transformedHeight(this, spec),
                            icon = { Icon(Icons.Filled.Refresh, null) },
                            transformation = SurfaceTransformation(spec)) { Text("Try again") }
                    } else talkButton("Talk")
                }
                TalkUi.AskMic -> {
                    item { Header(ImageVector.vectorResource(R.drawable.ic_mic), "Microphone", colors.onSurface, type.titleMedium, spec) }
                    item {
                        Text("Watchman needs the microphone to hear you. It only listens while you talk.", edgeText(spec),
                            colors.onSurface, textAlign = TextAlign.Center, style = type.bodyMedium)
                    }
                    item {
                        Button(onClick = { onEvent(TalkEvent.AllowMic) }, Modifier.transformedHeight(this, spec),
                            transformation = SurfaceTransformation(spec)) { Text("Allow") }
                    }
                    item {
                        FilledTonalButton(onClick = { onEvent(TalkEvent.NotNow) }, Modifier.transformedHeight(this, spec),
                            transformation = SurfaceTransformation(spec)) { Text("Not now") }
                    }
                }
                else -> {}
            }
            if (ui is TalkUi.Ready || ui is TalkUi.Listening || ui is TalkUi.Thinking || ui is TalkUi.Speaking) {
                // Keyed, so the disc keeps its gesture across states (moving it would cancel a hold mid-press).
                if (heldFromPill && ui is TalkUi.Listening) talkButton("Release to send")
                else item(key = "disc") { Disc(ui, onEvent) }
                item(key = "caption") {
                    Text(caption(ui), edgeText(spec), colors.onSurfaceVariant, textAlign = TextAlign.Center, style = type.labelMedium)
                }
            }
            item(key = "connection") {
                CompactButton(
                    onClick = { onEvent(TalkEvent.OpenConnection) },
                    modifier = Modifier.transformedHeight(this, spec),
                    icon = { Icon(Icons.Filled.Settings, null) },
                    colors = ButtonDefaults.filledTonalButtonColors(),
                    transformation = SurfaceTransformation(spec),
                ) { Text("Connection") }
            }
        }
    }
}

private fun caption(ui: TalkUi) = when (ui) {
    is TalkUi.Listening -> "Listening · tap to send"
    is TalkUi.Thinking -> if (ui.fetching) "Getting your message…" else "Thinking…"
    is TalkUi.Speaking -> "Speaking · tap to stop"
    else -> "Tap or hold to talk"
}

// Icon above a centred title, padded in from the sides: the first item sits where the round screen is narrowest.
@Composable
private fun TransformingLazyColumnItemScope.Header(icon: ImageVector, text: String, color: Color, style: TextStyle, spec: TransformationSpec) =
    Column(edgeText(spec).padding(horizontal = 16.dp).semantics(mergeDescendants = true) { heading() },
        horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(20.dp), tint = color)
        Text(text, color = color, style = style, textAlign = TextAlign.Center)
    }

// The answer itself: full width and untransformed, so a long one is never shrunk; the list scrolls it (rotary too).
@Composable
private fun AnswerText(text: String) = Text(text, Modifier.fillMaxWidth().padding(horizontal = 18.dp),
    MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)

@Composable
private fun TransformingLazyColumnItemScope.Said(heard: String, spec: TransformationSpec) =
    Text("You said “$heard”", edgeText(spec), MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodySmall)

@Composable
private fun TransformingLazyColumnItemScope.RoutePill(route: String, spec: TransformationSpec) {
    val label = when (route) { "phone" -> "via phone"; "wifi" -> "via Wi-Fi"; "bluetooth" -> "via Bluetooth"; else -> "via $route" }
    Box(Modifier.transformedHeight(this, spec).fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(label, Modifier.clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 10.dp, vertical = 2.dp), MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall)
    }
}

// The talk gesture, on the disc and on the Talk button. Tap starts and a second tap sends; a hold of TAP_MS or more
// sends on release. Tapping while speaking stops playback. Raw pointer input, since Button's click handling swallows
// press/release. held(true) when a press starts a talk, held(false) when that press ends.
@Composable
private fun Modifier.talkGesture(ui: TalkUi, onEvent: (TalkEvent) -> Unit, description: String,
                                 held: (Boolean) -> Unit = {}): Modifier {
    val current by rememberUpdatedState(ui)
    val send by rememberUpdatedState(onEvent)
    val hold by rememberUpdatedState(held)
    val (state, action) = when (ui) {
        is TalkUi.Listening -> "Listening, ${ui.seconds} of 30 seconds" to "Stop and send"
        is TalkUi.Thinking -> "Thinking" to null
        is TalkUi.Speaking -> "Speaking" to "Stop playback"
        else -> "Ready" to "Start talking"
    }
    return semantics {
        contentDescription = description
        stateDescription = state
        if (action == null) disabled()
        else {
            onClick(action) {
                send(when (current) {
                    is TalkUi.Listening -> TalkEvent.Stop
                    is TalkUi.Speaking -> TalkEvent.StopPlayback
                    else -> TalkEvent.Start
                }); true
            }
            if (ui !is TalkUi.Listening && ui !is TalkUi.Speaking) onLongClick("Hold to talk") { send(TalkEvent.Start); true }
        }
    }.pointerInput(Unit) { // only this control listens, so swipes beside it still scroll
        awaitEachGesture {
            val down = awaitFirstDown()
            val started = when (current) {
                is TalkUi.Listening -> { send(TalkEvent.Stop); false }
                is TalkUi.Speaking -> { send(TalkEvent.StopPlayback); false }
                is TalkUi.Thinking, TalkUi.AskMic -> false
                else -> { send(TalkEvent.Start); true }
            }
            if (started) hold(true)
            var heldMs = 0L // stays 0 if the gesture is cancelled (the app leaving): then it counts as a tap
            try {
                // Consume moves so the scrolling list can't take over the hold.
                do {
                    val event = awaitPointerEvent()
                    event.changes.forEach { it.consume() }
                    val up = event.changes.none { it.pressed }
                    if (up) heldMs = event.changes.first().uptimeMillis - down.uptimeMillis
                } while (!up)
            } finally {
                if (started) hold(false)
                // A hold sends on release; a tap keeps listening. A cancel sends nothing: onStop discards the clip.
                if (started && heldMs >= TAP_MS) send(TalkEvent.Stop)
            }
        }
    // Last in the chain, so adding it doesn't disturb the gesture. Without it a tap-started talk is stopped
    // (and so discarded) when the screen times out mid-sentence.
    }.then(if (ui is TalkUi.Listening) Modifier.keepScreenOn() else Modifier)
}

// The labelled Talk (or Answer) button on the Answer and Problem screens: Button's shape and colours, the disc's gesture.
@Composable
private fun TransformingLazyColumnItemScope.TalkButton(label: String, ui: TalkUi, onEvent: (TalkEvent) -> Unit,
                                                       spec: TransformationSpec, held: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.transformedHeight(this, spec).graphicsLayer { with(spec) { applyContainerTransformation(scrollProgress) } }
            .defaultMinSize(minHeight = ButtonDefaults.Height).clip(ButtonDefaults.shape)
            .background(colors.secondary).talkGesture(ui, onEvent, label, held).padding(ButtonDefaults.ContentPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(ImageVector.vectorResource(if (ui is TalkUi.Listening) R.drawable.ic_stop else R.drawable.ic_mic), null,
            Modifier.size(ButtonDefaults.IconSize), tint = colors.onSecondary)
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(label, color = colors.onSecondary, style = MaterialTheme.typography.labelMedium)
    }
}

// The talk control on the Ready, Listening, Thinking and Speaking screens.
@Composable
private fun Disc(ui: TalkUi, onEvent: (TalkEvent) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val (fill, ink) = when (ui) {
        is TalkUi.Listening -> colors.primary to colors.onPrimary
        is TalkUi.Thinking -> colors.surfaceContainerHigh to colors.onSurface
        is TalkUi.Speaking -> colors.primaryContainer to colors.onPrimaryContainer
        else -> colors.secondary to colors.onSecondary
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(Modifier.size(132.dp), contentAlignment = Alignment.Center) {
            when (ui) {
                is TalkUi.Listening -> CircularProgressIndicator(
                    progress = { ui.seconds / LIMIT_S }, modifier = Modifier.fillMaxSize(),
                    colors = ProgressIndicatorDefaults.colors(indicatorColor = colors.primary, trackColor = colors.surfaceContainer),
                    strokeWidth = 6.dp,
                )
                is TalkUi.Thinking -> CircularProgressIndicator(
                    Modifier.fillMaxSize(),
                    colors = ProgressIndicatorDefaults.colors(indicatorColor = colors.tertiary),
                    strokeWidth = 4.dp,
                )
                is TalkUi.Speaking -> PulseRing(colors.primary, 1200)
                else -> {}
            }
            Box(
                Modifier.size(108.dp).clip(CircleShape).background(fill)
                    .border(2.dp, if (ui is TalkUi.Thinking) colors.outlineVariant else colors.primary, CircleShape)
                    .talkGesture(ui, onEvent, "Talk"),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    when (ui) {
                        is TalkUi.Thinking -> Text("Thinking", color = ink, style = type.titleMedium)
                        is TalkUi.Listening -> {
                            Icon(ImageVector.vectorResource(R.drawable.ic_stop), null, Modifier.size(28.dp), tint = ink)
                            Text("${ui.seconds} s", color = ink, style = type.titleLarge)
                        }
                        is TalkUi.Speaking -> {
                            Icon(ImageVector.vectorResource(R.drawable.ic_stop), null, Modifier.size(28.dp), tint = ink)
                            Text("Stop", color = ink, style = type.titleMedium)
                        }
                        else -> {
                            Icon(ImageVector.vectorResource(R.drawable.ic_mic), null, Modifier.size(32.dp), tint = ink)
                            Text("Talk", color = ink, style = type.titleMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PulseRing(color: Color, periodMs: Int) {
    val t by rememberInfiniteTransition(label = "pulse").animateFloat(
        0f, 1f, infiniteRepeatable(tween(periodMs, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "t",
    )
    Canvas(Modifier.fillMaxSize()) {
        drawCircle(color.copy(alpha = color.alpha * (1 - 0.7f * t)), radius = (57 + 6 * t).dp.toPx(),
            style = Stroke(4.dp.toPx()))
    }
}

// Diagnostics, off the main screen: the URLs, a ping, and the last problem's raw detail.
@Composable
fun ConnectionScreen(diag: Diag, onPing: () -> Unit, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val listState = rememberTransformingLazyColumnState()
    val spec = rememberTransformationSpec()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
            item { Header(Icons.Filled.Settings, "Connection", colors.onSurface, type.titleMedium, spec) }
            item {
                FilledTonalButton(onClick = onPing, Modifier.transformedHeight(this, spec),
                    transformation = SurfaceTransformation(spec)) { Text("Ping") }
            }
            diag.ping?.let { (ok, status, detail) ->
                item {
                    Text(if (status == "…") "Checking…" else if (ok) status else "Problem: $status", edgeText(spec),
                        if (ok) colors.onSurface else colors.error, textAlign = TextAlign.Center, style = type.labelMedium)
                }
                if (detail.isNotEmpty()) item { Small(detail, spec) }
            }
            labelled("Server (Tailscale)", diag.serverUrl, spec)
            labelled("Home network", diag.homeUrl, spec)
            if (diag.lastProblem.isNotEmpty()) labelled("Last problem", diag.lastProblem, spec)
            item {
                CompactButton(onClick = onBack, modifier = Modifier.transformedHeight(this, spec),
                    icon = { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) }, colors = ButtonDefaults.filledTonalButtonColors(),
                    transformation = SurfaceTransformation(spec)) { Text("Back") }
            }
        }
    }
}

private fun TransformingLazyColumnScope.labelled(label: String, value: String, spec: TransformationSpec) {
    item {
        Text(label, edgeText(spec), MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelMedium)
    }
    item { Small(value, spec) }
}

@Composable
private fun TransformingLazyColumnItemScope.Small(text: String, spec: TransformationSpec) =
    Text(text, edgeText(spec), MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyExtraSmall)

// Short text that shrinks and fades at the round screen's top and bottom edges like the list's other items.
private fun TransformingLazyColumnItemScope.edgeText(spec: TransformationSpec) =
    Modifier.transformedHeight(this, spec)
        .graphicsLayer { with(spec) { applyContainerTransformation(scrollProgress) } }
        .fillMaxWidth().padding(horizontal = 8.dp)
