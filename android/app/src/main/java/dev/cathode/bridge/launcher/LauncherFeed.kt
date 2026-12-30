package dev.cathode.bridge.launcher

import dev.cathode.bridge.model.IntentRequestDto
import dev.cathode.bridge.accessibility.IntentLauncher
import dev.cathode.bridge.server.BridgeHttpServer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.Base64

/** Card as persisted on disk (includes private resume fields: uri, macro). */
@Serializable
data class LauncherCard(
    val id: String,
    val title: String,
    @SerialName("media_type") val mediaType: String? = null,
    @SerialName("tmdb_id") val tmdbId: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val packageName: String? = null,
    val uri: String? = null,
    val macro: String? = null,
    @SerialName("art_id") val artId: String? = null,
    val progress: Int? = null,
    @SerialName("remaining_ms") val remainingMs: Long? = null,
    val label: String? = null,
    val date: String? = null,
    val bucket: String? = null,
    val available: Boolean = true,
)

@Serializable
data class LauncherFeed(
    val version: Int = 1,
    @SerialName("updated_at_ms") val updatedAtMs: Long = 0L,
    @SerialName("continue_watching") val continueWatching: List<LauncherCard> = emptyList(),
    @SerialName("upcoming_calendar") val upcomingCalendar: List<LauncherCard> = emptyList(),
) {
    /** Resume lookup by stored id only. Continue-watching wins over calendar when ids collide. */
    fun findCard(id: String): LauncherCard? =
        continueWatching.firstOrNull { it.id == id } ?: upcomingCalendar.firstOrNull { it.id == id }

    /** Public view served on loopback: strips uri and macro so other local apps cannot read resume targets. */
    fun toPublic(): LauncherFeed = copy(
        continueWatching = continueWatching.map { it.copy(uri = null, macro = null) },
        upcomingCalendar = upcomingCalendar.map { it.copy(uri = null, macro = null) },
    )
}

@Serializable
data class LauncherFeedPutResponse(
    val ok: Boolean,
    @SerialName("continue_watching") val continueWatching: Int,
    @SerialName("upcoming_calendar") val upcomingCalendar: Int,
    val artwork: Int,
    @SerialName("dropped_fields") val droppedFields: Int,
)

class ValidatedFeed(
    val feed: LauncherFeed,
    /** Decoded JPEG bytes by art id, only those present in this push. */
    val artwork: Map<String, ByteArray>,
    val droppedFields: Int,
)

sealed class FeedValidation {
    data class Ok(val value: ValidatedFeed) : FeedValidation()
    data class Invalid(val error: String) : FeedValidation()
}

object LauncherFeedValidator {
    const val MAX_BODY_BYTES = 6 * 1024 * 1024
    const val MAX_CARDS_PER_LIST = 40
    const val MAX_ARTWORK_ENTRIES = 100
    const val MAX_ART_BYTES = 384 * 1024
    const val MAX_TITLE = 200
    const val MAX_LABEL = 40

    val ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
    val MACRO_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
    private val MEDIA_TYPES = setOf("tv", "movie")
    private val BUCKETS = setOf("available_now", "this_week", "coming_soon")

    private val parser = Json { ignoreUnknownKeys = true; isLenient = false }

