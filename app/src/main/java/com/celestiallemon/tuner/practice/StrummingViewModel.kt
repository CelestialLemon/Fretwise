package com.celestiallemon.tuner.practice

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.celestiallemon.tuner.metronome.MaxBpm
import com.celestiallemon.tuner.metronome.MinBpm
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class StrumPlayMode { Stopped, Listen, Practice }

const val DefaultStrumBpm = 80

/** Strums are quieter while practicing, so your own guitar sits on top of the guide. */
const val ListenStrumGain = 1f
const val GuideStrumGain = 0.55f

data class StrummingUiState(
    val loaded: Boolean = false,
    /** The user's saved patterns, newest first. */
    val saved: List<StrumGrid> = emptyList(),
    /** The pattern in the editor (and the player). */
    val editor: StrumGrid = newStrumGrid(),
    /** What the editor was opened from: a saved pattern, a starter, or null for a new one. */
    val source: StrumGrid? = null,
    val bpm: Int = DefaultStrumBpm,
    val mode: StrumPlayMode = StrumPlayMode.Stopped,
    /** Count-in steps of the running stream, for mapping the playhead to slots. */
    val playingCountIn: Int = 0,
    val click: Boolean = true,
    /** Play the strums along with you in practice mode. */
    val guide: Boolean = true,
    val saveBlocked: Boolean = false,
    /** Id of the running (or last) stream; callbacks from any other stream are ignored. */
    val session: Long = 0L,
    /** Failure notice from the latest playback stream, cleared on restart, stop, or dismiss. */
    val playbackError: String? = null,
) {
    val playing: Boolean get() = mode != StrumPlayMode.Stopped

    /** The saved pattern being edited, if the editor holds one. */
    val editingSaved: StrumGrid?
        get() = source?.takeIf { !it.isStarter }?.id?.let { id -> saved.firstOrNull { it.id == id } }

    /** Has the editor changed since it was opened from a saved pattern (or is it not saved at all)? */
    val unsaved: Boolean
        get() {
            val saved = editingSaved ?: return true
            return !editor.sameRhythm(saved) || editor.name != saved.name
        }

    /** Does the editor hold work that would be lost if something else were opened? */
    val dirty: Boolean
        get() {
            val from = source ?: return !editor.sameRhythm(newStrumGrid()) || editor.name.isNotBlank()
            return !editor.sameRhythm(from) || editor.name != from.name
        }

    /** Saving waits until the saved patterns have been read, so it can never write over them. */
    val canSave: Boolean get() = loaded && !editor.isSilent && unsaved && !saveBlocked
}

/**
 * Standalone strumming: edit a pattern, hear it, and play along at any tempo. The player has its own audio stream,
 * separate from the metronome, and patterns are saved in their own file ([StrumPatternStore]).
 *
 * Every change to the saved patterns (the first load included) runs one at a time under one lock, works from the
 * list as it is at that moment, and is only shown as done once it has been written. A save that fails leaves the
 * editor as it was, unsaved, so it can be tried again.
 */
