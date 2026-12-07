package com.celestiallemon.tuner.practice

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Saved strumming patterns, in their own file (`files/strum_patterns.json`) so they can never disturb the repertoire,
 * the metronome or any other save.
 *
 * Reading is forgiving: a missing file is an empty list, a pattern that doesn't make sense is skipped and the rest are
 * kept, and a file that can't be read at all is moved aside (never overwritten) before anything new is saved. Writes
 * go to a temp file that is renamed over the real one, so the file is always either the old or the new version.
 */
class StrumPatternStore(private val file: File) {
    @Serializable
    internal data class StoredPattern(
        val id: String,
        val name: String,
        val beats: Int,
        val subdivision: String,
        val strokes: String,
        val updatedAt: Long = 0L,
    )

    @Serializable
    internal data class StoredFile(val version: Int = Version, val patterns: List<StoredPattern> = emptyList())

    data class Loaded(
        val patterns: List<StrumGrid>,
        /** Name of the file an unreadable save was moved to, if that happened. */
        val keptUnreadableAs: String? = null,
        /** Patterns that were skipped because they didn't make sense. */
        val skipped: Int = 0,
        /** True if an unreadable file couldn't be moved aside, so saving is off to protect it. */
        val saveBlocked: Boolean = false,
        /** True if a file from a newer app couldn't be backed up, so saving is off to protect it. */
        val backupFailed: Boolean = false,
    )

    @Volatile var saveBlocked = false
        private set

    fun load(): Loaded {
        saveBlocked = false
        if (!file.exists()) return Loaded(emptyList())
        val root = try {
            json.parseToJsonElement(file.readText()).jsonObject
        } catch (e: Exception) {
            return moveAside()
        }
        val entries = (root["patterns"] as? JsonArray) ?: return moveAside()
        val version = runCatching { root["version"]?.jsonPrimitive?.intOrNull }.getOrNull() ?: Version
        var backupFailed = false
        if (version > Version) {
            // Written by a newer app: keep a copy before this version rewrites it in its own format. If the copy
            // can't be made, saving stays off so the newer file is never overwritten.
            val backup = File(file.parentFile, file.nameWithoutExtension + ".v$version.bak.json")
            backupFailed = runCatching {
                file.copyTo(backup, overwrite = true)
                check(backup.readBytes().contentEquals(file.readBytes())) { "backup differs" }
            }.isFailure
            if (backupFailed) saveBlocked = true
        }
        var skipped = 0
        val patterns = entries.mapNotNull { element ->
            val stored = runCatching { json.decodeFromJsonElement<StoredPattern>(element as JsonObject) }.getOrNull()
            val grid = stored?.toGrid()
            if (grid == null) skipped++
            grid
        }.distinctBy { it.id }
        return Loaded(patterns, skipped = skipped, saveBlocked = backupFailed, backupFailed = backupFailed)
    }

    private fun moveAside(): Loaded {
        val kept = File(file.parentFile, "strum-patterns-unreadable-${System.currentTimeMillis()}.json")
        return if (file.renameTo(kept)) {
            Loaded(emptyList(), keptUnreadableAs = kept.name)
        } else {
            saveBlocked = true
            Loaded(emptyList(), saveBlocked = true)
        }
    }

    /** Replaces the saved list with [patterns]. Throws if it couldn't be written. */
    fun save(patterns: List<StrumGrid>) {
        if (saveBlocked) throw IOException("Saving is off to protect an unreadable ${file.name}")
        val stored = StoredFile(
            patterns = patterns.filter { it.id != null && !it.isStarter }.map {
                StoredPattern(it.id!!, it.name, it.beats, it.subdivision.name, it.strokeCode(), it.updatedAt)
            },
        )
        val bytes = json.encodeToString(StoredFile.serializer(), stored).encodeToByteArray()
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!temp.renameTo(file)) {
            temp.delete()
            throw IOException("Couldn't replace ${file.name}")
        }
    }

    companion object {
        const val Version = 1
        const val FileName = "strum_patterns.json"

        internal val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

        internal fun StoredPattern.toGrid(): StrumGrid? {
            if (id.isBlank() || id.startsWith(StrumGrid.StarterPrefix)) return null
            val sub = Subdivision.entries.firstOrNull { it.name == subdivision } ?: return null
            if (beats !in 1..8) return null
            val dirs = parseStrokes(strokes) ?: return null
            if (dirs.size != beats * sub.stepsPerBeat) return null
            return StrumGrid(id, name.trim().take(MaxNameLength), beats, sub, dirs, updatedAt)
        }

        const val MaxNameLength = 40
    }
}
