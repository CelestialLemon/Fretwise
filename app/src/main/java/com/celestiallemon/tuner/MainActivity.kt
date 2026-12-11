package com.celestiallemon.tuner

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.celestiallemon.tuner.metronome.MetronomeViewModel
import com.celestiallemon.tuner.practice.ChordChangesViewModel
import com.celestiallemon.tuner.practice.StrummingViewModel
import com.celestiallemon.tuner.repertoire.RepertoireViewModel
import com.celestiallemon.tuner.repertoire.Song
import com.celestiallemon.tuner.practice.ActivityType
import com.celestiallemon.tuner.practice.PracticeFocus
import com.celestiallemon.tuner.practice.StrumPlayMode
import com.celestiallemon.tuner.practice.rememberPracticeLog
import com.celestiallemon.tuner.ui.PlayScreen
import com.celestiallemon.tuner.ui.PracticeHome
import com.celestiallemon.tuner.ui.StatsScreen
import com.celestiallemon.tuner.ui.TakeTimer
import com.celestiallemon.tuner.ui.AppShell
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.celestiallemon.tuner.ui.ChordChangesActions
import com.celestiallemon.tuner.ui.ChordChangesScreen
import com.celestiallemon.tuner.ui.SongChordInfo
import com.celestiallemon.tuner.ui.StrummingActions
import com.celestiallemon.tuner.ui.StrummingScreen
import com.celestiallemon.tuner.ui.FretwiseTheme
import com.celestiallemon.tuner.ui.MetronomeScreen
import com.celestiallemon.tuner.ui.Motion
import com.celestiallemon.tuner.ui.PermissionScreen
import com.celestiallemon.tuner.ui.RepertoireActions
import com.celestiallemon.tuner.ui.RepertoireScreen
import com.celestiallemon.tuner.ui.Tab
import com.celestiallemon.tuner.ui.TunerScreen

private sealed interface PracticeRoute {
    data object Home : PracticeRoute
    data object Metronome : PracticeRoute
    /** 1-minute chord changes for a song, or with null, free practice. */
    data class ChordChanges(val songId: String?) : PracticeRoute
    data class Strumming(val songId: String?) : PracticeRoute
    data class Play(val songId: String?, val timer: TakeTimer = TakeTimer()) : PracticeRoute
}

class MainActivity : ComponentActivity() {
    private val tuner: TunerViewModel by viewModels()
    private val metronome: MetronomeViewModel by viewModels()
    private val repertoire: RepertoireViewModel by viewModels()
    private val chordChanges: ChordChangesViewModel by viewModels()
    private val strumming: StrummingViewModel by viewModels()

    /** Stops every standalone drill (they each have their own audio stream). */
    private fun stopStandaloneDrills() {
        chordChanges.stop()
        strumming.stop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("capture", false)) tuner.capture(java.io.File(getExternalFilesDir(null), "capture.f32"))
        val prefs = getSharedPreferences("app", Context.MODE_PRIVATE)
        val rawTab = intent.getStringExtra("tab")
        val startTab = when {
            rawTab.equals("Tuner", true) -> Tab.Tuner
            rawTab.equals("Repertoire", true) || rawTab.equals("Songs", true) -> Tab.Songs
            rawTab.equals("Stats", true) -> Tab.Stats
            else -> Tab.Practice
        }
        val initialRoute: PracticeRoute = when {
            rawTab.equals("Metronome", true) -> PracticeRoute.Metronome
            rawTab.equals("ChordChanges", true) -> PracticeRoute.ChordChanges(null)
            rawTab.equals("Strumming", true) -> PracticeRoute.Strumming(null)
            else -> PracticeRoute.Home
        }

