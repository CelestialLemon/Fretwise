# Shared by push_song.sh and scripts/push_videos.sh: finds the phone, and copies files to it without replacing any by
# accident. Expects $serial (may be empty), $pkg and $force.

die() { echo "error: $*" >&2; exit 1; }

# Finds exactly one authorized device that has the app. Sets $serial, $dest, $part and $installed.
connect_phone() {
  [[ $pkg =~ ^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$ ]] || die "not a package name: $pkg"
  adb=${ADB:-$(command -v adb || echo "${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb")}
  command -v "$adb" >/dev/null || die "adb not found. Install Android platform-tools, or set ADB to its path."

  local devices state model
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

  model=$(remote getprop ro.product.model)
  installed=$(remote pm path "$pkg" || true)
  [[ $installed == package:* ]] || die "$pkg is not installed on $serial ($model)"
  echo "Device: $serial ($model), $pkg is installed"
  dest=/sdcard/Android/data/$pkg/files/videos
  # Never the same twice, so that a backup an earlier run had to leave behind is never mistaken for this run's.
  part=.push-$(date +%s)-$$-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')
}

# Runs a command on the phone. adb joins its arguments into one shell line, so they're quoted for that shell.
remote() {
  local line='' arg
  for arg in "$@"; do line+=" '${arg//\'/\'\\\'\'}'"; done
  "$adb" -s "$serial" shell "${line# }" </dev/null | tr -d '\r'
}

# Stops if any of these names is already on the phone, unless --force was given. A folder is never replaced.
check_free() {
  local name found
  for name in "$@"; do
    found=$(remote sh -c 'if [ -d "$1" ]; then echo folder; elif [ -e "$1" ]; then echo yes; else echo no; fi' sh "$dest/$name")
    case "$found" in
      no) ;;
      folder) die "$dest/$name is a folder on the phone. Move it away first." ;;
      yes) if $force; then echo "Will replace $name"; else die "$name is already on the phone. Pass --force to replace it."; fi ;;
      *) die "can't check $dest on the phone: $found" ;;
    esac
  done
}

# copy <file> <extension>: copies a file under a temporary name, and checks its size.
copy() {
  local temp=$dest/$part.$2.part got
  "$adb" -s "$serial" push "$1" "$temp" </dev/null
  got=$(remote stat -c %s "$temp")
  [ "$got" = "$(stat -c %s -- "$1")" ] || die "$1 was not copied completely"
}

# Runs on the phone, in one go: if the cable is pulled out halfway, it still finishes. Either both files end up
# under their final names, or everything is as it was. Nothing is replaced without force, not even a file that
# appeared after check_free. The lock keeps other pushes out meanwhile: mv -n checks first and renames later, and
# shared storage has no hard links to do both at once.
publish_script='
trap "" HUP INT TERM PIPE
part=$1/$2 force=$3 video=$1/$4 chart=${5:+$1/$5}
old=$part.mp4.old
lock=$1/.fretwise_push.lock
if ! mkdir "$lock"; then
  echo "could not lock $1. Is another push running? If not, delete the empty folder $lock and try again."
  exit 1
fi
trap "rmdir \"\$lock\"" EXIT
for file in "$video" ${chart:+"$chart"}; do
  # mv would put the file inside the folder.
  if [ -d "$file" ]; then echo "$file is a folder. Nothing was changed."; exit 1; fi
  if [ "$force" != true ] && [ -e "$file" ]; then echo "$file is already there. Nothing was changed."; exit 1; fi
done
put() {
  if [ "$force" = true ]; then mv -f "$1" "$2"; else mv -n "$1" "$2"; fi
  [ ! -e "$1" ] && [ -f "$2" ]
}
undo() {
  if [ -e "$old" ]; then mv -f "$old" "$video"; fi
  echo "could not put $1 in place. Is it already there, or is the phone full?"
  if [ -e "$old" ]; then echo "The old video could not be put back either. It is now called $old"; fi
  exit 1
}
if [ "$force" = true ] && [ -e "$video" ]; then
  mv -f "$video" "$old"
  [ ! -e "$video" ] || undo "$video"
fi
put "$part.mp4.part" "$video" || undo "$video"
if [ -n "$chart" ] && ! put "$part.json.part" "$chart"; then
  rm -f "$video"
  undo "$chart"
fi
rm -f "$old"
echo published
'

# publish <video name> [<chart name>]: gives the copied files their final names.
publish() {
  local result
  result=$(remote sh -c "$publish_script" sh "$dest" "$part" "$force" "$1" "${2-}") || true
  [ "${result##*$'\n'}" = published ] || die "${result:-lost the phone while finishing. Check which files are in $dest.}"
}

# Deletes unfinished copies.
clean_up_phone() {
  remote rm -f "$dest/$part.mp4.part" "$dest/$part.json.part" >/dev/null 2>&1 || true
}
