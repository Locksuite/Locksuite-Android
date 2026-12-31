#!/usr/bin/env bash
# Las mismas pruebas con el emulador oficial de Google, sin instalar firebase-tools: baja el emulador
# (34 MB) y lo corre directo, en una carpeta temporal. Hace falta Node 18+, Java 11+ y red.
#   bash directo.sh                              las reglas del repo
#   RULES=/ruta/a/otras.rules.json bash directo.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export RULES="$(realpath "${RULES:-$HERE/../../admin-backend/database.rules.json}")"
T="${TMPDIR:-/tmp}/locksuite-reglas"
mkdir -p "$T"
cp "$HERE/test_rules.mjs" "$T/"
cd "$T"
if [ ! -d node_modules/firebase ]; then
  echo '{"private":true}' > package.json
  npm install --no-audit --no-fund --ignore-scripts @firebase/rules-unit-testing@5.0.2 firebase@12.19.0
fi
[ -s emulador.jar ] || curl -fsSo emulador.jar \
  https://storage.googleapis.com/firebase-preview-drop/emulator/firebase-database-emulator-v4.11.2.jar
java -jar emulador.jar --host 127.0.0.1 --port 9000 > emulador.log 2>&1 &
EMULADOR=$!
trap 'kill $EMULADOR 2> /dev/null || true' EXIT
for _ in $(seq 60); do
  curl -s --noproxy '*' -o /dev/null http://127.0.0.1:9000/ && break
  kill -0 $EMULADOR 2> /dev/null || { cat emulador.log; exit 1; }
  sleep 0.5
done
# Todo es local: con un proxy en el medio no llegaría al emulador.
env -u HTTP_PROXY -u HTTPS_PROXY -u http_proxy -u https_proxy node test_rules.mjs
