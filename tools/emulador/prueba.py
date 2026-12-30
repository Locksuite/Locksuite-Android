#!/usr/bin/env python3
"""
Prueba de LockSuite en un Android de verdad, emulado. La corre tools/emulador/encender.sh.

Cada comprobación escribe «ok», «MAL» o «dato». Sale con error si hubo algún «MAL».
"""
import json
import random
import re
import subprocess
import sys
import time

DIR = sys.argv[1]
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


def caidas():
    c = sh("logcat -b crash -d -v brief")
    return [l for l in c.splitlines() if "FATAL EXCEPTION" in l or f"Process: {PKG}" in l]


def correr(titulo, f):
    print(f"\n== {titulo}   (minuto {(time.time() - T0) / 60:.1f})", flush=True)
    try:
        f()
    except Exception as e:  # una prueba rota no tapa a las demás
        ok(False, titulo, f"la prueba misma falló: {e!r}")


# ── pruebas ──────────────────────────────────────────────────────────────────

BASE = {}


def cambios_de_red(vueltas=3):
    """Wi-Fi ↔ datos, con consultas todo el tiempo. Devuelve el resumen."""
    p, arch = linea_de_tiempo(vueltas * 22 + 8)
    time.sleep(5)
    for _ in range(vueltas):
        sh("svc wifi disable")
        time.sleep(10)
        sh("svc wifi enable")
        time.sleep(12)
    p.wait(timeout=60)
    return resumen_linea(leer_linea(arch))


def sin_locksuite():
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
    BASE["cambio"] = cambios_de_red(2)
    dato("cambios de red sin LockSuite (buenas, fallidas, mayor hueco ms)", BASE["cambio"][:3])


def alta():
    out = adb("install", "-r", f"{DIR}/app.apk", timeout=240)
    if not ok("Success" in out, "instalar", out[-200:]):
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
    ok(v.startswith("Saved"), "regla de bloqueo guardada", v)
    time.sleep(1)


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


def accesibilidad():
    dato("PIN", control("pin", "482915"))
    sh(f"settings put secure enabled_accessibility_services {ACC}; settings put secure accessibility_enabled 1")
    t = esperar(lambda s: s.get("acc") and s.get("accRunning"), 40)
    ok(t is not None, "el servicio de accesibilidad se enlaza (segundos)", t)
    for m in ("setAccBounceSettings", "setSettingsEvasionEnabled"):
        dato(m, control("set", m, "true"))
    time.sleep(2)
    for titulo, intento in (
        ("ajustes de Accesibilidad", "am start -a android.settings.ACCESSIBILITY_SETTINGS"),
        ("ficha de LockSuite en Ajustes",
         f"am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:{PKG}"),
    ):
        rebotes = []
        for _ in range(4):
            sh("input keyevent HOME")
            time.sleep(1.5)
            sh(intento)
            t = time.time()
            fuera = None
            visto = False
            while time.time() - t < 9:
                foco = sh("dumpsys window | grep -E 'mCurrentFocus'")
                if "settings" in foco.lower():
                    visto = True
                elif visto or time.time() - t > 2.5:
                    fuera = round(time.time() - t, 1)
                    break
                time.sleep(0.2)
            rebotes.append(fuera)
        ok(None not in rebotes, f"rebota de {titulo} (segundos, 4 veces)", rebotes)
    # Apagarla tiene que notarse, y prenderla de nuevo también.
    sh("input keyevent HOME")
    sh("settings put secure accessibility_enabled 0; settings put secure enabled_accessibility_services ''")
    t = esperar(lambda s: s.get("accVerdict") == "VIOLATED", 40, 0.5)
    dato("se da cuenta de que la apagaron (segundos)", t)
    sh(f"settings put secure enabled_accessibility_services {ACC}; settings put secure accessibility_enabled 1")
    t = esperar(lambda s: s.get("accVerdict") == "OK" and s.get("acc"), 60, 0.5)
    ok(t is not None, "se da cuenta de que volvió (segundos)", t)


PANTALLAS = [
    "ui.auth.LoginActivity", "ui.auth.SetupPinActivity", "ui.dashboard.DashboardActivity",
    "ui.playstore.PlayStoreActivity", "ui.launcher.KosherSettingsActivity", "ui.emergency.EmergencyActivity",
    "ui.emergency.BlockAccessibilityActivity", "ui.update.AppUpdateActivity",
    "ui.verification.GoogleVerificationActivity",
]


