package com.celestiallemon.tuner.playalong

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.celestiallemon.tuner.practice.MaxChordChanges
import com.celestiallemon.tuner.repertoire.Song
import com.celestiallemon.tuner.repertoire.facts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/** A chart file that was found but not imported, and why. */
data class RejectedChart(val fileName: String, val reason: String)

/** What a sync changes. Charts that were already up to date appear in no list. */
data class ChartImportResult(
    val added: List<SongChart> = emptyList(),
    val updated: List<SongChart> = emptyList(),
    val rejected: List<RejectedChart> = emptyList(),
)

/** What [ChartRepository.scanExternalCharts] found. Nothing is stored until [ChartRepository.saveImported] gets [toSave]. */
data class ChartScan(
    val result: ChartImportResult,
    /** Every chart, bundled or imported, as they'll be once [toSave] is stored. */
    val charts: List<SongChart>,
    val toSave: List<LoadedChart>,
)

/** A chart and the folder it was imported from, which is null if it's bundled or that wasn't recorded. */
data class LoadedChart(val chart: SongChart, val source: ChartSource?)

/** The folder a chart was imported from. Its video is looked for there first, because the two were copied together. */
enum class ChartSource(internal val key: String) {
    /** The video folder the user picked. */
    PickedFolder("saf"),

    /** The app's own `files/videos/` folder, where `push_song.sh` copies songs. */
    AppVideos("app_videos"),
}

/**
 * Play-along song charts: the ones bundled in `assets/charts/`, plus charts imported from the phone's video
 * folders into `files/charts/` so a new song doesn't need a new APK.
 */
object ChartRepository {
    private const val CHARTS_DIR = "charts"
    private const val MAX_CHART_BYTES = 2_000_000
    /** Added to a stored chart, so that a chart and where it came from are always saved together. */
    private const val SOURCE_KEY = "importedFrom"
    private val idPattern = Regex("^[a-z0-9_]+$")
    private val timeSignatures = setOf("2/4", "3/4", "4/4", "6/8")
    /**
     * "TODO", "[TODO]", "TODO: ...", "TODO (...)", "TODO - ..." and "Capo TODO", but not "TODO DE TI" or
     * "Sobre Todo (Live)": it's also a word in Spanish song titles. `tools/playalong/lib.mjs` has the same rule.
     */
    private val todoMarker = Regex("""^\s*\[?(?i:todo)(\s*([:(\[\]]|$)|\s+-|-\s)|\p{Ll}\s+TODO\s*$""")
    private val saveLock = Mutex()

    fun loadBundled(context: Context): List<SongChart> {
        val files = runCatching { context.assets.list(CHARTS_DIR).orEmpty() }.getOrDefault(emptyArray())
        return files
            .filter { it.endsWith(".json", ignoreCase = true) }
            .mapNotNull { loadBundledFile(context, it) }
            .sortedBy { it.outputFilename.ifBlank { it.title } }
    }

    private fun loadBundledFile(context: Context, fileName: String): SongChart? = runCatching {
        context.assets.open("$CHARTS_DIR/$fileName").bufferedReader().use { SongChart.decode(it.readText()) }
    }.getOrNull()

    /** Charts previously copied into internal storage by [saveImported]. */
    fun loadImported(context: Context): List<SongChart> =
        importedDir(context).listFiles().orEmpty()
            .filter { it.isFile && it.extension == "json" }
            .mapNotNull { loadImportedFile(it)?.chart }
            .sortedBy { it.outputFilename }

    private fun loadImportedFile(file: File): LoadedChart? = runCatching {
        val stored = SongChart.json.parseToJsonElement(file.readText()).jsonObject
        val source = (stored[SOURCE_KEY] as? JsonPrimitive)?.contentOrNull
        LoadedChart(
            SongChart.json.decodeFromJsonElement(SongChart.serializer(), stored),
            ChartSource.entries.firstOrNull { it.key == source },
        )
    }.getOrNull()?.takeIf { validateChart(it.chart) == null }

    /**
     * The chart called [chartId] and where it came from, both from one read of one file, so a sync in between can't
     * mix them up. Like [loadAll], it prefers a bundled chart.
     */
    fun loadByIdWithSource(context: Context, chartId: String): LoadedChart? {
        if (!idPattern.matches(chartId)) return null
        val bundled = loadBundledFile(context, "$chartId.json")?.let { LoadedChart(it, source = null) }
        return (bundled ?: loadImportedFile(importedFile(context, chartId)))?.takeIf { it.chart.id == chartId }
    }

    /** Bundled charts followed by imported ones. An imported chart can never replace a bundled one. */
    fun loadAll(context: Context): List<SongChart> = (loadBundled(context) + loadImported(context)).distinctBy { it.id }