class StrummingViewModel @JvmOverloads constructor(
    application: Application,
    val engine: PracticeEngine = PracticeEngine(),
    private val sounds: PracticeSounds = PracticeSounds(engine.sampleRate),
    private val store: StrumPatternStore = StrumPatternStore(File(application.filesDir, StrumPatternStore.FileName)),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
    private val libraryLock = Mutex()
    private val sessions = AtomicLong()
    private val draftIds = AtomicLong()
    private val editRevs = AtomicLong()
    /** Maps a draft generation to the saved pattern id assigned by its first ordinary save; guarded by [libraryLock]. */
    private val draftSavedIds = object : LinkedHashMap<Long, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>?): Boolean = size > MaxTrackedDraftIds
    }
    private var live: StrumLive? = null
    @Volatile private var cleared = false

    private val _state = MutableStateFlow(
        StrummingUiState(
            bpm = prefs.getInt("bpm", DefaultStrumBpm).coerceIn(MinBpm, MaxBpm),
            click = prefs.getBoolean("click", true),
            guide = prefs.getBoolean("guide", true),
        ),
    )
    val state: StateFlow<StrummingUiState> = _state.asStateFlow()

    private val _messages = Channel<Message>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    data class Message(val text: String, val undo: (() -> Unit)? = null)

    init {
        // The load holds the library lock, so a save tapped while it runs waits for it instead of racing it.
        library { _ ->
            val loaded = withContext(io) {
                runCatching { store.load() }.getOrElse { StrumPatternStore.Loaded(emptyList(), saveBlocked = true) }
            }
            val saved = loaded.patterns.sortedByDescending { it.updatedAt }
            val lastId = prefs.getString("open", null)
            val open = saved.firstOrNull { it.id == lastId } ?: StarterPatterns.firstOrNull { it.id == lastId }
            var restored = false
            _state.update { s ->
                // Keep anything edited or explicitly opened while the file was loading.
                val untouched = s.source == null && s.editor == newStrumGrid() && draftIds.get() == 0L && editRevs.get() == 0L
                restored = untouched && open != null
                s.copy(
                    loaded = true,
                    saved = saved,
                    editor = if (restored) open!! else s.editor,
                    source = if (restored) open else s.source,
                    saveBlocked = loaded.saveBlocked,
                )
            }
            if (restored) {
                draftIds.incrementAndGet()
                editRevs.incrementAndGet()
                syncPlayer()
            }
            loaded.keptUnreadableAs?.let { _messages.send(Message("Couldn't read your saved patterns. The file was kept as $it.")) }
            if (loaded.backupFailed) {
                _messages.send(Message("Your patterns come from a newer Fretwise and couldn't be backed up. Saving is off, to protect them."))
            } else if (loaded.saveBlocked) {
                _messages.send(Message("Couldn't read your saved patterns. Saving is off, to protect them."))
            }
            if (loaded.skipped > 0) _messages.send(Message("Skipped ${loaded.skipped} saved pattern(s) that couldn't be read."))
        }
    }

    // ---- Editing -------------------------------------------------------------------------------------------------

    fun cycle(step: Int) = edit { it.cycle(step) }
    fun setSubdivision(sub: Subdivision) = edit { it.withSubdivision(sub) }
    fun setBeats(beats: Int) = edit { it.withBeats(beats) }
    fun clear() = edit { it.cleared() }
    fun alternate() = edit { it.alternating() }

    private fun edit(change: (StrumGrid) -> StrumGrid) {
        val before = _state.value.editor
        val after = change(before)
        if (after == before) return
        editRevs.incrementAndGet()
        _state.update { it.copy(editor = after) }
        syncPlayer()
    }

    /** Opens a saved or starter pattern in the editor (and the player, if it is playing). */
    fun open(pattern: StrumGrid) {
        val resolved = if (pattern.id != null && !pattern.isStarter) {
            _state.value.saved.firstOrNull { it.id == pattern.id } ?: pattern
        } else {
            pattern
        }
        replaceEditor(resolved, resolved)
    }

    fun newPattern() = replaceEditor(newStrumGrid(), null)

    /** Puts [editor] in the editor. Unsaved work it replaces can be brought back with Undo. */
    private fun replaceEditor(editor: StrumGrid, source: StrumGrid?) {
        val before = _state.value
        draftIds.incrementAndGet()
        editRevs.incrementAndGet()
        _state.update { it.copy(editor = editor, source = source) }
        prefs.edit { if (source?.id != null) putString("open", source.id) else remove("open") }
        syncPlayer()
        if (before.dirty && (before.editor != editor || before.source != source)) {
            val name = before.editor.name
            val text = if (name.isBlank()) "Discarded your unsaved pattern" else "Discarded unsaved changes to $name"
            _messages.trySend(Message(text, undo = {
                val curSaved = _state.value.saved
                val prevSource = before.source
                val restoredSource = prevSource?.let { src ->
                    if (src.isStarter) src else curSaved.firstOrNull { s -> s.id == src.id }
                }
                val restoredEditor = when {
                    restoredSource == null -> before.editor.copy(id = null)
                    before.editor.name == prevSource.name ->
                        before.editor.copy(id = restoredSource.id, name = restoredSource.name)
                    else -> before.editor.copy(id = restoredSource.id)
                }
                replaceEditor(restoredEditor, restoredSource)
            }))
        }
    }

    /** Same bar shape: the player picks the change up on its next step. Different shape: the loop restarts. */
    private fun syncPlayer() {
        val s = _state.value
        if (!s.playing) return
        val target = s.editor
        val l = live
        if (l != null && l.grid.stepCount == target.stepCount && l.grid.stepsPerBeat == target.stepsPerBeat) {
            l.grid = target
        } else {
            play(s.mode)
        }
    }

    // ---- Saving ---------------------------------------------------------------------------------------------------

    /** Runs [op] on the saved patterns, after every earlier change (and the first load) has finished. */
    private fun library(op: suspend (StrummingUiState) -> Unit) {
        viewModelScope.launch { libraryLock.withLock { op(_state.value) } }
    }

    private suspend fun write(list: List<StrumGrid>): Boolean = withContext(io) { runCatching { store.save(list) }.isSuccess }

    /**
     * Saves the editor. A saved pattern is updated in place; anything else (a starter or a new pattern) becomes a new
     * saved pattern, named [name] or "Pattern N" if no name is given. [asNew] always saves a separate copy.
     */
    fun save(name: String? = null, asNew: Boolean = false) {
        // Capture the exact draft and target at tap time so switching patterns while a disk write is in flight cannot
        // redirect this save to another pattern.
        val snapshot = _state.value
        if (snapshot.editor.isSilent || snapshot.saveBlocked) return
        val gen = draftIds.get()
        val capturedEditRev = editRevs.get()
        val editorSnapshot = snapshot.editor
        val sourceSnapshot = snapshot.source
        val targetId = snapshot.editingSaved?.id?.takeIf { !asNew }
        val cleanName = name?.trim()?.take(StrumPatternStore.MaxNameLength)?.takeIf { it.isNotEmpty() }
        library { s ->
            if (s.saveBlocked) return@library
            val now = System.currentTimeMillis()
            val resolvedTargetId = targetId ?: if (!asNew) draftSavedIds[gen] else null
            val target = resolvedTargetId?.let { id -> s.saved.firstOrNull { it.id == id } }
            val pattern = if (target != null) {
                val editedName = editorSnapshot.name.takeIf { it.isNotBlank() && it != sourceSnapshot?.name }
                editorSnapshot.copy(
                    id = target.id,
                    name = cleanName ?: editedName ?: target.name,
                    updatedAt = now,
                )
            } else {
                // A name typed for this unsaved pattern is kept; a starter's or a copied pattern's name is not.
                val typed = editorSnapshot.name.takeIf {
                    it.isNotBlank() && !asNew && (sourceSnapshot?.isStarter != true || sourceSnapshot.name != it)
                }
                editorSnapshot.copy(
                    id = UUID.randomUUID().toString(),
                    name = cleanName ?: typed ?: defaultPatternName(s.saved.map { it.name }),
                    updatedAt = now,
                )
            }
            // A rapid second tap of ordinary Save on a fresh draft with no net change is already persisted.
            if (targetId == null && target != null && pattern.sameRhythm(target) && pattern.name == target.name) {
                if (draftIds.get() == gen && editRevs.get() == capturedEditRev) {
                    _state.update { cur ->
                        if (draftIds.get() == gen && editRevs.get() == capturedEditRev) {
                            cur.copy(source = target, editor = target)
                        } else {
                            cur
                        }
                    }
                }
                return@library
            }
            val list = listOf(pattern) + s.saved.filter { it.id != pattern.id }
            if (!write(list)) {
                _messages.send(Message("Couldn't save ${pattern.name}. Check the phone's free storage, then try again."))
                return@library
            }
            if (asNew) {
                draftSavedIds.remove(gen)
            } else if (targetId == null) {
                draftSavedIds[gen] = pattern.id!!
            }
            var reopened = false
            var syncAudio = false
            _state.update { cur ->
                syncAudio = false
                // Link the editor to the saved pattern if it still holds the tapped draft, or if the user
                // reopened the same saved pattern while this write was in flight.
                if (draftIds.get() == gen) {
                    reopened = true
                    val updatedEditor = if (editRevs.get() == capturedEditRev) {
                        pattern
                    } else {
                        cur.editor.copy(id = pattern.id)
                    }
                    cur.copy(saved = list, source = pattern, editor = updatedEditor)
                } else if (cur.source?.id == pattern.id || cur.editor.id == pattern.id) {
                    reopened = true
                    val updatedEditor = if (cur.source != null && !cur.dirty) {
                        if (!cur.editor.sameRhythm(pattern)) syncAudio = true
                        pattern
                    } else {
                        val adoptName = cur.source != null && cur.editor.name == cur.source.name
                        cur.editor.copy(id = pattern.id, name = if (adoptName) pattern.name else cur.editor.name)
                    }
                    cur.copy(saved = list, source = pattern, editor = updatedEditor)
                } else {
                    reopened = false
                    cur.copy(saved = list)
                }
            }
            if (syncAudio) {
                editRevs.incrementAndGet()
                syncPlayer()
            }
            if (reopened) prefs.edit { putString("open", pattern.id) }
            _messages.send(Message(if (target != null) "Saved ${pattern.name}" else "Saved as ${pattern.name}"))
        }
    }

    /** Renames the editor's pattern; a saved one is saved straight away. */
    fun rename(name: String) {
        val clean = name.trim().take(StrumPatternStore.MaxNameLength)
        val snapshot = _state.value
        val targetId = snapshot.editingSaved?.id
        if (targetId == null) {
            if (snapshot.editor.name == clean) return
            editRevs.incrementAndGet()
            _state.update { it.copy(editor = it.editor.copy(name = clean)) }
            return
        }
        if (clean.isEmpty() || snapshot.saveBlocked) return
        library { s ->
            if (s.saveBlocked) return@library
            val saved = s.saved.firstOrNull { it.id == targetId } ?: return@library
            val renamed = saved.copy(name = clean, updatedAt = System.currentTimeMillis())
            val list = s.saved.map { if (it.id == renamed.id) renamed else it }
            if (!write(list)) {
                _messages.send(Message("Couldn't rename ${saved.name}. Check the phone's free storage, then try again."))
                return@library
            }
            var syncAudio = false
            _state.update { cur ->
                syncAudio = false
                if (cur.source?.id == renamed.id || cur.editor.id == renamed.id) {
                    val updatedEditor = if (cur.source != null && !cur.dirty) {
                        if (!cur.editor.sameRhythm(renamed)) syncAudio = true
                        renamed
                    } else {
                        cur.editor.copy(id = renamed.id, name = clean)
                    }
                    cur.copy(saved = list, editor = updatedEditor, source = renamed)
                } else {
                    cur.copy(saved = list)
                }
            }
            if (syncAudio) {
                editRevs.incrementAndGet()
                syncPlayer()
            }
        }
    }

    /** Deletes [pattern]; the message that says so can bring back the latest saved revision of it. */
    fun delete(pattern: StrumGrid) {
        val targetId = pattern.id ?: return
        library { s ->
            val latest = s.saved.firstOrNull { it.id == targetId } ?: return@library
            val list = s.saved.filter { it.id != latest.id }
            if (!write(list)) {
                _messages.send(Message("Couldn't delete ${latest.name}. Check the phone's free storage, then try again."))
                return@library
            }
            draftSavedIds.values.removeAll { it == latest.id }
            _state.update {
                // The editor keeps the strokes, now as an unsaved pattern.
                if (it.source?.id == latest.id || it.editor.id == latest.id) {
                    it.copy(saved = list, source = null, editor = it.editor.copy(id = null))
                } else {
                    it.copy(saved = list)
                }
            }
            if (prefs.getString("open", null) == latest.id) prefs.edit { remove("open") }
            _messages.send(Message("Deleted ${latest.name}", undo = { restore(latest) }))
        }
    }

    /** Brings back a deleted [pattern] (the Undo of its delete). */
    fun restore(pattern: StrumGrid) = library { s ->
        if (s.saved.any { it.id == pattern.id }) return@library
        val list = (s.saved + pattern).sortedByDescending { it.updatedAt }
        if (!write(list)) {
            _messages.send(Message("Couldn't bring back ${pattern.name}. Check the phone's free storage, then try again."))
            return@library
        }
        var relinked = false
        var syncAudio = false
        _state.update { cur ->
            syncAudio = false
            // If the editor still holds the deleted pattern untouched, or targets the same id, relink it.
            val sameDeleted = cur.source == null && cur.editor.sameRhythm(pattern) && cur.editor.name == pattern.name
            val sameId = pattern.id != null && (cur.source?.id == pattern.id || cur.editor.id == pattern.id)
            when {
                sameDeleted -> {
                    relinked = true
                    cur.copy(saved = list, source = pattern, editor = pattern)
                }
                sameId -> {
                    relinked = true
                    val updatedEditor = if (cur.source != null && !cur.dirty) {
                        if (!cur.editor.sameRhythm(pattern)) syncAudio = true
                        pattern
                    } else {
                        cur.editor.copy(id = pattern.id)
                    }
                    cur.copy(saved = list, source = pattern, editor = updatedEditor)
                }
                else -> {
                    relinked = false
                    cur.copy(saved = list)
                }
            }
        }
        if (syncAudio) {
            editRevs.incrementAndGet()
            syncPlayer()
        }
        if (relinked && pattern.id != null) prefs.edit { putString("open", pattern.id) }
    }

    /** Waits for every queued change to the saved patterns; for tests. */
    internal suspend fun awaitSaves() = libraryLock.withLock { }

    // ---- Playing --------------------------------------------------------------------------------------------------

    /** Hear the pattern on a loop, straight away. */
    fun listen() = play(StrumPlayMode.Listen)

    /** One bar of count-in, then play along with the click and (optionally) the guide strums. */
    fun practice() = play(StrumPlayMode.Practice)

    private fun play(mode: StrumPlayMode) {
        if (mode == StrumPlayMode.Stopped) return stop()
        if (cleared) return
        val s = _state.value
        val l = StrumLive(
            grid = s.editor,
            click = s.click,
            strums = mode == StrumPlayMode.Listen || s.guide,
            strumGain = if (mode == StrumPlayMode.Listen) ListenStrumGain else GuideStrumGain,
        )
        val script = StrumScript(l, sounds, countIn = mode == StrumPlayMode.Practice)
        val id = sessions.incrementAndGet()
        live = l
        _state.update {
            it.copy(mode = mode, playingCountIn = script.countInSteps, session = id, playbackError = null)
        }
        engine.start(
            script,
            s.bpm,
            onFailure = {
                // From the audio thread: stop and record the notice in one atomic update so a stale stream
                // can never post a failure notice after a restart, stop, or onCleared().
                _state.update {
                    if (cleared || it.session != id || !it.playing) it
                    else it.copy(
                        mode = StrumPlayMode.Stopped,
                        playingCountIn = 0,
                        playbackError = PlaybackFailureMessage,
                    )
                }
            },
        )
    }

    fun dismissPlaybackError(session: Long = _state.value.session) {
        _state.update { if (it.session == session && it.playbackError != null) it.copy(playbackError = null) else it }
    }

    fun stop() {
        live = null
        _state.update {
            if (it.playing || it.playbackError != null) {
                it.copy(mode = StrumPlayMode.Stopped, playingCountIn = 0, playbackError = null)
            } else {
                it
            }
        }
        engine.stop()
    }
    fun setBpm(bpm: Int) {
        val value = bpm.coerceIn(MinBpm, MaxBpm)
        _state.update { it.copy(bpm = value) }
        if (_state.value.playing) engine.bpm = value
        prefs.edit { putInt("bpm", value) }
    }

    fun nudge(delta: Int) = setBpm(_state.value.bpm + delta)

    fun setClick(on: Boolean) {
        _state.update { it.copy(click = on) }
        live?.click = on
        prefs.edit { putBoolean("click", on) }
    }

    fun setGuide(on: Boolean) {
        _state.update { it.copy(guide = on) }
        if (_state.value.mode == StrumPlayMode.Practice) live?.strums = on
        prefs.edit { putBoolean("guide", on) }
    }

    fun playhead(): PracticePlayhead? = engine.playhead()

    override fun onCleared() {
        cleared = true
        stop()
    }

    companion object {
        const val PrefsName = "strumming"
        const val PlaybackFailureMessage = "Couldn't play sound on this device right now."
        private const val MaxTrackedDraftIds = 64
    }
}
