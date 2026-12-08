# Instructions for agents

## Adding a song

Follow [tools/playalong/README.md](tools/playalong/README.md). `tools/playalong/playalong.mjs` runs every step; start with its
`doctor` command.

- Never commit or upload audio, video, subtitles, lyrics, stills of real songs, or credentials. Song workspaces live outside
  the repository, in `$FRETWISE_PLAYALONG_HOME` (default `~/.local/share/fretwise-playalong`).
- The analysis only guesses. Tempo, bar 1, key, capo, chords, sections and lyric timing need checking by ear or against a
  source the user trusts. Say what you checked and what is still a guess.
- Adding a song doesn't need a new APK: `pack` it into a `.fretwise` song file for the user to import
  (`Add song → Import a song file`), or push the chart and video and have them tap `⋮ → Sync play-along songs`. A song file
  holds the video, so it never goes in git or anywhere public either.
- Before touching a phone, check the adb serial and package and do a `--dry-run`. Don't replace files on it (`--force`),
  uninstall the app, or install an APK signed with another key unless the user says so and has exported a backup.

## Working on the app

`ANDROID_HOME=~/Android/Sdk ./gradlew testDebugUnitTest assembleDebug`. If you change the chord library or the play-along tools,
also run `node tools/playalong/test/run_tests.mjs`.