        setContent {
            FretwiseTheme {
                var tab by rememberSaveable { mutableStateOf(startTab) }
                var practiceRoute by remember { mutableStateOf(initialRoute) }
                val metronomeState by metronome.state.collectAsStateWithLifecycle()
                val repertoireState by repertoire.state.collectAsStateWithLifecycle()
                val chordChangesState by chordChanges.state.collectAsStateWithLifecycle()
                val strummingState by strumming.state.collectAsStateWithLifecycle()

                // A blank selection explicitly requests free drills. Otherwise default to today's first pick.
                val day = repertoireState.today.toString()
                var selection by remember(day) {
                    mutableStateOf(if (prefs.getString("focusDay", null) == day) prefs.getString("focus", null) else null)
                }
                fun selectSong(song: Song?) {
                    selection = song?.id.orEmpty()
                    prefs.edit { putString("focusDay", day).putString("focus", selection) }
                }
                val focusSong = if (selection == "") null else repertoireState.song(selection)
                    ?: repertoireState.todaySongs.firstOrNull()?.second ?: repertoireState.songs.firstOrNull()
                val sounding by remember { tuner.state.map { it.reading.active }.distinctUntilChanged() }
                    .collectAsStateWithLifecycle(false)
                val take = practiceRoute as? PracticeRoute.Play
                val strum = practiceRoute as? PracticeRoute.Strumming
                val activity = when {
                    tab == Tab.Tuner -> if (sounding && hasMicPermission()) PracticeFocus(ActivityType.Tuning) else null
                    tab == Tab.Practice && take?.timer?.running == true ->
                        PracticeFocus(if (take.songId == null) ActivityType.Free else ActivityType.Song, take.songId)
                    tab == Tab.Practice && chordChangesState.running -> PracticeFocus(ActivityType.Chords, chordChangesState.songId)
                    tab == Tab.Practice && strummingState.mode == StrumPlayMode.Practice ->
                        PracticeFocus(ActivityType.Strumming, strum?.songId)
                    metronomeState.playing -> PracticeFocus(ActivityType.Metronome, metronomeState.songId)
                    else -> null
                }
                val log = rememberPracticeLog(activity)

                fun openPlay(song: Song?) {
                    metronome.stop()
                    stopStandaloneDrills()
                    tab = Tab.Practice
                    practiceRoute = PracticeRoute.Play(song?.id, TakeTimer().apply { if (song == null) resume() })
                }

                fun openStrumming(song: Song?) {
                    metronome.stop()
                    chordChanges.stop()
                    tab = Tab.Practice
                    practiceRoute = PracticeRoute.Strumming(song?.id)
                }

                fun openChordChanges(song: Song?) {
                    tab = Tab.Practice
                    metronome.stop()
                    if (song != null) selectSong(song)
                    val chart = song?.let(repertoireState::chartFor)
                    chordChanges.open(
                        songId = song?.id,
                        songChords = chart?.uniqueChords()?.ifEmpty { null } ?: song?.chords.orEmpty(),
                        defaultLoop = chart?.loops?.firstOrNull()?.chords.orEmpty(),
                    )
                    practiceRoute = PracticeRoute.ChordChanges(song?.id)
                }

                // A song whose chord changes the play-along asked for. It's kept, as the app may have been stopped behind
                // the play-along, and opened once the songs are loaded.
                var chordsFor by rememberSaveable { mutableStateOf<String?>(null) }
                LaunchedEffect(chordsFor, repertoireState.loaded) {
                    val id = chordsFor ?: return@LaunchedEffect
                    if (!repertoireState.loaded) return@LaunchedEffect
                    chordsFor = null
                    tab = Tab.Practice
                    openChordChanges(repertoireState.song(id))
                }

                val playAlongLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) { result ->
                    if (result.resultCode == Activity.RESULT_OK) {
                        val data = result.data ?: return@rememberLauncherForActivityResult
                        val songId = data.getStringExtra(PlayAlongActivity.RESULT_SONG_ID) ?: return@rememberLauncherForActivityResult
                        if (data.getBooleanExtra(PlayAlongActivity.RESULT_PRACTICED_CHANGED, false)) {
                            val done = data.getBooleanExtra(PlayAlongActivity.RESULT_PRACTICED_TODAY, false)
                            val dateStr = data.getStringExtra(PlayAlongActivity.RESULT_PRACTICED_DATE)
                            val day = runCatching { dateStr?.let(java.time.LocalDate::parse) }.getOrNull() ?: repertoireState.today
                            repertoire.setPracticedOn(songId, day, done)
                        }
                        val linkedUri = data.getStringExtra(PlayAlongActivity.RESULT_VIDEO_URI)
                        if (linkedUri != null) {
                            repertoire.setVideoUri(songId, linkedUri.toUri())
                        } else if (data.getBooleanExtra(PlayAlongActivity.RESULT_CLEAR_VIDEO_URI, false)) {
                            repertoire.clearVideoUri(songId)
                        }
                        repertoire.refreshVideoFolder()
                        if (data.getBooleanExtra(PlayAlongActivity.RESULT_OPEN_CHORDS, false)) chordsFor = songId
                    }
                }

                fun launchPlayAlong(song: Song) {
                    metronome.stop()
                    stopStandaloneDrills()
                    val practiced = song.practicedOn(repertoireState.today)
                    playAlongLauncher.launch(
                        PlayAlongActivity.createIntent(this@MainActivity, song, practiced, repertoireState.today.toString()),
                    )
                }

                // The clicks would confuse the pitch detector, so the metronome stops when the tuner opens,
                // and it stops whenever the app leaves the screen.
                LaunchedEffect(tab) {
                    if (tab == Tab.Tuner) metronome.stop()
                    if (tab != Tab.Practice) take?.timer?.pause()
                }
                LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
                    metronome.stop()
                    stopStandaloneDrills()
                }
                // The drills also stop as soon as the screen loses the foreground (a dialog or translucent activity
                // on top, multi-window focus moving away), not only once it is hidden.
                LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
                    take?.timer?.pause()
                    stopStandaloneDrills()
                }
                // A standalone drill only plays while its own screen is showing: leaving it (back, another route,
                // the Tuner tab) stops it straight away, without waiting for the exit animation.
                LaunchedEffect(tab, practiceRoute) {
                    val onPractice = tab == Tab.Practice
                    if (!onPractice || practiceRoute !is PracticeRoute.ChordChanges) chordChanges.stop()
                    if (!onPractice || practiceRoute !is PracticeRoute.Strumming) strumming.stop()
                }
                LifecycleResumeEffect(Unit) {
                    repertoire.refreshDay()
                    onPauseOrDispose { }
                }

                BackHandler(enabled = tab == Tab.Practice && practiceRoute != PracticeRoute.Home) {
                    practiceRoute = PracticeRoute.Home
                }

                AppShell(
                    tab = tab,
                    onTab = { next ->
                        if (next == Tab.Practice && tab == Tab.Practice) {
                            practiceRoute = PracticeRoute.Home
                        } else {
                            tab = next
                        }
                    },
                    metronomePlaying = metronomeState.playing || chordChangesState.running || strummingState.playing,
                    timing = take?.timer?.running == true,
                    songsLeftToday = repertoireState.todaySongs.size - repertoireState.doneToday,
                ) { shown ->
                    when (shown) {
                        Tab.Songs -> RepertoireScreen(
                            state = repertoireState,
                            messages = repertoire.messages,
                            metronomeBpm = metronomeState.bpm,
                            metronomeSignature = metronomeState.signature.label,
                            metronomePlaying = metronomeState.playing,
                            actions = RepertoireActions(
                                add = { repertoire.add(it) },
                                edit = repertoire::edit,
                                delete = repertoire::delete,
                                move = repertoire::move,
                                toggleDone = repertoire::toggleDone,
                                swap = repertoire::swap,
                                export = repertoire::export,
                                readImport = repertoire::readImport,
                                confirmImport = repertoire::confirmImport,
                                cancelImport = repertoire::cancelImport,
                                openMetronome = { song ->
                                    tab = Tab.Practice
                                    if (song?.bpm != null) {
                                        val sig = repertoireState.chartFor(song)?.timeSignature()
                                        metronome.loadSong(song.title, song.bpm, sig, song.id)
                                    }
                                    practiceRoute = PracticeRoute.Metronome
                                },
                                openChordChanges = ::openChordChanges,
                                openStrumming = { openStrumming(null) },
                                openPlayAlong = ::launchPlayAlong,
                                focusSong = {
                                    selectSong(it)
                                    practiceRoute = PracticeRoute.Home
                                    tab = Tab.Practice
                                },
                                setVideoFolder = repertoire::setVideoFolder,
                                importSongFile = repertoire::importSongFile,
                                exportSongFile = { id, uri -> repertoire.exportSongFile(id, uri) },
                                importBundled = repertoire::importBundledCharts,
                            ),
                        )
                        Tab.Stats -> StatsScreen(log.history, repertoireState)
                        Tab.Tuner -> TunerTab(onStartPractice = {
                            openChordChanges(focusSong)
                        })
                        Tab.Practice -> AnimatedContent(
                            targetState = practiceRoute,
                            transitionSpec = { fadeIn(Motion.effects(180)) togetherWith fadeOut(Motion.effects(120)) },
                            label = "practiceRoute",
                        ) { route ->
                            when (route) {
                                PracticeRoute.Home -> PracticeHome(
                                    state = repertoireState,
                                    song = focusSong,
                                    history = log.history,
                                    tuning = tuner.state.value.run { "${instrument.name} · ${tuning.name}" },
                                    pattern = strummingState.editor,
                                    onSelect = ::selectSong,
                                    onStats = { tab = Tab.Stats },
                                    onSongs = { tab = Tab.Songs },
                                    onTune = { tab = Tab.Tuner },
                                    onChords = { openChordChanges(focusSong) },
                                    onStrum = { openStrumming(focusSong) },
                                    onPlay = { openPlay(focusSong) },
                                    onFree = { openPlay(null) },
                                    onMetronome = { practiceRoute = PracticeRoute.Metronome },
                                    metronomePlaying = metronomeState.playing,
                                )
                                is PracticeRoute.Play -> {
                                    val song = repertoireState.song(route.songId)
                                    PlayScreen(
                                        song = song,
                                        chart = song?.let(repertoireState::chartFor),
                                        timer = route.timer,
                                        done = song?.practicedOn(repertoireState.today) == true,
                                        onToggleDone = { song?.let { repertoire.toggleDone(it.id) } },
                                        onVideo = { song?.let(::launchPlayAlong) },
                                        onBack = { practiceRoute = PracticeRoute.Home },
                                    )
                                }
                                is PracticeRoute.ChordChanges -> {
                                    DisposableEffect(Unit) { onDispose { chordChanges.stop() } }
                                    val song = repertoireState.song(route.songId)
                                    val chart = song?.let(repertoireState::chartFor)
                                    ChordChangesScreen(
                                        song = song?.let {
                                            SongChordInfo(
                                                title = it.title,
                                                details = listOf(it.capoLabel, it.keyLabel).filter(String::isNotBlank).joinToString(" · "),
                                                loops = chart?.loops.orEmpty(),
                                                canPlay = it.hasPlayAlong,
                                            )
                                        },
                                        onPlaySong = { song?.let(::launchPlayAlong) },
                                        onStrum = { openStrumming(song) },
                                        state = chordChangesState,
                                        playhead = chordChanges::playhead,
                                        actions = ChordChangesActions(
                                            add = chordChanges::add,
                                            removeAt = chordChanges::removeAt,
                                            removeLast = chordChanges::removeLast,
                                            clear = chordChanges::clear,
                                            undoClear = chordChanges::undoClear,
                                            move = chordChanges::move,
                                            setChords = chordChanges::setChords,
                                            setBpm = chordChanges::setBpm,
                                            start = {
                                                metronome.stop()
                                                chordChanges.start()
                                            },
                                            stop = chordChanges::stop,
                                            dismissResult = chordChanges::dismissResult,
                                        ),
                                        onBack = { practiceRoute = PracticeRoute.Home },
                                    )
                                }
                                is PracticeRoute.Strumming -> {
                                    val song = repertoireState.song(route.songId)
                                    DisposableEffect(Unit) { onDispose { strumming.stop() } }
                                    StrummingScreen(
                                        song = song,
                                        onPlaySong = { openPlay(song) },
                                        state = strummingState,
                                        playhead = strumming::playhead,
                                        messages = strumming.messages,
                                        actions = StrummingActions(
                                            cycle = strumming::cycle,
                                            setSubdivision = strumming::setSubdivision,
                                            setBeats = strumming::setBeats,
                                            clear = strumming::clear,
                                            alternate = strumming::alternate,
                                            open = strumming::open,
                                            newPattern = strumming::newPattern,
                                            save = strumming::save,
                                            rename = strumming::rename,
                                            delete = strumming::delete,
                                            setBpm = strumming::setBpm,
                                            listen = {
                                                metronome.stop()
                                                strumming.listen()
                                            },
                                            practice = {
                                                metronome.stop()
                                                strumming.practice()
                                            },
                                            stop = strumming::stop,
                                            setClick = strumming::setClick,
                                            setGuide = strumming::setGuide,
                                            dismissPlaybackError = strumming::dismissPlaybackError,
                                        ),
                                        onBack = { practiceRoute = PracticeRoute.Home },
                                    )
                                }
                                PracticeRoute.Metronome -> MetronomeScreen(
                                    state = metronomeState,
                                    engine = metronome.engine,
                                    onToggle = metronome::toggle,
                                    onBpm = metronome::setBpm,
                                    onNudge = metronome::nudge,
                                    onTap = metronome::tap,
                                    onSignature = metronome::setSignature,
                                    onBack = { practiceRoute = PracticeRoute.Home },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /** The tuner, with the microphone permission flow. The mic only runs while this tab is on screen. */
    @SuppressLint("MissingPermission") // start() is only called once the permission is granted.
    @Composable
    private fun TunerTab(onStartPractice: () -> Unit) {
        var granted by remember { mutableStateOf(hasMicPermission()) }
        var askedOnce by remember { mutableStateOf(false) }
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            granted = it
            askedOnce = true
        }
        if (granted) {
            LifecycleResumeEffect(Unit) {
                tuner.start()
                onPauseOrDispose { tuner.stop() }
            }
            val state by tuner.state.collectAsStateWithLifecycle()
            TunerScreen(
                state = state,
                onSelectTuning = tuner::selectTuning,
                onA4Change = tuner::setA4,
                onLockString = tuner::lockString,
                onStartPractice = onStartPractice,
            )
        } else {
            // Re-check on resume, in case it was granted from Settings.
            LifecycleResumeEffect(Unit) {
                granted = hasMicPermission()
                onPauseOrDispose { }
            }
            LaunchedEffect(Unit) { if (!askedOnce) launcher.launch(Manifest.permission.RECORD_AUDIO) }
            PermissionScreen(
                permanentlyDenied = askedOnce && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO),
                onAllow = { launcher.launch(Manifest.permission.RECORD_AUDIO) },
                onOpenSettings = {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                },
            )
        }
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
