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
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celestiallemon.tuner.playalong.BeatPoint
import com.celestiallemon.tuner.playalong.ChartLoop
import com.celestiallemon.tuner.playalong.ChartImportResult
import com.celestiallemon.tuner.playalong.ChartRepository
import com.celestiallemon.tuner.playalong.ChartSource
import com.celestiallemon.tuner.playalong.ChordEvent
import com.celestiallemon.tuner.playalong.LoadedChart
import com.celestiallemon.tuner.playalong.RejectedChart
import com.celestiallemon.tuner.playalong.SongChart
import com.celestiallemon.tuner.playalong.SongPackage
import com.celestiallemon.tuner.playalong.VideoLibrary
import com.celestiallemon.tuner.repertoire.BackupFormat
import com.celestiallemon.tuner.repertoire.Level
import com.celestiallemon.tuner.repertoire.RepertoireData
import com.celestiallemon.tuner.repertoire.RepertoireViewModel
import com.celestiallemon.tuner.repertoire.Song
import com.celestiallemon.tuner.repertoire.SongDraft
import com.celestiallemon.tuner.repertoire.facts
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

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

    private val pickedDir = File(app.cacheDir, "picked")

    /** Makes [pickedDir] the video folder the user picked, behind a storage provider. */
    private fun pickFolder(): Uri {
        pickedDir.mkdirs()
        FolderProvider.root = pickedDir
        FolderProvider.modified = null
        Robolectric.setupContentProvider(FolderProvider::class.java, FolderProvider.AUTHORITY)
        return DocumentsContract.buildTreeDocumentUri(FolderProvider.AUTHORITY, "root").also { VideoLibrary(app).folderUri = it }
    }

    private fun json(chart: SongChart) = SongChart.json.encodeToString(SongChart.serializer(), chart)

    private fun push(chart: SongChart, name: String = "${chart.id}.json") = File(pushedDir, name).apply { writeText(json(chart)) }

    private fun import(folder: Uri? = null, songs: List<Song> = emptyList()): ChartImportResult = runBlocking {
        val scan = ChartRepository.scanExternalCharts(app, folder, songs)
        assertEquals(emptyList<RejectedChart>(), ChartRepository.saveImported(app, scan.toSave))
        assertEquals(ChartRepository.loadAll(app), scan.charts)
        scan.result
    }

    private fun loadById(id: String) = ChartRepository.loadByIdWithSource(app, id)?.chart

    /** Finds the video like the play-along screen does. */
    private fun resolveVideo(song: Song): Uri? {
        val loaded = ChartRepository.loadByIdWithSource(app, song.chartId!!)
        return VideoLibrary(app).resolveVideo(song, loaded?.chart, loaded?.source)
    }

    private fun song(chartId: String, title: String, artist: String = "") =
        Song(id = "s-$chartId", title = title, artist = artist, levelSince = 0, addedAt = 0, chartId = chartId)

    @Test
    fun bundledChartsAreValidAndCarryNoLyrics() {
        val bundled = ChartRepository.loadBundled(app)
        assertEquals(setOf("mine", "speak_now", "perfect", "love_story", "one_thing", "chahun"), bundled.map { it.id }.toSet())
        for (chart in bundled) {
            assertNull(chart.id, ChartRepository.validateChart(chart))
            assertFalse("lyrics" in app.assets.open("charts/${chart.id}.json").bufferedReader().use { it.readText() })
            assertTrue("${chart.id} comes with loops to practice", chart.loops.isNotEmpty())
        }
    }

    @Test
    fun aChartsLoopsSurviveImport() {
        val looped = chart.copy(loops = listOf(ChartLoop("Verse", listOf("G", "C", "G", "G")), ChartLoop("", listOf("C", "G"))))
        push(looped)
        assertEquals(listOf(looped), import().added)
        assertEquals(looped.loops, loadById("campfire")?.loops)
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
        push(chart.copy(loops = listOf(ChartLoop("Verse", listOf("G", "D")))), "loop-off-song.json")
        push(chart.copy(loops = listOf(ChartLoop("Verse", listOf("G", "G")))), "loop-one-chord.json")
        push(chart.copy(loops = listOf(ChartLoop("Verse", List(17) { if (it % 2 == 0) "G" else "C" }))), "loop-too-long.json")
        File(pushedDir, "fretwise-backup.json").writeText(BackupFormat.encode(listOf(song("x", "X"))))
        File(pushedDir, "half-pushed.json.part").writeText("{")

        val result = import()
        assertEquals(
            setOf(
                "malformed.json", "not-a-chart.json", "bad-id.json", "bad-video.json", "bad-beats.json", "no-chords.json", "no-tempo.json",
                "loop-off-song.json", "loop-one-chord.json", "loop-too-long.json",
            ),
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
        val tree = pickFolder()
        File(pickedDir, "campfire.json").writeText(json(chart))
        File(pickedDir, "backup.json").writeText(BackupFormat.encode(emptyList()))
        File(pickedDir, "broken.json").writeText("{")

        val result = import(tree)
        assertEquals(listOf(chart), result.added)
        assertEquals(listOf("broken.json"), result.rejected.map { it.fileName })
        // A folder that has since disappeared is skipped, not a crash.
        assertEquals(ChartImportResult(), import(DocumentsContract.buildTreeDocumentUri("gone.provider", "root")))
    }

    @Test
    fun readsNoMoreOfAFileThanAChartCanHold() {
        val tree = pickFolder()
        File(pickedDir, "endless.json").writeText("") // The provider says it's 0 bytes long, i.e. that it doesn't know.
        var served = 0L
        val endless = object : InputStream() {
            override fun read() = ' '.code.also { served++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b.fill(' '.code.toByte(), off, off + len)
                served += len
                check(served < 50_000_000) { "Still reading" }
                return len
            }
        }
        shadowOf(app.contentResolver).registerInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, "endless.json"), endless)
        File(pushedDir, "big.json").writeText(" ".repeat(2_000_001 - json(chart).length) + json(chart))

        val tooLarge = setOf("endless.json", "big.json").map { RejectedChart(it, "too large to be a chart") }.toSet()
        assertEquals(tooLarge, import(tree).rejected.toSet())
        assertEquals(2_000_001L, served)

        File(pushedDir, "big.json").writeText(" ".repeat(2_000_000 - json(chart).length) + json(chart))
        assertEquals("Exactly at the limit is fine", listOf(chart), import().added)
    }

    @Test
    fun draftsNeverReachTheAppNorBeatAFinishedChart() {
        push(chart).setLastModified(1_000_000)
        fun draft(name: String, text: String) = File(pushedDir, name).apply { writeText(text) }.name
        val drafts = listOf(
            draft("chart.draft.json", json(chart.copy(bpm = 1.0))),
            draft("marked.json", json(chart).dropLast(1) + ""","_draft":{"status":"DRAFT"}}"""),
            draft("null.json", json(chart).dropLast(1) + ""","_draft":null}"""),
        ) + listOf(
            chart.copy(title = "TODO"),
            chart.copy(artist = "todo"),
            chart.copy(keyLabel = "TODO (maybe G major)"),
            chart.copy(capoLabel = "Capo TODO"),
            chart.copy(events = listOf(ChordEvent("TODO", 0.0, 4.0))),
            chart.copy(events = listOf(ChordEvent("G", 0.0, 4.0, section = "Todo: name the sections"))),
        ).mapIndexed { i, unfinished -> push(unfinished, "todo$i.json").name }

        val result = import()
        assertEquals(drafts.toSet(), result.rejected.map { it.fileName }.toSet())
        assertEquals(listOf(chart), result.added)

    }

    @Test
    fun todoIsAlsoAWordInSongTitles() {
        // The same lists as in tools/playalong/test/run_tests.mjs.
        val drafts = listOf(
            "TODO", "todo", " Todo ", "[TODO]", "[todo] name", "TODO: Song Title", "Todo: name it", "TODO (check)", "todo(check)",
            "TODO - check", "TODO- check", "Song TODO",
        )
        val songs = listOf("TODO DE TI", "Todo de Ti", "todo de ti", "SOBRE TODO", "Sobre Todo (Live)", "TODO DE TI (Live)", "Método: Uno", "Todo-Poderoso")
        (drafts + songs).forEachIndexed { i, title -> push(chart.copy(id = "song$i", title = title, outputFilename = "$i.mp4"), "$title.json") }
        val result = import()
        assertEquals(drafts.map { "$it.json" }.toSet(), result.rejected.map { it.fileName }.toSet())
        assertEquals(songs.toSet(), result.added.map { it.title }.toSet())
    }

    @Test
    fun aChartExportedByTheToolsCanBeImported() {
        val exported = File("../tools/playalong/examples/campfire_cadence.json")
        val expected = SongChart.decode(exported.readText())
        assertEquals("Campfire Cadence", expected.title)
        assertEquals(listOf("Verse", "Chorus", "Outro"), expected.sections().map { it.name })
        assertTrue(expected.events.last().letRing)
        exported.copyTo(File(pushedDir, exported.name))
        assertEquals(listOf(expected), import().added)
    }

    @Test
    fun chartAndVideoComeFromTheSameFolder() {
        val tree = pickFolder()
        val usbVideo = Uri.fromFile(File(pushedDir, "Campfire.mp4").apply { writeText("usb") })
        File(pickedDir, "Campfire.mp4").writeText("picked")
        val pickedVideo = DocumentsContract.buildDocumentUriUsingTree(tree, "Campfire.mp4")
        val usbChart = chart.copy(bpm = 111.0)
        val pickedChart = chart.copy(bpm = 122.0)
        val song = song("campfire", "Campfire", "Nobody")

        fun syncAndResolve(usbModified: Long, pickedModified: Long, usb: SongChart = usbChart, picked: SongChart = pickedChart): Pair<SongChart, Uri?> {
            importedDir.deleteRecursively()
            push(usb).setLastModified(usbModified)
            File(pickedDir, "campfire.json").writeText(json(picked))
            FolderProvider.modified = pickedModified
            import(tree)
            val synced = loadById("campfire")!!
            return synced to resolveVideo(song)
        }

        assertEquals("USB copy is newer", usbChart to usbVideo, syncAndResolve(2_000_000, 1_000_000))
        assertEquals("Picked copy is newer", pickedChart to pickedVideo, syncAndResolve(1_000_000, 2_000_000))
        assertEquals("A known time beats an unknown one", usbChart to usbVideo, syncAndResolve(1_000_000, 0))
        assertEquals("Neither time is known", pickedChart to pickedVideo, syncAndResolve(0, 0))
        assertEquals("Same time", pickedChart to pickedVideo, syncAndResolve(1_000_000, 1_000_000))
        assertEquals("Same chart", chart to usbVideo, syncAndResolve(2_000_000, 1_000_000, chart, chart))

        // The chart stays the same, but a newer copy of the pair arrives in the other folder.
        FolderProvider.modified = 3_000_000
        assertEquals(ChartImportResult(), import(tree))
        assertEquals(pickedVideo, resolveVideo(song))

        // A video linked to the song by hand always wins.
        val linked = Uri.fromFile(File(app.cacheDir, "linked.mp4").apply { writeText("linked") })
        assertEquals(linked, resolveVideo(song.copy(videoUri = linked.toString())))

        // The other folder is still searched if the video is missing, and first for bundled songs.
        assertEquals(usbChart to usbVideo, syncAndResolve(2_000_000, 1_000_000))
        File(pushedDir, "Campfire.mp4").delete()
        assertEquals(pickedVideo, resolveVideo(song))
        val bundled = loadById("mine")!!
        for (dir in listOf(pushedDir, pickedDir)) File(dir, bundled.outputFilename).writeText("video")
        File(importedDir, "mine.json").writeText("""{"importedFrom":"app_videos"}""")
        assertEquals(
            DocumentsContract.buildDocumentUriUsingTree(tree, bundled.outputFilename),
            resolveVideo(song("mine", "Mine")),
        )
    }

    @Test
    fun theVideoMatchesTheChartThatWasReadEvenIfASyncReplacesItMeanwhile() {
        val tree = pickFolder()
        val usbVideo = Uri.fromFile(File(pushedDir, "Campfire.mp4").apply { writeText("usb") })
        File(pickedDir, "Campfire.mp4").writeText("picked")
        val pickedVideo = DocumentsContract.buildDocumentUriUsingTree(tree, "Campfire.mp4")
        val song = song("campfire", "Campfire", "Nobody")
        push(chart).setLastModified(1_000_000)
        import(tree)
        val before = ChartRepository.loadByIdWithSource(app, "campfire")!!
        assertEquals(LoadedChart(chart, ChartSource.AppVideos), before)

        val revised = chart.copy(bpm = 122.0)
        File(pickedDir, "campfire.json").writeText(json(revised))
        import(tree)
        val after = ChartRepository.loadByIdWithSource(app, "campfire")!!
        assertEquals(LoadedChart(revised, ChartSource.PickedFolder), after)

        assertEquals(usbVideo, VideoLibrary(app).resolveVideo(song, before.chart, before.source))
        assertEquals(pickedVideo, VideoLibrary(app).resolveVideo(song, after.chart, after.source))
        importedDir.deleteRecursively()
        assertEquals(usbVideo, VideoLibrary(app).resolveVideo(song, before.chart, before.source))
    }

    @Test
    fun sectionAndStrumCanBeNull() {
        File(pushedDir, "campfire.json").writeText(
            """{"id":"campfire","title":"Campfire","artist":"Nobody","keyLabel":"","capoLabel":"Capo 3","bpm":100,"bar1StartSec":0,
               "timeSig":"4/4","durationSec":20,"outputFilename":"Campfire.mp4","events":[{"c":"G","b":0,"n":4,"section":null,"strum":null}]}""",
        )
        assertEquals(listOf(chart.copy(events = listOf(ChordEvent("G", 0.0, 4.0)))), import().added)
    }

    @Test
    fun loadByIdReadsOneChart() {
        assertEquals(ChartRepository.loadBundled(app).single { it.id == "mine" }, loadById("mine"))
        push(chart)
        import()
        assertEquals(chart, loadById("campfire"))
        File(importedDir, "mine.json").writeText(json(chart.copy(id = "mine", title = "Hijacked")))
        assertEquals("Mine", loadById("mine")!!.title)
        File(importedDir, "other.json").writeText(json(chart))
        for (unknown in listOf("nope", "", "other", "../charts/campfire", "CAMPFIRE")) assertNull(unknown, loadById(unknown))
    }

    @Test
    fun videosAreLeftOutOfBackupsAndTransfers() {
        val excludedFrom = mutableListOf<String>()
        val xml = app.resources.getXml(R.xml.data_extraction_rules)
        var parent = ""
        while (xml.next() != XmlPullParser.END_DOCUMENT) {
            if (xml.eventType != XmlPullParser.START_TAG) continue
            if (xml.name != "exclude") parent = xml.name
            else if (xml.getAttributeValue(null, "domain") == "external" && xml.getAttributeValue(null, "path") == ".") excludedFrom += parent
        }
        assertEquals(listOf("cloud-backup", "device-transfer"), excludedFrom)
    }

    private val repertoireFile = File(app.filesDir, "repertoire.json")

    private fun savedData() = BackupFormat.json.decodeFromString(RepertoireData.serializer(), repertoireFile.readText())

    private fun savedSongs() = savedData().songs

    /** Starts the app's repertoire, runs [block], waits until what it changed is on disk (if [saved]), and stops it again. */
    private fun withModel(saved: Boolean = true, block: (RepertoireViewModel) -> Unit) {
        val model = RepertoireViewModel(app)
        try {
            waitUntil { model.state.value.loaded }
            block(model)
            waitUntil { !model.isSyncing }
            waitUntil {
                !saved || repertoireFile.exists() && savedData().let {
                    it.songs == model.state.value.songs && it.removedCharts == model.state.value.removedCharts
                }
            }
        } finally {
            model.viewModelScope.cancel()
        }
    }

    private fun RepertoireViewModel.sync(): Song {
        importBundledCharts()
        waitUntil { !isSyncing }
        return campfire()
    }

    private fun RepertoireViewModel.campfire() = state.value.songs.single { it.chartId == "campfire" }

    /** A repertoire saved before [Song.syncedChart] was recorded, with the chart it was made from. */
    private fun saveLegacyRepertoire() {
        push(chart)
        import()
        repertoireFile.writeText(
            """{"version":1,"songs":[{"id":"old","title":"Campfire","artist":"Nobody","bpm":100,"levelSince":5,"addedAt":4,
               "practiced":["2026-01-02"],"chartId":"campfire","capoLabel":"Capo 7","chords":["G","C"]}]}""",
        )
        assertNull(BackupFormat.decode(repertoireFile.readText()).single().syncedChart)
    }

    /** Makes every write of [file] fail until the returned folder is deleted: it's where the temp file should go. */
    private fun blockWritesTo(file: File) = File(file.path + ".tmp").apply { assertTrue(mkdirs()) }

    private val revised = chart.copy(bpm = 140.0, capoLabel = "Capo 5", keyLabel = "Key of A")

    private fun Song.synced() = listOf(id, bpm, capoLabel, keyLabel)

    @Test
    fun aFirstSyncThatStopsBeforeSavingTheSongsIsDoneAgainByTheNextOne() {
        saveLegacyRepertoire()
        val before = repertoireFile.readText()
        push(revised)
        val blocker = blockWritesTo(repertoireFile)
        withModel(saved = false) { it.sync() }
        assertEquals(before, repertoireFile.readText())
        assertEquals("The old chart still shows what the user changed", chart, loadById("campfire"))

        blocker.delete()
        withModel { assertEquals(listOf("old", 140, "Capo 7", "Key of A"), it.sync().synced()) }
        assertEquals(revised, loadById("campfire"))
    }

    @Test
    fun aFirstSyncThatStopsBeforeSavingTheChartsIsFinishedByTheNextOne() {
        saveLegacyRepertoire()
        push(revised)
        val blocker = blockWritesTo(File(importedDir, "campfire.json"))
        withModel { assertEquals(listOf("old", 140, "Capo 7", "Key of A"), it.sync().synced()) }
        assertEquals(chart, loadById("campfire"))

        withModel { it.edit("old", SongDraft("My campfire", "Me", bpm = 90)) }
        blocker.delete()
        withModel { model ->
            val song = model.sync()
            assertEquals(listOf("old", 90, "Capo 7", "Key of A"), song.synced())
            assertEquals("My campfire", song.title)
        }
        assertEquals(revised, loadById("campfire"))
    }

    @Test
    fun aNewSongRenamedBeforeItsChartWasSavedStillGetsIt() {
        push(chart)
        val blocker = blockWritesTo(File(importedDir, "campfire.json"))
        withModel { model -> model.edit(model.sync().id, SongDraft("My campfire", "Me", bpm = 90)) }
        assertNull(loadById("campfire"))
        blocker.delete()
        withModel { assertEquals("My campfire" to 90, it.sync().let { song -> song.title to song.bpm }) }
        assertEquals(chart, loadById("campfire"))
    }

    @Test
    fun aRestoredSongCatchesUpWithAChartThatWasRevisedSince() {
        push(chart)
        withModel { assertEquals(100, it.sync().bpm) }
        push(revised)
        assertEquals(1, import().updated.size)
        assertEquals(100, savedSongs().single { it.chartId == "campfire" }.bpm)
        withModel { assertEquals(listOf(140, "Capo 5", "Key of A"), it.sync().synced().drop(1)) }
    }

    @Test
    fun syncDoesNotBringBackATempoTheUserCleared() {
        push(chart)
        withModel { model ->
            val song = model.sync()
            model.edit(song.id, SongDraft(song.title, song.artist, bpm = null))
            assertNull(model.sync().bpm)
            push(chart.copy(capoLabel = "Capo 2"))
            assertEquals(null to "Capo 2", model.sync().let { it.bpm to it.capoLabel })
        }
        withModel { assertNull("Nor after a restart", it.sync().bpm) }
    }

    @Test
    fun syncsARepertoireSavedBeforeSyncsWereRecorded() {
        push(chart)
        import()
        repertoireFile.writeText(
            """{"version":1,"songs":[{"id":"old","title":"Campfire","artist":"Nobody","bpm":100,"levelSince":5,"addedAt":4,
               "practiced":["2026-01-02"],"chartId":"campfire","capoLabel":"Capo 3","chords":["G","C"]}]}""",
        )
        assertNull(BackupFormat.decode(repertoireFile.readText()).single().syncedChart)
        push(chart.copy(bpm = 104.0))
        withModel { model ->
            val song = model.sync()
            assertEquals("old", song.id)
            assertEquals(listOf(104, "Capo 3", "4/4", listOf("2026-01-02")), listOf(song.bpm, song.capoLabel, song.timeSig, song.practiced))
            assertEquals(song, BackupFormat.decode(BackupFormat.encode(listOf(song))).single())
        }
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
                existing.copy(
                    practiced = synced.practiced, chartId = "campfire", capoLabel = "Capo 3", timeSig = "4/4", chords = listOf("G", "C"),
                    syncedChart = chart.facts(),
                ),
                synced,
            )
            assertEquals(chart, model.state.value.chartFor(synced))
            assertEquals("The 6 bundled songs were added too", 7, model.state.value.songs.size)

            // A corrected chart updates what came from the chart, and nothing the user set.
            waitUntil { !model.isSyncing }
            val revised = chart.copy(bpm = 104.0, capoLabel = "Capo 2")
            push(revised)
            model.importBundledCharts()
            waitUntil { model.state.value.song("own")?.capoLabel == "Capo 2" }
            assertEquals(synced.copy(capoLabel = "Capo 2", syncedChart = revised.facts()), model.state.value.song("own"))
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun playAlongScreenFindsImportedChartAndItsVideo() {
        push(chart)
        import()
        pickFolder()
        FolderProvider.callers.clear()
        val song = song("campfire", "Campfire", "Nobody")
        val intent = PlayAlongActivity.createIntent(app, song, practicedToday = false, practicedDateIso = "2026-01-02")
        ActivityScenario.launch<PlayAlongActivity>(intent).use {
            // The video isn't there yet, so the screen names the file the imported chart expects.
            // It looks for both off the main thread.
            waitUntil { compose.onAllNodesWithText("Campfire.mp4", substring = true).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(FolderProvider.callers.isNotEmpty())
            assertFalse(Looper.getMainLooper().thread in FolderProvider.callers)
        }
        val video = File(pushedDir, "Campfire.mp4").apply { writeText("video") }
        assertEquals(Uri.fromFile(video), resolveVideo(song))
    }

    private fun RepertoireViewModel.hasCampfire() = state.value.songs.any { it.chartId == "campfire" }

    @Test
    fun aDeletedPlayAlongSongStaysDeleted() {
        push(chart)
        withModel { model ->
            model.delete(model.sync().id)
            model.importBundledCharts()
            waitUntil { !model.isSyncing }
            assertFalse("A sync doesn't add it back", model.hasCampfire())
        }
        withModel { model ->
            model.importBundledCharts()
            waitUntil { !model.isSyncing }
            assertFalse("Nor a sync after a restart", model.hasCampfire())
        }
    }

    @Test
    fun undoingADeleteKeepsTheSongThroughTheNextSync() {
        push(chart)
        withModel { model ->
            val song = model.sync()
            model.delete(song.id)
            runBlocking { model.messages.first { it.text.startsWith("Deleted") } }.undo!!()
            assertEquals(song.id, model.sync().id)
            assertEquals(emptySet<String>(), model.state.value.removedCharts)
        }
    }

    @Test
    fun aPickedFileWhoseChartCantBeSavedChangesNoSong() {
        push(chart)
        val revisedFile = File(app.cacheDir, "Campfire2.fretwise").apply { outputStream().use { SongPackage.write(it, revised, null) } }
        val newFile = File(app.cacheDir, "Ember.fretwise").apply {
            outputStream().use { SongPackage.write(it, chart.copy(id = "ember", title = "Ember", outputFilename = "Ember.mp4"), null) }
        }
        withModel { model ->
            val song = model.sync()
            model.add(SongDraft("Ember", "Nobody"))
            val texts = mutableListOf<String>()
            model.viewModelScope.launch { model.messages.collect { texts += it.text } }
            val blockers = listOf(blockWritesTo(File(importedDir, "campfire.json")), blockWritesTo(File(importedDir, "ember.json")))
            for (file in listOf(revisedFile, newFile)) {
                model.importSongFile(Uri.fromFile(file))
                waitUntil { texts.any { it.startsWith("Couldn't import ${file.name}") } }
                assertEquals("Couldn't import ${file.name}: it couldn't be saved", texts.last())
            }
            blockers.forEach { it.deleteRecursively() }
            assertEquals("A revised chart changed nothing", song, model.campfire())
            assertEquals(chart, model.state.value.charts["campfire"])
            val ember = model.state.value.songs.single { it.title == "Ember" }
            assertNull("A song typed in by hand isn't linked to a chart that isn't there", ember.chartId)
            assertNull(model.state.value.charts["ember"])
        }
    }

    @Test
    fun undoingADeleteAfterTheSongCameBackDoesNotAddItTwice() {
        push(chart)
        val file = File(app.cacheDir, "Campfire.fretwise").apply { outputStream().use { SongPackage.write(it, chart, null) } }
        withModel { model ->
            model.delete(model.sync().id)
            val undo = runBlocking { model.messages.first { it.text.startsWith("Deleted") } }.undo!!
            model.importSongFile(Uri.fromFile(file))
            waitUntil { !model.isSyncing && model.hasCampfire() }
            undo()
            assertEquals(1, model.state.value.songs.count { it.chartId == "campfire" })
            assertEquals(model.state.value.songs.size, model.state.value.songs.map { it.id }.toSet().size)
        }
    }

    @Test
    fun aDeletedBuiltInSongStaysDeletedAndIsNotCounted() {
        val builtIn = ChartRepository.loadBundled(app).first()
        withModel { model ->
            model.importBundledCharts()
            waitUntil { !model.isSyncing }
            val all = ChartRepository.loadBundled(app).size
            val before = runBlocking { withTimeout(10_000) { model.messages.first { it.text.startsWith("All ") } } }
            assertEquals("All $all play-along songs are already in your practice list", before.text)
            model.delete(model.state.value.songs.single { it.chartId == builtIn.id }.id)
            model.importBundledCharts()
            waitUntil { !model.isSyncing }
            assertTrue(model.state.value.songs.none { it.chartId == builtIn.id })
            val total = all - 1
            val summary = runBlocking { withTimeout(10_000) { model.messages.first { it.text.startsWith("All ") } } }
            assertEquals("All $total play-along songs are already in your practice list", summary.text)
        }
    }

    @Test
    fun aBackupRemembersWhichSongsWereDeleted() {
        push(chart)
        val backup = File(app.cacheDir, "backup.json")
        withModel { model ->
            model.delete(model.sync().id)
            model.export(Uri.fromFile(backup))
            waitUntil { backup.length() > 0 }
        }
        assertEquals(setOf("campfire"), BackupFormat.decodeData(backup.readText()).removedCharts)
        repertoireFile.delete()
        withModel { model ->
            model.readImport(Uri.fromFile(backup))
            waitUntil { model.state.value.pendingImport != null }
            model.confirmImport()
            model.importBundledCharts()
            waitUntil { !model.isSyncing }
            assertFalse("A restored backup keeps it deleted", model.hasCampfire())
            assertEquals(setOf("campfire"), model.state.value.removedCharts)
        }
    }

    @Test
    fun importingADeletedSongsFileBringsItBack() {
        push(chart)
        val file = File(app.cacheDir, "Campfire.fretwise").apply { outputStream().use { SongPackage.write(it, chart, null) } }
        withModel { model ->
            model.delete(model.sync().id)
            model.importSongFile(Uri.fromFile(file))
            waitUntil { !model.isSyncing && model.hasCampfire() }
            assertEquals(emptySet<String>(), model.state.value.removedCharts)
        }
        withModel { model ->
            model.importBundledCharts()
            waitUntil { !model.isSyncing }
            assertTrue("It stays after the next sync", model.hasCampfire())
        }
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
        callers += Thread.currentThread()
        val id = DocumentsContract.getDocumentId(uri)
        val cursor = MatrixCursor(projection!!)
        for (name in if (uri.lastPathSegment == "children") root.list()!!.toList() else listOf(id)) {
            val file = File(root, name)
            val values = mapOf(
                Document.COLUMN_DOCUMENT_ID to name,
                Document.COLUMN_DISPLAY_NAME to name,
                Document.COLUMN_MIME_TYPE to "application/json",
                Document.COLUMN_SIZE to file.length(),
                Document.COLUMN_LAST_MODIFIED to (modified ?: file.lastModified()),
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
        /** Overrides every file's modification time; 0 means unknown. */
        var modified: Long? = null
        /** Every thread that has queried this provider. */
        val callers: MutableSet<Thread> = ConcurrentHashMap.newKeySet()
    }
}
