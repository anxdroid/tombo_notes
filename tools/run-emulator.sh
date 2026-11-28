#!/usr/bin/env bash
# Avvia l'emulatore di test dal disco USB esterno (macchina da 16 GB): l'immagine API 37 impone almeno 4 GB, chiudere il resto.
# L'AVD vive su /Volumes/Backup/android-avd perché il disco interno non ha i 12 GB richiesti.
set -euo pipefail
export ANDROID_AVD_HOME=${ANDROID_AVD_HOME:-/Volumes/Backup/android-avd}
exec "$HOME/Library/Android/sdk/emulator/emulator" -avd Medium_Phone_API_37.0 \
  -memory 4096 -cores 2 -no-audio -no-boot-anim -no-snapshot-save "$@"
