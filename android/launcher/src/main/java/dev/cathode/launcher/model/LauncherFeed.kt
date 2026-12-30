package dev.cathode.launcher.model

import dev.cathode.launcher.data.JsonValue
import dev.cathode.launcher.data.StrictJson
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Locale

data class LauncherCard(
    val id: String,
    val title: String,
    val mediaType: String? = null,
    val tmdbId: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val packageName: String? = null,
    val artId: String? = null,
    val progress: Int? = null,
    val remainingMs: Long? = null,
    val label: String? = null,
    val date: String? = null,
    val bucket: String? = null,
    val available: Boolean = true,
)

data class LauncherFeed(
    val version: Int = 1,
    val updatedAtMs: Long = 0L,
    val continueWatching: List<LauncherCard> = emptyList(),
    val upcomingCalendar: List<LauncherCard> = emptyList(),
) {
    fun referencedArtIds(): Set<String> {
        val ids = HashSet<String>()
        for (card in continueWatching) card.artId?.let(ids::add)
        for (card in upcomingCalendar) card.artId?.let(ids::add)
        return ids
    }

    fun isEmpty(): Boolean = continueWatching.isEmpty() && upcomingCalendar.isEmpty()
}

object LauncherFeedParser {
    const val MAX_CARDS_PER_LIST = 40
    const val MAX_TITLE_LENGTH = 200
    const val MAX_LABEL_LENGTH = 40

    val ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
    val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    private val MEDIA_TYPES = setOf("tv", "movie")
    private val BUCKETS = setOf("available_now", "this_week", "coming_soon")

    fun parse(raw: String): LauncherFeed? {
        val root = StrictJson.parse(raw) as? JsonValue.Obj ?: return null
        val version = (root["version"] as? JsonValue.Num)?.toIntOrNull() ?: 1
        val updatedAtMs = (root["updated_at_ms"] as? JsonValue.Num)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

        val cw = parseCardList(root["continue_watching"], isContinue = true) ?: return null
        val upcoming = parseCardList(root["upcoming_calendar"], isContinue = false) ?: return null

        return LauncherFeed(
            version = version,
            updatedAtMs = updatedAtMs,
            continueWatching = cw,
            upcomingCalendar = sortUpcoming(upcoming),
        )
    }

    private fun parseCardList(element: JsonValue?, isContinue: Boolean): List<LauncherCard>? {
        if (element == null || element is JsonValue.Null) return emptyList()
        val array = element as? JsonValue.Arr ?: return null
        if (array.items.size > MAX_CARDS_PER_LIST) return null

        val result = ArrayList<LauncherCard>(array.items.size)
        val seenIds = HashSet<String>(array.items.size)
        for (item in array.items) {
            val obj = item as? JsonValue.Obj ?: continue
            val id = string(obj, "id") ?: continue
            if (!ID_REGEX.matches(id) || !seenIds.add(id)) continue
            val title = string(obj, "title")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TITLE_LENGTH }
                ?: continue

            val mediaType = string(obj, "media_type")?.takeIf { it in MEDIA_TYPES }
            val tmdbId = int(obj, "tmdb_id")?.takeIf { it >= 0 }
            val season = int(obj, "season")?.takeIf { it in 0..10_000 }
            val episode = int(obj, "episode")?.takeIf { it in 0..100_000 }
            val packageName = string(obj, "packageName")?.trim()?.takeIf {
                it.length <= 256 && PACKAGE_NAME_REGEX.matches(it)
            }
            val artId = string(obj, "art_id")?.takeIf { ID_REGEX.matches(it) }
            val progress = int(obj, "progress")?.takeIf { it in 0..100 }
            val remainingMs = long(obj, "remaining_ms")?.takeIf { it >= 0L }
            val label = string(obj, "label")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_LABEL_LENGTH }
            val date = string(obj, "date")?.takeIf { parseIsoDate(it) != null }
            val bucket = string(obj, "bucket")?.takeIf { it in BUCKETS }
            val available = if (isContinue) {
                true
            } else {
                (obj["available"] as? JsonValue.Bool)?.value ?: (bucket == "available_now")
            }

