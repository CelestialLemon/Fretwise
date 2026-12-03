package com.celestiallemon.tuner.playalong

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.celestiallemon.tuner.repertoire.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** A chart file that was found but not imported, and why. */
data class RejectedChart(val fileName: String, val reason: String)

/** What [ChartRepository.importExternalCharts] changed. Charts that were already up to date appear in no list. */
data class ChartImportResult(
    val added: List<SongChart> = emptyList(),
    val updated: List<SongChart> = emptyList(),
    val rejected: List<RejectedChart> = emptyList(),
)

/**
 * Play-along song charts: the ones bundled in `assets/charts/`, plus charts imported from the phone's video
 * folders into `files/charts/` so a new song doesn't need a new APK.
 */
object ChartRepository {
    private const val CHARTS_DIR = "charts"
    private const val MAX_CHART_BYTES = 2_000_000L
    private val idPattern = Regex("^[a-z0-9_]+$")
    private val timeSignatures = setOf("2/4", "3/4", "4/4", "6/8")
    private val importLock = Mutex()

    fun loadBundled(context: Context): List<SongChart> {
        val files = runCatching { context.assets.list(CHARTS_DIR).orEmpty() }.getOrDefault(emptyArray())
        return files
            .filter { it.endsWith(".json", ignoreCase = true) }
            .mapNotNull { fileName ->
                runCatching {
                    context.assets.open("$CHARTS_DIR/$fileName").bufferedReader().use {
                        SongChart.decode(it.readText())
                    }
                }.getOrNull()
            }
            .sortedBy { it.outputFilename.ifBlank { it.title } }
    }

    /** Charts previously copied into internal storage by [importExternalCharts]. */
    fun loadImported(context: Context): List<SongChart> =
        importedDir(context).listFiles().orEmpty()
            .filter { it.isFile && it.extension == "json" }
            .mapNotNull { file -> runCatching { SongChart.decode(file.readText()) }.getOrNull() }
            .filter { validateChart(it) == null }
            .sortedBy { it.outputFilename }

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
        !isPlainMp4Name(chart.outputFilename) -> "invalid video filename"
        else -> null
    }

    private fun isPlainMp4Name(name: String): Boolean =
        name.endsWith(".mp4") && name.removeSuffix(".mp4").isNotBlank() && '/' !in name && '\\' !in name && ".." !in name

    /**
     * Copies valid chart `.json` files from the app's external `videos/` folder and the user's video folder
     * ([videoFolderUri]) into internal storage. Repertoire backups in those folders are ignored. A chart is
     * rejected if its id belongs to a bundled chart or to a different song; re-importing the same song updates it.
     */
    suspend fun importExternalCharts(
        context: Context,
        videoFolderUri: Uri?,
        existingSongs: List<Song>,
    ): ChartImportResult = withContext(Dispatchers.IO) {
        importLock.withLock {
            val bundledIds = loadBundled(context).mapTo(mutableSetOf()) { it.id }
            val known = loadAll(context).associateByTo(mutableMapOf()) { it.id }
            val added = mutableListOf<SongChart>()
            val updated = mutableListOf<SongChart>()
            val rejected = mutableListOf<RejectedChart>()
            val seen = mutableSetOf<String>()

            // Newest first, so if both folders hold a copy of the same song, the latest edit wins.
            for (file in externalChartFiles(context, videoFolderUri).sortedByDescending { it.modified }) {
                try {
                    val chart = parse(file) ?: continue
                    val previous = known[chart.id]
                    val problem = validateChart(chart) ?: when {
                        chart.id in bundledIds -> "“${chart.id}” is a built-in song"
                        previous != null && !sameSong(previous.title, previous.artist, chart) ->
                            "“${chart.id}” is already used by “${previous.title}”"
                        // A song already linked to this imported chart may have been renamed by the user; that's fine.
                        previous == null && existingSongs.any { it.chartId == chart.id && !sameSong(it.title, it.artist, chart) } ->
                            "“${chart.id}” is already used by another song"
                        known.values.any { it.id != chart.id && it.outputFilename.equals(chart.outputFilename, ignoreCase = true) } ->
                            "its video belongs to another song"
                        else -> null
                    }
                    if (problem != null) {
                        rejected += RejectedChart(file.name, problem)
                        continue
                    }
                    if (!seen.add(chart.id) || chart == previous) continue
                    save(context, chart)
                    known[chart.id] = chart
                    if (previous == null) added += chart else updated += chart
                } catch (e: IOException) {
                    rejected += RejectedChart(file.name, "couldn't be read or saved")
                } catch (e: SecurityException) {
                    rejected += RejectedChart(file.name, "no permission to read it")
                } catch (e: IllegalArgumentException) { // Includes every JSON parsing error.
                    rejected += RejectedChart(file.name, "not a valid chart file")
                }
            }
            ChartImportResult(added, updated, rejected)
        }
    }

    private class ExternalFile(val name: String, val modified: Long, val size: Long, val read: () -> String)

    private fun externalChartFiles(context: Context, videoFolderUri: Uri?): List<ExternalFile> {
        val pushed = context.getExternalFilesDir("videos")?.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".json", ignoreCase = true) }
            .map { ExternalFile(it.name, it.lastModified(), it.length(), it::readText) }
        val picked = videoFolderUri?.let { uri ->
            // The folder may have been deleted or its permission revoked since it was picked.
            runCatching {
                DocumentFile.fromTreeUri(context, uri)?.listFiles().orEmpty()
                    .filter { it.name?.endsWith(".json", ignoreCase = true) == true && it.isFile }
                    .map { doc ->
                        ExternalFile(doc.name.orEmpty(), doc.lastModified(), doc.length()) {
                            val stream = context.contentResolver.openInputStream(doc.uri) ?: throw IOException("Can't open ${doc.name}")
                            stream.bufferedReader().use { it.readText() }
                        }
                    }
            }.getOrDefault(emptyList())
        }.orEmpty()
        return pushed + picked
    }

    /** Returns null for repertoire backups, which often live in the same folder. */
    private fun parse(file: ExternalFile): SongChart? {
        require(file.size <= MAX_CHART_BYTES) { "Too large to be a chart" }
        val root = SongChart.json.parseToJsonElement(file.read())
        if (root is JsonObject && root["songs"] is JsonArray && "events" !in root) return null
        return SongChart.json.decodeFromJsonElement(SongChart.serializer(), root)
    }

    private fun sameSong(title: String, artist: String, chart: SongChart): Boolean {
        fun key(text: String) = text.lowercase().filter(Char::isLetterOrDigit)
        return key(title) == key(chart.title) &&
            (artist.isBlank() || chart.artist.isBlank() || key(artist) == key(chart.artist))
    }

    private fun importedDir(context: Context) = File(context.filesDir, CHARTS_DIR)

    /** Writes a temp file and renames it into place, so a chart on disk is always complete. */
    private fun save(context: Context, chart: SongChart) {
        val dir = importedDir(context).apply { mkdirs() }
        val temp = File(dir, "${chart.id}.json.tmp")
        FileOutputStream(temp).use { out ->
            out.write(SongChart.json.encodeToString(SongChart.serializer(), chart).toByteArray())
            out.fd.sync()
        }
        if (!temp.renameTo(File(dir, "${chart.id}.json"))) {
            temp.delete()
            throw IOException("Couldn't save ${chart.id}")
        }
    }
}
