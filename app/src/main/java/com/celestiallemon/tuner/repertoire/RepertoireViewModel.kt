package com.celestiallemon.tuner.repertoire

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.celestiallemon.tuner.playalong.ChartRepository
import com.celestiallemon.tuner.playalong.PickedFile
import com.celestiallemon.tuner.playalong.SongPackage
import com.celestiallemon.tuner.playalong.RejectedChart
import com.celestiallemon.tuner.playalong.SongChart
import com.celestiallemon.tuner.playalong.VideoLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

data class RepertoireUiState(
    val loaded: Boolean = false,
    val songs: List<Song> = emptyList(),
    val today: LocalDate = LocalDate.now(),
    val plan: DayPlan = DayPlan(LocalDate.now().toString(), emptyMap()),
    /** A parsed backup waiting for the user to confirm it should replace everything. */
    val pendingImport: RepertoireData? = null,
    /** Bundled and imported play-along charts indexed by [SongChart.id]. */
    val charts: Map<String, SongChart> = emptyMap(),
    /** Display name of the user's selected video folder, if any. */
    val videoFolderName: String? = null,
    /** See [RepertoireData.removedCharts]. */
    val removedCharts: Set<String> = emptySet(),
) {
    fun song(id: String?) = songs.firstOrNull { it.id == id }

    fun chartFor(song: Song): SongChart? = song.chartId?.let { charts[it] }

    /** Today's songs in level order, with whether each is done. */
    val todaySongs: List<Pair<Level, Song>>
        get() = Level.entries.mapNotNull { level -> song(plan.picks[level])?.let { level to it } }

    val doneToday: Int get() = todaySongs.count { (_, song) -> song.practicedOn(today) }
}

/** Fields the add/edit form produces. */
data class SongDraft(
    val title: String = "",
    val artist: String = "",
    val bpm: Int? = null,
    val notes: String = "",
    val link: String = "",
)

class RepertoireViewModel(application: Application) : AndroidViewModel(application) {
    private val file = File(application.filesDir, "repertoire.json")
    val videoLibrary = VideoLibrary(application)

    /** Set when an unreadable save file couldn't be moved aside; saving would destroy it, so it's off. */
    @Volatile private var saveBlocked = false
    private val writeLock = Mutex()
    /** Mutations that arrived before initial disk load completed (e.g. restored activity results). */
    private val pendingMutations = mutableListOf<() -> Unit>()

    private var syncJob: Job? = null
    internal val isSyncing: Boolean get() = syncJob?.isActive == true

    private val _state = MutableStateFlow(RepertoireUiState())
    val state: StateFlow<RepertoireUiState> = _state.asStateFlow()

    private val _messages = Channel<Message>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    /** A one-off note for the snackbar; [undo] restores what the action changed. */
    data class Message(val text: String, val undo: (() -> Unit)? = null)

    init {
        viewModelScope.launch {
            val (data, charts, seeded) = withContext(Dispatchers.IO) {
                val charts = ChartRepository.loadAll(application)
                val existed = file.exists()
                val loaded = try {
                    load()
                } catch (e: Exception) {
                    // Move the unreadable file aside (a rename needs no free space) so no save overwrites it.
                    val kept = File(application.filesDir, "repertoire-unreadable-${System.currentTimeMillis()}.json")
                    if (file.renameTo(kept)) {
                        _messages.send(Message("Couldn't read your saved songs. The file was kept as ${kept.name}."))
                    } else {
                        saveBlocked = true
                        _messages.send(Message("Couldn't read your saved songs. Changes won't be saved, to protect them."))
                    }
                    RepertoireData()
                }
                if (!existed && loaded.songs.isEmpty() && charts.isNotEmpty()) {
                    val seedSongs = mergeBundledCharts(emptyList(), charts, System.currentTimeMillis()).songs
                    Triple(RepertoireData(songs = seedSongs), charts, true)
                } else {
                    Triple(loaded, charts, false)
                }
            }
            val today = LocalDate.now()
            val chartMap = charts.associateBy { it.id }
            val folderName = withContext(Dispatchers.IO) { videoLibrary.folderDisplayName() }
            _state.update { current ->
                current.copy(
                    loaded = true,
                    songs = data.songs,
                    today = today,
                    plan = planDay(today, data.songs, data.today),
                    charts = chartMap,
                    videoFolderName = folderName,
                    removedCharts = data.removedCharts - linkedCharts(data.songs),
                )
            }
            if (seeded) persist()
            if (pendingMutations.isNotEmpty()) {
                val queued = pendingMutations.toList()
                pendingMutations.clear()
                queued.forEach { it() }
            }
            // Roll over to a fresh practice set at midnight even if the app stays open.
            while (true) {
                val untilMidnight = Duration.between(LocalDateTime.now(), LocalDate.now().plusDays(1).atStartOfDay())
                delay(untilMidnight.toMillis() + 1_000)
                refreshDay()
            }
        }
    }

