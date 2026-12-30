package dev.cathode.launcher

import dev.cathode.launcher.model.CardFormatter
import dev.cathode.launcher.model.LauncherCard
import dev.cathode.launcher.model.LauncherFeedParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class LauncherFeedTest {

    @Test
    fun parsesValidFeedDeduplicatesAndSortsCalendar() {
        val raw = """
            {
              "version": 1,
              "updated_at_ms": 1700000000123,
              "continue_watching": [
                {
                  "id": "cw-1",
                  "title": "Severance",
                  "media_type": "tv",
                  "tmdb_id": 95396,
                  "season": 2,
                  "episode": 4,
                  "packageName": "com.nuvio.tv",
                  "uri": "nuvio://should-be-ignored",
                  "macro": "resume_show",
                  "art_id": "art_sev_s2",
                  "progress": 62,
                  "remaining_ms": 1440000
                },
                {
                  "id": "cw-1",
                  "title": "Duplicate Id"
                },
                {
                  "id": "bad/id",
                  "title": "Invalid Id"
                },
                {
                  "id": "cw-2",
                  "title": "Dune: Part Two",
                  "media_type": "movie",
                  "progress": 110,
                  "remaining_ms": -5,
                  "packageName": "not a package",
                  "art_id": "../evil"
                }
              ],
              "upcoming_calendar": [
                {
                  "id": "cal-soon",
                  "title": "Coming Later",
                  "media_type": "movie",
                  "date": "2027-01-14",
                  "bucket": "coming_soon",
                  "available": false
                },
                {
                  "id": "cal-week",
                  "title": "This Week Show",
                  "media_type": "tv",
                  "season": 1,
                  "episode": 3,
                  "date": "2027-01-02",
                  "bucket": "this_week"
                },
                {
                  "id": "cal-now",
                  "title": "Tonight Drop",
                  "media_type": "tv",
                  "season": 2,
                  "episode": 1,
                  "date": "2026-12-29",
                  "bucket": "available_now"
                }
              ]
            }
        """.trimIndent()

        val feed = LauncherFeedParser.parse(raw)
        assertNotNull(feed)
        feed!!

        assertEquals(1, feed.version)
        assertEquals(1700000000123L, feed.updatedAtMs)
        assertEquals(2, feed.continueWatching.size)

        val sev = feed.continueWatching[0]
        assertEquals("cw-1", sev.id)
        assertEquals("Severance", sev.title)
        assertEquals("com.nuvio.tv", sev.packageName)
        assertEquals("art_sev_s2", sev.artId)
        assertEquals(62, sev.progress)
        assertTrue(sev.available)

        val dune = feed.continueWatching[1]
        assertEquals("cw-2", dune.id)
        assertNull(dune.progress)
        assertNull(dune.remainingMs)
        assertNull(dune.packageName)
        assertNull(dune.artId)

        assertEquals(
            listOf("cal-now", "cal-week", "cal-soon"),
            feed.upcomingCalendar.map { it.id },
        )
        assertTrue(feed.upcomingCalendar[0].available)
        assertFalse(feed.upcomingCalendar[1].available)
        assertFalse(feed.upcomingCalendar[2].available)
        assertEquals(setOf("art_sev_s2"), feed.referencedArtIds())
    }

    @Test
    fun rejectsInvalidRootOrOversizedCardArray() {
        assertNull(LauncherFeedParser.parse("[]"))
        assertNull(LauncherFeedParser.parse("{\"continue_watching\": \"nope\"}"))

        val manyCards = (1..41).joinToString(",") { """{"id":"c$it","title":"Show $it"}""" }
        assertNull(LauncherFeedParser.parse("""{"continue_watching":[$manyCards]}"""))
    }

    @Test
    fun formatsContinueSubtitlesAndRemainingTime() {
        assertEquals("<1m left", CardFormatter.formatRemaining(45_000L))
        assertEquals("24m left", CardFormatter.formatRemaining(24 * 60_000L))
        assertEquals("1h left", CardFormatter.formatRemaining(60 * 60_000L))
        assertEquals("1h 12m left", CardFormatter.formatRemaining(72 * 60_000L))
        assertNull(CardFormatter.formatRemaining(0L))

        val epCard = LauncherCard(
            id = "a",
            title = "Severance",
            season = 2,
            episode = 4,
            remainingMs = 24 * 60_000L,
        )
        assertEquals("S2E4 · 24m left", CardFormatter.continueSubtitle(epCard))

        val labelCard = LauncherCard(
            id = "b",
            title = "Severance",
            label = "Part 1",
            remainingMs = 15 * 60_000L,
        )
        assertEquals("Part 1 · 15m left", CardFormatter.continueSubtitle(labelCard))

        val labelWithLeft = LauncherCard(
            id = "c",
            title = "Severance",
            label = "10m left",
            remainingMs = 10 * 60_000L,
        )
        assertEquals("10m left", CardFormatter.continueSubtitle(labelWithLeft))

        val pctOnly = LauncherCard(id = "d", title = "Movie", progress = 40)
        assertEquals("40% watched", CardFormatter.continueSubtitle(pctOnly))
    }

    @Test
    fun formatsCalendarPillsAndDetailsMeta() {
        val today = LocalDate.of(2026, 12, 29) // Tuesday

        assertEquals(
            "TONIGHT",
            CardFormatter.calendarPill(
                LauncherCard("1", "A", date = "2026-12-29", bucket = "available_now", available = true),
                today,
            ),
        )
        assertEquals(
            "NOW",
            CardFormatter.calendarPill(
                LauncherCard("2", "B", date = "2026-12-28", bucket = "available_now", available = true),
                today,
            ),
        )
        assertEquals(
            "TOMORROW",
            CardFormatter.calendarPill(
                LauncherCard("3", "C", date = "2026-12-30", bucket = "this_week", available = false),
                today,
            ),
        )
        assertEquals(
            "FRI",
            CardFormatter.calendarPill(
                LauncherCard("4", "D", date = "2027-01-01", bucket = "this_week", available = false),
                today,
            ),
        )
        assertEquals(
            "JAN 14",
            CardFormatter.calendarPill(
                LauncherCard("5", "E", date = "2027-01-14", bucket = "coming_soon", available = false),
                today,
            ),
        )
        assertEquals(
            "SOON",
            CardFormatter.calendarPill(
                LauncherCard("6", "F", bucket = "coming_soon", available = false),
                today,
            ),
        )

        val metaCard = LauncherCard(
            id = "7",
            title = "Show",
            mediaType = "tv",
            season = 3,
            episode = 2,
            label = "Digital Release",
            date = "2027-01-14",
            available = false,
        )
        assertEquals("TV Series · S3E2 · Digital Release · Jan 14, 2027", CardFormatter.detailsMeta(metaCard))
    }
}
