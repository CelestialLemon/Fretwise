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

die() { echo "error: $*" >&2; exit 1; }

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

[[ $pkg =~ ^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$ ]] || die "not a package name: $pkg"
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

# --- Exactly one authorized device ---
sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
adb=${ADB:-$(command -v adb || echo "$sdk/platform-tools/adb")}
command -v "$adb" >/dev/null || die "adb not found. Install Android platform-tools, or set ADB to its path."

devices=$("$adb" devices </dev/null | tr -d '\r' | tail -n +2 | grep -P '\t' || true)
[ -n "$devices" ] || die "no device connected. Plug in the phone and turn on USB debugging."
if [ -z "$serial" ]; then
  [ "$(wc -l <<<"$devices")" -eq 1 ] || die $'several devices are connected. Choose one with --serial:\n'"$devices"
  serial=${devices%%$'\t'*}
fi
state=$(awk -F'\t' -v s="$serial" '$1 == s { print $2 }' <<<"$devices")
case "$state" in
  device) ;;
  '') die $'device '"$serial"$' is not connected. Connected:\n'"$devices" ;;
  unauthorized) die "$serial is unauthorized. Unlock the phone and accept the USB debugging prompt." ;;
  *) die "$serial is not ready (state: $state)" ;;
esac

# Runs a command on the phone. adb joins its arguments into one shell line, so they're quoted for that shell.
remote() {
  local line='' arg
  for arg in "$@"; do line+=" '${arg//\'/\'\\\'\'}'"; done
  "$adb" -s "$serial" shell "${line# }" </dev/null | tr -d '\r'
}

model=$(remote getprop ro.product.model)
installed=$(remote pm path "$pkg" || true)
[[ $installed == package:* ]] || die "$pkg is not installed on $serial ($model)"
echo "Device: $serial ($model), $pkg is installed"

# --- Signing certificate ---
if [ -n "$apk" ]; then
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

# --- Never replace anything by accident ---
dest=/sdcard/Android/data/$pkg/files/videos
for name in "$video_name" "$song_id.json"; do
  found=$(remote sh -c 'if [ -e "$1" ]; then echo yes; else echo no; fi' sh "$dest/$name")
  case "$found" in
    no) ;;
    yes) if $force; then echo "Will replace $name"; else die "$name is already on the phone. Pass --force to replace it."; fi ;;
    *) die "can't check $dest on the phone: $found" ;;
  esac
done

if $dry_run; then
  echo "Dry run: would copy to $dest:"
  printf '  %s\n' "$video_name" "$song_id.json"
  exit 0
fi

# --- Copy under temporary names, check, then rename, so the app never sees half a file ---
part=".push-$$"
clean_up() {
  remote rm -f "$dest/$part.mp4.part" "$dest/$part.json.part" >/dev/null 2>&1 || true
  [ -z "${tmp:-}" ] || rm -rf "$tmp"
}
trap clean_up EXIT
remote mkdir -p "$dest"
copy() {
  "$adb" -s "$serial" push "$1" "$dest/$2" </dev/null
  local got
  got=$(remote stat -c %s "$dest/$2")
  [ "$got" = "$(stat -c %s -- "$1")" ] || die "$1 was not copied completely"
}
copy "$video" "$part.mp4.part"
copy "$chart" "$part.json.part"
remote mv -f "$dest/$part.mp4.part" "$dest/$video_name"
remote mv -f "$dest/$part.json.part" "$dest/$song_id.json"

echo
echo "Copied. Now on the phone: open Fretwise → Practice tab → ⋮ → Sync play-along songs"
