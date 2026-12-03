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
fun youtubeUrl(song: Song): String {
    val link = song.link.trim()
    if (link.isNotEmpty()) return if ("://" in link) link else "https://$link"
    val query = listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" ")
    return "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(query, "UTF-8")
}

/**
 * Carries chart corrections over to the songs linked to them. [old] and [new] are charts by id. A song's value is
 * replaced only while it still equals the old chart's, so anything the user changed is kept.
 */
fun List<Song>.withRevisedCharts(old: Map<String, SongChart>, new: Map<String, SongChart>): List<Song> = map { song ->
    val before = old[song.chartId]
    val after = new[song.chartId]
    if (before == null || after == null || before == after) return@map song
    song.copy(
        bpm = if (song.bpm == before.roundedBpm) after.roundedBpm else song.bpm,
        capoLabel = if (song.capoLabel == before.capoLabel) after.capoLabel else song.capoLabel,
        keyLabel = if (song.keyLabel == before.keyLabel) after.keyLabel else song.keyLabel,
        timeSig = if (song.timeSig == before.timeSig) after.timeSig else song.timeSig,
        chords = if (song.chords == before.uniqueChords()) after.uniqueChords() else song.chords,
    )
}

/** Result of merging bundled play-along [SongChart]s into an existing repertoire list. */
data class BundledMergeResult(
    val songs: List<Song>,
    val added: Int,
    val linked: Int,
)

/**
 * Merges [charts] into [existing] without ever creating duplicate song IDs or hijacking an
 * already-linked song that was renamed:
 * 1. First match existing songs strictly by `chartId == chart.id`.
 * 2. Only for charts still unmatched, match unlinked songs (`chartId.isNullOrBlank()`) by title.
 * 3. Append any remaining charts using a guaranteed-unique song ID.
 */
fun mergeBundledCharts(existing: List<Song>, charts: List<SongChart>, now: Long): BundledMergeResult {
    val updated = existing.toMutableList()
    val usedIds = updated.mapTo(mutableSetOf()) { it.id }
    val matchedChartIds = mutableSetOf<String>()
    var linked = 0
    var added = 0

    // Pass 1: exact chartId match (never hijack a song already linked to another chart).
    for (chart in charts) {
        val idx = updated.indexOfFirst { it.chartId == chart.id }
        if (idx >= 0) {
            matchedChartIds += chart.id
            val current = updated[idx]
            val refreshed = current.copy(
                bpm = current.bpm ?: chart.roundedBpm,
                capoLabel = current.capoLabel.ifBlank { chart.capoLabel },
                keyLabel = current.keyLabel.ifBlank { chart.keyLabel },
                timeSig = current.timeSig.ifBlank { chart.timeSig },
                chords = current.chords.ifEmpty { chart.uniqueChords() },
            )
            if (refreshed != current) {
                updated[idx] = refreshed
                linked++
            }
        }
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
            val current = updated[titleMatch]
            updated[titleMatch] = current.copy(
                chartId = chart.id,
                bpm = current.bpm ?: chart.roundedBpm,
                capoLabel = current.capoLabel.ifBlank { chart.capoLabel },
                keyLabel = current.keyLabel.ifBlank { chart.keyLabel },
                timeSig = current.timeSig.ifBlank { chart.timeSig },
                chords = current.chords.ifEmpty { chart.uniqueChords() },
            )
            linked++
        } else {
            val preferredId = "chart-${chart.id}"
            val uniqueId = if (preferredId !in usedIds) preferredId else UUID.randomUUID().toString()
            usedIds += uniqueId
            updated += Song(
                id = uniqueId,
                title = chart.title,
                artist = chart.artist,
                bpm = chart.roundedBpm,
                level = Level.L1,
                levelSince = now + idx,
                addedAt = now + idx,
                chartId = chart.id,
                capoLabel = chart.capoLabel,
                keyLabel = chart.keyLabel,
                timeSig = chart.timeSig,
                chords = chart.uniqueChords(),
            )
            added++
        }
    }
    return BundledMergeResult(updated, added, linked)
}

object BackupFormat {
    val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(songs: List<Song>): String = json.encodeToString(RepertoireData.serializer(), RepertoireData(songs = songs))

    /** Parses a backup file, throwing [IllegalArgumentException] with a readable message if it isn't one. */
    fun decode(text: String): List<Song> {
        val data = try {
            json.decodeFromString(RepertoireData.serializer(), text)
        } catch (e: Exception) {
            throw IllegalArgumentException("That file isn't a Fretwise backup.", e)
        }
        require(data.version <= 1) { "This backup is from a newer version of Fretwise." }
        require(data.songs.map { it.id }.toSet().size == data.songs.size) { "The backup has duplicate songs." }
        require(data.songs.all { it.title.isNotBlank() }) { "The backup has a song without a title." }
        return data.songs.map(::normalized)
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
