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
data class RejectedChart(val fileName: String, val reason: String, val chartId: String? = null)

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
    /** Videos inside song files, to unpack into the app's videos folder along with their charts. */
    val videos: List<PackagedVideo> = emptyList(),
    /** The song in the file the user picked, if they picked one and it could be read. */
    val pickedChart: SongChart? = null,
    /** Why the file the user picked can't be imported; null if it can, or none was picked. */
    val pickedProblem: String? = null,
)

/**
 * The video in a song file ([SongPackage]) for [chartId], to unpack as [outputFilename]. [open] reads the whole file
 * again to reach it.
 */
class PackagedVideo(val chartId: String, val outputFilename: String, val fileName: String, val open: () -> InputStream)

/** A file the user picked to import, read through [open]. */
class PickedFile(val name: String, val open: () -> InputStream)

/** A chart and the folder it was imported from, which is null if it's bundled or that wasn't recorded. */
data class LoadedChart(val chart: SongChart, val source: ChartSource?)

/** The folder a chart was imported from. Its video is looked for there first, because the two were copied together. */
enum class ChartSource(internal val key: String) {
    /** The video folder the user picked. */
    PickedFolder("saf"),

    /** The app's own `files/videos/` folder, where `push_song.sh` copies songs and song files are unpacked. */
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

