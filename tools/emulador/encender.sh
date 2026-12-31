#!/usr/bin/env bash
# Baja $IMAGEN, crea el Android emulado, espera a que prenda y corre prueba.py.
# Uso: encender.sh <carpeta de compilar.sh> nueva|vieja red|pantallas|equipo|dedos|todo
#      encender.sh solo    (nada más que prenderlo: para saber en pocos minutos si el emulador anda)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export LOG="$RUNNER_TEMP/emulador.log"
# prueba.py vuelve a correr esto mismo si el emulador se cierra solo a mitad de camino.
export PRENDER="emulator -avd prueba -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -camera-back none -camera-front none"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
# En GitHub está definida XDG_CONFIG_HOME, y con eso `avdmanager` guarda el emulador en una carpeta
# y `emulator` lo busca en otra: «Unknown AVD name» y se cierra. Así miran las dos la misma.
export ANDROID_AVD_HOME="$RUNNER_TEMP/avd"
mkdir -p "$ANDROID_AVD_HOME"

if [ "$1" != solo ]; then
  DIR="$(cd "$1" && pwd)"
  # Las dos versiones se compilaron en máquinas distintas: para poder actualizar una con la otra tienen
  # que llevar la misma firma. Se firman acá, con una llave de mentira que se tira al terminar.
  KS="$RUNNER_TEMP/una-sola.p12"
  keytool -genkeypair -keystore "$KS" -storetype PKCS12 -storepass prueba123 -alias prueba \
    -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=Prueba en emulador"
  SIGNER="$(ls "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -1)"
  for apk in "$DIR"/*.apk; do "$SIGNER" sign --ks "$KS" --ks-pass pass:prueba123 "$apk"; done
fi

yes 2> /dev/null | sdkmanager --licenses > /dev/null 2>&1 || true
sdkmanager --install emulator platform-tools "$IMAGEN" > /dev/null
echo no | avdmanager create avd -n prueba -k "$IMAGEN" --force > /dev/null
{ echo "hw.ramSize=3072"; echo "hw.cpu.ncore=3"; echo "disk.dataPartition.size=4G"; echo "hw.keyboard=yes"; echo "hw.lcd.width=720"; echo "hw.lcd.height=1280"; echo "hw.lcd.density=320"; } >> "$ANDROID_AVD_HOME/prueba.avd/config.ini"
$PRENDER > "$LOG" 2>&1 &
EMU=$!

fallo() { echo "El Android emulado no prendió: $1"; tail -60 "$LOG"; exit 1; }
prendido() { [ "$(timeout 10 adb shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = 1 ]; }
esperar_que_prenda() {
  local fin=$((SECONDS + $1))
  until prendido; do
    kill -0 "$EMU" 2> /dev/null || fallo "se cerró"
    [ "$SECONDS" -lt "$fin" ] || fallo "pasaron $1 segundos"
    sleep 2
  done
}
# Recién prendido, ADB corta algunas órdenes («unable to connect for root: closed»).
insistir() {
  local vez
  for vez in 1 2 3 4 5; do
    if timeout 30 "$@" > /dev/null 2>&1; then sleep 3; timeout 60 adb wait-for-device; return; fi
    sleep 4
  done
  fallo "no anduvo «$*»"
}
esperar_que_prenda 480
echo "Prendió a los $SECONDS segundos."

# En español, como los celulares de la flota: varias protecciones leen lo que dice la pantalla.
insistir adb root
insistir adb shell setprop persist.sys.locale es-AR
adb reboot; sleep 8
esperar_que_prenda 300
insistir adb unroot
echo "En español a los $SECONDS segundos: $(adb shell getprop persist.sys.locale)"

if [ "$1" = solo ]; then
  adb shell 'getprop ro.build.fingerprint; ls /sys/class/net; df /data | tail -1; am 2>&1 | grep -c " crash "; which monkey locksettings
    pm list packages -e | sed s/package:// | sort | tr "\n" " "'
  exit 0
fi
python3 -u "$HERE/prueba.py" "$DIR" "$2" "$3"
