# Adding a play-along song

How to go from a song you have on your computer to a play-along in Fretwise on the phone: a video with a scrolling
chord highway, plus a chart that gives the app its chord drills, sections, looping and capo reminder.

Adding a song doesn't need a new APK. The phone does need a Fretwise build that can import charts
(`⋮ → Sync play-along songs` in any build that includes this folder), so install that once first. The tools can't tell
which build is on the phone.

## What is automatic and what isn't

| Stage | Who does it |
| --- | --- |
| Extract audio, estimate tempo, beat and key | Automatic, but **an estimate**. Tempo can be half or double; key is often confused with its relative major/minor |
| Bar-by-bar chord guesses | Automatic, but **noisy major/minor guesses**, not a transcription |
| Where bar 1 starts | **You, by ear.** The tools only find a beat, not beat 1 |
| Key, capo and chord shapes | **You, by ear**, ideally against a chord sheet you trust |
| Sections and strumming | **You.** Nothing detects these |
| Lyrics and their timing (optional, video only) | **You.** Nothing detects these |
| Check the chart's format, render the video, export, copy to the phone | Automatic |
| Check that the video looks and feels right | **You.** Look at the stills, then play along to it |

An agent can do the manual stages too, but it must say what it checked and how. "The tool said G" is not a check.

## Setup

```
tools/playalong/playalong.mjs doctor
```

It checks everything below and prints the commands to install what's missing on Bazzite or another Linux:
Node 22+, Python with numpy and scipy, ffmpeg, Chromium, and optionally adb and the fonts Fraunces and Instrument Sans.
There is nothing to `npm install`.

### Where files go

Songs, videos and lyrics are copyrighted, so they live outside this repository, in `$FRETWISE_PLAYALONG_HOME`
(default `~/.local/share/fretwise-playalong`):

```
my_song/source.mp4         the song
my_song/dsp/               analysis: analysis.txt, bars.txt
my_song/chart.draft.json   the generated draft
my_song/my_song.json       your corrected chart
output/                    rendered videos
output/qa/my_song/         three stills to look at
```

The first six songs were made in `~/Desktop/ashu/guitar-playalong`. That folder is still the only copy of their source
videos and lyrics, so keep it, but nothing here needs it. Its charts still render:
`playalong.mjs render <that folder>/songs/mine.json`.

## Walkthrough

```
PA=${FRETWISE_PLAYALONG_HOME:-$HOME/.local/share/fretwise-playalong}
W=$PA/my_song
mkdir -p "$W"       # and put the song there, as source.mp4 or source.wav/.mp3/.m4a/.flac
```

### 1. Analyze

```
tools/playalong/playalong.mjs analyze "$W/source.mp4" --workdir "$W" --id my_song --title "My Song" --artist "Somebody"
```

Only use media you're allowed to use. An audio file works as well as a video; its play-along gets a plain dark background.

Read `dsp/analysis.txt` and `dsp/bars.txt`. Once you know better values, run it again with `--force` (this replaces the draft)
and any of:

- `--bpm 92 --phase 1.84`: the real tempo, and the second at which bar 1 starts.
- `--capo 3`: `bars.txt` then shows each sounding chord with the shape to play (`G -> E`), and the draft uses the shapes.
- `--time-sig 6/8`: in 6/8, BPM counts eighth notes.

### 2. Correct the chart

```
cp "$W/chart.draft.json" "$W/my_song.json"
```

Fix the copy by ear, using a chord sheet if you have one, in this order:

1. **Bar 1** (`bar1StartSec`) **and tempo** (`bpm`). Everything else hangs off these. If the recording speeds up or slows
   down, add `beatPoints`.
2. **Capo and key** (`capoLabel`: `No capo` or `Capo 2`; `keyLabel`: free text).
3. **Chords** (`events`), written as the shapes to play with that capo.
4. **Sections**: add `"section": "Verse 1"` to the chord each one starts on. The app uses them for its chips and loops.
5. **Strumming**, where the default doesn't fit.
6. **Loops** to practice: the song's chord changes worth drilling, such as each section's progression and any awkward
   pair. The app offers them on the song's Chord changes page.
7. Delete the `_draft` block. Until then, `export-chart` and `push` refuse the chart.

| Field | Meaning |
| --- | --- |
| `id` | Lowercase letters, digits and `_`. Never change it later: it links the song to your practice history |
| `title`, `artist`, `keyLabel`, `capoLabel` | Shown in the app and the video |
| `bpm`, `timeSig`, `bar1StartSec`, `durationSec` | `timeSig` is `2/4`, `3/4`, `4/4` or `6/8` |
| `outputFilename` | Name of the rendered `.mp4` |
| `events` | `{"c": chord, "b": start beat, "n": beats}`, plus optional `section`, `strum` and `letRing`. Beat 0 is bar 1; `"N.C."` is no chord |
| `loops` | Optional `[{"name": "Chorus", "chords": ["C", "G", "Am", "F"]}]`: chord changes to practice, one chord per beat. 2 to 16 chords, at least two different, all from `events`; repeat a chord to hold it. `validate` warns when there are none |
| `link` | Optional web page for the song (`https://…`), e.g. its video or a tab. Fills the song's link in the app if it has none |
| `beatPoints` | Optional `[{"t": seconds, "b": beat}, ...]` for a tempo that changes |
| `lyrics` | Optional, video only: `[{"startSec", "endSec", "text", "soft"}]`. Never leaves your computer except inside the video |
| `videoPath`, `videoLayout`, `videoShiftY`, `ppb`, `beatsPerDot`, `strumPatterns`, `customChords` | Video only. `videoLayout` is `widescreen` (default), `square` or `full_noshift`; `ppb` is pixels per beat |