    /** Re-checks the date; call when the app comes back to the front. */
    fun refreshDay() {
        val today = LocalDate.now()
        if (!_state.value.loaded || today == _state.value.today) return
        update { it.copy(today = today) }
    }

    fun add(draft: SongDraft): String {
        val now = System.currentTimeMillis()
        val song = Song(
            id = UUID.randomUUID().toString(),
            title = draft.title.trim(),
            artist = draft.artist.trim(),
            bpm = draft.bpm,
            notes = draft.notes.trim(),
            link = draft.link.trim(),
            level = Level.L1,
            levelSince = now,
            addedAt = now,
        )
        update { it.copy(songs = it.songs + song) }
        _messages.trySend(Message("Added “${song.title}” to L1"))
        return song.id
    }

    fun edit(id: String, draft: SongDraft) = updateSong(id) {
        it.copy(
            title = draft.title.trim(),
            artist = draft.artist.trim(),
            bpm = draft.bpm,
            notes = draft.notes.trim(),
            link = draft.link.trim(),
        )
    }

    fun move(id: String, level: Level) {
        val before = _state.value.song(id) ?: return
        updateSong(id) { it.movedTo(level, System.currentTimeMillis()) }
        val verb = if (level.ordinal > before.level.ordinal) "Moved up to" else "Moved back to"
        _messages.trySend(Message("$verb ${level.label}") { updateSong(id) { it.copy(level = before.level, levelSince = before.levelSince) } })
    }

    fun delete(id: String) {
        val song = _state.value.song(id) ?: return
        val index = _state.value.songs.indexOf(song)
        // Remember a play-along song's chart, or the next sync would add the song straight back.
        val chartId = song.chartId?.takeIf(String::isNotBlank)
        val others = _state.value.songs.mapTo(mutableSetOf()) { it.id } - song.id
        // Another song still linked to the chart keeps it.
        update { it.copy(songs = it.songs - song, removedCharts = it.removedCharts + listOfNotNull(chartId) - linkedCharts(it.songs - song)) }
        _messages.trySend(
            Message("Deleted “${song.title}”") {
                update { s ->
                    // A sync or import may have brought the song back already: it mustn't be there twice.
                    val back = s.songs.any { it.id == song.id || (chartId != null && it.chartId == chartId && it.id !in others) }
                    s.copy(
                        songs = if (back) s.songs else s.songs.toMutableList().apply { add(index.coerceAtMost(size), song) },
                        removedCharts = s.removedCharts - listOfNotNull(chartId).toSet(),
                    )
                }
            },
        )
    }

    fun toggleDone(id: String) = runWhenLoaded {
        val today = _state.value.today
        updateSong(id) { it.togglePracticed(today) }
    }

    fun setPracticedOn(id: String, day: LocalDate, done: Boolean) = runWhenLoaded {
        updateSong(id) { it.withPracticed(day, done) }
    }

