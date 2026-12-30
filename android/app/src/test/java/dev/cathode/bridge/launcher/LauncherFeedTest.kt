package dev.cathode.bridge.launcher

import dev.cathode.bridge.accessibility.ScreenshotOutcome
import dev.cathode.bridge.config.TokenGenerator
import dev.cathode.bridge.model.AccessibilityBridgeEvent
import dev.cathode.bridge.model.NodeAction
import dev.cathode.bridge.model.PlaybackStateDto
import dev.cathode.bridge.model.TreeNodeDto
import dev.cathode.bridge.server.BridgeBackend
import dev.cathode.bridge.server.configureBridgeModule
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

class LauncherFeedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val token = TokenGenerator.generate()
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
    private val jpegB64 = Base64.getEncoder().encodeToString(jpeg)

    private class Backend : BridgeBackend {
        override suspend fun getTree(focusOnly: Boolean, afterKey: Boolean): List<TreeNodeDto> = emptyList()
        override suspend fun performAction(id: String, action: NodeAction, value: Float?) = false
        override suspend fun launchApp(target: String) = false
        override suspend fun captureScreenshot(maxWidth: Int?): ScreenshotOutcome = ScreenshotOutcome.Unavailable("n/a")
        override suspend fun getPlayback() = PlaybackStateDto(available = false)
        override suspend fun seekTo(positionMs: Long) = false
        override val events: SharedFlow<AccessibilityBridgeEvent> = MutableSharedFlow()
    }

    private fun feedJson(extraCard: String = "", artwork: String = "\"a1\":\"$jpegB64\"") = """
        {"continue_watching":[
          {"id":"tv_123_1_2","title":"Show S1E2","media_type":"tv","tmdb_id":123,"season":1,"episode":2,
           "packageName":"com.nuvio.tv","uri":"nuvio://play/123","macro":"resume_show","art_id":"a1",
           "progress":42,"remaining_ms":1800000,"label":"Up Next"}$extraCard],
         "upcoming_calendar":[
          {"id":"movie_9","title":"Film","media_type":"movie","tmdb_id":9,"date":"2026-01-14","bucket":"coming_soon","available":false},
          {"id":"tv_5_2_1","title":"Tonight","date":"2026-12-29","bucket":"available_now","uri":"javascript:alert(1)"}],
         "artwork":{$artwork}}
    """.trimIndent()

    private fun validate(raw: String) = LauncherFeedValidator.validate(raw, nowMs = 1_000L)

    @Test
    fun validFeedNormalizesAndDropsBadOptionalFields() {
        val ok = validate(feedJson()) as FeedValidation.Ok
        val f = ok.value.feed
        assertEquals(1, f.continueWatching.size)
        assertTrue(f.continueWatching[0].available)
        assertEquals("nuvio://play/123", f.continueWatching[0].uri)
        assertFalse(f.upcomingCalendar[0].available)
        // javascript: uri dropped; available derived from bucket.
        assertNull(f.upcomingCalendar[1].uri)
        assertTrue(f.upcomingCalendar[1].available)
        assertEquals(1, ok.value.droppedFields)
        assertEquals(1, ok.value.artwork.size)
    }

    @Test
    fun rejectsUnsafeIdsDuplicatesAndBadArtwork() {
        fun err(raw: String) = (validate(raw) as FeedValidation.Invalid).error
        assertEquals("invalid_card_id", err("""{"continue_watching":[{"id":"../etc","title":"x"}]}"""))
        assertEquals("invalid_card_id", err("""{"continue_watching":[{"id":"a b","title":"x"}]}"""))
        assertEquals("duplicate_card_id", err("""{"continue_watching":[{"id":"a","title":"x"},{"id":"a","title":"y"}]}"""))
        assertEquals("invalid_card_title", err("""{"continue_watching":[{"id":"a"}]}"""))
        assertEquals("invalid_art_id", err("""{"artwork":{"../x":"$jpegB64"}}"""))
        assertEquals("artwork_not_jpeg", err("""{"artwork":{"x":"${Base64.getEncoder().encodeToString("hello world".toByteArray())}"}}"""))
        assertEquals("invalid_json", err("nope"))
        val many = (1..41).joinToString(",") { """{"id":"c$it","title":"t"}""" }
        assertEquals("too_many_cards", err("""{"continue_watching":[$many]}"""))
    }

    @Test
    fun duplicateIdAcrossListsPrefersContinueWatching() {
        val raw = """{"continue_watching":[{"id":"x","title":"cw","macro":"m1"}],"upcoming_calendar":[{"id":"x","title":"cal","available":true}]}"""
        val f = (validate(raw) as FeedValidation.Ok).value.feed
        assertEquals("cw", f.findCard("x")?.title)
        assertNull(f.findCard("missing"))
    }

    @Test
    fun invalidOptionalNumericsAreDropped() {
        val raw = """{"continue_watching":[{"id":"x","title":"t","progress":101,"remaining_ms":-5,"macro":"bad;rm","date":"2026-13-45","bucket":"soon"}]}"""
        val ok = validate(raw) as FeedValidation.Ok
        val c = ok.value.feed.continueWatching.single()
        assertNull(c.progress); assertNull(c.remainingMs); assertNull(c.macro); assertNull(c.date); assertNull(c.bucket)
        assertEquals(5, ok.value.droppedFields)
    }

    @Test
    fun storePersistsPrunesAndHidesPrivateFields() {
        val store = LauncherFeedStore(tmp.newFolder("launcher"))
        val ok = validate(feedJson()) as FeedValidation.Ok
        store.save(ok.value)
        assertNotNull(store.artFile("a1"))
        assertNull(store.artFile("../feed"))
        val first = store.currentSnapshot()
        val publicJson = first.publicJson
        assertFalse(publicJson.contains("nuvio://"))
        assertFalse(publicJson.contains("resume_show"))
        assertTrue(publicJson.contains("tv_123_1_2"))

        // Reload from disk keeps private fields for resume.
        val reloaded = LauncherFeedStore(tmp.root.resolve("launcher"))
        assertEquals("resume_show", reloaded.current()?.findCard("tv_123_1_2")?.macro)

        // New feed without art reference prunes art a1.
        val next = validate("""{"continue_watching":[{"id":"z","title":"z"}]}""") as FeedValidation.Ok
        store.save(ValidatedFeed(next.value.feed.copy(updatedAtMs = first.feed!!.updatedAtMs), emptyMap(), 0))
        assertFalse(first.etag == store.currentSnapshot().etag)
        assertTrue(first.publicJson.contains("tv_123_1_2"))
        assertNull(store.artFile("a1"))
    }

    @Test
    fun putRequiresBearerJsonAndSizeBound() = testApplication {
        val store = LauncherFeedStore(tmp.newFolder("p"))
        application { configureBridgeModule(backend = Backend(), tokenProvider = { token }, feedStore = store) }
        assertEquals(HttpStatusCode.Unauthorized, client.put("/launcher/feed") {
            contentType(ContentType.Application.Json); setBody(feedJson())
        }.status)
        assertEquals(HttpStatusCode.UnsupportedMediaType, client.put("/launcher/feed") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Text.Plain); setBody(feedJson())
        }.status)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.put("/launcher/feed") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("x".repeat(LauncherFeedValidator.MAX_BODY_BYTES + 10))
        }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/launcher/feed") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json); setBody("{bad")
        }.status)
        val ok = client.put("/launcher/feed") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json); setBody(feedJson())
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertTrue(ok.bodyAsText().contains("\"continue_watching\":1"))
        assertNotNull(store.current()?.findCard("tv_123_1_2"))
        // GET is not exposed on the authenticated listener, with or without auth; other routes stay protected.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/launcher/feed").status)
        assertEquals(HttpStatusCode.MethodNotAllowed, client.get("/launcher/feed") { header(HttpHeaders.Authorization, "Bearer $token") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/launch").status)
    }

    @Test
    fun putWithoutStoreIsUnavailable() = testApplication {
        application { configureBridgeModule(backend = Backend(), tokenProvider = { token }, feedStore = null) }
        assertEquals(HttpStatusCode.ServiceUnavailable, client.put("/launcher/feed") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json); setBody(feedJson())
        }.status)
    }

    @Test
    fun loopbackServerServesOnlyReadRoutesAndNoPrivateFields() = testApplication {
        val store = LauncherFeedStore(tmp.newFolder("l"))
        store.save((validate(feedJson()) as FeedValidation.Ok).value)
        application { configureLauncherFeedModule(store, 8766) }
        val h = { b: io.ktor.client.request.HttpRequestBuilder -> b.header(HttpHeaders.Host, "127.0.0.1:8766") }
        val feed = client.get("/launcher/feed") { h(this) }
        assertEquals(HttpStatusCode.OK, feed.status)
        assertFalse(feed.bodyAsText().contains("nuvio://"))
        val etag = feed.headers[HttpHeaders.ETag]!!
        assertEquals(HttpStatusCode.NotModified, client.get("/launcher/feed") { h(this); header(HttpHeaders.IfNoneMatch, etag) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/launcher/feed") { header(HttpHeaders.Host, "evil.example") }.status)
        val art = client.get("/launcher/art/a1") { h(this) }
        assertEquals(HttpStatusCode.OK, art.status)
        assertEquals("image/jpeg", art.headers[HttpHeaders.ContentType])
        assertEquals(HttpStatusCode.NotFound, client.get("/launcher/art/nope") { h(this) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/launcher/art/..%2Ffeed.json") { h(this) }.status)
        assertEquals(HttpStatusCode.NotFound, client.put("/launcher/feed") { h(this); setBody(feedJson()) }.status.let { if (it == HttpStatusCode.MethodNotAllowed) HttpStatusCode.NotFound else it })
        assertEquals(HttpStatusCode.NotFound, client.get("/tree") { h(this) }.status)
    }

    @Test
    fun resumeOrderViewThenMacroThenPackage() {
        fun card(uri: String? = "nuvio://x", macro: String? = "m", pkg: String? = "com.a.b", available: Boolean = true) =
            LauncherCard(id = "c", title = "t", uri = uri, macro = macro, packageName = pkg, available = available)
        val calls = ArrayList<String>()
        fun run(c: LauncherCard?, view: Boolean, macro: Boolean, pkg: Boolean): ResumeOutcome {
            calls.clear()
            return LauncherResume.resume(c,
                { _, _ -> calls += "view"; view }, { calls += "macro"; macro }, { calls += "pkg"; pkg })
        }
        assertEquals(ResumeOutcome.VIEW, run(card(), true, true, true))
        assertEquals(listOf("view"), calls)
        assertEquals(ResumeOutcome.MACRO_EVENT, run(card(), false, true, true))
        assertEquals(listOf("view", "macro"), calls)
        assertEquals(ResumeOutcome.PACKAGE, run(card(), false, false, true))
        assertEquals(ResumeOutcome.PACKAGE, run(card(uri = null, macro = null), true, true, true))
        assertEquals(listOf("pkg"), calls)
        assertEquals(ResumeOutcome.FAILED, run(card(), false, false, false))
        assertEquals(ResumeOutcome.NOT_AVAILABLE, run(card(available = false), true, true, true))
        assertTrue(calls.isEmpty())
        assertEquals(ResumeOutcome.UNKNOWN_CARD, run(null, true, true, true))
    }
}
