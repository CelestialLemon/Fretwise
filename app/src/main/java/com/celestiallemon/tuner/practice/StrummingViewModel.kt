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
) {
    val playing: Boolean get() = mode != StrumPlayMode.Stopped

    /** The saved pattern being edited, if the editor holds one. */
    val editingSaved: StrumGrid? get() = source?.takeIf { s -> s.id != null && !s.isStarter && saved.any { it.id == s.id } }

    /** Has the editor changed since it was opened from a saved pattern (or is it not saved at all)? */
    val unsaved: Boolean
        get() {
            val saved = editingSaved ?: return true
            return !editor.sameRhythm(saved) || editor.name != saved.name
        }

    val canSave: Boolean get() = !editor.isSilent && unsaved && !saveBlocked
}

/**
 * Standalone strumming: edit a pattern, hear it, and play along at any tempo. The player has its own audio stream,
 * separate from the metronome, and patterns are saved in their own file ([StrumPatternStore]).
 */
class StrummingViewModel @JvmOverloads constructor(
    application: Application,
    val engine: PracticeEngine = PracticeEngine(),
    private val sounds: PracticeSounds = PracticeSounds(engine.sampleRate),
    private val store: StrumPatternStore = StrumPatternStore(File(application.filesDir, StrumPatternStore.FileName)),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
    private val writeLock = Mutex()
    private var live: StrumLive? = null
    private var lastDeleted: StrumGrid? = null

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
        viewModelScope.launch {
            val loaded = withContext(io) { runCatching { store.load() }.getOrElse { StrumPatternStore.Loaded(emptyList()) } }
            val saved = loaded.patterns.sortedByDescending { it.updatedAt }
            val lastId = prefs.getString("open", null)
            val open = saved.firstOrNull { it.id == lastId } ?: StarterPatterns.firstOrNull { it.id == lastId }
            _state.update { s ->
                // Keep anything edited while the file was loading.
                val untouched = s.source == null && s.editor == newStrumGrid()
                s.copy(
                    loaded = true,
                    saved = saved,
                    editor = if (untouched && open != null) open else s.editor,
                    source = if (untouched && open != null) open else s.source,
                    saveBlocked = loaded.saveBlocked,
                )
            }
            loaded.keptUnreadableAs?.let { _messages.send(Message("Couldn't read your saved patterns. The file was kept as $it.")) }
            if (loaded.saveBlocked) _messages.send(Message("Couldn't read your saved patterns. Saving is off, to protect them."))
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
        _state.update { it.copy(editor = after) }
        applyToPlayer(before, after)
    }

    /** Opens a saved or starter pattern in the editor (and the player, if it is playing). */
    fun open(pattern: StrumGrid) {
        val before = _state.value.editor
        _state.update { it.copy(editor = pattern, source = pattern) }
        prefs.edit { putString("open", pattern.id) }
        applyToPlayer(before, pattern)
    }

    fun newPattern() {
        val before = _state.value.editor
        val fresh = newStrumGrid()
        _state.update { it.copy(editor = fresh, source = null) }
        prefs.edit { remove("open") }
        applyToPlayer(before, fresh)
    }

    /** Same bar shape: the player picks the change up on its next step. Different shape: the loop restarts. */
    private fun applyToPlayer(before: StrumGrid, after: StrumGrid) {
        val s = _state.value
        if (!s.playing) return
        val l = live
        if (l != null && before.stepCount == after.stepCount && before.stepsPerBeat == after.stepsPerBeat) {
            l.grid = after
        } else {
            play(s.mode)
        }
    }

    // ---- Saving ---------------------------------------------------------------------------------------------------

    /**
     * Saves the editor. A saved pattern is updated in place; anything else (a starter or a new pattern) becomes a new
     * saved pattern, named [name] or "Pattern N" if no name is given. [asNew] always saves a separate copy.
     */
    fun save(name: String? = null, asNew: Boolean = false) {
        val s = _state.value
        if (s.editor.isSilent || s.saveBlocked) return
        val now = System.currentTimeMillis()
        val target = s.editingSaved?.takeIf { !asNew }
        val cleanName = name?.trim()?.take(StrumPatternStore.MaxNameLength)?.takeIf { it.isNotEmpty() }
        val pattern = if (target != null) {
            s.editor.copy(id = target.id, name = cleanName ?: s.editor.name.ifBlank { target.name }, updatedAt = now)
        } else {
            // A name typed for this unsaved pattern is kept; a starter's or a copied pattern's name is not.
            val typed = s.editor.name.takeIf { it.isNotBlank() && !asNew && s.source?.name != it }
            s.editor.copy(
                id = UUID.randomUUID().toString(),
                name = cleanName ?: typed ?: defaultPatternName(s.saved.map { it.name }),
                updatedAt = now,
            )
        }
        val list = listOf(pattern) + s.saved.filter { it.id != pattern.id }
        _state.update { it.copy(saved = list, editor = pattern, source = pattern) }
        prefs.edit { putString("open", pattern.id) }
        persist(list, if (target != null) "Saved ${pattern.name}" else "Saved as ${pattern.name}")
    }

    /** Renames the editor's pattern; a saved one is saved straight away. */
    fun rename(name: String) {
        val clean = name.trim().take(StrumPatternStore.MaxNameLength)
        val s = _state.value
        val saved = s.editingSaved
        if (saved == null) {
            _state.update { it.copy(editor = it.editor.copy(name = clean)) }
            return
        }
        if (clean.isEmpty()) return
        val renamed = saved.copy(name = clean, updatedAt = System.currentTimeMillis())
        val list = s.saved.map { if (it.id == renamed.id) renamed else it }
        _state.update { it.copy(saved = list, editor = it.editor.copy(name = clean), source = renamed) }
        persist(list, null)
    }

    fun delete(pattern: StrumGrid) {
        val s = _state.value
        if (s.saved.none { it.id == pattern.id }) return
        val list = s.saved.filter { it.id != pattern.id }
        lastDeleted = pattern
        _state.update {
            // The editor keeps the strokes, now as an unsaved pattern.
            if (it.source?.id == pattern.id) it.copy(saved = list, source = null, editor = it.editor.copy(id = null))
            else it.copy(saved = list)
        }
        persist(list, "Deleted ${pattern.name}", undo = ::undoDelete)
    }

    fun undoDelete() {
        val restored = lastDeleted ?: return
        lastDeleted = null
        val s = _state.value
        if (s.saved.any { it.id == restored.id }) return
        val list = (s.saved + restored).sortedByDescending { it.updatedAt }
        _state.update { it.copy(saved = list) }
        persist(list, null)
    }

    private fun persist(list: List<StrumGrid>, done: String?, undo: (() -> Unit)? = null) {
        viewModelScope.launch {
            val ok = writeLock.withLock {
                withContext(io) {
                    // Save whatever is newest by the time the lock is ours, so writes can't land out of order.
                    runCatching { store.save(_state.value.saved) }.isSuccess
                }
            }
            if (!ok) _messages.send(Message("Couldn't save your patterns. Check the phone's free storage."))
            else if (done != null) _messages.send(Message(done, undo))
        }
    }

    /** Waits for every queued save; for tests. */
    internal suspend fun awaitSaves() = writeLock.withLock { }

    // ---- Playing --------------------------------------------------------------------------------------------------

    /** Hear the pattern on a loop, straight away. */
    fun listen() = play(StrumPlayMode.Listen)

    /** One bar of count-in, then play along with the click and (optionally) the guide strums. */
    fun practice() = play(StrumPlayMode.Practice)

    private fun play(mode: StrumPlayMode) {
        if (mode == StrumPlayMode.Stopped) return stop()
        val s = _state.value
        val l = StrumLive(
            grid = s.editor,
            click = s.click,
            strums = mode == StrumPlayMode.Listen || s.guide,
            strumGain = if (mode == StrumPlayMode.Listen) ListenStrumGain else GuideStrumGain,
        )
        val script = StrumScript(l, sounds, countIn = mode == StrumPlayMode.Practice)
        live = l
        _state.update { it.copy(mode = mode, playingCountIn = script.countInSteps) }
        engine.start(
            script,
            s.bpm,
            onFailure = {
                _state.update { it.copy(mode = StrumPlayMode.Stopped) }
                _messages.trySend(Message("Couldn't play sound on this device right now."))
            },
        )
    }

    fun stop() {
        engine.stop()
        live = null
        _state.update { if (it.playing) it.copy(mode = StrumPlayMode.Stopped, playingCountIn = 0) else it }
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

    override fun onCleared() = engine.stop()

    companion object {
        const val PrefsName = "strumming"
    }
}
