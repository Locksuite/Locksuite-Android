#!/usr/bin/env bash
# Deja en salida/ la app de prueba. Uso: compilar.sh nueva|vieja  («vieja» = la última BETA publicada, $PUBLICADA).
set -euo pipefail
cd "$(dirname "$0")/../.."
SDK="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
yes | "$SDK" --licenses > /dev/null 2>&1 || true
"$SDK" --install "platforms;android-36" "build-tools;36.0.0" > /dev/null
BT="$ANDROID_HOME/build-tools/36.0.0"
JAR="$ANDROID_HOME/platforms/android-36/android.jar"
mkdir -p salida

if [ "$1" = vieja ]; then
  cp -r tools/emulador "$RUNNER_TEMP/emulador"
  git checkout -q "$PUBLICADA"
  mkdir -p tools/emulador
  cp -r "$RUNNER_TEMP/emulador/." tools/emulador/
fi
tools/emulador/preparar.sh
sh ./gradlew --no-configuration-cache :app:assembleRelease
cp app/build/outputs/apk/release/*.apk "salida/$1.apk"

if [ "$1" = nueva ]; then
  C="$RUNNER_TEMP/clases"; mkdir -p "$C"
  javac -nowarn --release 8 -cp "$JAR" -d "$C" tools/emulador/sonda/Sonda.java
  "$BT/d8" --min-api 24 --output salida/sonda.jar "$C"/*.class
  # Una app cualquiera, vacía, para probar qué pasa cuando alguien instala lo que no debe.
  cat > "$C/extra.xml" <<'X'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.prueba.extra" android:versionCode="1" android:versionName="1">
  <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="34"/>
  <application android:label="Extra" android:hasCode="false"/>
</manifest>
X
  "$BT/aapt2" link -o salida/extra.apk --manifest "$C/extra.xml" -I "$JAR"
  "$BT/apksigner" sign --ks "$RUNNER_TEMP/prueba.p12" --ks-pass pass:prueba123 salida/extra.apk
fi
ls -la salida
