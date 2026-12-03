#!/usr/bin/env bash
# Copies one play-along song (its app chart and its video) to a phone over adb. It never installs or uninstalls
# anything, never touches the app's own data, and never replaces a file unless --force is given.
set -euo pipefail

usage() {
  cat <<'USAGE'
Usage: push_song.sh --chart <id.json> --video <video.mp4> [options]
       push_song.sh --check-apk <app.apk> [--serial <id>] [--package <name>]

  --chart <id.json>    App chart written by "playalong.mjs export-chart"
  --video <file.mp4>   Rendered video, named like the chart's outputFilename
  --serial <id>        Which device to use (required if several are connected)
  --package <name>     App to copy to (default: com.celestiallemon.tuner)
  --dry-run            Check everything, but copy nothing
  --force              Replace this song's files if they're already on the phone
  --check-apk <apk>    Compare the installed app's signing certificate with an APK's. On its own, exits with 3 if
                       they differ, which means the APK can't be installed as an update.
USAGE
}

. "$(dirname -- "$(readlink -f -- "${BASH_SOURCE[0]}")")/adb_lib.sh"

serial='' chart='' video='' pkg=com.celestiallemon.tuner apk='' dry_run=false force=false
while [ $# -gt 0 ]; do
  case "$1" in
    --serial|--chart|--video|--package|--check-apk)
      [ $# -ge 2 ] && [ -n "$2" ] || die "$1 needs a value"
      case "$1" in
        --serial) serial=$2 ;;
        --chart) chart=$2 ;;
        --video) video=$2 ;;
        --package) pkg=$2 ;;
        --check-apk) apk=$2 ;;
      esac
      shift 2 ;;
    --dry-run) dry_run=true; shift ;;
    --force) force=true; shift ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "unknown option: $1" ;;
  esac
done

if [ -n "$chart$video" ]; then
  [ -n "$chart" ] && [ -n "$video" ] || die "--chart and --video go together"
  [ -f "$chart" ] || die "chart not found: $chart"
  [ -f "$video" ] || die "video not found: $video"
elif [ -z "$apk" ]; then
  usage >&2
  exit 2
fi
[ -z "$apk" ] || [ -f "$apk" ] || die "APK not found: $apk"

# --- The chart and the video must belong together ---
if [ -n "$chart" ]; then
  fields=$(python3 - "$chart" <<'PY'
import json, re, sys
try:
    chart = json.load(open(sys.argv[1], encoding='utf-8'))
    song_id, video = chart['id'], chart['outputFilename']
    private = [k for k in ('lyrics', 'videoPath', '_draft') if k in chart]
    if not re.fullmatch(r'[a-z0-9_]+', song_id):
        sys.exit('error: invalid id in the chart')
    if not re.fullmatch(r'[^/\\\x00-\x1f]+\.mp4', video) or '..' in video:
        sys.exit('error: invalid outputFilename in the chart')
    if private:
        sys.exit(f'error: the chart still has {", ".join(private)}. Run "playalong.mjs export-chart" first.')
    print(song_id, video, sep='\n')
except (OSError, ValueError, KeyError, TypeError) as e:
    sys.exit(f'error: not a valid chart: {e!r}')
PY
  )
  song_id=${fields%%$'\n'*}
  video_name=${fields#*$'\n'}
  [ "$(basename -- "$chart")" = "$song_id.json" ] || die "the chart must be named $song_id.json"
  [ "$(basename -- "$video")" = "$video_name" ] || die "the chart expects a video named \"$video_name\""
fi

connect_phone

# --- Signing certificate ---
if [ -n "$apk" ]; then
  sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
  apksigner=$(command -v apksigner || find "$sdk/build-tools" -name apksigner 2>/dev/null | sort -V | tail -1 || true)
  [ -n "$apksigner" ] || die "apksigner not found. Install Android build-tools, or set ANDROID_HOME."
  certs() {
    "$apksigner" verify --print-certs "$1" | grep -v '^Source Stamp' |
      sed -n 's/.*certificate SHA-256 digest: *//p' | sort -u
  }
  # "dumpsys package" only shows a short hash, so compare with the installed APK itself.
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT
  base=$(head -1 <<<"$installed")
  "$adb" -s "$serial" pull "${base#package:}" "$tmp/installed.apk" </dev/null >/dev/null || die "can't read the installed APK"
  have=$(certs "$tmp/installed.apk") && want=$(certs "$apk") && [ -n "$have" ] && [ -n "$want" ] || die "can't read the signing certificates"
  if [ "$have" = "$want" ]; then
    echo "Signing certificate matches: $have"
  else
    cat >&2 <<WARN

!!! SIGNING CERTIFICATE MISMATCH !!!
  installed: $have
  candidate: $want
$apk can't update the installed app. Uninstalling first would DELETE the repertoire and practice history.
In Fretwise, use  ⋮ → Export backup  and copy that file off the phone before doing anything else.

WARN
    [ -n "$chart" ] || exit 3
  fi
  [ -n "$chart" ] || exit 0
fi

check_free "$video_name" "$song_id.json"

note="Adding songs this way needs a Fretwise build that can import charts, which has to be installed once. This script
only knows that some build is installed. It worked if Sync's message counts the song and it shows up in your list."

if $dry_run; then
  echo "Dry run: would copy to $dest:"
  printf '  %s\n' "$video_name" "$song_id.json"
  echo "$note"
  exit 0
fi

clean_up() {
  clean_up_phone
  [ -z "${tmp:-}" ] || rm -rf "$tmp"
}
trap clean_up EXIT
remote mkdir -p "$dest"
copy "$video" mp4
copy "$chart" json
publish "$video_name" "$song_id.json"

echo
echo "Copied. Now on the phone: open Fretwise → Practice tab → ⋮ → Sync play-along songs"
echo "$note"
