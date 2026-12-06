package watchman.ping

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import watchman.relay.Request
import watchman.relay.Response
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException

// The watch's talk flow on the JVM under Robolectric: the real ViewModel and screens, with the network, the player
// and the ping faked. Each send waits until the test answers it.
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = RobolectricDeviceQualifiers.WearOSLargeRound)
class WatchUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val ctx = ApplicationProvider.getApplicationContext<Application>()
    private val sends = mutableListOf<Pair<Request, CompletableDeferred<Outcome>>>()
    private var plays = 0
    private var playUntilStopped = false
    private var playCancelled = false
    private var pingHangs = false
    private lateinit var vm: TalkViewModel
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before fun setUp() {
        File(ctx.cacheDir, "clip.m4a").writeBytes(byteArrayOf(1, 2, 3)) // the shadow recorder writes no file
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putString("server_url", PH).putString("home_url", PH).commit()
    }

    @After fun tearDown() { scenario?.close() }

    private fun open(mic: Boolean = true) {
        if (mic) shadowOf(ctx).grantPermissions(Manifest.permission.RECORD_AUDIO)
        vm = TalkViewModel(
            send = { _, req -> CompletableDeferred<Outcome>().also { sends += req to it }.await() },
            player = {
                plays++
                if (playUntilStopped) try { awaitCancellation() } finally { playCancelled = true }
            },
            pinger = { if (pingHangs) awaitCancellation(); Triple(true, "200 pong · phone", "via Pixel 9 (phone)") },
        )
        scenario = host { WatchTheme { WatchApp(vm) } }
    }

    private fun answer(result: Result<Response>) {
        compose.waitUntil(5_000) { sends.any { !it.second.isCompleted } }
        sends.last { !it.second.isCompleted }.second.complete(Outcome("phone", "via Pixel 9 (phone)", result))
    }

    private fun spoken(vararg headers: Pair<String, String>) =
        Result.success(Response(200, mapOf("Content-Type" to "audio/ogg") + headers, ByteArray(4)))

    private val talkReply = spoken("X-Transcript" to "what%27s%20the%20weather", "X-Answer" to "Mild%20and%20dry")

    private fun disc() = compose.onNodeWithContentDescription("Talk")

    // Waits for a line containing text, scrolling the lazy list to it if it is composed off screen.
    private fun shows(text: String): SemanticsNodeInteraction {
        val m = hasText(text, substring = true)
        compose.waitUntil(5_000) {
            compose.onAllNodes(m).fetchSemanticsNodes().isNotEmpty() ||
                runCatching { compose.onNode(hasScrollToIndexAction()).performScrollToNode(m) }.isSuccess
        }
        return compose.onNode(m)
    }

    // The list is lazy: scroll the item into view first.
    private fun click(text: String) {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
        compose.onNodeWithText(text).performClick()
    }

    private fun talk() {
        disc().performClick()
        shows("Listening")
        disc().performClick()
        shows("Thinking…")
    }

    @Test fun tapStartsListeningAndSecondTapSends() {
        open()
        disc().performClick()
        shows("Listening")
        disc().performClick()
        shows("Thinking…")
        answer(talkReply)
        shows("Mild and dry")
        shows("You said “what's the weather”")
        assertEquals("/talk", sends.single().first.path)
    }

    @Test fun handoffSummaryListensForTheYesNo() {
        open()
        talk()
        answer(spoken("X-Transcript" to "close%20BEE-279", "X-Answer" to "I%27ll%20move%20it%20to%20Done.", "X-Confirm" to "1"))
        shows("Listening") // after the summary plays, without a tap
        disc().performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); sends.size == 2 } // the clip read resumes on main
        assertEquals("/talk", sends[1].first.path)
        answer(talkReply) // an ordinary reply: no further listening
        shows("Mild and dry")
        assertEquals(2, sends.size)
    }

    @Test fun holdRecordsAndReleaseSends() {
        open()
        disc().performTouchInput { down(center) }
        shows("Listening")
        disc().performTouchInput { advanceEventTime(600); up() }
        shows("Thinking…")
    }

    @Test fun problemShownInPlainWordsWithRetry() {
        open()
        talk()
        answer(Result.failure(ConnectException("failed to connect to /10.0.2.2 (port 8080)")))
        shows("Can't reach the server")
        shows("Check the phone is nearby")
        compose.onAllNodes(hasText("java.", substring = true)).assertCountEquals(0)
        click("Try again")
        compose.waitUntil(5_000) { sends.size == 2 }
        assertEquals("/talk", sends[1].first.path)
    }

    @Test fun tapWhileSpeakingStopsPlayback() {
        playUntilStopped = true
        open()
        talk()
        answer(talkReply)
        shows("Speaking · tap to stop")
        disc().performClick()
        shows("Answer")
        compose.waitUntil(5_000) { playCancelled }
    }

    @Test fun replayFollowsAnAnswer() {
        open()
        talk()
        answer(talkReply)
        shows("Mild and dry")
        click("Replay")
        compose.waitUntil(5_000) { plays == 2 }
    }

    @Test fun diagnosticsReachableFromTheChip() {
        open()
        talk()
        answer(Result.failure(SocketTimeoutException("timeout")))
        shows("The server took too long")
        compose.onAllNodes(hasText("SocketTimeoutException", substring = true)).assertCountEquals(0)
        click("Connection")
        shows(PH)
        shows("SocketTimeoutException") // the raw detail lives here only
        click("Ping")
        shows("200 pong · phone")
        click("Back")
        shows("The server took too long")
    }

    @Test fun firstTalkAsksForTheMic() {
        open(mic = false)
        disc().performClick()
        shows("Allow")
        shows("It only listens while you talk.")
        assertEquals(0, sends.size)
    }

    @Test fun pushedMessageShowsAsAMessage() {
        open()
        compose.runOnIdle { vm.message(ctx, "0".repeat(32)) }
        shows("Getting your message…")
        answer(spoken("X-Text" to "Build%20finished"))
        shows("New message")
        shows("Build finished")
        assertEquals("/message/" + "0".repeat(32), sends.single().first.path)
        click("Answer") // tap to start, then the disc's tap sends
        shows("Listening")
        disc().performClick()
        shows("Thinking…")
        assertEquals("/talk", sends[1].first.path)
    }

    // The labelled Talk button after an answer keeps hold-to-talk: it stays under the finger until release.
    @Test fun holdOnTheTalkButtonRecordsAndReleaseSends() {
        open()
        talk()
        answer(talkReply)
        shows("Mild and dry")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Talk"))
        disc().performTouchInput { down(center) } // the button, labelled Talk: the disc is gone after an answer
        shows("Listening")
        // Still the button, not the disc, under the finger.
        compose.onNodeWithContentDescription("Release to send").performTouchInput { advanceEventTime(600); up() }
        shows("Thinking…")
        assertEquals(2, sends.size)
    }

    @Test fun aMessageWithoutAudioOffersNoReplay() {
        open()
        talk()
        answer(talkReply)
        shows("Mild and dry")
        compose.runOnIdle { vm.message(ctx, "0".repeat(32)) }
        answer(Result.success(Response(503, mapOf("X-Text" to "Build%20finished"), "no voice".toByteArray())))
        shows("Build finished")
        assertTrue(runCatching { compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Replay")) }.isFailure)
        compose.runOnIdle { vm.replay() }
        compose.waitForIdle()
        assertEquals(1, plays)
    }

    @Test fun leavingMidRecordingSendsNothing() {
        open()
        disc().performTouchInput { down(center) }
        shows("Listening")
        disc().performTouchInput { advanceEventTime(600); cancel() } // the system cancels the press as the app leaves
        shows("Listening")
        compose.runOnIdle { vm.discard() } // MainActivity.onStop
        shows("Tap or hold to talk")
        assertEquals(0, sends.size)
    }

    @Test fun tooLongOffersTalkNotRetry() {
        open()
        talk()
        answer(Result.success(Response(413, emptyMap(), "too long".toByteArray())))
        shows("That was too long")
        assertTrue(runCatching { compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Try again")) }.isFailure)
        click("Talk")
        shows("Listening")
        assertEquals(1, sends.size)
    }

    @Test fun talkCutsShortAPing() {
        pingHangs = true
        open()
        click("Connection")
        click("Ping")
        shows("Checking…")
        click("Back")
        disc().performClick()
        shows("Listening")
    }

    @Test fun noNotificationAskAtLaunch() {
        open()
        compose.waitForIdle()
        scenario!!.onActivity { assertNull(shadowOf(it).lastRequestedPermission) }
    }

    @Test fun missedPushAsksForNotificationsOnNextOpen() {
        notePushMissed(ctx)
        open()
        compose.waitForIdle()
        scenario!!.onActivity {
            assertTrue(Manifest.permission.POST_NOTIFICATIONS in shadowOf(it).lastRequestedPermission.requestedPermissions)
        }
    }
}