    fun setVideoUri(id: String, uri: Uri) {
        runCatching {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        runWhenLoaded {
            updateSong(id) { it.copy(videoUri = uri.toString()) }
        }
    }

    fun clearVideoUri(id: String) = runWhenLoaded {
        updateSong(id) { it.copy(videoUri = "") }
    }

    fun setVideoFolder(treeUri: Uri) {
        runCatching {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        videoLibrary.folderUri = treeUri
        val name = videoLibrary.folderDisplayName()
        _state.update { it.copy(videoFolderName = name) }
        _messages.trySend(Message(if (name != null) "Video folder set to “$name”" else "Video folder updated"))
    }

    /** Refreshes the displayed video folder name after it may have been changed in [PlayAlongActivity]. */
    fun refreshVideoFolder() {
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { videoLibrary.folderDisplayName() }
            _state.update { it.copy(videoFolderName = name) }
        }
    }

    /**
     * Imports new or revised charts from the phone's video folders, then merges every chart into the repertoire:
     * links matching existing songs to their chart metadata, and adds any missing songs to L1.
     *
     * The songs are saved before the charts. A song from before [Song.syncedChart] was recorded needs the old chart to
     * tell what the user changed, so the old chart may only be replaced once those songs are on disk.
     */
    fun importBundledCharts() = sync()

    /**
     * Imports one song file ([SongPackage]) or chart the user picked, along with a normal sync. Its video goes into the
     * app's videos folder, so the file itself can be deleted or moved afterwards.
     */
    fun importSongFile(uri: Uri) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            // A cloud provider may take a while to answer, so not on the main thread.
            val name = withContext(Dispatchers.IO) { displayName(uri) }
            if (!SongPackage.isPackage(name) && !name.endsWith(".json", ignoreCase = true)) {
                _messages.send(Message("That isn't a Fretwise song file (.fretwise)"))
                return@launch
            }
            sync(PickedFile(name) { app.contentResolver.openInputStream(uri) ?: throw IOException("Can't open $name") })
        }
    }

    private fun displayName(uri: Uri): String = runCatching {
        getApplication<Application>().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()

    private fun sync(picked: PickedFile? = null) = runWhenLoaded {
        if (isSyncing && picked == null) return@runWhenLoaded
        val running = syncJob
        syncJob = viewModelScope.launch {
            // A file picked during a sync is imported right after it.
            running?.join()
            val app = getApplication<Application>()
            val scan = ChartRepository.scanExternalCharts(
                app, videoLibrary.folderUri, _state.value.songs, listOfNotNull(picked), removed = _state.value.removedCharts,
            )
            val (found, charts, toSave, videos) = scan
            if (picked != null && scan.pickedProblem != null) {
                _messages.send(Message("Couldn't import ${picked.name}: ${scan.pickedProblem}"))
                return@launch
            }
            if (charts.isEmpty()) {
                _messages.send(Message("No play-along songs found"))
                return@launch
            }
            val chartsById = charts.associateBy { it.id }
            // Picking a song's file asks for it, even if the user deleted that song before.
            val importedChart = scan.pickedChart
            val before = _state.value
            val now = System.currentTimeMillis()
            var added = 0
            var linked = 0
            var revised = emptySet<String>()
            var removed = emptySet<String>()
            // Merge into the state as it is now, so a song ticked off while the files were being read stays ticked.
            updateUnsaved { s ->
                val merged = mergeBundledCharts(s.songs, charts, now, previous = s.charts, removed = s.removedCharts - setOfNotNull(importedChart?.id))
                // A song linked by hand to a deleted song's chart takes it back.
                removed = s.removedCharts - setOfNotNull(importedChart?.id) - linkedCharts(merged.songs)
                added = merged.added
                linked = merged.linked
                revised = merged.revised
                s.copy(songs = merged.songs, charts = chartsById, removedCharts = removed)
            }
            if (!save()) {
                if (saveBlocked) _messages.send(Message("Couldn't sync, because changes aren't being saved"))
                return@launch
            }
            val unsaved = ChartRepository.saveImported(app, toSave, videos)
            // Deleted songs aren't in the list, so they're neither counted nor reported as updated.
            val updated = (revised + found.updated.map { it.id } - removed).size
            val pickedUnsaved = importedChart?.let { chart -> unsaved.firstOrNull { it.chartId == chart.id } }
            val id = importedChart?.id
            if (id != null && pickedUnsaved?.reason == ChartRepository.CHART_NOT_SAVED) {
                // A folder sync would try again, but nothing will bring the picked file back: undo what it did to the
                // songs it touched, keeping any practice ticked meanwhile, so they match the chart on the phone.
                updateUnsaved { s ->
                    s.copy(
                        songs = s.songs.mapNotNull { song ->
                            if (song.chartId != id) return@mapNotNull song
                            before.song(song.id)?.copy(practiced = song.practiced, level = song.level, levelSince = song.levelSince)
                        },
                        charts = before.charts[id]?.let { s.charts + (id to it) } ?: (s.charts - id),
                        removedCharts = if (id in before.removedCharts) s.removedCharts + id else s.removedCharts,
                    )
                }
                save()
            }
            _messages.send(
                Message(
                    when {
                        picked == null -> syncSummary(charts.count { it.id !in removed }, added, linked, updated, unsaved + found.rejected)
                        importedChart == null -> "Imported ${picked.name}"
                        pickedUnsaved?.reason == ChartRepository.CHART_NOT_SAVED -> "Couldn't import ${picked.name}: it ${pickedUnsaved.reason}"
                        pickedUnsaved != null -> "“${importedChart.title}” is in your practice list, but ${pickedUnsaved.reason}"
                        else -> "“${importedChart.title}” is in your practice list"
                    },
                ),
            )
        }
    }

    private fun syncSummary(total: Int, added: Int, linked: Int, updated: Int, rejected: List<RejectedChart>): String {
        val changes = listOf("added" to added, "linked" to linked, "updated" to updated).filter { (_, n) -> n > 0 }
        val summary = if (changes.isEmpty()) {
            when (total) {
                0 -> "No play-along songs to add"
                1 -> "The play-along song is already in your practice list"
                else -> "All $total play-along songs are already in your practice list"
            }
        } else {
            changes.joinToString(", ") { (verb, n) -> "$verb $n" }.replaceFirstChar(Char::uppercase) +
                " play-along ${plural(added + linked + updated)}"
        }
        val first = rejected.firstOrNull() ?: return summary
        val others = rejected.size - 1
        return "$summary. Skipped ${first.fileName}: ${first.reason}" + if (others > 0) " (and $others more)" else ""
    }

    /** Puts [songId] in today's slot for its level. */
    fun swap(level: Level, songId: String) =
        update { it.copy(plan = it.plan.copy(picks = it.plan.picks + (level to songId))) }

    fun export(uri: Uri) = runWhenLoaded {
        val songs = _state.value.songs
        val removed = _state.value.removedCharts
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use {
                        it.write(BackupFormat.encode(songs, removed).toByteArray())
                    }
                }
            }
            _messages.send(
                Message(if (result.isSuccess) "Backup saved · ${songs.size} ${plural(songs.size)}" else "Couldn't save the backup"),
            )
        }
    }

    /**
     * Writes [songId]'s song file ([SongPackage]) to [uri]: its chart, its link, and its video if it's on the phone.
     * A song without a chart has nothing to put in one.
     */
    fun exportSongFile(songId: String, uri: Uri) = runWhenLoaded {
        val song = _state.value.song(songId) ?: return@runWhenLoaded
        val chartId = song.chartId ?: return@runWhenLoaded
        viewModelScope.launch {
            val app = getApplication<Application>()
            val withVideo = runCatching {
                withContext(Dispatchers.IO) {
                    val (chart, source) = ChartRepository.loadByIdWithSource(app, chartId) ?: error("no chart")
                    val video = videoLibrary.resolveVideo(song, chart, source)
                    app.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                        val input = video?.let { app.contentResolver.openInputStream(it) }
                        input.use { SongPackage.write(out, chart.copy(link = chart.link.ifBlank { chartLink(song.link) }), it) }
                        input != null
                    }
                }
            }
            _messages.send(
                Message(
                    when (withVideo.getOrNull()) {
                        true -> "Saved “${song.title}” with its video"
                        false -> "Saved “${song.title}”, without a video: none is on this phone"
                        null -> "Couldn't save “${song.title}”"
                    },
                ),
            )
        }
    }

    /** Reads a backup and holds it in [RepertoireUiState.pendingImport] until [confirmImport]. */
    fun readImport(uri: Uri) {
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val text = getApplication<Application>().contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
                    BackupFormat.decodeData(text)
                }
            }
            result.onSuccess { data -> _state.update { it.copy(pendingImport = data) } }
            result.onFailure { e ->
                _messages.send(Message((e as? IllegalArgumentException)?.message ?: "Couldn't read that file"))
            }
        }
    }

    fun confirmImport() = runWhenLoaded {
        val backup = _state.value.pendingImport ?: return@runWhenLoaded
        val songs = backup.songs
        update {
            it.copy(
                songs = songs,
                // Songs deleted here or in the backup stay deleted, unless the backup has them.
                removedCharts = it.removedCharts + backup.removedCharts - linkedCharts(songs),
                pendingImport = null,
                plan = DayPlan(it.today.toString(), emptyMap()),
            )
        }
        _messages.trySend(Message("Restored ${songs.size} ${plural(songs.size)}"))
    }

    fun cancelImport() = _state.update { it.copy(pendingImport = null) }

    private fun runWhenLoaded(op: () -> Unit) {
        if (_state.value.loaded) op() else pendingMutations += op
    }

    private fun updateSong(id: String, change: (Song) -> Song) {
        val current = _state.value.song(id) ?: return
        val next = change(current)
        if (next == current) return
        update { s -> s.copy(songs = s.songs.map { if (it.id == id) change(it) else it }) }
    }

    /** Applies [change], re-plans the day so the practice set stays valid, and saves. */
    private fun update(change: (RepertoireUiState) -> RepertoireUiState) {
        if (!_state.value.loaded) return
        updateUnsaved(change)
        persist()
    }

    private fun updateUnsaved(change: (RepertoireUiState) -> RepertoireUiState) = _state.update { old ->
        val new = change(old)
        new.copy(plan = planDay(new.today, new.songs, new.plan))
    }

    private fun persist() {
        viewModelScope.launch { save() }
    }

    /** Returns whether the current state is now on disk. */
    private suspend fun save(): Boolean = withContext(Dispatchers.IO) {
        writeLock.withLock {
            // Read the state inside the lock so the last write always holds the newest data.
            val snapshot = _state.value
            if (!snapshot.loaded || saveBlocked) return@withLock false
            val data = RepertoireData(songs = snapshot.songs, today = snapshot.plan, removedCharts = snapshot.removedCharts)
            try {
                writeAtomically(BackupFormat.json.encodeToString(RepertoireData.serializer(), data).toByteArray())
                true
            } catch (e: Exception) {
                // Every save writes the whole repertoire, so the next change retries this one.
                _messages.send(Message("Couldn't save your changes. Check the phone's free storage."))
                false
            }
        }
    }

    /**
     * Writes to a temp file, syncs it to disk, then renames it over the real file. The rename is atomic, so
     * the saved file is always either the old version or the new one. Any failure throws.
     */
    private fun writeAtomically(bytes: ByteArray) {
        val temp = File(file.parentFile, file.name + ".tmp")
        java.io.FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!temp.renameTo(file)) {
            temp.delete()
            throw java.io.IOException("Couldn't replace ${file.name}")
        }
    }

    /** Reads the saved repertoire. A missing file is an empty repertoire; a broken one throws. */
    private fun load(): RepertoireData {
        if (!file.exists()) return RepertoireData()
        val data = BackupFormat.json.decodeFromString(RepertoireData.serializer(), file.readBytes().decodeToString())
        return data.copy(songs = data.songs.map(BackupFormat::normalized))
    }

    private fun plural(n: Int) = if (n == 1) "song" else "songs"

    private fun linkedCharts(songs: List<Song>) = songs.mapNotNullTo(mutableSetOf()) { it.chartId?.takeIf(String::isNotBlank) }
}
