#!/usr/bin/env python3
"""
Prueba de LockSuite en un Android de verdad, emulado. La corre tools/emulador/encender.sh.

Cada comprobación escribe «ok», «MAL» o «dato». Sale con error si hubo algún «MAL».
"""
import base64
import io
import json
import random
import re
import socketserver
import subprocess
import sys
import threading
import time

DIR = sys.argv[1]
MODO = sys.argv[2] if len(sys.argv) > 2 else "nueva"   # «vieja» = la versión publicada, para comparar
PARTE = sys.argv[3] if len(sys.argv) > 3 else "todo"   # «red», «pantallas» o «equipo»: cada una en su emulador
PKG = "com.ejemplo.locksuite"
ADMIN = PKG + "/.receiver.DeviceAdminReceiver"
ACC = PKG + "/com.ejemplo.locksuite.service.LockSuiteAccessibilityService"
BUENO = "github.io"      # cualquier nombre adelante resuelve
MALO = "blogspot.com"    # ídem; la prueba le pone una regla de bloqueo
T0 = time.time()
resultados = []


# ── herramientas ─────────────────────────────────────────────────────────────

def anotar(estado, nombre, detalle=""):
    resultados.append((estado, nombre, str(detalle)))
    print(f"  {estado:<4} {nombre}: {detalle}", flush=True)


def ok(cond, nombre, detalle=""):
    anotar("ok" if cond else "MAL", nombre, detalle)
    return bool(cond)


def dato(nombre, detalle=""):
    anotar("dato", nombre, detalle)


def adb(*a, timeout=60):
    try:
        p = subprocess.run(["adb", *a], capture_output=True, text=True, errors="replace", timeout=timeout)
        return (p.stdout + p.stderr).strip()
    except subprocess.TimeoutExpired:
        return "ADB_VENCIDO"


def sh(cmd, timeout=60):
    return adb("shell", cmd, timeout=timeout)


def control(cmd, a="", b="", espera=180):
    q = f"am broadcast --include-stopped-packages --receiver-foreground -n {PKG}/.emu.EmuDriver --es cmd {cmd}"
    if a != "":
        q += f" --es a '{a}'"
    if b != "":
        q += f" --es b '{b}'"
    out = sh(q, timeout=40)
    m = re.search(r'data="(.*)"', out, re.S)
    if not m:
        return "SIN_RESPUESTA " + out[-200:]
    if m.group(1) != "EN_CURSO":
        return m.group(1)
    fin = time.time() + espera
    while time.time() < fin:
        s = estado()
        if s and s.get("busy") != cmd:
            return s.get("last", "")
        time.sleep(1.5)
    return "NO_TERMINO"


def estado():
    try:
        return json.loads(control("state"))
    except Exception:
        return {}


def esperar(cond, segundos, cada=1.0):
    """Espera a que `cond(estado)` se cumpla. Devuelve cuánto tardó, o None."""
    t = time.time()
    while time.time() - t < segundos:
        s = estado()
        if s and cond(s):
            return round(time.time() - t, 1)
        time.sleep(cada)
    return None


def sonda(*a, timeout=40):
    out = sh("CLASSPATH=/data/local/tmp/sonda.jar app_process /system/bin Sonda " + " ".join(str(x) for x in a), timeout)
    lineas = [l for l in out.splitlines() if not l.startswith("WARNING") and l.strip()]
    return lineas[-1] if lineas else ""


def nombre(base):
    return f"x{random.randrange(16 ** 8):08x}.{base}"


def ms(r):
    m = re.search(r"(\d+)ms", r)
    return int(m.group(1)) if m else -1


def bloqueada(r):
    """¿La respuesta de la sonda es la de un sitio bloqueado?"""
    if r.startswith("NO"):
        return True
    ips = re.findall(r"[0-9a-f.:]+(?=,)", r)
    return bool(ips) and all(i in ("0.0.0.0", "::", "127.0.0.1", "::1") for i in ips)


