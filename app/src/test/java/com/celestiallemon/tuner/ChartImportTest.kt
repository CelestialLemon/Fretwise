package com.celestiallemon.tuner

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celestiallemon.tuner.playalong.BeatPoint
import com.celestiallemon.tuner.playalong.ChartImportResult
import com.celestiallemon.tuner.playalong.ChartRepository
import com.celestiallemon.tuner.playalong.ChordEvent
import com.celestiallemon.tuner.playalong.SongChart
import com.celestiallemon.tuner.playalong.VideoLibrary
import com.celestiallemon.tuner.repertoire.BackupFormat
import com.celestiallemon.tuner.repertoire.Level
import com.celestiallemon.tuner.repertoire.RepertoireData
import com.celestiallemon.tuner.repertoire.RepertoireViewModel
import com.celestiallemon.tuner.repertoire.Song
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Adding a song by dropping its chart next to its video, then `⋮ → Sync play-along songs`. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class ChartImportTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val pushedDir = app.getExternalFilesDir("videos")!!
    private val importedDir = File(app.filesDir, "charts")

    private val chart = SongChart(
        id = "campfire",
        title = "Campfire",
        artist = "Nobody",
        capoLabel = "Capo 3",
        bpm = 100.0,
        durationSec = 20.0,
        outputFilename = "Campfire.mp4",
        events = listOf(ChordEvent("G", 0.0, 4.0, section = "Verse"), ChordEvent("C", 4.0, 4.0)),
    )

    private fun json(chart: SongChart) = SongChart.json.encodeToString(SongChart.serializer(), chart)

    private fun push(chart: SongChart, name: String = "${chart.id}.json") = File(pushedDir, name).apply { writeText(json(chart)) }

    private fun import(folder: Uri? = null, songs: List<Song> = emptyList()): ChartImportResult =
        runBlocking { ChartRepository.importExternalCharts(app, folder, songs) }

    private fun song(chartId: String, title: String, artist: String = "") =
        Song(id = "s-$chartId", title = title, artist = artist, levelSince = 0, addedAt = 0, chartId = chartId)

    @Test
    fun bundledChartsAreValidAndCarryNoLyrics() {
        val bundled = ChartRepository.loadBundled(app)
        assertEquals(setOf("mine", "speak_now", "perfect", "love_story", "one_thing", "chahun"), bundled.map { it.id }.toSet())
        for (chart in bundled) {
            assertNull(chart.id, ChartRepository.validateChart(chart))
            assertFalse("lyrics" in app.assets.open("charts/${chart.id}.json").bufferedReader().use { it.readText() })
        }
    }

    @Test
    fun importsPushedChartAndLoadsItWithTheBundledOnes() {
        File(pushedDir, "campfire.json").writeText(json(chart).dropLast(1) + ""","lyrics":[{"text":"la la"}],"videoPath":"/home/me/x.mp4"}""")
        assertEquals(listOf(chart), import().added)
        assertEquals(ChartRepository.loadBundled(app) + chart, ChartRepository.loadAll(app))

        val stored = importedDir.listFiles()!!.single()
        assertEquals("campfire.json", stored.name)
        assertFalse("lyrics" in stored.readText() || "videoPath" in stored.readText())
        assertEquals("A second sync changes nothing", ChartImportResult(), import())
    }

    @Test
    fun importedFileCanNeverShadowABundledChart() {
        importedDir.mkdirs()
        File(importedDir, "mine.json").writeText(json(chart.copy(id = "mine", title = "Hijacked")))
        assertEquals("Mine", ChartRepository.loadAll(app).single { it.id == "mine" }.title)
        push(chart.copy(id = "mine", title = "Mine", artist = "Taylor Swift"))
        assertEquals(listOf("mine.json"), import().rejected.map { it.fileName })
    }

    @Test
    fun rejectsBrokenChartsAndIgnoresBackups() {
        File(pushedDir, "malformed.json").writeText("""{"id": "oops", """)
        File(pushedDir, "not-a-chart.json").writeText("""[1, 2]""")
        push(chart.copy(id = "../evil"), "bad-id.json")
        push(chart.copy(outputFilename = "../Campfire.mp4"), "bad-video.json")
        push(chart.copy(beatPoints = listOf(BeatPoint(0.0, 0.0), BeatPoint(2.0, 4.0), BeatPoint(1.0, 8.0))), "bad-beats.json")
        push(chart.copy(events = emptyList()), "no-chords.json")
        push(chart.copy(bpm = 0.0), "no-tempo.json")
        File(pushedDir, "fretwise-backup.json").writeText(BackupFormat.encode(listOf(song("x", "X"))))
        File(pushedDir, "half-pushed.json.part").writeText("{")

        val result = import()
        assertEquals(
            setOf("malformed.json", "not-a-chart.json", "bad-id.json", "bad-video.json", "bad-beats.json", "no-chords.json", "no-tempo.json"),
            result.rejected.map { it.fileName }.toSet(),
        )
        assertEquals(emptyList<SongChart>(), result.added + ChartRepository.loadImported(app))
    }

    @Test
    fun rejectsChartWhoseIdBelongsToADifferentSong() {
        push(chart)
        assertEquals(1, import(songs = listOf(song("campfire", "Wonderwall", "Oasis"))).rejected.size)
        assertEquals(1, import(songs = listOf(song("campfire", "Campfire", "Somebody Else"))).rejected.size)
        assertEquals(1, import(songs = listOf(song("campfire", " campfire ", "NOBODY"))).added.size)

        // Nor can another song take over an imported chart, or another chart's video.
        push(chart.copy(title = "Wonderwall"))
        push(chart.copy(id = "copycat", title = "Copycat"))
        assertEquals(setOf("campfire.json", "copycat.json"), import().rejected.map { it.fileName }.toSet())
        assertEquals(listOf(chart), ChartRepository.loadImported(app))
    }

    @Test
    fun updatesAnImportedChartEvenIfItsSongWasRenamed() {
        push(chart)
        import()
        val revised = chart.copy(bpm = 102.0)
        push(revised)
        val result = import(songs = listOf(song("campfire", "Campfire (slow version)", "Nobody")))
        assertEquals(listOf(revised), result.updated)
        assertEquals(listOf(revised), ChartRepository.loadImported(app))
        assertEquals("No temp files left", listOf("campfire.json"), importedDir.list()!!.toList())
    }

    @Test
    fun importsFromThePickedVideoFolder() {
        val folder = File(app.cacheDir, "picked").apply { mkdirs() }
        File(folder, "campfire.json").writeText(json(chart))
        File(folder, "backup.json").writeText(BackupFormat.encode(emptyList()))
        File(folder, "broken.json").writeText("{")
        FolderProvider.root = folder
        Robolectric.setupContentProvider(FolderProvider::class.java, FolderProvider.AUTHORITY)
        val tree = DocumentsContract.buildTreeDocumentUri(FolderProvider.AUTHORITY, "root")

        val result = import(tree)
        assertEquals(listOf(chart), result.added)
        assertEquals(listOf("broken.json"), result.rejected.map { it.fileName })
        // A folder that has since disappeared is skipped, not a crash.
        assertEquals(ChartImportResult(), import(DocumentsContract.buildTreeDocumentUri("gone.provider", "root")))
    }

    @Test
    fun syncKeepsLevelsHistoryAndATickMadeWhileItRuns() {
        val existing = Song(
            id = "own", title = "Campfire", artist = "Nobody", bpm = 90, notes = "my notes",
            level = Level.L3, levelSince = 5, addedAt = 4, practiced = listOf("2026-01-02"),
        )
        File(app.filesDir, "repertoire.json")
            .writeText(BackupFormat.json.encodeToString(RepertoireData.serializer(), RepertoireData(songs = listOf(existing))))
        val model = RepertoireViewModel(app)
        try {
            waitUntil { model.state.value.loaded }
            val today = model.state.value.today.toString()

            push(chart)
            model.importBundledCharts()
            model.toggleDone("own") // The main thread hasn't seen the import finish yet.
            waitUntil { model.state.value.song("own")?.chartId != null }

            val synced = model.state.value.song("own")!!
            assertEquals(listOf("2026-01-02", today), synced.practiced)
            assertEquals(
                existing.copy(practiced = synced.practiced, chartId = "campfire", capoLabel = "Capo 3", timeSig = "4/4", chords = listOf("G", "C")),
                synced,
            )
            assertEquals(chart, model.state.value.chartFor(synced))
            assertEquals("The 6 bundled songs were added too", 7, model.state.value.songs.size)

            // A corrected chart updates what came from the chart, and nothing the user set.
            waitUntil { !model.isSyncing }
            push(chart.copy(bpm = 104.0, capoLabel = "Capo 2"))
            model.importBundledCharts()
            waitUntil { model.state.value.song("own")?.capoLabel == "Capo 2" }
            assertEquals(synced.copy(capoLabel = "Capo 2"), model.state.value.song("own"))
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun playAlongScreenFindsImportedChartAndItsVideo() {
        push(chart)
        import()
        val song = song("campfire", "Campfire", "Nobody")
        val intent = PlayAlongActivity.createIntent(app, song, practicedToday = false, practicedDateIso = "2026-01-02")
        ActivityScenario.launch<PlayAlongActivity>(intent).use {
            // The video isn't there yet, so the screen names the file the imported chart expects.
            compose.onNodeWithText("Campfire.mp4", substring = true).assertExists()
        }
        val video = File(pushedDir, "Campfire.mp4").apply { writeText("video") }
        assertEquals(Uri.fromFile(video), VideoLibrary(app).resolveVideo(song, chart))
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue("Timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }
}

/** A one-folder Storage Access Framework provider, standing in for the folder picked on the phone. */
class FolderProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val id = DocumentsContract.getDocumentId(uri)
        val cursor = MatrixCursor(projection!!)
        for (name in if (uri.lastPathSegment == "children") root.list()!!.toList() else listOf(id)) {
            val file = File(root, name)
            val values = mapOf(
                Document.COLUMN_DOCUMENT_ID to name,
                Document.COLUMN_DISPLAY_NAME to name,
                Document.COLUMN_MIME_TYPE to "application/json",
                Document.COLUMN_SIZE to file.length(),
                Document.COLUMN_LAST_MODIFIED to file.lastModified(),
            )
            cursor.addRow(projection.map { values[it] })
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(root, DocumentsContract.getDocumentId(uri)), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        const val AUTHORITY = "com.celestiallemon.tuner.test.folder"
        lateinit var root: File
    }
}
