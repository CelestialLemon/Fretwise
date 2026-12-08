package com.celestiallemon.tuner.repertoire

import com.celestiallemon.tuner.playalong.SongChart
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** How well a song is learned. Songs enter at [L1] and are promoted by hand until they reach [Memory]. */
@Serializable
enum class Level(val label: String, val softCap: Int?) {
    L1("L1", 3),
    L2("L2", 3),
    L3("L3", 4),
    Memory("Memory", null);

    val next: Level? get() = entries.getOrNull(ordinal + 1)
    val previous: Level? get() = entries.getOrNull(ordinal - 1)
}

/** The parts of a [SongChart] that are copied into the songs linked to it. */
@Serializable
data class ChartFacts(
    val bpm: Int? = null,
    val capoLabel: String = "",
    val keyLabel: String = "",
    val timeSig: String = "",
    val chords: List<String> = emptyList(),
)

fun SongChart.facts() = ChartFacts(roundedBpm, capoLabel, keyLabel, timeSig, uniqueChords())

@Serializable
data class Song(
    val id: String,
    val title: String,
    val artist: String = "",
    /** Target tempo, if known. */
    val bpm: Int? = null,
    val notes: String = "",
    /** A tab, video, or anything else to open for this song. */
    val link: String = "",
    val level: Level = Level.L1,
    /** When the song entered its current level (epoch ms). Songs within a level are listed oldest first. */
    val levelSince: Long,
    val addedAt: Long,
    /** Every day this song was practiced, as ISO dates, ascending, no repeats. */
    val practiced: List<String> = emptyList(),
    /** Optional id of a play-along chart, bundled or imported (matches `<id>.json`). */
    val chartId: String? = null,
    /** e.g. "Capo 2" or "No capo". */
    val capoLabel: String = "",
    /** e.g. "Key of G" or "Key of D (C shapes)". */
    val keyLabel: String = "",
    /** Time signature label, e.g. "4/4" or "6/8". */
    val timeSig: String = "",
    /** Distinct chord shapes used in this song. */
    val chords: List<String> = emptyList(),
    /** Optional persisted URI to a local play-along video file for this song. */
    val videoUri: String = "",
    /** What the chart said when it was last applied to this song. Null for songs saved before this was recorded. */
    val syncedChart: ChartFacts? = null,
) {
    val practiceCount: Int get() = practiced.size
    val lastPracticed: LocalDate? get() = practiced.lastOrNull()?.let(LocalDate::parse)
    val hasPlayAlong: Boolean get() = !chartId.isNullOrBlank() || videoUri.isNotBlank()

    fun practicedOn(day: LocalDate) = day.toString() in practiced

    /** Ticks or unticks [day] as practiced. */
    fun togglePracticed(day: LocalDate): Song {
        val key = day.toString()
        return copy(practiced = if (key in practiced) practiced - key else (practiced + key).sorted())
    }

    /** Explicitly sets whether [day] is marked as practiced. */
    fun withPracticed(day: LocalDate, done: Boolean): Song {
        val key = day.toString()
        return when {
            done && key !in practiced -> copy(practiced = (practiced + key).sorted())
            !done && key in practiced -> copy(practiced = practiced - key)
            else -> this
        }
    }

    fun movedTo(level: Level, now: Long) = if (level == this.level) this else copy(level = level, levelSince = now)
}

/** Today's practice set: one song id per level. */
@Serializable
data class DayPlan(val date: String, val picks: Map<Level, String>)

@Serializable
data class RepertoireData(
    val version: Int = 1,
    val songs: List<Song> = emptyList(),
    val today: DayPlan? = null,
    /** Ids of the charts whose songs the user deleted, so a sync doesn't add them back. */
    val removedCharts: Set<String> = emptySet(),
)

/** Songs of [level], oldest in the level first. */
fun List<Song>.inLevel(level: Level) = filter { it.level == level }.sortedWith(compareBy({ it.levelSince }, { it.addedAt }))

/**
 * Builds the practice set for [day]. Picks from an earlier plan on the same day are kept (so ticking a song
 * off doesn't make the app pick another), as long as the song still exists and is still in that level.
 * Empty slots get the song in that level that was practiced least recently; never-practiced songs come first.
 */
