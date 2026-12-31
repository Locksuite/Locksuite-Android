#!/bin/bash
# Arma una copia del panel con Firebase FALSO (en memoria, sin red) y corre las pruebas
# de comportamiento de tools/panel_render/. Ver README.md.
#
#   bash tools/panel_render/run.sh            # copia en una carpeta temporal
#   bash tools/panel_render/run.sh /tmp/pr    # o en la que digas
set -e
AQUI="$(cd "$(dirname "$0")" && pwd)"
RAIZ="$(cd "$AQUI/../.." && pwd)"
DEST="${1:-$(mktemp -d)}"
mkdir -p "$DEST"
PUB="$RAIZ/admin-backend/public"
cp "$PUB"/*.html "$PUB"/*.js "$PUB"/*.css "$DEST"/
cp -r "$PUB/images" "$DEST"/ 2>/dev/null || true
cp "$AQUI"/fake-firebase.js "$AQUI"/fake-function.js "$AQUI"/test_panel.js "$AQUI"/test_ficha.js "$AQUI"/test_tienda.js "$AQUI"/test_diag.js "$AQUI"/test_diag_borrado.js "$DEST"/
# El firebase-config.js real apunta al proyecto de verdad: acá se reemplaza.
echo "firebase.initializeApp({});" > "$DEST/firebase-config.js"
python3 - "$DEST" <<'PY'
import re, sys, os
d = sys.argv[1]
for f in ("index.html", "celular.html", "dominios.html", "tienda.html"):
    p = os.path.join(d, f)
    s = open(p, encoding="utf-8").read()
    # Sin los SDK de gstatic (no hay red); en su lugar, el Firebase falso.
    s = re.sub(r'<script src="https://www\.gstatic\.com/firebasejs/[^"]+"></script>\s*', "", s)
    extra = '<script src="fake-firebase.js"></script>\n  <script src="firebase-config.js"></script>'
    if f != "dominios.html":
        extra += '\n  <script src="fake-function.js"></script>'
    s = s.replace('<script src="firebase-config.js"></script>', extra, 1)
    open(p, "w", encoding="utf-8").write(s)
PY
cd "$DEST"
# 30/12/2026 (B.173) — las cinco corren SIEMPRE y a la vez. Antes iban en fila con `set -e`: la primera que
# fallaba cortaba el resto, y así «Barra lateral» en rojo (una prueba mal armada) estuvo tapando que la lista
# «Actualizar apps» de la ficha no se dibujaba.
correr() { node "$1.js" > "$1.log" 2>&1; echo $? > "$1.salida"; }
PRUEBAS="test_panel test_ficha test_tienda test_diag test_diag_borrado"
for t in $PRUEBAS; do correr "$t" & done
wait
titulo() {
  case "$1" in
    test_panel) echo "== Barra lateral (index.html + app.js)" ;;
    test_ficha) echo "== Ficha completa (celular.html + comun.js + celular.js)" ;;
    test_tienda) echo "== Tienda Play (tienda.html + tienda_logic.js + tienda.js)" ;;
    test_diag) echo "== Registro de errores (celular.html + diag_logic.js + diag_remoto.js)" ;;
    test_diag_borrado) echo "== Eliminar / archivar borra (o conserva) el registro de errores (index.html + app.js)" ;;
  esac
}
MAL=0
for t in $PRUEBAS; do
  titulo "$t"
  cat "$t.log"
  [ "$(cat "$t.salida")" = 0 ] || { MAL=1; echo ">>> $t: CON FALLAS"; }
done
[ $MAL = 0 ] && echo "== TODO EL PANEL EN VERDE" || { echo "== HAY FALLAS EN EL PANEL"; exit 1; }
