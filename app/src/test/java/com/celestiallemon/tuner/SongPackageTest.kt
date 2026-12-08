package com.celestiallemon.tuner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celestiallemon.tuner.playalong.ChartLoop
import com.celestiallemon.tuner.playalong.ChartRepository
import com.celestiallemon.tuner.playalong.ChartScan
import com.celestiallemon.tuner.playalong.ChartSource
import com.celestiallemon.tuner.playalong.ChordEvent
import com.celestiallemon.tuner.playalong.PickedFile
import com.celestiallemon.tuner.playalong.RejectedChart
import com.celestiallemon.tuner.playalong.SongChart
import com.celestiallemon.tuner.playalong.SongPackage
import com.celestiallemon.tuner.repertoire.Level
import com.celestiallemon.tuner.repertoire.Song
import com.celestiallemon.tuner.repertoire.chartLink
import com.celestiallemon.tuner.repertoire.mergeBundledCharts
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Song files (`.fretwise`): one file with a song's chart and video, to import, sync and share. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class SongPackageTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val videosDir = app.getExternalFilesDir("videos")!!

    private val chart = SongChart(
        id = "campfire",
        title = "Campfire",
        artist = "Nobody",
        capoLabel = "Capo 3",
        bpm = 100.0,
        durationSec = 20.0,
        outputFilename = "Campfire.mp4",
        events = listOf(ChordEvent("G", 0.0, 4.0, section = "Verse", strum = "soft4"), ChordEvent("C", 4.0, 4.0)),
        loops = listOf(ChartLoop("Verse", listOf("G", "C"))),
        link = "https://example.com/campfire",
    )
    private val video = ByteArray(300_000) { (it * 31).toByte() }

    private fun pack(chart: SongChart, video: ByteArray? = this.video): ByteArray =
        ByteArrayOutputStream().also { SongPackage.write(it, chart, video?.let(::ByteArrayInputStream)) }.toByteArray()

    private fun scan(picked: List<PickedFile> = emptyList(), songs: List<Song> = emptyList(), removed: Set<String> = emptySet()): ChartScan =
        runBlocking { ChartRepository.scanExternalCharts(app, null, songs, picked, removed) }

    private fun sync(picked: List<PickedFile> = emptyList()): ChartScan = scan(picked).also {
        assertEquals(emptyList<RejectedChart>(), runBlocking { ChartRepository.saveImported(app, it.toSave, it.videos) })
    }

    @Test
    fun aSongFileBringsItsChartAndVideoAndIsUnpackedOnlyOnce() {
        File(videosDir, "campfire.fretwise").writeBytes(pack(chart))
        assertEquals(listOf(chart), sync().result.added)
        val loaded = ChartRepository.loadByIdWithSource(app, "campfire")!!
        assertEquals(chart, loaded.chart)
        assertEquals(ChartSource.AppVideos, loaded.source)
        assertArrayEquals(video, File(videosDir, "Campfire.mp4").readBytes())
        assertFalse("No temp file is left", File(videosDir, "Campfire.mp4.part").exists())

        // The next sync finds nothing to do, and doesn't copy the video again.
        val again = sync()
        assertEquals(emptyList<SongChart>(), again.result.added + again.result.updated)
        assertEquals(emptyList<Any>(), again.videos)

        // A video that went missing comes back from the song file.
        File(videosDir, "Campfire.mp4").delete()
        assertEquals(1, sync().videos.size)
        assertArrayEquals(video, File(videosDir, "Campfire.mp4").readBytes())
    }

    @Test
    fun aDeletedSongsFileInTheFolderLeavesItsVideoAlone() {
        File(videosDir, "campfire.fretwise").writeBytes(pack(chart))
        sync()
        File(videosDir, "Campfire.mp4").delete()
        File(videosDir, "campfire.fretwise").writeBytes(pack(chart.copy(bpm = 104.0)))
        val skipped = scan(removed = setOf("campfire"))
        assertEquals(emptyList<Any>(), skipped.videos)
        assertEquals("Nor is its revised chart saved without its video", emptyList<Any>(), skipped.toSave)
        // Once the song is back, the next sync brings both.
        assertEquals(1, scan().videos.size)
        // Picking it brings the video back even while it's deleted.
        val bytes = pack(chart)
        assertEquals(1, scan(listOf(PickedFile("Campfire.fretwise") { ByteArrayInputStream(bytes) }), removed = setOf("campfire")).videos.size)
        // A different song still can't take a deleted song's id.
        val other = pack(chart.copy(title = "Another song"))
        val reuse = scan(listOf(PickedFile("Another.fretwise") { ByteArrayInputStream(other) }), removed = setOf("campfire"))
        assertEquals("“campfire” is already used by “Campfire”", reuse.pickedProblem)
    }

    @Test
    fun aRevisedSongFileReplacesTheChartAndVideo() {
        File(videosDir, "campfire.fretwise").writeBytes(pack(chart))
        sync()
        val revised = chart.copy(bpm = 104.0)
        val newVideo = ByteArray(1_000) { 7 }
        File(videosDir, "campfire.fretwise").writeBytes(pack(revised, newVideo))
        assertEquals(listOf(revised), sync().result.updated)
        assertArrayEquals(newVideo, File(videosDir, "Campfire.mp4").readBytes())
    }

    @Test
    fun aPickedSongFileIsImportedFromWhereverItIs() {
        val bytes = pack(chart)
        val result = sync(listOf(PickedFile("Campfire.fretwise") { ByteArrayInputStream(bytes) })).result
        assertEquals(listOf(chart), result.added)
        assertArrayEquals(video, File(videosDir, "Campfire.mp4").readBytes())
        // And a song file without a video still brings the song.
        val noVideo = chart.copy(id = "quiet", title = "Quiet", outputFilename = "Quiet.mp4")
        val quiet = pack(noVideo, video = null)
        assertEquals(listOf(noVideo), sync(listOf(PickedFile("Quiet.fretwise") { ByteArrayInputStream(quiet) })).result.added)
        assertFalse(File(videosDir, "Quiet.mp4").exists())
    }

    @Test
    fun aBuiltInSongsFileBringsJustItsVideo() {
        // Saved on one phone, imported on another: the app already has the chart, but not the video.
        val mine = ChartRepository.loadBundled(app).single { it.id == "mine" }
        val bytes = pack(mine)
        val scan = sync(listOf(PickedFile("Mine.fretwise") { ByteArrayInputStream(bytes) }))
        assertEquals(emptyList<RejectedChart>(), scan.result.rejected)
        assertEquals(emptyList<SongChart>(), scan.result.added + scan.result.updated + ChartRepository.loadImported(app))
        assertArrayEquals(video, File(videosDir, mine.outputFilename).readBytes())
        // Once it's there, a sync of the same file in a folder doesn't copy it again; picking the file does, as its
        // video may have been made again.
        File(videosDir, "Mine.fretwise").writeBytes(bytes)
        try {
            assertEquals(emptyList<Any>(), scan().videos)
        } finally {
            File(videosDir, "Mine.fretwise").delete()
        }
        assertEquals(1, scan(listOf(PickedFile("Mine.fretwise") { ByteArrayInputStream(bytes) })).videos.size)
    }

    @Test
    fun brokenOrForeignFilesAreRejectedWithAReason() {
        fun zip(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z -> entries.forEach { (name, data) -> z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() } }
        }.toByteArray()
        val songJson = { c: SongChart, format: Int -> """{"fretwise":$format,${SongChart.json.encodeToString(SongChart.serializer(), c).drop(1)}""".toByteArray() }
        val files = mapOf(
            "garbage.fretwise" to "not a zip at all".toByteArray(),
            "empty.fretwise" to zip("readme.txt" to "hi".toByteArray()),
            "future.fretwise" to zip("song.json" to songJson(chart, SongPackage.FORMAT + 1)),
            "plain.fretwise" to zip("song.json" to SongChart.json.encodeToString(SongChart.serializer(), chart).toByteArray()),
            "escape.fretwise" to pack(chart.copy(outputFilename = "../evil.mp4")),
            "script.fretwise" to pack(chart.copy(link = "javascript:alert(1)")),
        )
        val reasons = files.map { (name, bytes) -> PickedFile(name) { ByteArrayInputStream(bytes) } }
            .flatMap { scan(listOf(it)).result.rejected }
            .associate { it.fileName to it.reason }
        assertEquals(
            mapOf(
                "garbage.fretwise" to "it has no song in it",
                "empty.fretwise" to "it has no song in it",
                "future.fretwise" to "it needs a newer version of Fretwise",
                "plain.fretwise" to "it isn't a Fretwise song file",
                "escape.fretwise" to "invalid video filename",
                "script.fretwise" to "invalid link",
            ),
            reasons,
        )
        // Nothing was written.
        assertTrue(videosDir.listFiles().orEmpty().none { it.name.endsWith(".mp4") || it.name.endsWith(".part") })
    }

    @Test
    fun entriesCanNeverChooseWhereAVideoGoes() {
        val bytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("song.json"))
                z.write("""{"fretwise":1,${SongChart.json.encodeToString(SongChart.serializer(), chart).drop(1)}""".toByteArray())
                z.putNextEntry(ZipEntry("../../escape.mp4"))
                z.write(byteArrayOf(1, 2, 3))
                z.putNextEntry(ZipEntry("video.mp4"))
                z.write(video)
            }
        }.toByteArray()
        sync(listOf(PickedFile("tricky.fretwise") { ByteArrayInputStream(bytes) }))
        assertArrayEquals(video, File(videosDir, "Campfire.mp4").readBytes())
        assertFalse(File(videosDir.parentFile!!.parentFile, "escape.mp4").exists())
    }

    @Test
    fun theLinkReachesTheSongWithoutReplacingOneTheUserTypedIn() {
        val added = mergeBundledCharts(emptyList(), listOf(chart), 1_000L).songs.single()
        assertEquals("https://example.com/campfire", added.link)
        val mine = Song(id = "1", title = "Campfire", artist = "Nobody", link = "https://my.tabs/campfire", level = Level.L1, levelSince = 0, addedAt = 0)
        assertEquals("https://my.tabs/campfire", mergeBundledCharts(listOf(mine), listOf(chart), 1_000L).songs.single().link)
    }

    @Test
    fun aLinkTypedInTheAppBecomesOneAChartAccepts() {
        assertEquals("", chartLink("  "))
        assertEquals("https://www.youtube.com/watch?v=x", chartLink(" www.youtube.com/watch?v=x "))
        assertEquals("http://tabs.example/x", chartLink("http://tabs.example/x"))
        assertEquals("", chartLink("ftp://files.example/x"))
        assertEquals("", chartLink("javascript:alert(1)"))
        for (link in listOf("www.youtube.com/watch?v=x", "HTTPS://example.com", "ftp://x/y")) {
            assertNull(link, ChartRepository.validateChart(chart.copy(link = chartLink(link))))
        }
    }

    @Test
    fun aSongFileReadsBackAsTheSameChart() {
        val bytes = pack(chart)
        assertEquals(chart, SongPackage.readSong(ByteArrayInputStream(bytes)))
        val out = ByteArrayOutputStream()
        assertTrue(SongPackage.copyVideo(ByteArrayInputStream(bytes), out))
        assertArrayEquals(video, out.toByteArray())
        assertEquals("AC DC Back in Black.fretwise", SongPackage.fileName("AC/DC Back in Black"))
        assertEquals("song.fretwise", SongPackage.fileName(" ?* "))
    }

    @Test
    fun aSongFileAlwaysSpellsOutItsTempoAndTimeSignature() {
        // A chart at 120 bpm in 4/4 matches the defaults; the file still has to say so for the tools to read it.
        val plain = chart.copy(bpm = 120.0, timeSig = "4/4")
        val json = ZipInputStream(ByteArrayInputStream(pack(plain, video = null))).use { zip ->
            generateSequence { zip.nextEntry }.first { it.name == "song.json" }
            SongChart.json.parseToJsonElement(zip.readBytes().decodeToString()).jsonObject
        }
        assertEquals(120.0, json.getValue("bpm").jsonPrimitive.double, 0.0)
        assertEquals("4/4", json.getValue("timeSig").jsonPrimitive.content)
        assertEquals(plain, SongPackage.readSong(ByteArrayInputStream(pack(plain, video = null))))
    }

    @Test
    fun aSongFileHasEveryFieldTheToolsRequire() {
        // Every field at its default: none may be left out (validateChart in tools/playalong/lib.mjs needs them).
        val plain = SongChart(id = "plain", title = "Plain", durationSec = 10.0, outputFilename = "Plain.mp4", events = listOf(ChordEvent("G", 0.0, 4.0)))
        val json = ZipInputStream(ByteArrayInputStream(pack(plain, video = null))).use { zip ->
            generateSequence { zip.nextEntry }.first { it.name == "song.json" }
            SongChart.json.parseToJsonElement(zip.readBytes().decodeToString()).jsonObject
        }
        for (key in listOf("artist", "keyLabel", "capoLabel", "bpm", "bar1StartSec", "timeSig", "durationSec", "outputFilename", "events")) {
            assertTrue("$key is written", key in json)
        }
        assertFalse("no nulls", json.toString().contains("null"))
        assertEquals(plain, SongPackage.readSong(ByteArrayInputStream(pack(plain, video = null))))
    }

    @Test
    fun aFileWithABrokenEntryNameIsRejectedNotACrash() {
        val bytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("song.json"))
                zip.write("""{"fretwise":1,"id":"campfire","title":"Campfire","durationSec":20,"outputFilename":"Campfire.mp4","events":[{"c":"G","b":0,"n":4}]}""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("zzzz"))
                zip.write(ByteArray(10))
                zip.closeEntry()
            }
        }.toByteArray()
        // The second entry's name isn't valid UTF-8.
        val zzzz = "zzzz".toByteArray()
        var at = 0
        while (true) {
            at = (at until bytes.size - 3).firstOrNull { i -> (0..3).all { bytes[i + it] == zzzz[it] } } ?: break
            for (k in 0..3) bytes[at + k] = 0xFF.toByte()
        }
        val scan = scan(listOf(PickedFile("campfire.fretwise") { ByteArrayInputStream(bytes) }))
        assertEquals("campfire", scan.pickedChart?.id)
        // Looking for its video reads past the broken name: the file is turned down, and the song is still saved.
        val unsaved = runBlocking { ChartRepository.saveImported(app, scan.toSave, scan.videos) }
        assertEquals(listOf(RejectedChart("campfire.fretwise", "its video couldn't be unpacked", "campfire")), unsaved)
        assertEquals("campfire", ChartRepository.loadByIdWithSource(app, "campfire")?.chart?.id)
    }

    @Test
    fun aVideoThatWontUnpackStillLeavesTheSongWorking() {
        SongPackage.maxVideoBytes = 1000
        try {
            val scan = scan(listOf(PickedFile("campfire.fretwise") { ByteArrayInputStream(pack(chart)) }))
            val unsaved = runBlocking { ChartRepository.saveImported(app, scan.toSave, scan.videos) }
            assertEquals(listOf(RejectedChart("campfire.fretwise", "its video is too large", "campfire")), unsaved)
            assertEquals(chart, ChartRepository.loadByIdWithSource(app, "campfire")?.chart)
            assertFalse(File(videosDir, "Campfire.mp4").exists())
        } finally {
            SongPackage.maxVideoBytes = 4L * 1024 * 1024 * 1024
        }
    }

    @Test
    fun aRevisedSongsVideoThatFailedIsTriedAgainByTheNextSync() {
        File(videosDir, "campfire.fretwise").writeBytes(pack(chart))
        sync()
        val revised = chart.copy(bpm = 104.0)
        val newVideo = ByteArray(2_000) { 9 }
        File(videosDir, "campfire.fretwise").writeBytes(pack(revised, newVideo))
        SongPackage.maxVideoBytes = 1000
        try {
            val failed = scan()
            assertEquals(1, runBlocking { ChartRepository.saveImported(app, failed.toSave, failed.videos) }.size)
            assertEquals(revised, ChartRepository.loadByIdWithSource(app, "campfire")?.chart)
        } finally {
            SongPackage.maxVideoBytes = 4L * 1024 * 1024 * 1024
        }
        // The chart is already saved, but the video is still owed.
        assertEquals(1, sync().videos.size)
        assertArrayEquals(newVideo, File(videosDir, "Campfire.mp4").readBytes())
        assertEquals(emptyList<Any>(), sync().videos)
    }

    @Test
    fun anEmptyVideoNeverReplacesOne() {
        sync(listOf(PickedFile("campfire.fretwise") { ByteArrayInputStream(pack(chart)) }))
        sync(listOf(PickedFile("campfire.fretwise") { ByteArrayInputStream(pack(chart, video = ByteArray(0))) }))
        assertArrayEquals(video, File(videosDir, "Campfire.mp4").readBytes())
    }

    @Test
    fun pickingASongFileAgainBringsItsNewVideo() {
        sync(listOf(PickedFile("campfire.fretwise") { ByteArrayInputStream(pack(chart)) }))
        val remade = ByteArray(1000) { 7 }
        val scan = sync(listOf(PickedFile("campfire.fretwise") { ByteArrayInputStream(pack(chart, remade)) }))
        assertEquals(chart, scan.pickedChart)
        assertArrayEquals(remade, File(videosDir, "Campfire.mp4").readBytes())
    }

    @Test
    fun aPickedFileIsJudgedOnItsOwnNotByAFolderFileOfTheSameName() {
        File(videosDir, "campfire.fretwise").writeText("not a zip")
        try {
            val scan = scan(listOf(PickedFile("campfire.fretwise") { ByteArrayInputStream(pack(chart)) }))
            assertNull(scan.pickedProblem)
            assertEquals(chart, scan.pickedChart)
        } finally {
            File(videosDir, "campfire.fretwise").delete()
        }
        val backup = """{"version":1,"songs":[]}"""
        val scan = scan(listOf(PickedFile("fretwise-backup.json") { ByteArrayInputStream(backup.toByteArray()) }))
        assertEquals("it's a backup of your songs: use Import backup instead", scan.pickedProblem)
    }

    @Test
    fun onlyAFinishedSongInAKnownFormatIsRead() {
        fun file(song: String) = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip -> zip.putNextEntry(ZipEntry("song.json")); zip.write(song.toByteArray()); zip.closeEntry() }
        }.toByteArray()
        val body = """"id":"campfire","title":"Campfire","durationSec":20,"outputFilename":"Campfire.mp4","events":[{"c":"G","b":0,"n":4}]"""
        for (format in listOf("0", "-1", "\"1\"")) {
            val e = runCatching { SongPackage.readSong(ByteArrayInputStream(file("{\"fretwise\":$format,$body}"))) }.exceptionOrNull()
            assertEquals(format, "it isn't a Fretwise song file", e?.message)
        }
        val draft = runCatching { SongPackage.readSong(ByteArrayInputStream(file("{\"fretwise\":1,\"_draft\":{},$body}"))) }.exceptionOrNull()
        assertEquals("it's still a draft", draft?.message)
        assertEquals("invalid video filename", ChartRepository.validateChart(chart.copy(outputFilename = "Live: take 2?.mp4")))
    }

    @Test
    fun theToolsExampleSongFileImports() {
        // tools/playalong/examples/campfire_cadence.fretwise is what `playalong.mjs pack` makes of the example chart.
        val packed = File("../tools/playalong/examples/campfire_cadence.fretwise").readBytes()
        val expected = SongChart.decode(File("../tools/playalong/examples/campfire_cadence.json").readText())
        val result = sync(listOf(PickedFile("campfire_cadence.fretwise") { ByteArrayInputStream(packed) })).result
        assertEquals(listOf(expected), result.added)
    }
}
