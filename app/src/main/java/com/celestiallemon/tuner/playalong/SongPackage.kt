package com.celestiallemon.tuner.playalong

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * A Fretwise song file (`.fretwise`): everything one song needs, in one file to share, back up or import.
 *
 * It's a zip holding, in this order:
 * - `song.json`: the song's chart (see `tools/playalong/README.md`): title, artist, tempo, capo, key, chords,
 *   sections, strumming, loops to practice and a link, plus `"fretwise": 1`, the format version. It comes first, so
 *   reading it never means reading past the video.
 * - `video.mp4` (optional): the play-along video.
 *
 * Any other entry is ignored, and nothing in the file chooses where anything is written: the video always lands under
 * its chart's [SongChart.outputFilename] in the app's own videos folder. `tools/playalong/playalong.mjs pack` writes
 * the same format.
 */
object SongPackage {
    const val EXTENSION = ".fretwise"
    const val MIME_TYPE = "application/octet-stream"
    const val FORMAT = 1
    internal const val SONG = "song.json"
    internal const val VIDEO = "video.mp4"
    private const val FORMAT_KEY = "fretwise"
    private const val MAX_SONG_BYTES = 2_000_000
    /** Far more than any play-along video; it stops a small file from unpacking until the phone is full. */
    internal var maxVideoBytes = 4L * 1024 * 1024 * 1024

    /** Writes every field, defaults included, as the tools need them (`validateChart` in lib.mjs); nulls are left out. */
    private val writer = Json(SongChart.json) {
        encodeDefaults = true
        explicitNulls = false
    }

    fun isPackage(name: String) = name.endsWith(EXTENSION, ignoreCase = true)

    /** The file name to suggest for a song called [title]. */
    fun fileName(title: String): String = title.replace(Regex("""[\\/:*?"<>|]+"""), " ").trim().ifBlank { "song" } + EXTENSION

    /** A file that isn't a song file this app can read, and why. */
    class Unreadable(reason: String) : IOException(reason)

    /**
     * Reads `song.json` from a song file. Throws [Unreadable] for anything else: not a zip, no song, a newer format, or
     * a song too large to be a chart. JSON errors come through as [IllegalArgumentException], like for a plain chart.
     */
    fun readSong(stream: InputStream): SongChart {
        val root = SongChart.json.parseToJsonElement(readEntry(stream, SONG) { readCapped(it) } ?: throw Unreadable("it has no song in it"))
        val obj = root as? JsonObject ?: throw Unreadable("it has no song in it")
        val format = (obj[FORMAT_KEY] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()
        if (format == null || format < 1) throw Unreadable("it isn't a Fretwise song file")
        if (format > FORMAT) throw Unreadable("it needs a newer version of Fretwise")
        if ("_draft" in obj) throw Unreadable("it's still a draft")
        return SongChart.json.decodeFromJsonElement(SongChart.serializer(), obj)
    }

    /**
     * Copies the song file's video into [out]. Returns false if it has none, or an empty one. Throws [Unreadable] if it's
     * larger than any real video.
     */
    fun copyVideo(stream: InputStream, out: OutputStream): Boolean = readEntry(stream, VIDEO) { input ->
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxVideoBytes) throw Unreadable("its video is too large")
            out.write(buffer, 0, n)
        }
        total > 0
    } ?: false

    /** Writes a song file for [chart], with [video] if there is one. */
    fun write(out: OutputStream, chart: SongChart, video: InputStream?) {
        val song = JsonObject(mapOf(FORMAT_KEY to JsonPrimitive(FORMAT)) + writer.encodeToJsonElement(SongChart.serializer(), chart).jsonObject)
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(SONG))
            zip.write(song.toString().toByteArray())
            zip.closeEntry()
            if (video != null) {
                // A video doesn't compress; storing it as is keeps export fast.
                zip.setLevel(Deflater.NO_COMPRESSION)
                zip.putNextEntry(ZipEntry(VIDEO))
                video.copyTo(zip)
                zip.closeEntry()
            }
        }
    }

    private fun <T> readEntry(stream: InputStream, name: String, read: (InputStream) -> T): T? = try {
        val zip = ZipInputStream(stream)
        var found: T? = null
        while (found == null) {
            val entry = zip.nextEntry ?: break
            if (!entry.isDirectory && entry.name == name) found = read(zip)
        }
        found
    } catch (e: ZipException) {
        throw Unreadable("it isn't a Fretwise song file")
    } catch (e: IllegalArgumentException) {
        // ZipInputStream's way of saying an entry's name isn't valid UTF-8.
        throw Unreadable("it isn't a Fretwise song file")
    }

    private fun readCapped(stream: InputStream): String {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = stream.read(buffer, 0, minOf(buffer.size, MAX_SONG_BYTES + 1 - bytes.size()))
            if (n < 0) return bytes.toByteArray().decodeToString()
            bytes.write(buffer, 0, n)
            if (bytes.size() > MAX_SONG_BYTES) throw Unreadable("its song is too large")
        }
    }
}
