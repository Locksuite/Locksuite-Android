#!/usr/bin/env bash
# Baja $IMAGEN, crea el Android emulado, espera a que prenda y corre prueba.py.
# Uso: encender.sh <carpeta de compilar.sh> nueva|vieja red|pantallas|equipo|todo
set -euo pipefail
DIR="$(cd "$1" && pwd)"
HERE="$(cd "$(dirname "$0")" && pwd)"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"

# Las dos versiones se compilaron en máquinas distintas: para poder actualizar una con la otra tienen
# que llevar la misma firma. Se firman acá, con una llave de mentira que se tira al terminar.
KS="$RUNNER_TEMP/una-sola.p12"
keytool -genkeypair -keystore "$KS" -storetype PKCS12 -storepass prueba123 -alias prueba \
  -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=Prueba en emulador"
SIGNER="$(ls "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -1)"
for apk in "$DIR"/*.apk; do "$SIGNER" sign --ks "$KS" --ks-pass pass:prueba123 "$apk"; done

yes | sdkmanager --licenses > /dev/null 2>&1 || true
sdkmanager --install emulator platform-tools "$IMAGEN" > /dev/null
echo no | avdmanager create avd -n prueba -k "$IMAGEN" --force > /dev/null
CFG="$HOME/.android/avd/prueba.avd/config.ini"
[ -f "$CFG" ] || CFG="$(find "$HOME" -path '*prueba.avd/config.ini' 2>/dev/null | head -1)"
{ echo "hw.ramSize=3072"; echo "hw.cpu.ncore=3"; echo "disk.dataPartition.size=4G"; echo "hw.keyboard=yes"; echo "hw.lcd.width=720"; echo "hw.lcd.height=1280"; echo "hw.lcd.density=320"; } >> "$CFG"
emulator -avd prueba -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect \
  -camera-back none -camera-front none > "$DIR/emulador.log" 2>&1 &
adb wait-for-device
timeout 420 adb shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 1; done' || { tail -40 "$DIR/emulador.log"; exit 1; }

# En español, como los celulares de la flota: varias protecciones leen lo que dice la pantalla.
adb root > /dev/null; sleep 3; adb wait-for-device
adb shell 'setprop persist.sys.locale es-AR; setprop sys.boot_completed 0; stop; sleep 2; start'
timeout 300 adb shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 1; done'
adb unroot > /dev/null; sleep 3; adb wait-for-device

python3 -u "$HERE/prueba.py" "$DIR" "$2" "$3"