            result.add(
                LauncherCard(
                    id = id,
                    title = title,
                    mediaType = mediaType,
                    tmdbId = tmdbId,
                    season = season,
                    episode = episode,
                    packageName = packageName,
                    artId = artId,
                    progress = progress,
                    remainingMs = remainingMs,
                    label = label,
                    date = date,
                    bucket = bucket,
                    available = available,
                ),
            )
        }
        return result
    }

    fun sortUpcoming(cards: List<LauncherCard>): List<LauncherCard> {
        if (cards.size <= 1) return cards
        return cards.withIndex()
            .sortedWith(
                compareBy<IndexedValue<LauncherCard>>(
                    { bucketRank(it.value) },
                    { it.value.date ?: "9999-99-99" },
                    { it.index },
                ),
            )
            .map { it.value }
    }

    private fun bucketRank(card: LauncherCard): Int {
        return when {
            card.bucket == "available_now" -> 0
            card.available -> 0
            card.bucket == "this_week" -> 1
            card.bucket == "coming_soon" -> 2
            else -> 3
        }
    }

    fun parseIsoDate(raw: String?): LocalDate? {
        if (raw == null || raw.length != 10) return null
        return try {
            LocalDate.parse(raw)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun string(obj: JsonValue.Obj, key: String): String? =
        (obj[key] as? JsonValue.Str)?.value

    private fun long(obj: JsonValue.Obj, key: String): Long? =
        (obj[key] as? JsonValue.Num)?.toLongOrNull()

    private fun int(obj: JsonValue.Obj, key: String): Int? =
        (obj[key] as? JsonValue.Num)?.toIntOrNull()
}

object CardFormatter {
    private val MONTH_DAY = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val FULL_DATE = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
    private val DAY_OF_WEEK = DateTimeFormatter.ofPattern("EEE", Locale.US)

    fun episodeCode(card: LauncherCard): String? {
        val s = card.season ?: return null
        val e = card.episode ?: return null
        return "S${s}E${e}"
    }

    fun formatRemaining(remainingMs: Long?): String? {
        if (remainingMs == null || remainingMs <= 0L) return null
        val totalMinutes = remainingMs / 60_000L
        return when {
            totalMinutes < 1L -> "<1m left"
            totalMinutes < 60L -> "${totalMinutes}m left"
            else -> {
                val hours = totalMinutes / 60L
                val minutes = totalMinutes % 60L
                if (minutes == 0L) "${hours}h left" else "${hours}h ${minutes}m left"
            }
        }
    }

    fun continueSubtitle(card: LauncherCard): String {
        val remaining = formatRemaining(card.remainingMs)
        val rawLabel = card.label?.trim()?.takeIf { it.isNotEmpty() }
        if (rawLabel != null) {
            return if (remaining != null && !rawLabel.contains("left", ignoreCase = true)) {
                "$rawLabel · $remaining"
            } else {
                rawLabel
            }
        }
        val parts = ArrayList<String>(2)
        episodeCode(card)?.let(parts::add)
        remaining?.let(parts::add)
        if (parts.isNotEmpty()) return parts.joinToString(" · ")
        card.progress?.let { return "$it% watched" }
        return if (card.mediaType == "movie") "Movie" else "Continue"
    }

    fun calendarPill(card: LauncherCard, today: LocalDate = LocalDate.now()): String {
        val parsedDate = LauncherFeedParser.parseIsoDate(card.date)
        if (card.available) {
            return when {
                parsedDate == today && card.bucket == "available_now" -> "TONIGHT"
                card.bucket == "available_now" -> "NOW"
                parsedDate == today -> "TODAY"
                else -> "AVAILABLE"
            }
        }
        if (parsedDate != null) {
            val days = ChronoUnit.DAYS.between(today, parsedDate)
            return when {
                days == 0L -> "TONIGHT"
                days == 1L -> "TOMORROW"
                days in 2L..6L -> parsedDate.format(DAY_OF_WEEK).uppercase(Locale.US)
                else -> parsedDate.format(MONTH_DAY).uppercase(Locale.US)
            }
        }
        return when (card.bucket) {
            "available_now" -> "NOW"
            "this_week" -> "THIS WEEK"
            "coming_soon" -> "SOON"
            else -> "UPCOMING"
        }
    }

    fun calendarSubtitle(card: LauncherCard): String {
        val rawLabel = card.label?.trim()?.takeIf { it.isNotEmpty() }
        if (rawLabel != null) return rawLabel
        episodeCode(card)?.let { return it }
        return when (card.mediaType) {
            "movie" -> if (card.available) "Movie · Watch now" else "Movie"
            "tv" -> if (card.available) "New episode" else "Upcoming episode"
            else -> if (card.available) "Available now" else "Upcoming release"
        }
    }

    fun fullReleaseDate(card: LauncherCard): String? {
        val parsed = LauncherFeedParser.parseIsoDate(card.date) ?: return null
        return parsed.format(FULL_DATE)
    }

    fun detailsMeta(card: LauncherCard): String {
        val parts = ArrayList<String>(4)
        when (card.mediaType) {
            "tv" -> parts.add("TV Series")
            "movie" -> parts.add("Movie")
        }
        episodeCode(card)?.let(parts::add)
        card.label?.trim()?.takeIf { it.isNotEmpty() && it != episodeCode(card) }?.let(parts::add)
        fullReleaseDate(card)?.let(parts::add)
        return parts.joinToString(" · ")
    }
}