    fun validate(raw: String, bridgePackage: String = BridgeHttpServer.DEFAULT_BRIDGE_PACKAGE, nowMs: Long = System.currentTimeMillis()): FeedValidation {
        val root = try {
            parser.parseToJsonElement(raw) as? JsonObject ?: return FeedValidation.Invalid("invalid_json")
        } catch (_: Exception) {
            return FeedValidation.Invalid("invalid_json")
        }
        var dropped = 0
        val cw = cardArray(root["continue_watching"]) ?: return FeedValidation.Invalid("invalid_continue_watching")
        val up = cardArray(root["upcoming_calendar"]) ?: return FeedValidation.Invalid("invalid_upcoming_calendar")
        if (cw.size > MAX_CARDS_PER_LIST || up.size > MAX_CARDS_PER_LIST) return FeedValidation.Invalid("too_many_cards")

        val artwork = LinkedHashMap<String, ByteArray>()
        val artEl = root["artwork"]
        if (artEl != null && artEl !is JsonNull) {
            val obj = artEl as? JsonObject ?: return FeedValidation.Invalid("invalid_artwork")
            if (obj.size > MAX_ARTWORK_ENTRIES) return FeedValidation.Invalid("too_much_artwork")
            for ((key, v) in obj) {
                if (!ID_REGEX.matches(key)) return FeedValidation.Invalid("invalid_art_id")
                val b64 = (v as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?: return FeedValidation.Invalid("invalid_artwork")
                if (b64.length > MAX_ART_BYTES * 4 / 3 + 8) return FeedValidation.Invalid("artwork_too_large")
                val bytes = try {
                    Base64.getDecoder().decode(b64)
                } catch (_: IllegalArgumentException) {
                    return FeedValidation.Invalid("invalid_artwork")
                }
                if (bytes.size > MAX_ART_BYTES) return FeedValidation.Invalid("artwork_too_large")
                if (!isJpeg(bytes)) return FeedValidation.Invalid("artwork_not_jpeg")
                artwork[key] = bytes
            }
        }

        val cwCards = ArrayList<LauncherCard>()
        val upCards = ArrayList<LauncherCard>()
        for ((list, out, isContinue) in listOf(Triple(cw, cwCards, true), Triple(up, upCards, false))) {
            val seen = HashSet<String>()
            for (el in list) {
                val obj = el as? JsonObject ?: return FeedValidation.Invalid("invalid_card")
                val id = str(obj, "id")
                if (id == null || !ID_REGEX.matches(id)) return FeedValidation.Invalid("invalid_card_id")
                if (!seen.add(id)) return FeedValidation.Invalid("duplicate_card_id")
                val title = str(obj, "title")?.trim()
                if (title.isNullOrEmpty() || title.length > MAX_TITLE) return FeedValidation.Invalid("invalid_card_title")
                var d = 0
                fun <T> opt(key: String, f: (JsonElement) -> T?): T? {
                    val e = obj[key] ?: return null
                    if (e is JsonNull) return null
                    val r = f(e)
                    if (r == null) d++
                    return r
                }
                val mediaType = opt("media_type") { prim(it)?.takeIf { s -> s in MEDIA_TYPES } }
                val tmdb = opt("tmdb_id") { int(it)?.takeIf { n -> n >= 0 } }
                val season = opt("season") { int(it)?.takeIf { n -> n in 0..10_000 } }
                val episode = opt("episode") { int(it)?.takeIf { n -> n in 0..100_000 } }
                val pkg = opt("packageName") {
                    prim(it)?.trim()?.takeIf { s -> s.length <= 256 && BridgeHttpServer.PACKAGE_NAME_REGEX.matches(s) && s != bridgePackage }
                }
                val uri = opt("uri") {
                    val s = prim(it)?.trim() ?: return@opt null
                    val v = IntentLauncher.validateRequest(IntentRequestDto(uri = s, action = "VIEW"), bridgePackage)
                    if (v is IntentLauncher.ValidationResult.Valid) s else null
                }
                val macro = opt("macro") { prim(it)?.trim()?.takeIf { s -> MACRO_REGEX.matches(s) } }
                val artId = opt("art_id") { prim(it)?.takeIf { s -> ID_REGEX.matches(s) } }
                val progress = opt("progress") { int(it)?.takeIf { n -> n in 0..100 } }
                val remaining = opt("remaining_ms") { long(it)?.takeIf { n -> n >= 0 } }
                val label = opt("label") { prim(it)?.trim()?.takeIf { s -> s.isNotEmpty() && s.length <= MAX_LABEL } }
                val date = opt("date") {
                    prim(it)?.takeIf { s -> s.length == 10 && try { LocalDate.parse(s); true } catch (_: DateTimeParseException) { false } }
                }
                val bucket = opt("bucket") { prim(it)?.takeIf { s -> s in BUCKETS } }
                val availableRaw = opt("available") { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.contentOrNull?.toBooleanStrictOrNull() }
                dropped += d
                val available = if (isContinue) true else availableRaw ?: (bucket == "available_now")
                out += LauncherCard(
                    id = id, title = title, mediaType = mediaType, tmdbId = tmdb, season = season, episode = episode,
                    packageName = pkg, uri = uri, macro = macro, artId = artId, progress = progress,
                    remainingMs = remaining, label = label, date = date, bucket = bucket, available = available,
                )
            }
        }
        return FeedValidation.Ok(
            ValidatedFeed(
                feed = LauncherFeed(updatedAtMs = nowMs, continueWatching = cwCards, upcomingCalendar = upCards),
                artwork = artwork,
                droppedFields = dropped,
            ),
        )
    }

    fun isJpeg(b: ByteArray): Boolean =
        b.size > 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()

    private fun cardArray(e: JsonElement?): JsonArray? = when (e) {
        null, is JsonNull -> JsonArray(emptyList())
        is JsonArray -> e
        else -> null
    }

    private fun str(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun prim(e: JsonElement): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun long(e: JsonElement): Long? = (e as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toLongOrNull()
    private fun int(e: JsonElement): Int? = long(e)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
}
