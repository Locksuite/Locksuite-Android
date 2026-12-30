#!/usr/bin/env bash
# Crea el Android emulado, espera a que prenda y corre prueba.py. Uso: encender.sh <carpeta con app.apk y sonda.jar>
set -euo pipefail
DIR="$(cd "$1" && pwd)"
HERE="$(cd "$(dirname "$0")" && pwd)"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
echo no | avdmanager create avd -n prueba -k "$IMAGEN" --force > /dev/null
CFG="$HOME/.android/avd/prueba.avd/config.ini"
[ -f "$CFG" ] || CFG="$(find "$HOME" -path '*prueba.avd/config.ini' 2>/dev/null | head -1)"
{ echo "hw.ramSize=3072"; echo "hw.cpu.ncore=3"; echo "disk.dataPartition.size=4G"; echo "hw.keyboard=yes"; echo "hw.lcd.width=720"; echo "hw.lcd.height=1280"; echo "hw.lcd.density=320"; } >> "$CFG"
emulator -avd prueba -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect \
  -camera-back none -camera-front none > "$DIR/emulador.log" 2>&1 &
adb wait-for-device
timeout 420 adb shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 1; done' || { tail -40 "$DIR/emulador.log"; exit 1; }
python3 -u "$HERE/prueba.py" "$DIR"