    /** Returns why [chart] can't be used, or null if it's valid. */
    fun validateChart(chart: SongChart): String? = when {
        !idPattern.matches(chart.id) -> "invalid id"
        chart.title.isBlank() -> "no title"
        chart.events.isEmpty() -> "no chords"
        !(chart.bpm > 0.0) -> "invalid tempo"
        !(chart.durationSec > 0.0) -> "invalid duration"
        chart.bar1StartSec < 0.0 -> "invalid bar 1 start"
        chart.timeSig !in timeSignatures -> "unsupported time signature"
        chart.events.any { it.c.isBlank() || it.b < 0.0 || !(it.n > 0.0) } -> "invalid chord timing"
        chart.events.zipWithNext().any { (a, b) -> b.b <= a.b } -> "chords out of order"
        chart.beatPoints.zipWithNext().any { (a, b) -> b.t <= a.t || b.b <= a.b } -> "beat points out of order"
        chart.loops.any { !validLoop(it, chart) } -> "invalid practice loop"
        !isPlainMp4Name(chart.outputFilename) -> "invalid video filename"
        else -> null
    }

    /** The same rule as `validateChart` in `tools/playalong/lib.mjs`: 2 to 16 of the song's chords, not all the same. */
    private fun validLoop(loop: ChartLoop, chart: SongChart): Boolean {
        val inSong = chart.uniqueChords().toSet()
        return loop.chords.size in 2..MaxChordChanges && loop.chords.distinct().size >= 2 && loop.chords.all { it in inSong }
    }

    private fun isPlainMp4Name(name: String): Boolean =
        name.endsWith(".mp4") && name.removeSuffix(".mp4").isNotBlank() && '/' !in name && '\\' !in name && ".." !in name

    /**
     * Reads the valid chart `.json` files in the app's external `videos/` folder and the user's video folder
     * ([videoFolderUri]), without storing anything. Repertoire backups in those folders are ignored. A chart is
     * rejected if it's an unfinished draft, or if its id belongs to a bundled chart or to a different song;
     * re-importing the same song updates it. If both folders hold the same song, the newer copy wins.
     */
    suspend fun scanExternalCharts(context: Context, videoFolderUri: Uri?, existingSongs: List<Song>): ChartScan =
        withContext(Dispatchers.IO) {
            val bundledIds = loadBundled(context).mapTo(mutableSetOf()) { it.id }
            val known = loadAll(context).associateByTo(mutableMapOf()) { it.id }
            val added = mutableListOf<SongChart>()
            val updated = mutableListOf<SongChart>()
            val rejected = mutableListOf<RejectedChart>()
            val toSave = mutableListOf<LoadedChart>()
            val seen = mutableSetOf<String>()

            // The first copy of a song wins. Some providers don't know when a file was modified; those sort last.
            val newestFirst = compareByDescending<ExternalFile> { it.modified }.thenBy { it.source }.thenBy { it.name }
            for (file in externalChartFiles(context, videoFolderUri).sortedWith(newestFirst)) {
                try {
                    val chart = parse(file) ?: continue
                    val previous = known[chart.id]
                    val problem = validateChart(chart) ?: when {
                        chart.id in bundledIds -> "“${chart.id}” is a built-in song"
                        previous != null && !sameSong(previous.title, previous.artist, chart) ->
                            "“${chart.id}” is already used by “${previous.title}”"
                        // A song already linked to this imported chart may have been renamed by the user; that's fine.
                        // The chart itself can be missing if the app died before saveImported, or after restoring a backup.
                        previous == null && existingSongs.any {
                            it.chartId == chart.id && it.syncedChart != chart.facts() && !sameSong(it.title, it.artist, chart)
                        } -> "“${chart.id}” is already used by another song"
                        known.values.any { it.id != chart.id && it.outputFilename.equals(chart.outputFilename, ignoreCase = true) } ->
                            "its video belongs to another song"
                        else -> null
                    }
                    if (problem != null) {
                        rejected += RejectedChart(file.name, problem)
                        continue
                    }
                    if (!seen.add(chart.id)) continue
                    val loaded = LoadedChart(chart, file.source)
                    if (chart == previous) {
                        // Same chart, but the other folder may now have the newer copy of the pair.
                        if (loadByIdWithSource(context, chart.id) != loaded) toSave += loaded
                        continue
                    }
                    toSave += loaded
                    known[chart.id] = chart
                    if (previous == null) added += chart else updated += chart
                } catch (e: NotAChart) {
                    rejected += RejectedChart(file.name, e.reason)
                } catch (e: IOException) {
                    rejected += RejectedChart(file.name, "couldn't be read")
                } catch (e: SecurityException) {
                    rejected += RejectedChart(file.name, "no permission to read it")
                } catch (e: IllegalArgumentException) { // Includes every JSON parsing error.
                    rejected += RejectedChart(file.name, "not a valid chart file")
                }
            }
            val (bundled, imported) = known.values.partition { it.id in bundledIds }
            ChartScan(ChartImportResult(added, updated, rejected), bundled + imported.sortedBy { it.outputFilename }, toSave)
        }

