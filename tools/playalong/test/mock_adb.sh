#!/usr/bin/env bash
# Stands in for adb in the tests. The "phone" is the folder $MOCK_PHONE; no real device is ever involved.
echo "$*" >> "$MOCK_PHONE/calls.log"
if [ "$1" = devices ]; then
  printf 'List of devices attached\n%b\n' "${MOCK_DEVICES-PIXEL\tdevice\n}"
  exit 0
fi
[ "$1" = -s ] || { echo "mock adb: no serial given" >&2; exit 1; }
shift 2
case "$1" in
  push) cp -- "$2" "$MOCK_PHONE$3"; [ -z "${MOCK_TRUNCATE-}" ] || : > "$MOCK_PHONE$3" ;;
  pull) echo "${MOCK_INSTALLED_CERT-aaaa}" > "$3" ;;
  shell)
    case "$2" in
      "'getprop'"*) echo "Pixel 7a" ;;
      "'pm' 'path'"*) [ -n "${MOCK_NO_APP-}" ] || echo "package:/data/app/base.apk" ;;
      *) sh -c "${2//\/sdcard/$MOCK_PHONE/sdcard}" ;;
    esac ;;
  *) echo "mock adb: unexpected command: $*" >&2; exit 1 ;;
esac