def pantallas():
    pid = estado().get("pid")
    for p in PANTALLAS:
        antes = len(caidas())
        r = control("open", f"{PKG}.{p}")
        time.sleep(4)
        for _ in range(3):
            sh("input swipe 360 1000 360 300 200")
        time.sleep(1.5)
        ahora = len(caidas())
        ok(r == "OK" and ahora == antes, f"abrir {p.split('.')[-1]}", r if ahora == antes else caidas()[-2:])
        sh("input keyevent HOME")
        time.sleep(1)
    ok(estado().get("pid") == pid, "el proceso sigue siendo el mismo", (pid, estado().get("pid")))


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


def reinicio():
    antes = estado()
    adb("reboot")
    time.sleep(8)
    adb("wait-for-device", timeout=240)
    t = time.time()
    # Consultas desde el primer momento en que Android deja correr algo.
    arch = "/data/local/tmp/arranque.txt"
    p = None
    while time.time() - t < 120:
        if "OK" in sh("ls /system/bin/app_process > /dev/null 2>&1 && echo OK"):
            p = segundo_plano(
                f"CLASSPATH=/data/local/tmp/sonda.jar app_process /system/bin Sonda loop 100 500 {BUENO} {MALO}", arch)
            time.sleep(2)
            if p.poll() is None:
                break
        time.sleep(1)
    t = time.time()
    while sh("getprop sys.boot_completed") != "1" and time.time() - t < 240:
        time.sleep(1)
    sh("input keyevent 82; wm dismiss-keyguard")
    t = esperar(lambda s: s.get("tunnel"), 120)
    s = estado()
    ok(t is not None, "después de reiniciar la VPN levanta sola (segundos desde que prendió)", t)
    ok(s.get("pid") != antes.get("pid"), "es un arranque nuevo")
    if p:
        p.wait(timeout=180)
        pts = leer_linea(arch)
        b, f, h, fugas = resumen_linea(pts)
        listo = s.get("readyAt", 0)
        dato("consultas durante el arranque (buenas, fallidas, hueco ms)", (b, f, h))
        dato("la VPN quedó lista (ms desde el encendido)", listo)
        dato("bloqueados que resolvieron ANTES de que la VPN esté lista", len([x for x in fugas if x[0] < listo]))
        despues = [x for x in fugas if x[0] >= listo]
        ok(not despues, "ningún bloqueado pasó con la VPN lista", despues[:3])
    filtro(" después de reiniciar")
    r = sh("settings get global http_proxy")
    dato("proxy general después de arrancar", r)
    t = esperar(lambda s: s.get("acc"), 60)
    ok(t is not None, "la accesibilidad vuelve sola (segundos)", t)


def cierre():
    c = sh("logcat -b crash -d -v time")
    mias = [i for i, l in enumerate(c.splitlines()) if f"Process: {PKG}" in l]
    ok(not mias, "ninguna caída de LockSuite", len(mias))
    if mias:
        ls = c.splitlines()
        for i in mias[:4]:
            print("\n".join("      " + x for x in ls[max(0, i - 1):i + 18]))
    for tipo in ("data_app_crash", "data_app_anr", "data_app_native_crash"):
        d = sh(f"dumpsys dropbox --print {tipo}", timeout=90)
        propias = d.count(f"Process: {PKG}")
        ok(propias == 0, f"registro del sistema: {tipo}", propias)
        if propias:
            k = d.find(f"Process: {PKG}")
            print("\n".join("      " + x for x in d[max(0, k - 200):k + 3500].splitlines()))
    s = estado()
    ok(s.get("tunnel"), "al final la VPN sigue arriba", {k: s.get(k) for k in ("health", "heals", "in", "fwd", "up", "blk", "out")})
    print("\n-- registro propio de LockSuite (lo último)")
    print("\n".join("      " + x[:260] for x in control("diag", "60").splitlines()))


if __name__ == "__main__":
    pasos = [
        ("Sin LockSuite", sin_locksuite), ("Alta", alta), ("Filtro a fondo", filtro_a_fondo),
        ("Cambio de red", cambio_de_red), ("Corte total de internet", corte_total),
        ("Accesibilidad", accesibilidad), ("Pantallas", pantallas), ("Reposo", reposo),
        ("Reinicio", reinicio), ("Perfil estricto", perfil_estricto), ("Cierre", cierre),
    ]
    for titulo, f in pasos:
        correr(titulo, f)
    malos = [r for r in resultados if r[0] == "MAL"]
    print(f"\n===== {len([r for r in resultados if r[0] == 'ok'])} bien, {len(malos)} mal, en {(time.time() - T0) / 60:.0f} min")
    for _, n, d in malos:
        print(f"  MAL  {n}: {d[:300]}")
    if malos:
        print("\n-- lo que dijo LockSuite en el registro de Android")
        log = sh(f"logcat -d -v time --pid={estado().get('pid', 1)} | tail -150", timeout=60)
        print("\n".join("      " + x[:240] for x in log.splitlines()))
    sys.exit(1 if malos else 0)