fun planDay(day: LocalDate, songs: List<Song>, previous: DayPlan?): DayPlan {
    val kept = if (previous?.date == day.toString()) previous.picks else emptyMap()
    val picks = buildMap {
        for (level in Level.entries) {
            val candidates = songs.inLevel(level)
            val keep = kept[level]?.takeIf { id -> candidates.any { it.id == id } }
            val pick = keep ?: leastRecentlyPracticed(candidates)?.id
            if (pick != null) put(level, pick)
        }
    }
    return DayPlan(day.toString(), picks)
}

private fun leastRecentlyPracticed(songs: List<Song>): Song? =
    // ISO dates sort lexically; "" (never practiced) sorts first. Ties go to the song that's been in the level longest.
    songs.minWithOrNull(compareBy({ it.practiced.lastOrNull() ?: "" }, { it.levelSince }, { it.addedAt }))

/** "Practiced 12× · last 3 days ago", or "Not practiced yet". */
fun practiceSummary(song: Song, today: LocalDate): String {
    val last = song.lastPracticed ?: return "Not practiced yet"
    val count = song.practiceCount
    return "Practiced $count× · ${relativeDay(last, today)}"
}

fun relativeDay(day: LocalDate, today: LocalDate): String {
    val days = ChronoUnit.DAYS.between(day, today)
    return when {
        days <= 0L -> "today"
        days == 1L -> "yesterday"
        days < 7L -> "$days days ago"
        days < 14L -> "a week ago"
        days < 60L -> "${days / 7} weeks ago"
        days < 365L -> "${days / 30} months ago"
        else -> "over a year ago"
    }
}

/** A YouTube URL for [song]: its saved link if there is one, otherwise a search for "title artist". */
/**
 * [link] as a web address a chart accepts: blank stays blank, "www.x.com" gets `https://`, and anything that isn't a web
 * page (another scheme) is dropped.
 */
fun chartLink(link: String): String {
    val trimmed = link.trim()
    return when {
        trimmed.isEmpty() -> ""
        trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) -> trimmed
        "://" in trimmed || trimmed.startsWith("javascript:", ignoreCase = true) -> ""
        else -> "https://$trimmed"
    }
}

fun youtubeUrl(song: Song): String {
    val link = song.link.trim()
    if (link.isNotEmpty()) return if ("://" in link) link else "https://$link"
    val query = listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" ")
    return "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(query, "UTF-8")
}

/**
 * Copies [chart]'s facts into a song linked to it, and records them in [Song.syncedChart]. A value is replaced only
 * while it still equals the one copied last time, so anything the user changed or cleared is kept.
 *
 * The last copied facts are stored with the song rather than taken from the old chart, because the song may be older
 * than that chart, e.g. after restoring a backup.
 *
 * @param previous the old chart, for a song without recorded facts. Its blank values are filled in too.
 */
private fun Song.withChart(chart: SongChart, previous: SongChart?): Song {
    val new = chart.facts()
    val old = syncedChart ?: previous?.facts()
    val fillBlanks = syncedChart == null
    fun <T> merge(current: T, isBlank: Boolean, fact: (ChartFacts) -> T): T =
        if ((fillBlanks && isBlank) || (old != null && current == fact(old))) fact(new) else current
    return copy(
        bpm = merge(bpm, bpm == null) { it.bpm },
        capoLabel = merge(capoLabel, capoLabel.isBlank()) { it.capoLabel },
        keyLabel = merge(keyLabel, keyLabel.isBlank()) { it.keyLabel },
        timeSig = merge(timeSig, timeSig.isBlank()) { it.timeSig },
        chords = merge(chords, chords.isEmpty()) { it.chords },
        link = link.ifBlank { chart.link },
        syncedChart = new,
    )
}

/** Result of merging play-along [SongChart]s into an existing repertoire list. */
data class BundledMergeResult(
    val songs: List<Song>,
    val added: Int,
    val linked: Int,
    /** Ids of the charts that changed a song already linked to them. */
    val revised: Set<String>,
)

