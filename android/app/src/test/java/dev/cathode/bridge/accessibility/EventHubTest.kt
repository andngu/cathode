package dev.cathode.bridge.accessibility

import dev.cathode.bridge.launcher.LauncherCard
import dev.cathode.bridge.model.AccessibilityBridgeEvent
import dev.cathode.bridge.server.BridgeJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EventHubTest {

    @Test
    fun launcherResumeCarriesEpisodeMetadataWithoutPrivateTargets() = runTest {
        val hub = EventHub(clockMs = { 42L })
        val events = mutableListOf<AccessibilityBridgeEvent>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.events.take(1).toList(events)
        }
        val card = LauncherCard(
            id = "tv_123_1_7", title = "Show", season = 1, episode = 7,
            uri = "app://show/123", macro = "resume",
        )
        assertTrue(hub.publish(EventHub.TYPE_LAUNCHER_RESUME, text = card.macro, media = card))
        job.join()
        assertEquals("launcher.resume", events.single().type)
        assertEquals("resume", events.single().text)
        assertEquals(card.copy(uri = null, macro = null), events.single().media)
    }

    @Test
    fun goodnightAndUserActivityEmitExactTypesWithoutKeyOrScreenContent() = runTest {
        val hub = EventHub(clockMs = { 99L })
        val events = mutableListOf<AccessibilityBridgeEvent>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.events.take(2).toList(events)
        }
        val leakedCard = LauncherCard(id = "secret", title = "Private", uri = "app://x", macro = "m")

        assertTrue(
            hub.publish(
                type = EventHub.TYPE_REMOTE_GOODNIGHT,
                packageName = "com.example",
                className = "SecretActivity",
                windowId = 7,
                text = "KEYCODE_PROG_BLUE",
                contentDescription = "desc",
                media = leakedCard,
            ),
        )
        assertTrue(
            hub.publish(
                type = EventHub.TYPE_USER_ACTIVITY,
                packageName = "com.example",
                className = "SecretActivity",
                windowId = 7,
                text = "KEYCODE_DPAD_DOWN",
                contentDescription = "desc",
                media = leakedCard,
            ),
        )
        job.join()

        assertEquals(
            """{"type":"remote.goodnight","timestampMs":99}""",
            BridgeJson.instance.encodeToString(events[0]),
        )
        assertEquals(
            """{"type":"user.activity","timestampMs":99}""",
            BridgeJson.instance.encodeToString(events[1]),
        )
    }

    @Test
    fun forwardsOnlyAllowedEventsAndCoalescesContentChangedBursts() = runTest {
        var now = 1_000L
        val hub = EventHub(contentChangedMinIntervalMs = 150L, clockMs = { now })

        val received = mutableListOf<String>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.events.take(4).toList().forEach { received.add(it.type) }
        }

        // Unlisted event ignored
        assertFalse(hub.publish("TYPE_VIEW_CLICKED", packageName = "com.example"))

        // Window state & focus events pass through immediately
        assertTrue(hub.publish(EventHub.TYPE_WINDOW_STATE_CHANGED, packageName = "com.tv", windowId = 1))
        assertTrue(hub.publish(EventHub.TYPE_VIEW_FOCUSED, packageName = "com.tv", windowId = 1))

        // First content change passes; rapid repeat within 150ms coalesced
        assertTrue(hub.publish(EventHub.TYPE_WINDOW_CONTENT_CHANGED, packageName = "com.tv", windowId = 1))
        now += 50L
        assertFalse(hub.publish(EventHub.TYPE_WINDOW_CONTENT_CHANGED, packageName = "com.tv", windowId = 1))

        // After interval elapses, next content change passes
        now += 110L
        assertTrue(hub.publish(EventHub.TYPE_WINDOW_CONTENT_CHANGED, packageName = "com.tv", windowId = 1))

        job.join()
        assertEquals(
            listOf(
                EventHub.TYPE_WINDOW_STATE_CHANGED,
                EventHub.TYPE_VIEW_FOCUSED,
                EventHub.TYPE_WINDOW_CONTENT_CHANGED,
                EventHub.TYPE_WINDOW_CONTENT_CHANGED,
            ),
            received,
        )
    }

    @Test
    fun truncatesOversizedEventStrings() = runTest {
        val hub = EventHub(clockMs = { 42L })
        var capturedText: String? = null
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.events.take(1).collect { capturedText = it.text }
        }

        val longText = "x".repeat(EventHub.MAX_EVENT_TEXT_LENGTH + 100)
        assertTrue(hub.publish(EventHub.TYPE_VIEW_FOCUSED, text = longText))

        job.join()
        assertEquals(EventHub.MAX_EVENT_TEXT_LENGTH, capturedText?.length)
    }

    @Test
    fun coalescesSameStatePlaybackEventsButEmitsTransitionsImmediately() = runTest {
        var now = 2_000L
        val hub = EventHub(playbackChangedMinIntervalMs = 50L, clockMs = { now })

        val received = mutableListOf<String?>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.events.take(3).toList().forEach { received.add(it.text) }
        }

        assertTrue(hub.publish(EventHub.TYPE_PLAYBACK_CHANGED, packageName = "com.nuvio.tv", text = "playing"))
        now += 10L
        assertFalse(hub.publish(EventHub.TYPE_PLAYBACK_CHANGED, packageName = "com.nuvio.tv", text = "playing"))
        assertTrue(hub.publish(EventHub.TYPE_PLAYBACK_CHANGED, packageName = "com.nuvio.tv", text = "paused"))
        now += 60L
        assertTrue(hub.publish(EventHub.TYPE_PLAYBACK_CHANGED, packageName = "com.nuvio.tv", text = "paused"))

        job.join()
        assertEquals(listOf("playing", "paused", "paused"), received)
    }
}
