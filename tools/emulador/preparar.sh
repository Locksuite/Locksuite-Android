#!/usr/bin/env bash
# Deja el árbol listo para compilar la app DE PRUEBA, sin ninguna clave ni dirección de producción.
# Solo se corre en una máquina descartable (GitHub Actions): pisa local.properties y google-services.json.
set -euo pipefail
cd "$(dirname "$0")/../.."
[ "${CI:-}" = "true" ] || { echo "Solo en CI."; exit 1; }

# Firma de mentira, nueva en cada máquina: encender.sh vuelve a firmar todo con una sola.
KS="$RUNNER_TEMP/prueba.p12"
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storetype PKCS12 -storepass prueba123 -alias prueba \
  -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=Prueba en emulador"
cat > local.properties <<P
sdk.dir=${ANDROID_HOME}
RELEASE_STORE_FILE=${KS}
RELEASE_STORE_PASSWORD=prueba123
RELEASE_KEY_ALIAS=prueba
RELEASE_KEY_PASSWORD=prueba123
P

# Firebase de mentira: el celular emulado no puede aparecer en el panel ni escribir en la base real.
python3 - <<'P'
import json
json.dump({
    "project_info": {"project_number": "123456789012", "project_id": "prueba-emulador",
                     "firebase_url": "https://prueba-emulador.invalid", "storage_bucket": "prueba-emulador.invalid"},
    "client": [{
        "client_info": {"mobilesdk_app_id": "1:123456789012:android:" + "0" * 22,
                        "android_client_info": {"package_name": "com.ejemplo.locksuite"}},
        "oauth_client": [], "api_key": [{"current_key": "AIza" + "0" * 35}], "services": {}}],
    "configuration_version": "1"}, open("app/google-services.json", "w"))
P

# El control remoto de la prueba, solo en esta copia.
mkdir -p app/src/release
cp -r tools/emulador/gancho/. app/src/release/

# gradle.properties fija el almacén de certificados de Windows, que acá no existe.
sed -i '/trustStoreType/d' gradle.properties

# El emulador es x86: se suma esa arquitectura a las dos de los celulares.
sed -i 's/setOf("arm64-v8a", "armeabi-v7a")/setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")/' app/build.gradle.kts
grep -q '"x86_64"' app/build.gradle.kts