`strum` is `fourBeat`, `driving4`, `soft4`, `twoBeat`, `waltz6`, `ring` or `stop`, or a name from `strumPatterns`:
`{"mine": {"cycleBeats": 2, "slots": [{"dir": "down", "lbl": "1"}, {"dir": "dot", "lbl": "2"}]}}`, where `dir` is `down`, `up` or
`dot`. `customChords` looks like `{"Gadd13": {"frets": ["x", 3, 2, 0, 1, 0], "fingers": [0, 3, 2, 0, 1, 0]}}`, from the low E
string up, plus optional `baseFret` and `barre` (`{"fret", "from", "to"}`, with strings 0 to 5).

These chords have fretboard diagrams in the app: C G D Em Am Am7 Dm A E F Fmaj7 Bm Bm7 B7 B D/F# Dsus4 Asus2 Asus4
Cadd9 Em7 F#m C#m G#m. Others play fine but show no diagram.

`examples/campfire_cadence.json` is a complete small chart.

### 3. Render and look at it

```
tools/playalong/playalong.mjs validate "$W/my_song.json"
tools/playalong/playalong.mjs render "$W/my_song.json" --media "$W/source.mp4"
```

A four-minute song takes several minutes and 1–2 GB of temporary space next to the output (`--tmpdir` moves it). An
existing video is only replaced with `--force`. If a render fails, nothing was replaced, so just run it again.

Open the three stills it lists, then play along to the video. Chords that drift out of time mean the tempo or bar 1 is off.

### 4. Check the pair

```
tools/playalong/playalong.mjs validate "$W/my_song.json" --media "$PA/output/My Song (Play-Along).mp4"
tools/playalong/playalong.mjs export-chart "$W/my_song.json" --out "$W/app/my_song.json"
```

The exported chart has no lyrics and no local paths. You only need it for options C and D below; `pack` and `push` make their own.

### 5. Put it on the phone

**Option A: a song file.** One file with the chart and the video, the way songs are meant to reach the app:

```
tools/playalong/playalong.mjs pack "$W/my_song.json" --video "$PA/output/My Song (Play-Along).mp4" --out "$PA/output/My Song.fretwise"
```

Copy `My Song.fretwise` to the phone any way you like (USB, a cloud drive, a message to yourself), then in Fretwise:
**Practice → Add song → Import a song file**, or **⋮ → Import song file**. The app unpacks the video into its own
videos folder, so the file can be deleted afterwards. A song file left in the **⋮ → Video folder** is imported on
**Sync** too. In the app, **Save as song file** on a song's sheet makes the same file again, with its video, to move it
to another phone. A song file holds the video, so it's covered by the rule below: keep it off git and anything public.
Format: a zip of `song.json` (the exported chart plus `"fretwise": 1`) and an optional `video.mp4`;
[`examples/campfire_cadence.fretwise`](examples/campfire_cadence.fretwise) is the example chart packed without one.

**Option B: USB or wireless debugging.**

```
tools/playalong/playalong.mjs push "$W/my_song.json" "$PA/output/My Song (Play-Along).mp4" --serial <id> --dry-run
```

Run it again without `--dry-run` to copy. It needs one authorized phone with Fretwise installed, refuses to replace files
without `--force`, and never touches your repertoire. `adb devices` lists serials. Then, in Fretwise:
**Practice → ⋮ → Sync play-along songs**.

The dry run checks that Fretwise is installed (`pm path`), not that it's a build that can import charts. You know it is when
Sync's message at the bottom of the screen counts the new song, and the song appears in your list. If it says nothing is new,
install a current build once (option D) and sync again.

**Option C: chart and video separately.** Copy the video and the exported `my_song.json` into the folder you chose in
**⋮ → Video folder**, any way you like. Then **⋮ → Sync play-along songs**. Drafts are skipped. If a song is in both this folder and the one
`push` copies to, the app uses the newer chart, and the video next to it.

To correct a song later, change the chart, keep its `id`, `title` and `artist`, copy it again (`push --force`) and sync again.
Levels, practice history and anything you edited in the app are kept. Sync adds back songs you deleted from your list, as it
always has for the built-in ones.

**Option D: a new APK.** Only for changes to the app itself, or to build a chart into `app/src/main/assets/charts/`.
An update only installs over an app signed with the same key, so check first:

```
tools/playalong/push_song.sh --check-apk app/build/outputs/apk/release/app-release.apk --serial <id>
```

This compares the SHA-256 certificates of the APK and the installed app (`apksigner verify --print-certs`;
`dumpsys package` only shows a short hash). If they differ, the app would have to be uninstalled, which **deletes your
repertoire and practice history**. Before that, use **⋮ → Export backup** and copy the file off the phone. Imported charts
aren't in that backup; push them again afterwards.

## What must never be committed or uploaded

Audio, video, subtitles, lyrics, stills of real songs, and credentials. This repository has a remote, and CI logs and
artifacts count too. `.gitignore` catches the common file types as a last resort, not as the plan.

## Starting a thread for the next song

> Add a play-along for "SONG" by ARTIST to Fretwise. My copy of it is at PATH. The chords I trust are: … (capo N).
> Follow tools/playalong/README.md. Keep all media and lyrics outside git. Tell me which parts of the chart you checked
> and which are still guesses, show me the stills, and do a dry run before copying anything to my phone.

## Tests

```
node tools/playalong/test/run_tests.mjs
```

Takes a minute or two. It synthesizes its own audio and uses a fake phone.
