# Fretwise

A guitar practice app for Android with a two-tab flow — **Tuner** → **Practice** — combining a pitch-detecting tuner,
daily repertoire planning, 1-minute chord-change drills built from each song's chords and loops, strumming drills, a metronome, and
landscape play-along video guides.

<p>
  <img src="docs/screenshots/2-flat.png" width="220" alt="Tuning the A string, 38 cents flat">
  <img src="docs/screenshots/10-repertoire.png" width="220" alt="Practice tab with today's set and quick tools">
  <img src="docs/screenshots/12-chords.png" width="220" alt="Chord changes for one song: its loops and its chords">
  <img src="docs/screenshots/9-metronome.png" width="220" alt="Metronome at 92 BPM in 6/8">
  <img src="docs/screenshots/14-chord-changes-drill.png" width="220" alt="1-minute chord-change drill on D, G next">
  <img src="docs/screenshots/15-strumming.png" width="220" alt="Strumming pattern editor while playing along">
</p>

## Tuner

- **Detection:** McLeod Pitch Method (normalized autocorrelation via FFT), with the period refined over several repetitions for sub-cent precision. Input is low-passed per instrument to cut mic hiss. See `audio/PitchDetector.kt`.
- **Stability:** adaptive noise gate, median + exponential smoothing, string auto-detection with hysteresis, and a string counts as tuned once it holds within ±4 cents for 0.3 s (the needle stays green until 6 cents off, so it doesn't flicker at the edge). See `TunerTracker.kt`.
- **Instruments:** guitar (11 tunings), 7-string, bass (4/5-string), ukulele, chromatic. Adjustable A4 reference.

## Metronome

30–250 BPM from a rotary dial (haptic tick per BPM), ± buttons (hold to repeat) or tap tempo; 2/4, 3/4, 4/4, 6/8
with an accented downbeat. Clicks are mixed into one continuous PCM stream, so timing is sample-accurate, and the beat
lights follow the audio playhead. It keeps playing on the Repertoire tab, and stops on the Tuner tab (the clicks would
confuse pitch detection) or when the app leaves the screen. See `metronome/`.

## Practice (Repertoire, Chords & Play-Along)

- **Repertoire:** Songs move through four levels by hand: **L1** (just picked up) → **L2** → **L3** → **Memory**. L1–L3 have soft caps (3/3/4) that warn without blocking. Each day the app picks the least recently practiced song from every level; tick them off or swap one for another song in its level. Bundled play-along song charts live in `app/src/main/assets/charts/` and seed automatically on first launch (or via `⋮ → Sync play-along songs`). The same Sync action imports new songs from the phone's video folder, so adding one doesn't need a new APK.
- **Song files:** A `.fretwise` file holds one song: its chart (chords, sections, strumming, loops to practice, link) and
  its play-along video. **Add song → Import a song file** (or **⋮ → Import song file**) brings it in, unpacking the video
  into the app's own videos folder; one left in the video folder is imported on Sync. **Save as song file** on a song's
  sheet writes it back out, video included, to share or move. Typing a song in is still there for songs without a chart.
  `tools/playalong/playalong.mjs pack` makes one on a computer. See `playalong/SongPackage.kt`. Data lives in `files/repertoire.json` with `⋮ → Export/Import` JSON backups. See `repertoire/` and `playalong/`.
- **Chord changes:** Open it from a song (its sheet's **Chord changes** button) to practice that song's changes: its
  chords come with their diagrams, and the loops its chart lists (Verse, Chorus, a tricky pair) are one tap away. Each
  song keeps its own loop and tempo; the Practice page's card is free practice with any chord. Build a loop of up to 16 chords by tapping them in order (the same chord can go in more than once, and **Clear** starts over), set a BPM, and run a 1-minute drill. After a one-bar count-in, the
  chord changes on every beat and loops through your chords in order. The screen shows the chord to play, the next one,
  a beat pulse and the time left. You don't tap anything and the microphone stays off. After exactly 60 s of audio
  you get a summary and a one-tap restart. Clicks, visuals and the clock all come from one sample-accurate audio
  stream, so the BPM you see is the BPM you hear. See `practice/ChordChanges.kt` and `ui/ChordChangesScreen.kt`.
- **Strumming:** Build a pattern from down, up and rest strokes in 8ths or 16ths over 2–4 beats, or start from a
  preset. **Listen** plays it with synthesized strums; down and up sound different and rests are silent. **Play
  along** adds a count-in and a click under quieter guide strums, and the highlighted slot follows the audio. Patterns
  are saved to `files/strum_patterns.json`. A damaged file is set aside, never overwritten. See
  `practice/Strumming.kt` and `ui/StrummingScreen.kt`.
- **Play-Along Video Player:** Full-screen landscape Media3 player with capo reminder, pitch-preserved speed control (`0.5×`, `0.75×`, `0.85×`, `0.9×`, `0.95×`, `1×`), section jumper chips, section looping, and direct "Practiced today" marking. Copy a song to the phone with `tools/playalong/playalong.mjs push` (no reinstall needed), or pick your phone's video folder once via `⋮ → Video folder`. `scripts/push_videos.sh` copies a whole folder of videos at once. See `PlayAlongActivity.kt`.
- **Adding a song:** [tools/playalong/README.md](tools/playalong/README.md) covers the whole way from a recording to a play-along on the phone.

## Design

`ui/Theme.kt` holds the design system: a warm Material 3 dark scheme taken from the instrument (rosewood, bone, brass),
a level colour ramp from hot to cool (ember → amber → sage → lake), Outfit for display type, and motion tokens
(springs for movement, short eased tweens for colour).

```
./gradlew testDebugUnitTest          # detector accuracy + tracker tests
./gradlew recordRoborazziDebug       # renders docs/screenshots/
./gradlew assembleRelease            # app/build/outputs/apk/release/app-release.apk
```

## Debugging with real audio

Launch with `adb shell am start -n com.celestiallemon.tuner/.MainActivity --ez capture true` to save the raw mic
input to `/sdcard/Android/data/com.celestiallemon.tuner/files/capture.f32`, then pull it and replay it through the
pipeline: `CAPTURE=capture.f32 REPLAY_OUT=replay.txt ./gradlew testDebugUnitTest --tests '*CaptureReplayTest*'`.