    /** The reason [saveImported] gives for a chart it couldn't store, as opposed to a video it couldn't unpack. */
    const val CHART_NOT_SAVED = "couldn't be saved"
    private val plainMp4 = Regex("""[^/\\:*?"<>|\x00-\x1f]+\.mp4""")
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
        chart.link.isNotBlank() && !chart.link.startsWith("https://", ignoreCase = true) && !chart.link.startsWith("http://", ignoreCase = true) -> "invalid link"
        !isPlainMp4Name(chart.outputFilename) -> "invalid video filename"
        else -> null
    }

    /** The same rule as `validateChart` in `tools/playalong/lib.mjs`: 2 to 16 of the song's chords, not all the same. */
    private fun validLoop(loop: ChartLoop, chart: SongChart): Boolean {
        val inSong = chart.uniqueChords().toSet()
        return loop.chords.size in 2..MaxChordChanges && loop.chords.distinct().size >= 2 && loop.chords.all { it in inSong }
    }

    /** The same rule as `validateChart` in `tools/playalong/lib.mjs`: no folders, and nothing shared storage refuses. */
    private fun isPlainMp4Name(name: String): Boolean = plainMp4.matches(name) && ".." !in name && name.first() !in "-. "

    /**
     * Reads the valid chart `.json` and song (`.fretwise`) files in the app's external `videos/` folder and the user's
     * video folder ([videoFolderUri]), plus any [picked] by the user, without storing anything. Repertoire backups in
     * those folders are ignored. A song file's video is unpacked into the app's videos folder when its chart is saved,
     * so its chart counts as coming from there. A picked file always wins over the folders' copies. A chart is
     * rejected if it's an unfinished draft, or if its id belongs to a bundled chart or to a different song;
     * re-importing the same song updates it. If both folders hold the same song, the newer copy wins. The [removed]
     * charts' songs were deleted: the folders' files for them are left alone until the song comes back.
     */
    suspend fun scanExternalCharts(
        context: Context,
        videoFolderUri: Uri?,
        existingSongs: List<Song>,
        picked: List<PickedFile> = emptyList(),
        removed: Set<String> = emptySet(),
    ): ChartScan =
        withContext(Dispatchers.IO) {
            val bundledIds = loadBundled(context).mapTo(mutableSetOf()) { it.id }
            val known = loadAll(context).associateByTo(mutableMapOf()) { it.id }
            val added = mutableListOf<SongChart>()
            val updated = mutableListOf<SongChart>()
            val rejected = mutableListOf<RejectedChart>()
            val toSave = mutableListOf<LoadedChart>()
            val videos = mutableListOf<PackagedVideo>()
            val seen = mutableSetOf<String>()
            val appVideos = context.getExternalFilesDir("videos")
            val pickedFiles = picked.map { ExternalFile(it.name, Long.MAX_VALUE, ChartSource.AppVideos, it.open, picked = true) }
            var pickedChart: SongChart? = null
            var pickedProblem: String? = null
            fun reject(file: ExternalFile, reason: String) {
                rejected += RejectedChart(file.name, reason)
                if (file.picked) pickedProblem = reason
            }

            // The first copy of a song wins. Some providers don't know when a file was modified; those sort last.
            val newestFirst = compareByDescending<ExternalFile> { it.picked }.thenByDescending { it.modified }.thenBy { it.source }.thenBy { it.name }
            for (file in (pickedFiles + externalChartFiles(context, videoFolderUri)).sortedWith(newestFirst)) {
                try {
                    val chart = parse(file) ?: if (file.picked) throw NotAChart("it's a backup of your songs: use Import backup instead") else continue
                    // Not even saved: a revised chart without its video would be out of step with it once the song is back.
                    if (!file.picked && chart.id in removed) continue
                    if (file.picked) pickedChart = chart
                    val previous = known[chart.id]
                    val packaged = SongPackage.isPackage(file.name)
                    // A video that failed to unpack last time is tried again, even if an older one is there.
                    fun videoMissing(name: String) = appVideos == null || File(appVideos, retryMarker(name)).exists() ||
                        File(appVideos, name).let { !it.isFile || it.length() == 0L }
                    // A built-in song's file (saved on another phone) brings only its video: the app has the chart.
                    // A picked file's video always replaces the one there: it may have been made again since.
                    if (packaged && previous != null && chart.id in bundledIds && sameSong(previous.title, previous.artist, chart)) {
                        if (seen.add(chart.id) && (file.picked || videoMissing(previous.outputFilename))) {
                            videos += PackagedVideo(chart.id, previous.outputFilename, file.name, file.open)
                        }
                        continue
                    }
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
                        reject(file, problem)
                        continue
                    }
                    if (!seen.add(chart.id)) continue
                    val loaded = LoadedChart(chart, if (packaged) ChartSource.AppVideos else file.source)
                    // A song file's video is unpacked again only if its chart changed or the video has gone.
                    if (packaged && (file.picked || chart != previous || videoMissing(chart.outputFilename))) {
                        videos += PackagedVideo(chart.id, chart.outputFilename, file.name, file.open)
                    }
                    if (chart == previous) {
                        // Same chart, but the other folder may now have the newer copy of the pair, or its video went.
                        if (loadByIdWithSource(context, chart.id) != loaded || videos.any { it.chartId == chart.id }) toSave += loaded
                        continue
                    }
                    toSave += loaded
                    known[chart.id] = chart
                    if (previous == null) added += chart else updated += chart
                } catch (e: NotAChart) {
                    reject(file, e.reason)
                } catch (e: SongPackage.Unreadable) {
                    reject(file, e.message.orEmpty())
                } catch (e: IOException) {
                    reject(file, "couldn't be read")
                } catch (e: SecurityException) {
                    reject(file, "no permission to read it")
                } catch (e: IllegalArgumentException) { // Includes every JSON parsing error.
                    reject(file, "not a valid chart file")
                }
            }
            val (bundled, imported) = known.values.partition { it.id in bundledIds }
            ChartScan(
                ChartImportResult(added, updated, rejected),
                bundled + imported.sortedBy { it.outputFilename },
                toSave,
                videos,
                pickedChart.takeIf { pickedProblem == null },
                pickedProblem,
            )
        }

    /**
     * Copies [charts] into internal storage, each after unpacking its video from [videos], if it has one there. Returns
     * the charts that couldn't be saved and the videos that couldn't be unpacked; the next sync tries them again. A
     * video that won't unpack doesn't stop its chart: the song works without one, and its play-along says so.
     */
    suspend fun saveImported(context: Context, charts: List<LoadedChart>, videos: List<PackagedVideo> = emptyList()): List<RejectedChart> =
        withContext(Dispatchers.IO) {
            saveLock.withLock {
                // Videos for built-in songs, which have no chart to save.
                val videoOnly = videos.filter { v -> charts.none { it.chart.id == v.chartId } }.mapNotNull { unpackOrReject(context, it) }
                videoOnly + charts.mapNotNull { loaded ->
                    val video = videos.firstOrNull { it.chartId == loaded.chart.id }
                    val videoProblem = video?.let { unpackOrReject(context, it) }
                    try {
                        save(context, loaded)
                        videoProblem
                    } catch (e: IOException) {
                        RejectedChart(video?.fileName ?: "${loaded.chart.id}.json", CHART_NOT_SAVED, loaded.chart.id)
                    }
                }
            }
        }

    private fun unpackOrReject(context: Context, video: PackagedVideo): RejectedChart? {
        val marker = context.getExternalFilesDir("videos")?.let { File(it, retryMarker(video.outputFilename)) }
        val problem = try {
            unpackVideo(context, video)
            null
        } catch (e: SongPackage.Unreadable) {
            // The song itself was read, so only a problem with the video makes sense here.
            e.message?.takeIf { it.startsWith("its video") } ?: "its video couldn't be unpacked"
        } catch (e: IOException) {
            "its video couldn't be unpacked"
        } catch (e: SecurityException) {
            "no permission to read it"
        }
        // The chart is saved anyway, so nothing else would tell the next sync that its video is still to come.
        runCatching { if (problem == null) marker?.delete() else marker?.createNewFile() }
        return problem?.let { RejectedChart(video.fileName, it, video.chartId) }
    }

    private fun retryMarker(videoName: String) = "$videoName.retry"

    /**
     * Unpacks [video] into the app's videos folder, through a temp file, so a video there is always whole. A song file
     * without a video leaves the folder alone.
     */
    private fun unpackVideo(context: Context, video: PackagedVideo) {
        val dir = context.getExternalFilesDir("videos") ?: throw IOException("No storage for videos")
        dir.mkdirs()
        val name = video.outputFilename
        val temp = File(dir, "$name.part")
        try {
            val found = video.open().use { input -> FileOutputStream(temp).use { out -> SongPackage.copyVideo(input, out).also { out.fd.sync() } } }
            if (!found) return
            if (!temp.renameTo(File(dir, name))) throw IOException("Couldn't place $name")
        } finally {
            temp.delete()
        }
    }

    private class NotAChart(val reason: String) : Exception(reason)

    /** [modified] is 0 if unknown. */
    private class ExternalFile(
        val name: String,
        val modified: Long,
        val source: ChartSource,
        val open: () -> InputStream,
        /** The file the user picked to import, rather than one found in a folder. */
        val picked: Boolean = false,
    )

    private fun externalChartFiles(context: Context, videoFolderUri: Uri?): List<ExternalFile> {
        val pushed = context.getExternalFilesDir("videos")?.listFiles().orEmpty()
            .filter { it.isFile && isChartOrSongFile(it.name) }
            .map { ExternalFile(it.name, it.lastModified(), ChartSource.AppVideos, it::inputStream) }
        val picked = videoFolderUri?.let { uri ->
            // The folder may have been deleted or its permission revoked since it was picked.
            runCatching {
                DocumentFile.fromTreeUri(context, uri)?.listFiles().orEmpty()
                    .filter { isChartOrSongFile(it.name.orEmpty()) && it.isFile }
                    .map { doc ->
                        ExternalFile(doc.name.orEmpty(), doc.lastModified(), ChartSource.PickedFolder, open = {
                            context.contentResolver.openInputStream(doc.uri) ?: throw IOException("Can't open ${doc.name}")
                        })
                    }
            }.getOrDefault(emptyList())
        }.orEmpty()
        return pushed + picked
    }

    private fun isChartOrSongFile(name: String) = name.endsWith(".json", ignoreCase = true) || SongPackage.isPackage(name)

    /** Returns null for repertoire backups, which often live in the same folder. */
    private fun parse(file: ExternalFile): SongChart? {
        if (file.name.endsWith(".draft.json", ignoreCase = true)) throw NotAChart("it's still a draft")
        val chart = if (SongPackage.isPackage(file.name)) {
            file.open().use(SongPackage::readSong)
        } else {
            val root = SongChart.json.parseToJsonElement(file.open().use(::readCapped))
            if (root is JsonObject && root["songs"] is JsonArray && "events" !in root) return null
            if (root is JsonObject && "_draft" in root) throw NotAChart("it's still a draft")
            SongChart.json.decodeFromJsonElement(SongChart.serializer(), root)
        }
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
