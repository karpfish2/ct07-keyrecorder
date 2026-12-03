#!/bin/bash
# Установка на CT07: выдаёт WRITE_SECURE_SETTINGS, убирает из «режима мыши», запускает,
# затем выдаёт микрофон и память, чтобы не показывать системный диалог разрешений.
set -e
"$(dirname "$0")/scripts/ct07-install.sh" "$(dirname "$0")/build/app.apk" .RecorderActivity
S=$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator-/ {print $1; exit}')
for p in RECORD_AUDIO READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE; do
    adb -s "$S" shell pm grant io.github.keyrec android.permission.$p
done