def segundo_plano(cmd, archivo):
    """Corre algo adentro del celular, con la salida en un archivo de ahí."""
    p = subprocess.Popen(["adb", "shell", f"{cmd} > {archivo} 2>&1"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return p


def linea_de_tiempo(segundos, cada=250):
    arch = f"/data/local/tmp/linea{random.randrange(10 ** 6)}.txt"
    p = segundo_plano(
        f"CLASSPATH=/data/local/tmp/sonda.jar app_process /system/bin Sonda loop {segundos} {cada} {BUENO} {MALO}", arch)
    return p, arch


def leer_linea(arch):
    pts = []
    for l in sh(f"cat {arch}").splitlines():
        m = re.match(r"(\d+) ([PB]) (OK|NO)(.*) (\d+)ms$", l.strip())
        if m:
            pts.append((int(m.group(1)), m.group(2), m.group(3) == "OK" and not bloqueada("OK" + m.group(4)), int(m.group(5))))
    return pts


def resumen_linea(pts):
    """(consultas buenas, fallidas, mayor hueco en ms sin una respuesta buena, bloqueados que pasaron)."""
    perm = sorted(p for p in pts if p[1] == "P")
    buenos = sorted(t + d for t, _, r, d in perm if r)
    marcas = ([perm[0][0]] if perm else []) + buenos + ([perm[-1][0]] if perm else [])
    hueco = max([b - a for a, b in zip(marcas, marcas[1:])] or [-1])
    fugas = [p for p in pts if p[1] == "B" and p[2]]
    return len(buenos), len(perm) - len(buenos), hueco, fugas


TIPOS_DE_CAIDA = ("data_app_crash", "data_app_anr", "data_app_native_crash", "system_app_crash", "system_app_anr")


def caidas_guardadas(tipo, proceso=PKG):
    """Las caídas que Android anotó (sobreviven al reinicio). Las que provoca la prueba misma no cuentan."""
    d = sh(f"dumpsys dropbox --print {tipo}", timeout=90)
    return [e for e in d.split("=" * 40)
            if f"Process: {proceso or ''}" in e and "shell-induced crash" not in e]


def pid_vivo():
    """El proceso de LockSuite, sin despertarlo (preguntarle el estado lo arranca)."""
    return sh(f"pidof {PKG}").split(" ")[0]


def caidas():
    c = sh("logcat -b crash -d -v brief")
    return [l for l in c.splitlines() if "FATAL EXCEPTION" in l or f"Process: {PKG}" in l]


FOTOS = []


def foto(titulo):
    """Guarda lo que se ve en la pantalla; al final salen todas juntas en el registro."""
    p = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=40)
    FOTOS.append((titulo, p.stdout))


def mostrar_fotos(por_hoja=8, ancho=270):
    """Hojas de miniaturas en base64, una línea «FOTO hoja parte texto»: el registro es lo único que siempre se puede bajar."""
    try:
        from PIL import Image, ImageDraw
    except ImportError:
        return dato("fotos", "falta Pillow")
    for h in range(0, len(FOTOS), por_hoja):
        grupo = FOTOS[h:h + por_hoja]
        minis = []
        for titulo, png in grupo:
            try:
                im = Image.open(io.BytesIO(png)).convert("RGB")
                minis.append((titulo, im.resize((ancho, round(im.height * ancho / im.width)), Image.LANCZOS)))
            except Exception as e:
                dato(f"foto de {titulo}", f"no salió: {e!r}")
        if not minis:
            continue
        alto = max(m.height for _, m in minis) + 16
        hoja = Image.new("RGB", (len(minis) * (ancho + 6), alto), "white")
        d = ImageDraw.Draw(hoja)
        for i, (titulo, m) in enumerate(minis):
            d.text((i * (ancho + 6) + 3, 2), titulo.encode("ascii", "replace").decode(), fill="black")
            hoja.paste(m, (i * (ancho + 6), 16))
        out = io.BytesIO()
        hoja.save(out, "JPEG", quality=62)
        b = base64.b64encode(out.getvalue()).decode()
        for i in range(0, len(b), 3000):
            print(f"FOTO {h // por_hoja} {i // 3000} {b[i:i + 3000]}")


def correr(titulo, f):
    print(f"\n== {titulo}   (minuto {(time.time() - T0) / 60:.1f})", flush=True)
    try:
        f()
    except Exception as e:  # una prueba rota no tapa a las demás
        ok(False, titulo, f"la prueba misma falló: {e!r}")


# ── pruebas ──────────────────────────────────────────────────────────────────

BASE = {}
PIN = "482915"
API = 0   # se lee en sin_locksuite()


def hay_wifi():
    return "wlan0" in sh("ls /sys/class/net")   # el emulador de Android 7 no tiene


def cambios_de_red(vueltas=3):
    """Wi-Fi ↔ datos (o datos sí ↔ datos no), con consultas todo el tiempo. Devuelve el resumen."""
    red = "wifi" if hay_wifi() else "data"
    p, arch = linea_de_tiempo(vueltas * 22 + 8)
    time.sleep(5)
    for _ in range(vueltas):
        sh(f"svc {red} disable")
        time.sleep(10)
        sh(f"svc {red} enable")
        time.sleep(12)
    p.wait(timeout=60)
    return resumen_linea(leer_linea(arch))


def sin_locksuite():
    global API
    API = int(sh("getprop ro.build.version.sdk"))
    adb("push", f"{DIR}/sonda.jar", "/data/local/tmp/sonda.jar")
    dato("Android", sh("getprop ro.build.version.release") + " · " + sh("getprop ro.build.fingerprint"))
    sh("svc data enable; settings put global stay_on_while_plugged_in 7; input keyevent 82; wm dismiss-keyguard")
    r = ""
    for _ in range(25):
        r = sonda("dns", nombre(BUENO))
        if r.startswith("OK"):
            break
        time.sleep(2)
    if not ok(r.startswith("OK"), "red del emulador, sin LockSuite", r):
        print(sh("dumpsys connectivity | head -60"))
    dato("abrir una página sin LockSuite", sonda("http", "https://www.google.com/generate_204"))
    BASE["ping"] = "1 received" in sh("ping -c 1 -W 3 8.8.8.8")
    dato("¿contesta el ping a 8.8.8.8 sin LockSuite?", BASE["ping"])
    if PARTE in ("red", "todo"):
        BASE["cambio"] = cambios_de_red(2)
        dato("cambios de red sin LockSuite (buenas, fallidas, mayor hueco ms)", BASE["cambio"][:3])


def alta():
    # Se empieza con la versión publicada, como cualquier celular de hoy.
    out = adb("install", "-r", f"{DIR}/vieja.apk", timeout=240)
    if not ok("Success" in out, "instalar la versión publicada", out[-200:]):
        raise SystemExit("no se pudo instalar")
    out = sh(f"dpm set-device-owner {ADMIN}")
    ok("Success" in out, "dueño del equipo", out[-300:])
    t = esperar(lambda s: s.get("tunnel"), 90)
    ok(t is not None, "la VPN levantó sola después del alta (segundos)", t)
    s = estado()
    dato("estado", s)
    ok(s.get("owner"), "figura como dueño")
    ok(s.get("watchdog"), "vigilancia corriendo")
    v = control("rule", MALO, "FORCE_BLOCK")
    ok(v == "kotlin.Unit" or v.startswith("Saved"), "regla de bloqueo guardada", v)
    dato("PIN", control("pin", PIN))
    sh(f"settings put secure enabled_accessibility_services {ACC}; settings put secure accessibility_enabled 1")
    t = esperar(lambda s: s.get("acc") and s.get("accRunning"), 40)
    ok(t is not None, "la accesibilidad se enlaza (segundos)", t)
    filtro(" con la versión publicada")
    if MODO == "nueva":
        actualizacion()
        s = estado()
        ok(s.get("pin") and s.get("rules") == 1, "el PIN y la regla siguen después de actualizar", (s.get("pin"), s.get("rules")))
        ok(control("trypin", PIN).startswith("Success"), "el PIN de siempre sigue entrando")


def filtro(etiqueta=""):
    r = sonda("dns", nombre(BUENO))
    ok(r.startswith("OK") and not bloqueada(r), f"sitio permitido resuelve{etiqueta}", r)
    r = sonda("dns", nombre(MALO))
    ok(bloqueada(r), f"sitio bloqueado no resuelve{etiqueta}", r)
    r = sonda("http", "https://www.google.com/generate_204")
    ok(r.startswith("HTTP 204"), f"abrir una página{etiqueta}", r)


def filtro_a_fondo():
    filtro()
    for servidor in ("10.0.0.1", "8.8.8.8", "1.1.1.1"):
        for via in ("udp", "tcp"):
            r = sonda(via, servidor, nombre(BUENO))
            ok("RESP id=bien rcode=0" in r and "a=-" not in r, f"{via} a {servidor}, permitido", r)
            r = sonda(via, servidor, nombre(MALO))
            pasa = "RESP" in r and "rcode=0" in r and "a=-" not in r and "a=0.0.0.0" not in r
            ok("RESP id=bien" in r and not pasa, f"{via} a {servidor}, bloqueado", r)
    r = sonda("tcp", "8.8.8.8", "google.com", 16)
    ok("RESP id=bien rcode=0" in r, "respuesta grande (TXT) por TCP", r)
    r = sonda("udp", "8.8.8.8", "google.com", 16)
    ok("RESP id=bien rcode=0" in r, "respuesta grande (TXT) por UDP", r)
    for puerto in (853, 443):
        r = sonda("connect", "8.8.8.8", puerto, 8000)
        ok(r.startswith("CERRADO") and ms(r) < 2500, f"DNS cifrado (8.8.8.8:{puerto}) rechazado al instante", r)
    r = sh("ping -c 2 -W 3 8.8.8.8")
    ok(" 2 received" in r, "el ping a 8.8.8.8 contesta", r.splitlines()[-2:] if r else r)
    # Muchas consultas juntas, como al abrir varias apps.
    p, arch = linea_de_tiempo(12, 40)
    p.wait(timeout=60)
    b, f, h, fugas = resumen_linea(leer_linea(arch))
    ok(f <= max(3, b * 0.02), "ráfaga de 50 consultas por segundo (buenas, fallidas, hueco ms)", (b, f, h))
    ok(not fugas, "ningún bloqueado pasó en la ráfaga", fugas[:3])
    c = sh("dumpsys connectivity")
    vpn = [l for l in c.splitlines() if "NetworkAgentInfo" in l and "VPN" in l]
    if vpn:
        dato("la VPN según Android", vpn[0].strip()[:700])
        if "TRANSPORT_WIFI" in vpn[0] or "WIFI" in vpn[0].split("Capabilities")[-1][:80]:
            ok("NOT_METERED" in vpn[0], "en Wi-Fi no figura como conexión con límite de datos")


def dns_privado():
    """Alguien logra prender el DNS privado de Android, que va cifrado y directo a otro servidor."""
    if API < 28:
        dato("DNS privado", "este Android no lo tiene")
        return
    sh("settings put global private_dns_specifier dns.google; settings put global private_dns_mode hostname")
    t = time.time()
    paso = []
    while time.time() - t < 100:
        r = sonda("dns", nombre(MALO))
        if not bloqueada(r):
            paso.append(r)
        if sh("settings get global private_dns_mode") in ("off", "opportunistic"):
            break
        time.sleep(3)
    ok(not paso, "con DNS privado puesto a mano, el bloqueado sigue bloqueado", paso[:3])
    ok(time.time() - t < 100, "LockSuite lo vuelve a apagar (segundos)", round(time.time() - t, 1))
    time.sleep(3)
    filtro(" después del DNS privado")


def cambio_de_red():
    antes = estado()
    b, f, h, fugas = cambios_de_red(3)
    s = estado()
    dato("con LockSuite (buenas, fallidas, mayor hueco ms)", (b, f, h))
    base = BASE.get("cambio", (0, 0, 0, []))[2]
    ok(h <= base + 3500, f"el hueco sin internet es el de la red misma (sin LockSuite: {base} ms)", f"{h} ms")
    ok(not fugas, "ningún bloqueado pasó durante los cambios", fugas[:3])
    ok(s.get("pid") == antes.get("pid"), "el proceso no murió", (antes.get("pid"), s.get("pid")))
    ok(s.get("readyAt") == antes.get("readyAt") and s.get("heals") == antes.get("heals"),
       "la VPN no se rehízo", {k: (antes.get(k), s.get(k)) for k in ("readyAt", "heals")})
    if not hay_wifi():
        filtro(" después de los cambios")
        return
    # Volver al Wi-Fi no tiene que cortar una conexión que ya estaba abierta por datos.
    sh("svc wifi disable")
    time.sleep(8)
    arch = "/data/local/tmp/abierta.txt"
    p = segundo_plano("CLASSPATH=/data/local/tmp/sonda.jar app_process /system/bin Sonda hold www.google.com 443 18", arch)
    time.sleep(6)
    sh("svc wifi enable")
    p.wait(timeout=60)
    r = sh(f"cat {arch}").splitlines()
    ok(any(l.startswith("SIGUE") for l in r), "la conexión abierta sobrevive a volver al Wi-Fi", r)
    time.sleep(45)  # la comprobación de los 45 s tampoco la tiene que rehacer
    s = estado()
    ok(s.get("readyAt") == antes.get("readyAt"), "a los 45 s sigue siendo la misma VPN", s.get("health"))
    filtro(" después de los cambios")


def sin_ninguna_red():
    """Como modo avión o un sótano: se va todo y después vuelve."""
    antes = estado()
    sh("svc wifi disable; svc data disable")
    time.sleep(6)
    r = sonda("dns", nombre(BUENO))
    ok(not r.startswith("OK") and ms(r) < 12000, "sin red, la consulta falla sin quedarse colgada", r)
    time.sleep(12)
    sh("svc data enable; svc wifi enable")
    t = time.time()
    while time.time() - t < 60 and not sonda("dns", nombre(BUENO)).startswith("OK"):
        time.sleep(0.5)
    ok(time.time() - t < 40, "cuando vuelve la red, internet vuelve (segundos)", round(time.time() - t, 1))
    s = estado()
    ok(s.get("readyAt") == antes.get("readyAt"), "sin rehacer la VPN", s.get("health"))
    filtro(" después de quedarse sin red")


def modos_de_ahorro():
    """Ahorro de batería, de datos y reposo profundo: ahí Android le corta la red a lo que no está a la vista."""
    antes = estado()
    sh("dumpsys battery unplug; settings put global low_power 1; input keyevent HOME; input keyevent 223")
    time.sleep(12)
    dato("ahorro de batería", sh("settings get global low_power"))
    filtro(" con ahorro de batería y la pantalla apagada")
    sh("settings put global low_power 0; cmd netpolicy set restrict-background true; svc wifi disable")
    time.sleep(12)
    dato("ahorro de datos", sh("cmd netpolicy get restrict-background"))
    filtro(" con ahorro de datos, por datos móviles")
    sh("cmd netpolicy set restrict-background false; svc wifi enable")
    dato("reposo profundo", sh("dumpsys deviceidle enable; dumpsys deviceidle force-idle; dumpsys deviceidle get deep"))
    time.sleep(20)
    filtro(" en reposo profundo")
    sh("dumpsys deviceidle unforce; dumpsys battery reset; input keyevent 224; input keyevent 82; wm dismiss-keyguard")
    time.sleep(3)
    filtro(" al despertar")
    s = estado()
    ok(all(s.get(k) == antes.get(k) for k in ("pid", "readyAt", "heals")), "el proceso y la VPN siguen siendo los mismos",
       {k: (antes.get(k), s.get(k)) for k in ("pid", "readyAt", "heals")})


def corte_total():
    dato("orden de cortar", control("internet", "off"))
    time.sleep(2)
    r = sonda("dns", nombre(BUENO))
    ok(bloqueada(r), "con el corte, los sitios no resuelven", r)
    r = sonda("http", "https://www.google.com/generate_204")
    ok(not r.startswith("HTTP"), "con el corte, no se abre una página", r)
    r = sonda("dns", "mtalk.google.com")
    ok(r.startswith("OK") and not bloqueada(r), "la vía de rescate sigue abierta", r)
    dato("orden de devolver", control("internet", "on"))
    t = time.time()
    r = ""
    while time.time() - t < 30:
        r = sonda("http", "https://www.google.com/generate_204")
        if r.startswith("HTTP 204"):
            break
        time.sleep(1)
    ok(r.startswith("HTTP 204"), "internet vuelve (segundos)", round(time.time() - t, 1))
    filtro(" después del corte")


def actividad():
    """La pantalla que está al frente, como «paquete/.Clase»."""
    m = re.search(r"ResumedActivity[:=] ?ActivityRecord\{\S+ \S+ (\S+)", sh("dumpsys activity activities"))
    return m.group(1) if m else ""


def cuanto_dura(pantalla, segundos=9):
    """Segundos hasta que [pantalla] deja de estar al frente. None si se quedó."""
    t = time.time()
    visto = False
    while time.time() - t < segundos:
        if pantalla in actividad():
            visto = True
        elif visto or time.time() - t > 3:
            return round(time.time() - t, 1)
        time.sleep(0.1)
    return None


def accesibilidad():
    for m in ("setAccBounceSettings", "setSettingsEvasionEnabled"):
        dato(m, control("set", m, "true"))
    time.sleep(2)
    # El menú de Accesibilidad se puede usar (lupa, tamaño de letra…); la ficha de LockSuite, no.
    rebotes = []
    for vuelta in range(3):
        sh("input keyevent HOME")
        sh("am start -a android.settings.ACCESSIBILITY_SETTINGS")
        time.sleep(4)
        if vuelta == 0:
            ok("settings/" in actividad(), "el menú de Accesibilidad se puede usar", actividad())
        t = textos()
        fila = next((t[k] for k in t if k.strip() == "LockSuite"), None)
        if not fila:
            dato("LockSuite no figura en el menú", list(t)[:15])
            break
        sh(f"input tap {fila[0]} {fila[1]}")
        rebotes.append(cuanto_dura("SubSettings"))
    ok(rebotes and None not in rebotes, "rebota de la ficha de LockSuite en Accesibilidad (segundos)", rebotes)
    rebotes = []
    for _ in range(4):
        sh("input keyevent HOME")
        time.sleep(1.5)
        sh(f"am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:{PKG}")
        rebotes.append(cuanto_dura("com.android.settings/"))
    ok(None not in rebotes, "rebota de «Información de la app» de LockSuite (segundos)", rebotes)
    # Apagarla tiene que notarse, y prenderla de nuevo también.
    sh("input keyevent HOME")
    sh("settings put secure accessibility_enabled 0; settings put secure enabled_accessibility_services ''")
    t = esperar(lambda s: s.get("accVerdict") == "VIOLATED", 40, 0.5)
    ok(t is not None, "se da cuenta de que la apagaron (segundos)", t)
    sh(f"settings put secure enabled_accessibility_services {ACC}; settings put secure accessibility_enabled 1")
    t = esperar(lambda s: s.get("accVerdict") == "OK" and s.get("acc"), 60, 0.5)
    ok(t is not None, "se da cuenta de que volvió (segundos)", t)


PANTALLAS = [
    "ui.auth.LoginActivity", "ui.auth.SetupPinActivity", "ui.dashboard.DashboardActivity",
    "ui.launcher.KosherLauncherActivity", "ui.launcher.KosherSettingsActivity",
    "ui.playstore.PlayStoreActivity", "ui.aurora.AuroraStoreActivity",
    "ui.emergency.EmergencyActivity", "ui.emergency.BlockAccessibilityActivity", "ui.update.AppUpdateActivity",
    "ui.verification.GoogleVerificationActivity", "ui.stub.VideoViewStubActivity",
    "ui.shopping.MercadoLibreShopActivity", "ui.shopping.SheinShopActivity", "ui.shopping.AliExpressShopActivity",
    "ui.shopping.AmazonShopActivity", "ui.shopping.AirbnbShopActivity", "ui.shopping.BookingShopActivity",
]
PESTANAS = ["Inicio", "Aplicaciones", "Bloqueo de apps", "Políticas", "DNS", "Servicios", "Perfiles"]


def pantallas():
    pid = estado().get("pid")
    for m in ("", "MercadoLibre", "Shein", "AliExpress", "Amazon", "Airbnb", "Booking"):
        control("set", f"setSafeShopping{m}Enabled", "true")
    for p in PANTALLAS:
        antes = len(caidas())
        r = control("open", f"{PKG}.{p}")
        time.sleep(4)
        foto(p.split(".")[-1])
        for _ in range(3):
            sh("input swipe 360 1000 360 300 200")
        time.sleep(1.5)
        ahora = len(caidas())
        ok(r == "OK" and ahora == antes, f"abrir {p.split('.')[-1]}", r if ahora == antes else caidas()[-2:])
        sh("input keyevent HOME")
        time.sleep(1)
    ok(estado().get("pid") == pid, "el proceso sigue siendo el mismo", (pid, estado().get("pid")))


def textos():
    """Lo que se lee en la pantalla, con el centro de cada texto."""
    r = {}
    for l in control("texts").splitlines():
        c = l.split("\t")
        if len(c) == 3:
            r.setdefault(c[0], (int(c[1]), int(c[2])))
    return r


def panel():
    """El panel de administración, pestaña por pestaña y de punta a punta."""
    pid = estado().get("pid")
    control("open", f"{PKG}.ui.dashboard.DashboardActivity")
    time.sleep(5)
    fila = None
    for p in PESTANAS:
        antes = len(caidas())
        t = textos()
        if fila is None and "Inicio" in t:
            fila = t["Inicio"][1]
        for _ in range(3):
            if p in t and abs(t[p][1] - (fila or 0)) < 40 or fila is None:
                break
            sh(f"input swipe 600 {fila} 200 {fila} 300")   # las pestañas de la derecha no entran en la pantalla
            time.sleep(1)
            t = textos()
        if not ok(p in t, f"pestaña {p}", "" if p in t else list(t)[:12]):
            continue
        sh(f"input tap {t[p][0]} {t[p][1]}")
        time.sleep(3)
        foto(p)
        for i in range(10):
            sh("input swipe 360 1050 360 350 120")
            if i == 3:
                time.sleep(1.5)
                foto(p + " (mas abajo)")
        time.sleep(1)
        ahora = len(caidas())
        ok(ahora == antes and estado().get("pid") == pid, f"recorrer {p}", caidas()[-2:] if ahora != antes else "")
        for _ in range(12):
            sh("input swipe 360 450 360 1150 80")
    sh("input keyevent HOME")


def puertas_cerradas():
    """Alguien sin el PIN (acá, la consola de Android) intenta abrir el panel, darle órdenes y sacar la app."""
    antes = estado()
    control("logout")
    for titulo, orden, negado in (
        ("abrir el panel desde afuera", f"am start -n {PKG}/.ui.dashboard.DashboardActivity", "not exported"),
        ("apagar la VPN desde afuera", f"am startservice -n {PKG}/.service.KosherVpnService -a STOP_VPN", "not exported"),
        ("apagar la vigilancia desde afuera", f"am stopservice -n {PKG}/.service.WatchdogForegroundService", "not exported"),
        ("leer sus datos", f"ls /data/data/{PKG}/shared_prefs", "denied"),
        ("leer sus datos como depuración", f"run-as {PKG} ls", "not debuggable"),
        ("borrar sus datos", f"pm clear {PKG}", "Failed"),
        ("desinstalarla", f"pm uninstall {PKG}", "Failure"),
        ("quitarle el control del equipo", f"dpm remove-active-admin {ADMIN}", "SecurityException"),
    ):
        r = sh(orden)
        ok(negado.lower() in r.lower(), f"no deja {titulo}", " ".join(r.split())[-200:])
    sh(f"am start -n {PKG}/.ui.auth.LoginActivity")
    time.sleep(3)
    ok("LoginActivity" in actividad() or "Launcher" in actividad(), "sin sesión, lo que abre es el pedido de PIN", actividad())
    sh("input keyevent HOME")
    s = estado()
    ok(s.get("tunnel") and s.get("pid") == antes.get("pid") and s.get("pin"), "después de los intentos sigue todo igual",
       {k: s.get(k) for k in ("tunnel", "watchdog", "pin", "rules")})


def cpu(pid):
    s = sh(f"cat /proc/{pid}/stat")
    try:
        c = s.rsplit(")", 1)[1].split()
        return int(c[11]) + int(c[12])
    except Exception:
        return None


def reposo(segundos=60):
    sh("input keyevent HOME")
    time.sleep(5)
    pid = estado().get("pid")
    a = cpu(pid)
    time.sleep(segundos)
    b = cpu(pid)
    if a is None or b is None:
        dato("uso de procesador en reposo", "no se pudo leer")
        return
    uso = (b - a) / 100 / segundos * 100  # 100 tics por segundo
    ok(uso < 6, "uso de procesador en reposo, pantalla prendida (% de un núcleo)", round(uso, 2))
    m = sh(f"dumpsys meminfo {PKG}")
    tot = re.search(r"TOTAL(?: PSS)?:?\s+(\d+)", m)
    dato("memoria (MB)", round(int(tot.group(1)) / 1024) if tot else m[-200:])


def candados():
    """Las restricciones que Android dice tener puestas («no_install_apps»…)."""
    return sorted(set(re.findall(r"\bno_[a-z_]+", sh("dumpsys device_policy; dumpsys user", timeout=90))))


def faltan_candados():
    puestos = candados()
    return [x for x in ["no_factory_reset", "no_safe_boot", "no_config_vpn"] + ["no_config_private_dns"] * (API >= 29) if x not in puestos]


def gracia_que_vence_apagado():
    """El período de gracia vence mientras el celular se reinicia: al volver se tiene que cerrar solo (B.173)."""
    dato("mantener ADB", control("keepadb"))
    r = control("grace", "60", espera=240)
    ok(r == "true" and estado().get("grace"), "empieza el período de gracia", r)
    dato("candados durante la gracia", candados())
    p, arch = reiniciar(60)
    sh("input keyevent 82; wm dismiss-keyguard")
    t = esperar(lambda s: "grace" in s and not s["grace"], 300, 2)
    ok(t is not None, "al volver a prender se cierra solo (segundos)", t)
    dato("perfil que quedó", control("pref", "master_profile_id"))
    ok(not faltan_candados(), "los candados quedaron puestos", faltan_candados())
    t = esperar(lambda s: s.get("tunnel"), 60)
    ok(t is not None, "y la VPN arriba (segundos)", t)
    r = sonda("dns", nombre(MALO))
    ok(bloqueada(r), "sitio bloqueado, después de la gracia", r)


def perfil_estricto():
    t = time.time()
    r = control("profile", "kosher_estricto", espera=240)
    ok(r == "true", f"aplicar el perfil estricto ({time.time() - t:.0f} s)", r)
    time.sleep(8)
    s = estado()
    ok(s.get("tunnel"), "la VPN sigue arriba con el perfil estricto", {k: s.get(k) for k in ("tunnel", "health", "pid")})
    r = sonda("dns", nombre(MALO))
    ok(bloqueada(r), "sitio bloqueado, con el perfil estricto", r)
    dato("sitio común, con el perfil estricto", sonda("dns", nombre(BUENO)))
    dato("WhatsApp resuelve con el perfil estricto", sonda("dns", "g.whatsapp.net"))
    dato("candados puestos", candados())
    ok(not faltan_candados(), "los que cierran el celular están puestos", faltan_candados())
    dato("crear otro usuario", sh("pm create-user otro"))


def instalar_con_todo_cerrado():
    """Con el perfil estricto nadie instala nada, salvo LockSuite: así llegan sus actualizaciones y las apps de la Tienda."""
    adb("push", f"{DIR}/extra.apk", "/data/local/tmp/extra.apk")
    sh(f"pm uninstall {EXTRA}")
    r = sh("pm install /data/local/tmp/extra.apk")
    ok("Success" not in r and not instalada(EXTRA), "instalar desde afuera no se puede", r[-160:])
    r = control("install", "/data/local/tmp/extra.apk")
    time.sleep(15)
    ok(r == "OK" and instalada(EXTRA), "la Tienda instala una app y queda", r)
    antes = estado()
    p, arch = linea_de_tiempo(40, 400)
    time.sleep(2)
    dato("LockSuite se instala encima a sí misma", control("install", espera=20))
    t = esperar(lambda s: s.get("tunnel") and s.get("pid") != antes.get("pid"), 90)
    ok(t is not None, "vuelve sola, con la VPN (segundos)", t)
    p.wait(timeout=90)
    b, f, h, fugas = resumen_linea(leer_linea(arch))
    dato("consultas mientras se actualizaba (buenas, fallidas, hueco ms)", (b, f, h))
    dato("bloqueados que pasaron mientras se reemplazaba", len(fugas))
    t = esperar(lambda s: s.get("acc"), 60)
    ok(t is not None, "la accesibilidad vuelve sola (segundos)", t)
    t = time.time()
    while time.time() - t < 200 and "no_install_apps" not in candados():
        time.sleep(5)
    r = sh("pm install /data/local/tmp/extra.apk")
    ok("Success" not in r, f"el candado de instalar volvió a cerrarse ({time.time() - t:.0f} s)", r[-160:])


def reiniciar(segundos):
    """Reinicia y deja consultas corriendo desde el primer momento en que Android deja correr algo."""
    adb("reboot")
    time.sleep(8)
    adb("wait-for-device", timeout=240)
    arch = f"/data/local/tmp/arranque{random.randrange(10 ** 6)}.txt"
    p = None
    t = time.time()
    while time.time() - t < 120:
        if "OK" in sh("ls /system/bin/app_process > /dev/null 2>&1 && echo OK"):
            p = segundo_plano(
                f"CLASSPATH=/data/local/tmp/sonda.jar app_process /system/bin Sonda loop {segundos} 500 {BUENO} {MALO}", arch)
            time.sleep(2)
            if p.poll() is None:
                break
        time.sleep(1)
    t = time.time()
    while sh("getprop sys.boot_completed") != "1" and time.time() - t < 240:
        time.sleep(1)
    return p, arch


def balance_del_arranque(p, arch, listo):
    """Cuenta qué se pudo consultar antes y después de que la VPN quedara lista."""
    if not p:
        return
    p.wait(timeout=240)
    b, f, h, fugas = resumen_linea(leer_linea(arch))
    dato("consultas durante el arranque (buenas, fallidas, hueco ms)", (b, f, h))
    dato("la VPN quedó lista (ms desde el encendido)", listo)
    dato("bloqueados que resolvieron ANTES de que la VPN esté lista", len([x for x in fugas if x[0] < listo]))
    despues = [x for x in fugas if x[0] >= listo]
    ok(not despues, "ningún bloqueado pasó con la VPN lista", despues[:3])


def reinicio():
    antes = estado()
    p, arch = reiniciar(100)
    sh("input keyevent 82; wm dismiss-keyguard")
    t = esperar(lambda s: s.get("tunnel"), 120)
    s = estado()
    ok(t is not None, "después de reiniciar la VPN levanta sola (segundos desde que prendió)", t)
    ok(s.get("pid") != antes.get("pid"), "es un arranque nuevo")
    balance_del_arranque(p, arch, s.get("readyAt", 0))
    filtro(" después de reiniciar")
    dato("proxy general después de arrancar", sh("settings get global http_proxy"))
    t = esperar(lambda s: s.get("acc"), 60)
    ok(t is not None, "la accesibilidad vuelve sola (segundos)", t)


def reinicio_con_clave():
    """Con clave de pantalla los datos siguen cifrados hasta que la escriben: LockSuite arranca sin poder leer los suyos."""
    r = sh("locksettings set-pin 1234")
    if "set to" not in r:
        dato("clave de pantalla", "este Android no deja ponerla por ADB: " + r[:120])
        return
    p, arch = reiniciar(130)
    time.sleep(15)
    dato("antes de la clave: ¿hay túnel?", "tun0" in sh("ls /sys/class/net"))
    dato("antes de la clave: sitio bloqueado", sonda("dns", nombre(MALO)))
    dato("antes de la clave: sitio permitido", sonda("dns", nombre(BUENO)))
    dato("antes de la clave: ¿contesta LockSuite?", bool(estado()))
    sh("input keyevent 224; input keyevent 82")
    time.sleep(2)
    sh("input text 1234; input keyevent 66")
    t = esperar(lambda s: s.get("tunnel") and s.get("rules") == 1, 90)
    s = estado()
    if not ok(t is not None, "al escribir la clave, la VPN queda lista con sus reglas (segundos)", t):
        foto("con clave de pantalla")
    ok(s.get("watchdog"), "al escribir la clave, la vigilancia corre")
    balance_del_arranque(p, arch, s.get("readyAt", 0))
    filtro(" con clave de pantalla")
    t = esperar(lambda s: s.get("acc"), 60)
    ok(t is not None, "con clave de pantalla, la accesibilidad vuelve sola (segundos)", t)
    dato("sacar la clave", sh("locksettings clear --old 1234"))


def apps_del_celular():
    """Abre todas las apps que trae el celular, con LockSuite puesto. ¿Alguna se cierra?"""
    pid = estado().get("pid")
    pkgs = []
    for l in sh("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "
                "|| pm list packages").splitlines():
        m = re.match(r"\s*(?:package:)?([a-z][\w.]+)(?:/|$)", l)
        if m and m.group(1) not in pkgs and m.group(1) != PKG:
            pkgs.append(m.group(1))
    antes = {t: len(caidas_guardadas(t, None)) for t in TIPOS_DE_CAIDA}
    for p in pkgs[:30]:
        sh(f"monkey -p {p} -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1")
        time.sleep(4)
    sh("input keyevent HOME")
    nuevas = [e for t in TIPOS_DE_CAIDA for e in caidas_guardadas(t, None)[antes[t]:]]
    dato(f"se abrieron {len(pkgs[:30])} apps; se cerraron con error",
         [re.search(r"Process: (\S+)", e).group(1) + ": " + next((l for l in e.splitlines() if "Exception" in l or "Error" in l), "")[:140]
          for e in nuevas])
    ok(estado().get("pid") == pid, "LockSuite siguió corriendo mientras tanto", (pid, estado().get("pid")))


def navegador():
    """Chrome de verdad: un sitio permitido abre y uno bloqueado no."""
    if "package:com.android.chrome" not in sh("pm list packages -e com.android.chrome").split():
        dato("Chrome", "no está o LockSuite lo tiene apagado")
        return
    sh("am set-debug-app --persistent com.android.chrome; "
       "echo 'chrome --disable-fre --no-first-run --no-default-browser-check' > /data/local/tmp/chrome-command-line")
    leido = {}
    for url in ("https://www.example.com", f"https://{nombre(MALO)}"):
        sh("am force-stop com.android.chrome")
        sh(f"am start -a android.intent.action.VIEW -d {url} -p com.android.chrome")
        time.sleep(14)
        foto("Chrome " + url[8:])
        leido[url] = " | ".join(textos())
    a, b = leido.values()
    ok("Example Domain" in a, "Chrome abre un sitio permitido", a[:300])
    ok("ERR_NAME_NOT_RESOLVED" in b or "ERR_ADDRESS" in b or "ERR_CONNECTION" in b, "Chrome no abre uno bloqueado", b[:300])
    sh("am clear-debug-app; rm -f /data/local/tmp/chrome-command-line; input keyevent HOME")


EXTRA = "com.prueba.extra"


def instalada(pkg):
    return f"package:{pkg}" in sh(f"pm list packages {pkg}").split()


def esperar_fuera(pkg, segundos):
    t = time.time()
    while time.time() - t < segundos:
        if not instalada(pkg):
            return round(time.time() - t, 1)
        time.sleep(1)
    return None


def app_no_permitida():
    """Con «solo se instala lo permitido», una app ajena se va sola; también si LockSuite estaba cerrado."""
    adb("push", f"{DIR}/extra.apk", "/data/local/tmp/extra.apk")
    dato("solo se puede instalar WhatsApp", control("onlyinstall", "com.whatsapp"))
    time.sleep(3)
    dato("instalar una ajena con LockSuite andando", sh("pm install /data/local/tmp/extra.apk"))
    t = esperar_fuera(EXTRA, 40)
    if not ok(t is not None, "LockSuite la saca (segundos)", t):
        sh(f"pm uninstall {EXTRA}")
    dato("adb como root", adb("root"))
    time.sleep(3)
    adb("wait-for-device")
    r = sh(f"(while true; do kill -9 $(pidof {PKG}) 2>/dev/null; sleep 0.05; done) & M=$!; sleep 1;"
           f" pm install /data/local/tmp/extra.apk; sleep 1; kill $M", timeout=90)
    dato("instalar la misma con LockSuite cerrado", r[-160:])
    dato("vuelve a correr", estado().get("pid"))
    t = esperar_fuera(EXTRA, 60)
    ok("Success" in r and t is not None, "al volver, LockSuite la saca igual (segundos)", t)
    adb("unroot")
    time.sleep(3)
    adb("wait-for-device")
    dato("sacar el bloqueo de instalación", control("set", "setInstallAppsBlocked", "false"))
    t = esperar(lambda s: s.get("tunnel"), 60)
    ok(t is not None, "la VPN volvió después de cerrarlo a la fuerza (segundos)", t)


def se_cura_sola():
    """Una falla, o Android que la cierra: el proceso, la VPN y la accesibilidad vuelven sin que nadie toque nada (B.112)."""
    for titulo, orden in (("una falla", f"am crash {PKG}"), ("otra falla enseguida", f"am crash {PKG}")):
        viejo = pid_vivo()
        r = sh(orden)
        if "nknown" in r or "Error" in r:
            dato("este Android no sabe provocar una falla", r[:120])
            break
        t = time.time()
        while time.time() - t < 60 and pid_vivo() in ("", viejo):
            time.sleep(0.3)
        ok(pid_vivo() not in ("", viejo), f"después de {titulo}, el proceso vuelve (segundos)", round(time.time() - t, 1))
        time.sleep(8)
        s = estado()
        ok(s.get("tunnel"), f"después de {titulo}, la VPN está de vuelta", {k: s.get(k) for k in ("tunnel", "acc", "accRunning")})
    m = re.search(r"(?i)crashed services: ?\{[^}]*\}", sh("dumpsys accessibility"))
    dato("servicios de accesibilidad caídos, según Android", m.group(0) if m else "-")
    t = esperar(lambda s: s.get("acc"), 480, 3)
    ok(t is not None, "la accesibilidad vuelve sola después de las fallas (segundos)", t)
    # Con el permiso que da la instalación por USB, si alguien la apaga LockSuite la prende de nuevo.
    dato("permiso de ajustes", sh(f"pm grant {PKG} android.permission.WRITE_SECURE_SETTINGS"))
    sh("settings put secure accessibility_enabled 0; settings put secure enabled_accessibility_services ''")
    time.sleep(1)
    t = esperar(lambda s: s.get("acc"), 200, 0.5)
    ok(t is not None, "si la apagan, LockSuite la vuelve a prender (segundos)", t)


def actualizacion():
    """La versión nueva instalada encima, como en cualquier celular."""
    antes = estado()
    p, arch = linea_de_tiempo(45, 400)
    time.sleep(3)
    out = adb("install", "-r", f"{DIR}/{MODO}.apk", timeout=240)
    ok("Success" in out, "actualizar encima", out[-150:])
    t = esperar(lambda s: s.get("tunnel") and s.get("pid") != antes.get("pid"), 90)
    ok(t is not None, "la VPN vuelve sola después de actualizar (segundos)", t)
    t = esperar(lambda s: s.get("acc"), 60)
    ok(t is not None, "la accesibilidad vuelve sola después de actualizar (segundos)", t)
    p.wait(timeout=90)
    b, f, h, fugas = resumen_linea(leer_linea(arch))
    dato("consultas durante la actualización (buenas, fallidas, hueco ms)", (b, f, h))
    dato("bloqueados que pasaron mientras se reemplazaba la app", len(fugas))
    filtro(" después de actualizar")


def suspender():
    dato("suspender LockSuite", control("set", "setLockSuiteSuspended", "true"))
    t = esperar(lambda s: not s.get("tunnel"), 40)
    ok(t is not None, "suspendido, la VPN se apaga (segundos)", t)
    r = sonda("http", "https://www.google.com/generate_204")
    ok(r.startswith("HTTP 204"), "suspendido, internet anda", r)
    dato("volver", control("set", "setLockSuiteSuspended", "false"))
    t = esperar(lambda s: s.get("tunnel"), 60)
    ok(t is not None, "al volver, la VPN levanta (segundos)", t)
    filtro(" después de suspender y volver")


class Proxy(socketserver.ThreadingTCPServer):
    """Un proxy cualquiera, como el que alguien escribiría en el Wi-Fi para saltear el filtro."""
    allow_reuse_address = True
    daemon_threads = True
    pedidos = []

    class Atender(socketserver.StreamRequestHandler):
        def handle(self):
            linea = self.rfile.readline().decode("latin-1").strip()
            Proxy.pedidos.append((time.time(), linea))
            cuerpo = b"<html><head><title>POR EL PROXY</title></head><body>x</body></html>"
            self.wfile.write(b"HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\nContent-Length: "
                             + str(len(cuerpo)).encode() + b"\r\n\r\n" + cuerpo)


def proxy_wifi():
    if API > 28 or not hay_wifi():
        dato("proxy en el Wi-Fi", "solo hace falta probarlo en Android 7 a 9 y con Wi-Fi")
        return
    srv = Proxy(("0.0.0.0", 8899), Proxy.Atender)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    dato("antes", control("proxies"))
    dato("abrir una página antes", control("web", "http://neverssl.com/", espera=40))
    dato("poner el proxy", control("wifiproxy", "10.0.2.2:8899"))
    t = time.time()
    visto = libre = None
    while time.time() - t < 45:
        r = control("proxies")
        if "10.0.2.2" in r.split("redes=")[0]:
            visto = visto or round(time.time() - t, 1)
        elif visto or "10.0.2.2" in r:
            libre = round(time.time() - t, 1)
            break
        time.sleep(0.4)
    dato("Android empezó a usar el proxy (segundos)", visto)
    ok(libre is not None, "LockSuite lo anuló (segundos)", libre)
    dato("así quedó", control("proxies"))
    dato("proxy general", sh("settings get global global_http_proxy_host; settings get global global_http_proxy_exclusion_list"))
    time.sleep(3)
    antes = len(Proxy.pedidos)
    r = control("web", "http://neverssl.com/?" + nombre("x"), espera=40)
    ok("titulo=" in r and "PROXY" not in r, "la página abre sin pasar por el proxy", r)
    ok(len(Proxy.pedidos) == antes, "al proxy no le llegó nada", Proxy.pedidos[antes:][:3])
    filtro(" con un proxy puesto en el Wi-Fi")
    dato("sacar el proxy", control("wifiproxy", "no"))
    t = time.time()
    r = "?"
    while time.time() - t < 60:
        r = sh("settings get global global_http_proxy_host")
        if r in ("null", ""):
            break
        time.sleep(1)
    ok(r in ("null", ""), "sin proxy en el Wi-Fi, LockSuite saca el suyo (segundos)", round(time.time() - t, 1))
    filtro(" después de sacar el proxy")


def dedos_locos():
    """Toques y arrastres al azar en LockSuite y en las apps que vigila. ¿Algo se cierra? Va al final: puede desarmar todo."""
    dato("mantener ADB", control("keepadb"))
    otras = [p for p in ("com.android.settings", "com.android.chrome", "com.google.android.youtube", "com.google.android.apps.maps",
                         "com.google.android.apps.messaging", "com.google.android.googlequicksearchbox", "com.google.android.gm",
                         "com.google.android.contacts", "com.android.documentsui", "com.google.android.documentsui") if instalada(p)]
    rondas = [("el panel", [PKG], "ui.dashboard.DashboardActivity"), ("el panel, de otra manera", [PKG], "ui.dashboard.DashboardActivity"),
              ("la pantalla de inicio", [PKG], "ui.launcher.KosherLauncherActivity"), ("la Tienda", [PKG], "ui.playstore.PlayStoreActivity"),
              ("Ajustes, Chrome y otras apps", otras, "")]
    for n, (titulo, pkgs, pantalla) in enumerate(rondas):
        antes = {t: len(caidas_guardadas(t)) for t in TIPOS_DE_CAIDA}
        control("logout")   # con la sesión abierta, las protecciones de pantalla no actúan
        p = segundo_plano("monkey " + " ".join("-p " + x for x in pkgs) + f" -s {n + 41} --throttle 80 --pct-syskeys 0 --pct-anyevent 0"
                          f" --pct-appswitch {0 if pantalla else 12} --ignore-crashes --ignore-timeouts --ignore-security-exceptions 1300",
                          "/data/local/tmp/monkey.txt")
        if pantalla:
            time.sleep(4)
            control("open", f"{PKG}.{pantalla}")
        try:
            p.wait(timeout=260)
        except subprocess.TimeoutExpired:
            sh("pkill -f com.android.commands.monkey")
        foto(f"azar {titulo}"[:34])
        nuevas = [e for t in TIPOS_DE_CAIDA for e in caidas_guardadas(t)[antes[t]:]]
        ok(not nuevas, f"toques al azar en {titulo}", sh("grep -E 'Events injected|aborted|CRASH|ANR' /data/local/tmp/monkey.txt")[-300:])
        for e in nuevas[:3]:
            print("\n".join("      " + l[:220] for l in e.strip().splitlines()[:45]))
        sh("input keyevent HOME")


def cierre():
    for tipo in TIPOS_DE_CAIDA[:3]:
        e = caidas_guardadas(tipo)
        ok(not e, f"LockSuite no se cayó ({tipo})", len(e))
        for x in e[:3]:
            print("\n".join("      " + l[:220] for l in x.strip().splitlines()[:45]))
    s = estado()
    ok(s.get("tunnel"), "al final la VPN sigue arriba", {k: s.get(k) for k in ("health", "heals", "in", "fwd", "up", "blk", "out")})
    print("\n-- registro propio de LockSuite (lo último)")
    print("\n".join("      " + x[:260] for x in control("diag", "60").splitlines()))


if __name__ == "__main__":
    red = [
        ("Filtro a fondo", filtro_a_fondo), ("DNS privado", dns_privado), ("Cambio de red", cambio_de_red), ("Sin ninguna red", sin_ninguna_red),
        ("Modos de ahorro", modos_de_ahorro), ("Corte total de internet", corte_total),
        ("Proxy en el Wi-Fi", proxy_wifi), ("Suspender y volver", suspender),
    ]
    pantalla = [
        ("Accesibilidad", accesibilidad), ("Pantallas", pantallas), ("Panel", panel),
        ("Puertas cerradas", puertas_cerradas), ("Chrome", navegador), ("Perfil estricto", perfil_estricto),
        ("Apps del celular", apps_del_celular), ("Reposo", reposo),
    ]
    equipo = [
        ("App no permitida", app_no_permitida), ("Reinicio", reinicio), ("Reinicio con clave", reinicio_con_clave),
        ("Se cura sola", se_cura_sola), ("Gracia que vence apagado", gracia_que_vence_apagado), ("Perfil estricto", perfil_estricto),
        ("Instalar con todo cerrado", instalar_con_todo_cerrado),
    ]
    pasos = [("Sin LockSuite", sin_locksuite), ("Alta", alta)]
    pasos += {"red": red, "pantallas": pantalla, "equipo": equipo}.get(PARTE, red + pantalla + equipo) + [("Cierre", cierre)]
    if PARTE in ("pantallas", "todo"):
        pasos.append(("Toques al azar", dedos_locos))
    for titulo, f in pasos:
        correr(titulo, f)
    malos = [r for r in resultados if r[0] == "MAL"]
    print(f"\n===== {len([r for r in resultados if r[0] == 'ok'])} bien, {len(malos)} mal, en {(time.time() - T0) / 60:.0f} min")
    for _, n, d in malos:
        print(f"  MAL  {n}: {d[:300]}")
    if FOTOS:
        mostrar_fotos()
    if malos:
        print("\n-- lo que dijo LockSuite en el registro de Android")
        log = sh(f"logcat -d -v time --pid={estado().get('pid', 1)} | tail -150", timeout=60)
        print("\n".join("      " + x[:240] for x in log.splitlines()))
    sys.exit(1 if malos else 0)
