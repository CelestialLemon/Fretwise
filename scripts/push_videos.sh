#!/usr/bin/env bash
set -euo pipefail

# Pushes a whole folder of play-along .mp4 videos onto a connected Android device, into Fretwise's external videos
# folder, replacing any with the same name.
# To add one new song (chart and video, without replacing anything), use tools/playalong/push_song.sh instead.
# Usage: ./scripts/push_videos.sh [path/to/videos_dir]

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEFAULT_DIR="${FRETWISE_PLAYALONG_HOME:-$HOME/.local/share/fretwise-playalong}/output"
# Where videos lived before tools/playalong; still used if it's there and the new folder isn't.
LEGACY_DIR="$SCRIPT_DIR/../../guitar-playalong/output"
if [ ! -d "$DEFAULT_DIR" ] && [ -d "$LEGACY_DIR" ]; then DEFAULT_DIR="$LEGACY_DIR"; fi
SRC_DIR="${1:-$DEFAULT_DIR}"
PKG="com.celestiallemon.tuner"
DEST_DIR="/sdcard/Android/data/$PKG/files/videos"

if [ ! -d "$SRC_DIR" ]; then
  echo "Video directory not found: $SRC_DIR" >&2
  echo "Pass the folder containing your play-along .mp4 files as the first argument." >&2
  exit 1
fi

# Fails with adb's own explanation if there is no device, it's unauthorized, or there are several.
adb get-state >/dev/null

adb shell mkdir -p "$DEST_DIR"

count=0
shopt -s nullglob
for file in "$SRC_DIR"/*.mp4; do
  echo "Pushing $(basename "$file")..."
  adb push "$file" "$DEST_DIR/"
  count=$((count + 1))
done

echo "Done — pushed $count video(s) to $DEST_DIR"
