#!/usr/bin/env bash
# Copies a whole folder of play-along videos to a phone over adb, e.g. after reinstalling the app. To add a song, use
# tools/playalong/playalong.mjs push instead: it also copies the song's chart.
set -euo pipefail

usage() {
  cat <<'USAGE'
Usage: push_videos.sh [<folder>] [options]

  <folder>           Folder with .mp4 files (default: $FRETWISE_PLAYALONG_HOME/output,
                     or ~/.local/share/fretwise-playalong/output)
  --serial <id>      Which device to use (required if several are connected)
  --package <name>   App to copy to (default: com.celestiallemon.tuner)
  --dry-run          Check everything, but copy nothing
  --force            Replace videos that are already on the phone
USAGE
}

. "$(dirname -- "$(readlink -f -- "${BASH_SOURCE[0]}")")/../tools/playalong/adb_lib.sh"

serial='' dir='' pkg=com.celestiallemon.tuner dry_run=false force=false
while [ $# -gt 0 ]; do
  case "$1" in
    --serial|--package)
      [ $# -ge 2 ] && [ -n "$2" ] || die "$1 needs a value"
      if [ "$1" = --serial ]; then serial=$2; else pkg=$2; fi
      shift 2 ;;
    --dry-run) dry_run=true; shift ;;
    --force) force=true; shift ;;
    -h|--help) usage; exit 0 ;;
    -*) usage >&2; die "unknown option: $1" ;;
    *) [ -z "$dir" ] || { usage >&2; die "only one folder can be given"; }
       dir=$1; shift ;;
  esac
done

dir=${dir:-${FRETWISE_PLAYALONG_HOME:-$HOME/.local/share/fretwise-playalong}/output}
[ -d "$dir" ] || { usage >&2; die "folder not found: $dir"; }
shopt -s nullglob
videos=("$dir"/*.mp4)
[ ${#videos[@]} -gt 0 ] || die "no .mp4 files in $dir"

connect_phone
check_free "${videos[@]##*/}"

if $dry_run; then
  echo "Dry run: would copy to $dest:"
  printf '  %s\n' "${videos[@]##*/}"
  exit 0
fi

trap clean_up_phone EXIT
remote mkdir -p "$dest"
for video in "${videos[@]}"; do
  copy "$video" mp4
  publish "${video##*/}"
done
echo "Copied ${#videos[@]} video(s) to $dest"