    /** Copies [charts] into internal storage. Returns the ones that couldn't be saved; the next sync tries them again. */
    suspend fun saveImported(context: Context, charts: List<LoadedChart>): List<RejectedChart> = withContext(Dispatchers.IO) {
        saveLock.withLock {
            charts.mapNotNull { loaded ->
                try {
                    save(context, loaded)
                    null
                } catch (e: IOException) {
                    RejectedChart("${loaded.chart.id}.json", "couldn't be saved")
                }
            }
        }
    }

    private class NotAChart(val reason: String) : Exception(reason)

    /** [modified] is 0 if unknown. */
    private class ExternalFile(val name: String, val modified: Long, val source: ChartSource, val open: () -> InputStream)

    private fun externalChartFiles(context: Context, videoFolderUri: Uri?): List<ExternalFile> {
        val pushed = context.getExternalFilesDir("videos")?.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".json", ignoreCase = true) }
            .map { ExternalFile(it.name, it.lastModified(), ChartSource.AppVideos, it::inputStream) }
        val picked = videoFolderUri?.let { uri ->
            // The folder may have been deleted or its permission revoked since it was picked.
            runCatching {
                DocumentFile.fromTreeUri(context, uri)?.listFiles().orEmpty()
                    .filter { it.name?.endsWith(".json", ignoreCase = true) == true && it.isFile }
                    .map { doc ->
                        ExternalFile(doc.name.orEmpty(), doc.lastModified(), ChartSource.PickedFolder) {
                            context.contentResolver.openInputStream(doc.uri) ?: throw IOException("Can't open ${doc.name}")
                        }
                    }
            }.getOrDefault(emptyList())
        }.orEmpty()
        return pushed + picked
    }

    /** Returns null for repertoire backups, which often live in the same folder. */
    private fun parse(file: ExternalFile): SongChart? {
        if (file.name.endsWith(".draft.json", ignoreCase = true)) throw NotAChart("it's still a draft")
        val root = SongChart.json.parseToJsonElement(file.open().use(::readCapped))
        if (root is JsonObject && root["songs"] is JsonArray && "events" !in root) return null
        if (root is JsonObject && "_draft" in root) throw NotAChart("it's still a draft")
        val chart = SongChart.json.decodeFromJsonElement(SongChart.serializer(), root)
        val labels = listOf(chart.title, chart.artist, chart.keyLabel, chart.capoLabel) + chart.events.flatMap { listOf(it.c, it.section) }
        if (labels.any { it != null && todoMarker.containsMatchIn(it) }) throw NotAChart("it still has a TODO in it")
        return chart
    }

    /** Reads at most [MAX_CHART_BYTES]. The reported file size can't be relied on: it may be unknown, or still growing. */
    private fun readCapped(stream: InputStream): String {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = stream.read(buffer, 0, minOf(buffer.size, MAX_CHART_BYTES + 1 - bytes.size()))
            if (n < 0) return bytes.toByteArray().decodeToString()
            bytes.write(buffer, 0, n)
            if (bytes.size() > MAX_CHART_BYTES) throw NotAChart("too large to be a chart")
        }
    }

    private fun sameSong(title: String, artist: String, chart: SongChart): Boolean {
        fun key(text: String) = text.lowercase().filter(Char::isLetterOrDigit)
        return key(title) == key(chart.title) &&
            (artist.isBlank() || chart.artist.isBlank() || key(artist) == key(chart.artist))
    }

    private fun importedDir(context: Context) = File(context.filesDir, CHARTS_DIR)

    private fun importedFile(context: Context, chartId: String) = File(importedDir(context), "$chartId.json")

    /** Writes a temp file and renames it into place, so a chart on disk is always complete. */
    private fun save(context: Context, loaded: LoadedChart) {
        val (chart, source) = loaded
        val fields = SongChart.json.encodeToJsonElement(SongChart.serializer(), chart).jsonObject
        val stored = JsonObject(fields + (SOURCE_KEY to JsonPrimitive(source?.key)))
        val dir = importedDir(context).apply { mkdirs() }
        val temp = File(dir, "${chart.id}.json.tmp")
        FileOutputStream(temp).use { out ->
            out.write(stored.toString().toByteArray())
            out.fd.sync()
        }
        if (!temp.renameTo(importedFile(context, chart.id))) {
            temp.delete()
            throw IOException("Couldn't save ${chart.id}")
        }
    }
}
