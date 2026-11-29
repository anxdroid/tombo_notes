#!/usr/bin/env bash
# Strumenti per il telefono reale (es. Galaxy Note9 SM-N960F, Android 10) collegato via USB/Wi-Fi.
#   tools/device.sh install            installa la build debug (com.anxdroid.tombonotes.debug)
#   tools/device.sh install-release    installa la build release firmata (com.anxdroid.tombonotes)
#   tools/device.sh test               esegue i test strumentati sul dispositivo (Argon2, Ink, crypto)
#   tools/device.sh log                logcat filtrato sull'app (Ctrl+C per uscire)
#   tools/device.sh shot [file.png]    screenshot
#   tools/device.sh info               modello, Android, ABI, stato S Pen
# Se ci sono più dispositivi: ANDROID_SERIAL=<seriale> tools/device.sh ...
set -euo pipefail
cd "$(dirname "$0")/.."
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
DEBUG_PKG=com.anxdroid.tombonotes.debug
case "${1:-}" in
  install)          "$ADB" install -r -g app/build/outputs/apk/debug/app-debug.apk ;;
  install-release)  "$ADB" install -r app/build/outputs/apk/release/app-release.apk ;;
  test)
    "$ADB" install -r -g app/build/outputs/apk/debug/app-debug.apk >/dev/null
    "$ADB" install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk >/dev/null
    "$ADB" shell am instrument -w -r "${DEBUG_PKG}.test/androidx.test.runner.AndroidJUnitRunner" ;;
  log)
    PID=$("$ADB" shell pidof "$DEBUG_PKG" || true)
    if [[ -n "$PID" ]]; then "$ADB" logcat --pid="$PID"; else "$ADB" logcat | grep -iE "tombo|AndroidRuntime"; fi ;;
  shot) "$ADB" exec-out screencap -p > "${2:-screen.png}" && echo "${2:-screen.png}" ;;
  info)
    "$ADB" shell getprop ro.product.model; "$ADB" shell getprop ro.build.version.release
    "$ADB" shell getprop ro.product.cpu.abi
    "$ADB" shell pm list features | grep -iE "stylus|spen|fingerprint|strongbox" || true ;;
  *) sed -n '2,10p' "$0"; exit 1 ;;
esac