/**
 * Merges [charts] into [existing] without ever creating duplicate song IDs or hijacking an
 * already-linked song that was renamed:
 * 1. First match existing songs strictly by `chartId == chart.id`, and carry over what changed in the chart.
 * 2. Only for charts still unmatched, match unlinked songs (`chartId.isNullOrBlank()`) by title.
 * 3. Append any remaining charts using a guaranteed-unique song ID, except the [removed] ones: the user deleted
 *    their songs. A song typed in by hand can still link to one of those in step 2.
 *
 * [previous] holds the charts by id as they were before this sync; see [withChart].
 */
fun mergeBundledCharts(
    existing: List<Song>,
    charts: List<SongChart>,
    now: Long,
    previous: Map<String, SongChart> = emptyMap(),
    removed: Set<String> = emptySet(),
): BundledMergeResult {
    val updated = existing.toMutableList()
    val usedIds = updated.mapTo(mutableSetOf()) { it.id }
    val chartsById = charts.associateBy { it.id }
    val matchedChartIds = mutableSetOf<String>()
    val revised = mutableSetOf<String>()
    var linked = 0
    var added = 0

    // Pass 1: exact chartId match (never hijack a song already linked to another chart).
    for ((idx, song) in existing.withIndex()) {
        val chart = chartsById[song.chartId] ?: continue
        matchedChartIds += chart.id
        updated[idx] = song.withChart(chart, previous[chart.id])
        if (updated[idx].copy(syncedChart = song.syncedChart) != song) revised += chart.id
    }

    // Pass 2: link unlinked songs by title + compatible artist, or append missing charts with unique IDs.
    for ((idx, chart) in charts.withIndex()) {
        if (chart.id in matchedChartIds) continue
        val titleMatch = updated.indexOfFirst {
            it.chartId.isNullOrBlank() &&
                it.title.equals(chart.title, ignoreCase = true) &&
                (it.artist.isBlank() || chart.artist.isBlank() || it.artist.equals(chart.artist, ignoreCase = true))
        }
        if (titleMatch >= 0) {
            updated[titleMatch] = updated[titleMatch].copy(chartId = chart.id, syncedChart = null).withChart(chart, previous = null)
            linked++
        } else if (chart.id !in removed) {
            val preferredId = "chart-${chart.id}"
            val uniqueId = if (preferredId !in usedIds) preferredId else UUID.randomUUID().toString()
            usedIds += uniqueId
            updated += Song(
                id = uniqueId,
                title = chart.title,
                artist = chart.artist,
                level = Level.L1,
                levelSince = now + idx,
                addedAt = now + idx,
                chartId = chart.id,
            ).withChart(chart, previous = null)
            added++
        }
    }
    return BundledMergeResult(updated, added, linked, revised)
}

object BackupFormat {
    val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(songs: List<Song>, removedCharts: Set<String> = emptySet()): String =
        json.encodeToString(RepertoireData.serializer(), RepertoireData(songs = songs, removedCharts = removedCharts))

    /** The songs in a backup file; see [decodeData]. */
    fun decode(text: String): List<Song> = decodeData(text).songs

    /**
     * Parses a backup file, throwing [IllegalArgumentException] with a readable message if it isn't one. Only its songs
     * and [RepertoireData.removedCharts] are kept: today's plan is made again.
     */
    fun decodeData(text: String): RepertoireData {
        val data = try {
            json.decodeFromString(RepertoireData.serializer(), text)
        } catch (e: Exception) {
            throw IllegalArgumentException("That file isn't a Fretwise backup.", e)
        }
        require(data.version <= 1) { "This backup is from a newer version of Fretwise." }
        require(data.songs.map { it.id }.toSet().size == data.songs.size) { "The backup has duplicate songs." }
        require(data.songs.all { it.title.isNotBlank() }) { "The backup has a song without a title." }
        return RepertoireData(songs = data.songs.map(::normalized), removedCharts = data.removedCharts)
    }

    /** Sorts and de-duplicates practice dates, rejecting any that aren't real ISO dates. */
    fun normalized(song: Song): Song {
        val dates = song.practiced.map { date ->
            try {
                LocalDate.parse(date)
            } catch (e: Exception) {
                throw IllegalArgumentException("The backup has an invalid practice date: $date", e)
            }
        }
        return song.copy(practiced = dates.distinct().sorted().map(LocalDate::toString))
    }
}
