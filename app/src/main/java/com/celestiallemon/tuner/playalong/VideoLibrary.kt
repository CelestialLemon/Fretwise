package com.celestiallemon.tuner.playalong

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.celestiallemon.tuner.repertoire.Song
import java.io.File

/**
 * Resolves local play-along `.mp4` videos from a song's individually linked video URI ([Song.videoUri]), and otherwise
 * from two folders, starting with the one the song's chart was imported from:
 * - a user-selected Storage Access Framework folder (`OpenDocumentTree`),
 * - the app's external `videos/` folder (`/sdcard/Android/data/<pkg>/files/videos/`).
 */
class VideoLibrary(private val context: Context) {
    private val prefs = context.getSharedPreferences("playalong", Context.MODE_PRIVATE)

    var folderUri: Uri?
        get() = prefs.getString(KEY_FOLDER_URI, null)?.takeIf { it.isNotBlank() }?.toUri()
        set(value) {
            prefs.edit { putString(KEY_FOLDER_URI, value?.toString()) }
        }

    /** Human-readable name for the selected SAF folder, if any. */
    fun folderDisplayName(): String? {
        val uri = folderUri ?: return null
        return runCatching { DocumentFile.fromTreeUri(context, uri)?.name }.getOrNull()
    }

    /** Directory where `tools/playalong/push_song.sh` and `scripts/push_videos.sh` push play-along videos via `adb`. */
    fun appVideosDir(): File? = context.getExternalFilesDir("videos")

    /**
     * Finds a playable video URI for [song] (and optional [chart]), or null if not yet on the device. [chartSource] is
     * where that chart came from ([LoadedChart.source]). This reads files and asks other apps' storage providers, so
     * don't call it on the main thread.
     */
    fun resolveVideo(song: Song, chart: SongChart?, chartSource: ChartSource?): Uri? {
        // 1. Direct per-song video URI.
        if (song.videoUri.isNotBlank()) {
            val uri = song.videoUri.toUri()
            if (isReadable(uri)) return uri
        }

        // An imported chart and its video were copied to the same folder, so look there first. Otherwise, the picked one.
        val pickedFirst = listOfNotNull(pickedFolder(), appFolder())
        val folders = if (chartSource == ChartSource.AppVideos) pickedFirst.asReversed() else pickedFirst

        // 2. Exact filename match.
        val expectedName = chart?.outputFilename?.takeIf { it.isNotBlank() }
        if (expectedName != null) {
            folders.firstNotNullOfOrNull { it.find(expectedName) }?.let { return it }
        }

        // 3. Fallback substring match when no exact filename exists.
        val keys = listOfNotNull(song.title, chart?.id).map(::normalize).filter { it.length >= 3 }
        return folders.firstNotNullOfOrNull { folder ->
            val videos = folder.list().filter { (name, _) -> name.endsWith(".mp4", ignoreCase = true) }
            val match = videos.firstOrNull { (name, _) -> name.equals(expectedName, ignoreCase = true) }
                ?: videos.firstOrNull { (name, _) ->
                    val normalized = normalize(name.substringBeforeLast('.'))
                    keys.any { it in normalized }
                }
            match?.second
        }
    }

    /** A place videos can be. [list] returns the name and URI of every file. */
    private class Folder(val find: (name: String) -> Uri?, val list: () -> List<Pair<String, Uri>>)

    private fun pickedFolder(): Folder? {
        val root = folderUri?.let { runCatching { DocumentFile.fromTreeUri(context, it) }.getOrNull() }
        if (root == null || !root.canRead()) return null
        return Folder(
            find = { name -> root.findFile(name)?.takeIf { it.isFile }?.uri },
            list = { root.listFiles().filter { it.isFile }.map { it.name.orEmpty() to it.uri } },
        )
    }

    private fun appFolder(): Folder? {
        val dir = appVideosDir()?.takeIf { it.isDirectory } ?: return null
        return Folder(
            find = { name -> File(dir, name).takeIf { it.isFile }?.let(Uri::fromFile) },
            list = { dir.listFiles().orEmpty().filter { it.isFile }.map { it.name to Uri.fromFile(it) } },
        )
    }

    private fun isReadable(uri: Uri): Boolean = runCatching {
        if (uri.scheme == "file") {
            uri.path?.let { File(it).isFile } == true
        } else {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } == true
        }
    }.getOrDefault(false)

    private fun normalize(text: String): String = text.lowercase().replace(Regex("[^a-z0-9]+"), "")

    companion object {
        private const val KEY_FOLDER_URI = "video_folder_uri"
    }
}
