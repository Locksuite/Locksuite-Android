#!/usr/bin/env python3
"""
Prueba de LockSuite en un Android de verdad, emulado. La corre tools/emulador/encender.sh.

Cada comprobación escribe «ok», «MAL» o «dato». Sale con error si hubo algún «MAL».
"""
import base64
import io
import json
import os
import random
import re
import socketserver
import subprocess
import sys
import threading
import time

DIR = sys.argv[1]
MODO = sys.argv[2] if len(sys.argv) > 2 else "nueva"   # «vieja» = la versión publicada, para comparar
PARTE = sys.argv[3] if len(sys.argv) > 3 else "todo"   # «red», «pantallas», «equipo» o «dedos»: cada una en su emulador
PASOS = os.environ.get("PASOS", "")   # expresión regular: de esa parte, solo los pasos con ese nombre
PKG = "com.ejemplo.locksuite"
ADMIN = PKG + "/.receiver.DeviceAdminReceiver"
ACC = PKG + "/com.ejemplo.locksuite.service.LockSuiteAccessibilityService"
BUENO = "github.io"      # cualquier nombre adelante resuelve
MALO = "blogspot.com"    # ídem; la prueba le pone una regla de bloqueo
SIEMPRE = "www.google.com"   # LockSuite lo frena siempre, sin reglas: dice si una consulta pasó por ella
PAGINA = "http://connectivitycheck.gstatic.com/generate_204"   # contesta 204
OTRA = "http://neverssl.com/"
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
        if a[0] not in ("reconnect", "wait-for-device"):
            adb("reconnect", timeout=10)
            adb("wait-for-device", timeout=40)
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


def hasta(cond, segundos, cada=0.3):
    """Segundos hasta que se cumple [cond]; None si no llegó."""
    t = time.time()
    while time.time() - t < segundos:
        if cond():
            return round(time.time() - t, 1)
        time.sleep(cada)
    return None


def sonda(*a, timeout=40):
    orden = "CLASSPATH=/data/local/tmp/sonda.jar app_process /system/bin Sonda " + " ".join(str(x) for x in a)
    out = sh(orden, timeout)
    if out == "ADB_VENCIDO" or "no devices/emulators" in out or "device offline" in out:   # se cortó el cable, no internet
        adb("wait-for-device", timeout=60)
        out = sh(orden, timeout)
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
        f"CLASSPATH=/data/local/tmp/sonda.jar app_process /system/bin Sonda loop {segundos} {cada} {BUENO} {MALO} {SIEMPRE}", arch)
    return p, arch


def leer_linea(arch):
    pts = []
    for l in sh(f"cat {arch}").splitlines():
        m = re.match(r"(\d+) ([PBC]) (OK|NO)(.*) (\d+)ms$", l.strip())
        if m:
            contesto = m.group(3) == "OK"
            frenada = contesto and bloqueada("OK" + m.group(4))
            pts.append((int(m.group(1)), "D" if m.group(2) == "C" and frenada else m.group(2), contesto and not frenada, int(m.group(5))))
    return pts


def resumen_linea(pts):
    """(consultas buenas, fallidas, mayor hueco en ms sin una respuesta buena, bloqueados que pasaron)."""
    perm = sorted(p for p in pts if p[1] == "P")
    buenos = sorted(t + d for t, _, r, d in perm if r)
    marcas = ([perm[0][0]] if perm else []) + buenos + ([perm[-1][0]] if perm else [])
    hueco = max([b - a for a, b in zip(marcas, marcas[1:])] or [-1])
    fugas = [p for p in pts if p[1] == "B" and p[2]]
    return len(buenos), len(perm) - len(buenos), hueco, fugas


def fugas_por_dentro(pts):
    """Bloqueados que resolvieron cuando las consultas ya pasaban por LockSuite: la que frena siempre, hecha a la vez, la frenó («D»)."""
    por_dentro = {t for t, q, _, _ in pts if q == "D"}
    return [p for p in pts if p[1] == "B" and p[2] and p[0] in por_dentro]


TIPOS_DE_CAIDA = ("data_app_crash", "data_app_anr", "data_app_native_crash", "system_app_crash", "system_app_anr")


def caidas_guardadas(tipo, proceso=PKG):
    """Las caídas que Android anotó (sobreviven al reinicio). Las que provoca la prueba misma no cuentan."""
    d = sh(f"dumpsys dropbox --print {tipo}", timeout=90)
    return [e for e in d.split("=" * 40) if f"Process: {proceso or ''}" in e and "falla de prueba" not in e]


def pid_vivo():
    """El proceso de LockSuite, sin despertarlo (preguntarle el estado lo arranca)."""
    return sh(f"pidof {PKG}").split(" ")[0]


def contar_caida(e):
    """Lo útil de una caída. Si fue una traba, qué estaba haciendo la pantalla y, si esperaba a otro hilo, ese también."""
    lineas = [l[:200] for l in e.strip().splitlines()]
    def hilo(marca, cuantas):
        i = next((n for n, l in enumerate(lineas) if l.startswith('"') and re.search(marca, l)), None)
        return [] if i is None else lineas[i:i + cuantas]
    principal = hilo(r'^"main" ', 60)
    otro = re.search(r"held by thread (\d+)", "\n".join(principal))
    sale = lineas[:14] + principal + (hilo(rf"\btid={otro.group(1)}\b", 40) if otro else []) if principal else lineas[:45]
    print("\n".join("      " + l for l in sale), flush=True)


def caidas():
    c = sh("logcat -b crash -d -v brief")
    return [l for l in c.splitlines() if "FATAL EXCEPTION" in l or f"Process: {PKG}" in l]


FOTOS = []


def foto(titulo):
    """Guarda lo que se ve en la pantalla; al final salen todas juntas en el registro."""
    try:
        FOTOS.append((titulo, subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=40).stdout))
    except subprocess.TimeoutExpired:
        dato(f"foto de {titulo}", "no salió a tiempo")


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


def responde():
    for _ in range(4):
        if sh("getprop sys.boot_completed", timeout=15) == "1":
            return True
        time.sleep(5)
    return False


def prender_de_nuevo():
    """El emulador a veces se cierra o se cuelga solo. Se muestra qué dijo y se prende otra vez, con los mismos datos."""
    log = os.environ["LOG"]
    print(subprocess.run(f"tail -25 '{log}'; sudo dmesg | tail -12; free -m; pkill -9 qemu-system", shell=True, capture_output=True, text=True).stdout)
    time.sleep(3)
    subprocess.Popen(f"exec {os.environ['PRENDER']} >> '{log}' 2>&1", shell=True, start_new_session=True)
    t = time.time()
    while time.time() - t < 300 and sh("getprop sys.boot_completed", timeout=15) != "1":
        time.sleep(3)
    time.sleep(10)
    sh("settings put global stay_on_while_plugged_in 7; input keyevent 82; wm dismiss-keyguard")


repetidas = 0


def correr(titulo, f):
    global repetidas
    print(f"\n== {titulo}   (minuto {(time.time() - T0) / 60:.1f})", flush=True)
    desde = len(resultados)
    try:
        f()
    except Exception as e:  # una prueba rota no tapa a las demás
        ok(False, titulo, f"la prueba misma falló: {e!r}")
    if repetidas < 3 and not responde():
        repetidas += 1
        print("-- el Android emulado dejó de contestar: esta parte no vale y se repite", flush=True)
        del resultados[desde:]
        prender_de_nuevo()
        correr(titulo, f)


# ── pruebas ──────────────────────────────────────────────────────────────────

BASE = {}
PIN = "482915"
API = 0   # se lee en sin_locksuite()


def pausa():
    """Cuánto tarda en verse una pantalla recién abierta: Android 7 y 8 esperan 5 s después de tocar Inicio."""
    return 8 if API < 28 else 4


def hay_wifi():
    """El emulador de Android 7 no tiene Wi-Fi, o tiene la placa y no se conecta nunca: ahí se prueba con los datos."""
    return BASE["wifi"] if "wifi" in BASE else "wlan0" in sh("ls /sys/class/net")


def por_donde_sale():
    """La red que usa cualquier app en este momento: «wlan0» es el Wi-Fi."""
    m = re.search(r" dev (\S+)", sh("ip route get 142.250.1.1"))
    return m.group(1) if m else "ninguna"


def usar_el_wifi():
    """El emulador puede arrancar en datos, con el Wi-Fi prendido pero sin conectar: así no hay cambio de red que probar."""
    antes = por_donde_sale()
    if hay_wifi() and antes != "wlan0":
        sh("svc wifi enable; cmd wifi connect-network AndroidWifi open")
        t = time.time()
        while time.time() - t < 45 and por_donde_sale() != "wlan0":
            time.sleep(1)
    dato("red por la que sale (al empezar, después de pedirle el Wi-Fi)", (antes, por_donde_sale()))
    if hay_wifi() and por_donde_sale() != "wlan0":
        dato("el Wi-Fi según Android", sh("cmd wifi status | head -20; dumpsys wifi | grep -m3 -iE 'mNetworkInfo|Wi-Fi is'"))
    BASE["wifi"] = por_donde_sale() == "wlan0"
    ok(BASE["wifi"] or API < 28, "el Wi-Fi del emulador se conecta (en Android 7 no hace falta)")


def cambios_de_red(vueltas=3):
    """Wi-Fi ↔ datos (o datos sí ↔ datos no), con consultas todo el tiempo. Devuelve el resumen y las redes usadas."""
    red = "wifi" if hay_wifi() else "data"
    p, arch = linea_de_tiempo(vueltas * 22 + 8)
    time.sleep(5)
    redes = [por_donde_sale()]
    for _ in range(vueltas):
        sh(f"svc {red} disable")
        time.sleep(10)
        redes.append(por_donde_sale())
        sh(f"svc {red} enable")
        time.sleep(12)
        redes.append(por_donde_sale())
    p.wait(timeout=60)
    return (*resumen_linea(leer_linea(arch)), redes)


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
    dato("abrir una página sin LockSuite", sonda("http", PAGINA))
    BASE["ping"] = "1 received" in sh("ping -c 1 -W 3 8.8.8.8")
    dato("¿contesta el ping a 8.8.8.8 sin LockSuite?", BASE["ping"])
    if PARTE in ("red", "todo"):
        usar_el_wifi()
        BASE["cambio"] = cambios_de_red(2)
        dato("cambios de red sin LockSuite (buenas, fallidas, mayor hueco ms; redes)", (*BASE["cambio"][:3], BASE["cambio"][4]))


def instalar(archivo):
    """Instala o actualiza. En Android 7 `adb install` a veces se cuelga: entonces se copia y se instala desde adentro."""
    out = adb("install", "-r", archivo, timeout=150)
    if "Success" not in out:
        adb("push", archivo, "/data/local/tmp/app.apk", timeout=120)
        out += " · " + sh("pm install -r /data/local/tmp/app.apk", timeout=240)
    return out


def alta():
    # Se empieza con la versión publicada, como cualquier celular de hoy.
    out = instalar(f"{DIR}/vieja.apk")
    if not ok("Success" in out, "instalar la versión publicada", out[-200:]):
        raise SystemExit("no se pudo instalar")
    for _ in range(5):
        out = sh(f"dpm set-device-owner {ADMIN}")
        if "Success" in out or "already set" in out:
            break
        dato("Android todavía no deja ponerle dueño", out[:300])
        time.sleep(15)
    ok("Success" in out or "already set" in out, "dueño del equipo", out[:300])
    # Lo mismo que da el instalador. El permiso de ajustes, solo en una parte: las altas por QR no lo tienen.
    sh(f"dumpsys deviceidle whitelist +{PKG}")
    if PARTE == "red":
        dato("permiso de ajustes", sh(f"pm grant {PKG} android.permission.WRITE_SECURE_SETTINGS"))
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
        r = control("probe")
        ok(r.startswith(f"sdk={API} "), "la activación desde el propio celular puede consultar a Android", r)


def filtro(etiqueta=""):
    r = sonda("dns", nombre(BUENO))
    ok(r.startswith("OK") and not bloqueada(r), f"sitio permitido resuelve{etiqueta}", r)
    r = sonda("dns", nombre(MALO))
    ok(bloqueada(r), f"sitio bloqueado no resuelve{etiqueta}", r)
    r = sonda("http", PAGINA)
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
    r = sonda("tcp", "8.8.8.8", "microsoft.com", 16)
    ok("RESP id=bien rcode=0" in r and "an=0" not in r, "respuesta grande (TXT) por TCP", r)
    r = sonda("udp", "8.8.8.8", "microsoft.com", 16)
    ok("RESP id=bien rcode=0" in r and ("an=0" not in r or "tc=1" in r), "respuesta grande (TXT) por UDP", r)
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


def avisos_de_cambio(desde):
    """Lo que LockSuite anotó, desde la hora [desde], cada vez que empezó a salir por otra red."""
    return [l.split("sale por ")[1].split(";")[0] for l in sh(f"logcat -v time -s KosherVPN:I -t '{desde}'").splitlines() if "Ahora se sale por" in l]


def cambio_de_red():
    antes, desde = estado(), hora_del_celular()
    b, f, h, fugas, redes = cambios_de_red(3)
    s = estado()
    if hay_wifi():
        ok(len(set(redes)) > 1, "la red cambió de verdad", redes)
        cambios = sum(a != b for a, b in zip(redes, redes[1:]))
        avisos = avisos_de_cambio(desde)
        ok(MODO == "vieja" or len(avisos) >= cambios, f"LockSuite se entera de cada cambio ({cambios})", avisos)
    else:
        dato("este Android emulado no tiene Wi-Fi: se cortan y vuelven los datos", redes)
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
    p = segundo_plano("CLASSPATH=/data/local/tmp/sonda.jar app_process /system/bin Sonda hold connectivitycheck.gstatic.com 80 18", arch)
    time.sleep(6)
    sh("svc wifi enable")
    p.wait(timeout=60)
    r = sh(f"cat {arch}").splitlines()
    ok(any(l.startswith("SIGUE") for l in r), "la conexión abierta sobrevive a volver al Wi-Fi", r)
    time.sleep(45)   # la vigilancia, que repara una VPN sorda, no se tiene que confundir
    s = estado()
    ok(s.get("readyAt") == antes.get("readyAt"), "un rato después sigue siendo la misma VPN", s.get("health"))
    filtro(" después de los cambios")


def sin_ninguna_red():
    """Como modo avión o un sótano: se va todo y después vuelve."""
    antes = estado()
    sh("svc wifi disable; svc data disable")
    time.sleep(6)
    r = sonda("dns", nombre(BUENO))
    ok(not r.startswith("OK") and ms(r) < 12000, "sin red, la consulta falla sin quedarse colgada", r)
    r = sh("ping -c 1 -W 3 8.8.8.8")
    ok("1 received" not in r, "sin red, LockSuite no contesta el ping como si hubiera", r.splitlines()[-2:])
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
    r = sonda("http", OTRA)
    ok(not r.startswith("HTTP"), "con el corte, no se abre una página", r)
    r = sonda("dns", "mtalk.google.com")
    ok(r.startswith("OK") and not bloqueada(r), "la vía de rescate sigue abierta", r)
    dato("orden de devolver", control("internet", "on"))
    t = time.time()
    r = ""
    while time.time() - t < 30:
        r = sonda("http", PAGINA)
        if r.startswith("HTTP 204"):
            break
        time.sleep(1)
    ok(r.startswith("HTTP 204"), "internet vuelve (segundos)", round(time.time() - t, 1))
    filtro(" después del corte")


def actividad():
    """La pantalla que está al frente, como «paquete/.Clase»."""
    m = re.search(r"ResumedActivity[:=] ?ActivityRecord\{\S+ \S+ (\S+)", sh("dumpsys activity activities"))
    return m.group(1) if m else ""


camino = []   # por dónde pasó la pantalla en el último cuanto_dura()


FICHA = "InstalledAppDetails|SpaActivity|AppInfoDashboard"   # «Información de la app», según el Android


def cuanto_dura(pantalla, segundos=9):
    """Segundos hasta que [pantalla] (una expresión regular) deja de estar al frente. None si se quedó."""
    t = time.time()
    visto = False
    camino.clear()
    while time.time() - t < segundos:
        a = actividad()
        if not camino or camino[-1][1] != a:
            camino.append((round(time.time() - t, 1), a))
        if re.search(pantalla, a):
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
        fila = next((t[k] for k in t if k.strip().startswith("LockSuite")), None)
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
        rebotes.append(cuanto_dura(FICHA))
        if rebotes[-1] is None:
            dato("no rebotó; por dónde pasó la pantalla", camino)
            foto("no reboto")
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


def abrir(p, direccion=""):
    """Abre una pantalla de LockSuite. La de inicio solo se queda abierta si está activada."""
    if "KosherLauncher" in p:
        control("launcher", "true")
    return control("open", f"{PKG}.{p}", direccion)


def cerrar(p):
    if "KosherLauncher" in p:
        control("launcher", "false")
    sh("input keyevent HOME")
    time.sleep(1)


def fondo_de_pantalla():
    """Activar la pantalla de inicio cambia el fondo, y eso lo hace la barra de Android: si se cayó, tarda hasta 30 s."""
    antes = len(caidas())
    dato("activar la pantalla de inicio ocupa el hilo de la pantalla (ms)", control("launcherui", "true"))
    control("launcher", "false")
    sh("su 0 kill -9 $(pidof com.android.systemui)")
    ms = control("launcherui", "true")
    ok(ms.isdigit() and int(ms) < 3000, "con la barra de Android caída, tampoco congela el panel (ms)", ms)
    time.sleep(12)
    sh("wm dismiss-keyguard")
    control("launcher", "false")
    ok(len(caidas()) == antes, "sin trabas ni cierres de LockSuite", caidas()[-2:])


VERIFICACION = "ui.verification.GoogleVerificationActivity"


def verificacion_aparte():
    """La ventana de Verificación Google usa el motor de Chrome: tiene su propio proceso, y lo que le pase no toca al filtro."""
    if MODO == "vieja":
        dato("Verificación Google", "en la versión publicada comparte proceso con la VPN")
        return
    antes = estado()
    abrir(VERIFICACION, "https://g.co/verifyaccount")
    time.sleep(12)
    foto("Verificacion Google")
    aparte = sh(f"pidof {PKG}:verificacion")
    ok(aparte not in ("", str(antes.get("pid"))), "corre en un proceso aparte", (aparte, antes.get("pid")))
    sh(f"su 0 kill -9 {aparte}")
    time.sleep(3)
    s = estado()
    ok(all(s.get(k) == antes.get(k) for k in ("pid", "readyAt", "acc")), "si se cae, el filtro ni se entera", {k: (antes.get(k), s.get(k)) for k in ("pid", "readyAt", "acc")})
    # Lo que esa ventana le pide al proceso principal: anotar un bloqueo y sacar su ícono.
    abrir(VERIFICACION, "https://www.example.com/")
    time.sleep(pausa())
    ok("verificacion-google" in control("audit"), "lo que bloquea queda anotado para el panel", control("audit")[-300:])
    abrir(VERIFICACION)
    time.sleep(pausa())
    for _ in range(4):
        t = textos()
        if any(k.startswith("Ícono en pantalla de inicio") for k in t):
            break
        sh("input swipe 360 1000 360 300 200")
        time.sleep(1.5)
    y = next((v[1] for k, v in textos().items() if k.startswith("Ícono en pantalla de inicio")), None)
    if ok(y, "se ve el interruptor de su ícono", list(textos())[:20]):
        sh(f"input tap 650 {y + 15}")
        time.sleep(3)
        ok(control("pref", "user_google_verify_icon_visible") == "false", "sacar su ícono desde esa ventana queda guardado")
    # Android 7 a 9 cierra a toda app que haya usado el motor de Chrome cuando ese motor se actualiza.
    motor = next(iter(re.findall(r"(?i)current webview package[^:]*: \(([\w.]+),", sh("dumpsys webviewupdate"))), "")
    ruta = sh(f"pm path {motor} | head -1").replace("package:", "")
    if API <= 28 and motor and ruta:
        antes = pid_vivo()
        r = sh(f"cp {ruta} /data/local/tmp/motor.apk; pm install -r -d /data/local/tmp/motor.apk; rm -f /data/local/tmp/motor.apk", timeout=240)
        time.sleep(5)
        ok("Success" in r and pid_vivo() == antes, f"actualizar {motor} no cierra a LockSuite", (r[-80:], antes, pid_vivo()))
    cerrar(VERIFICACION)


def mal_nacido():
    """Android 11: si a un proceso le llega un cambio de proxy mientras nace, Android le niega para siempre preguntar por la red. Se provoca."""
    if API != 30:
        dato("proceso mal nacido", "le pasa solo a Android 11")
        return
    sh("settings put global hidden_api_policy 1")
    time.sleep(2)
    control("badstart", "on")
    sh(f"su 0 kill -9 {pid_vivo()}")
    t = esperar(lambda s: s.get("tunnel"), 90, 0.5)
    ok(t is not None, "mal nacido, la VPN levanta igual (segundos)", t)
    if "mal nacido" not in control("badstart", "ver"):
        ok(False, "no se pudo provocar", control("badstart", "ver"))
        return
    esperar(lambda s: s.get("acc"), 60)
    filtro(" con el proceso mal nacido")
    antes, desde = estado(), hora_del_celular()
    b, f, h, fugas, redes = cambios_de_red(1)
    ok(b > f and not fugas, "mal nacido, internet anda al cambiar de red (buenas, fallidas, hueco ms, bloqueados que pasaron)", (b, f, h, fugas[:3]))
    dato("se entera del cambio de red", (redes, avisos_de_cambio(desde)))
    filtro(" después de cambiar de red mal nacido")
    abrir(VERIFICACION, "https://g.co/verifyaccount")
    time.sleep(15)
    foto("Verificacion Google mal nacida")
    s = estado()
    ok(all(s.get(k) == antes.get(k) for k in ("pid", "readyAt", "acc")), "mal nacido, abrir Verificación Google no tira abajo el filtro",
       {k: (antes.get(k), s.get(k)) for k in ("pid", "readyAt", "acc")})
    dato("proceso de Verificación Google", sh(f"pidof {PKG}:verificacion"))
    cerrar(VERIFICACION)
    control("badstart", "off")
    sh("settings delete global hidden_api_policy")
    sh(f"su 0 kill -9 {pid_vivo()}")
    ok(esperar(lambda s: s.get("tunnel") and s.get("acc"), 120, 0.5) is not None, "y vuelve a nacer bien", control("badstart", "ver"))


def app_colgada():
    """Adelante hay una app que no contesta (acá, Ajustes congelado). LockSuite le pregunta qué muestra: no se tiene que colgar con ella."""
    antes = {t: len(caidas_guardadas(t)) for t in TIPOS_DE_CAIDA}
    sh("input keyevent HOME; am start -a android.settings.SETTINGS")
    time.sleep(pausa() + 2)
    sh("su 0 kill -STOP $(pidof com.android.settings)")
    r = control("notices", "com.android.settings", "30", espera=150)
    sh("su 0 kill -CONT $(pidof com.android.settings)")
    m = re.fullmatch(r"(\d+) (\d+) (\d+) (\d+)", r)
    peor, ocupado, total, avisos = (int(x) for x in m.groups()) if m else (0, 0, 0, 0)
    ok(m and 1000 < peor < 7000, "con una app colgada, la espera más larga del panel es una sola (ms)", r)
    ok(m and ocupado < total * 0.6, "con una app colgada, el panel queda libre casi la mitad del tiempo (%)", m and round(100 - 100 * ocupado / total))
    nuevas = [e for t in TIPOS_DE_CAIDA for e in caidas_guardadas(t)[antes[t]:]]
    ok(not nuevas, "LockSuite no se trabó con ella", len(nuevas))
    for e in nuevas[:1]:
        contar_caida(e)
    time.sleep(3)
    sh("input keyevent HOME")
    time.sleep(1.5)
    sh(f"am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:{PKG}")
    t = cuanto_dura(FICHA)
    ok(t is not None, "cuando la app revive, LockSuite la vuelve a vigilar (segundos)", t)
    sh("input keyevent HOME")


def pantallas():
    # Que Android cierre sin preguntar a las apps suyas que se traban acá: el cartel taparía las fotos. Las de LockSuite quedan anotadas igual.
    sh("settings put global hide_error_dialogs 1; settings put system font_scale 1.1; sleep 2; settings put system font_scale 1.0")
    pid = estado().get("pid")
    for m in ("", "MercadoLibre", "Shein", "AliExpress", "Amazon", "Airbnb", "Booking"):
        control("set", f"setSafeShopping{m}Enabled", "true")
    for p in PANTALLAS:
        if repetidas and "shopping" in p:
            dato(f"abrir {p.split('.')[-1]}", "no se repite: con las tiendas abiertas se cierra este Android emulado entero")
            continue
        antes = len(caidas())
        r = abrir(p)
        time.sleep(13 if "shopping" in p else pausa())
        foto(p.split(".")[-1])
        for _ in range(3):
            sh("input swipe 360 1000 360 300 200")
        time.sleep(1.5)
        ahora = len(caidas())
        ok(r == "OK" and ahora == antes, f"abrir {p.split('.')[-1]}", r if ahora == antes else caidas()[-2:])
        cerrar(p)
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
    abrir("ui.dashboard.DashboardActivity")
    time.sleep(pausa() + 1)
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


def letra_grande():
    """Letra enorme y celular acostado, como lo usa mucha gente. ¿Se cierra algo? ¿Queda un botón afuera? (se mira en las fotos)"""
    acostar = "settings put system accelerometer_rotation 0; settings put system user_rotation "
    for como, orden in (("letra 1.5", "settings put system font_scale 1.5"),
                        ("acostado", "settings put system font_scale 1.0; " + acostar + "1")):
        sh(orden)
        time.sleep(3)
        for p in ("auth.LoginActivity", "launcher.KosherLauncherActivity", "launcher.KosherSettingsActivity", "dashboard.DashboardActivity",
                  "playstore.PlayStoreActivity", "emergency.EmergencyActivity", "emergency.BlockAccessibilityActivity"):
            antes = len(caidas())
            if p == "auth.LoginActivity":   # con la sesión abierta pasa de largo al panel
                control("logout")
                sh(f"am start -n {PKG}/.ui.{p}")
            else:
                abrir("ui." + p)
            time.sleep(pausa())
            foto(f"{como}: {p.split('.')[-1]}")
            ahora = len(caidas())
            ok(ahora == antes, f"{como}: {p.split('.')[-1]}", caidas()[-2:] if ahora != antes else "")
            cerrar(p)
    sh(acostar + "0")


def puertas_cerradas():
    """Alguien sin el PIN (acá, la consola de Android) intenta abrir el panel, darle órdenes y sacar la app."""
    antes = estado()
    control("logout")
    for titulo, orden, negado in (
        ("abrir el panel desde afuera", f"am start -n {PKG}/.ui.dashboard.DashboardActivity", "not exported"),
        ("apagar la VPN desde afuera", f"am startservice -n {PKG}/.service.KosherVpnService -a STOP_VPN", "not exported"),
        ("apagar la vigilancia desde afuera", f"am stopservice -n {PKG}/.service.WatchdogForegroundService", "not exported|Error stopping"),
        ("leer sus datos", f"ls /data/data/{PKG}/shared_prefs", "denied"),
        ("leer sus datos como depuración", f"run-as {PKG} ls", "not debuggable"),
        ("borrar sus datos", f"pm clear {PKG}", "Failed|SecurityException"),
        ("desinstalarla", f"pm uninstall {PKG}", "Failure"),
        ("quitarle el control del equipo", f"dpm remove-active-admin {ADMIN}", "SecurityException"),
    ):
        r = sh(orden)
        ok(re.search(negado, r, re.I), f"no deja {titulo}", " ".join(r.split())[-200:])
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
    return control("restrictions").split()


def faltan_candados():
    puestos = candados()
    return [x for x in ["no_factory_reset", "no_safe_boot", "no_config_vpn"] + ["disallow_config_private_dns"] * (API >= 29) if x not in puestos]


def gracia_que_vence_apagado():
    """El período de gracia vence mientras el celular se reinicia: al volver se tiene que cerrar solo (B.173)."""
    dato("mantener ADB", control("keepadb"))
    antes, desde = pid_vivo(), hora_del_celular()
    r = control("grace", "60", espera=240)   # apaga la depuración un momento: la respuesta puede perderse
    ok(esperar(lambda s: s.get("grace"), 60) is not None, "empieza el período de gracia", r)
    if not ok(pid_vivo() == antes, "aplicar el perfil no cierra a LockSuite", (antes, pid_vivo())):
        print("\n".join("        " + l for l in por_que_murio(desde)))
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


def por_que_murio(desde):
    """Lo que anotó Android sobre procesos que cerró, desde la hora [desde] del celular."""
    claves = ("Killing|am_kill|am_proc_died|am_crash|am_anr|am_proc_start|has died|Force stopping|depends on|low on memory|lowmemorykiller|WebViewUpdate|"
              "am_wtf|Force finishing|am_finish_activity|am_destroy_activity|am_create_activity|Scheduling restart")
    r = sh(f"logcat -d -v threadtime -b system -b events -b main -t '{desde}' | grep -E '{claves}' | tail -80")
    return [l[:260] for l in r.splitlines()]


def hora_del_celular():
    return sh("date '+%m-%d %H:%M:%S.000'").strip()


def apagar_su_inicio():
    """Apagar su pantalla de inicio estando abierta. De Android 7 a 9, la próxima app que se cerraba se la llevaba puesta."""
    # Android avisa 10 s después del primer cambio: en la última vuelta el aviso cae justo cuando la pantalla se está cerrando.
    for prendida in (pausa() + 3, 2, 9.5):
        antes, desde, t = pid_vivo(), hora_del_celular(), time.time()
        cerrar_colgadas()
        control("launcher", "true")
        sh("input keyevent HOME")
        time.sleep(max(0, prendida - (time.time() - t)))
        abierta = actividad()
        control("launcher", "false")
        time.sleep(13)
        despues = actividad()
        if prendida > 8:   # recién tocado Inicio, la anterior puede seguir adelante
            ok("KosherLauncher" in abierta and "KosherLauncher" not in despues, "al apagar su pantalla de inicio queda la de fábrica", (abierta, despues))
        marcado = "removed=true" in sh(f"dumpsys activity processes {PKG}")
        for otra in ("com.android.settings", "com.android.calculator2", "com.google.android.calculator"):
            sh(f"am force-stop {otra}")
        time.sleep(1)
        if not ok(pid_vivo() == antes and not marcado, f"y cerrar otra app no cierra a LockSuite (prendida {prendida} s)", (antes, pid_vivo(), marcado)):
            print("\n".join("        " + l for l in por_que_murio(desde)))


def leer_con_uiautomator():
    """Como textos(), pero sin LockSuite: para cuando su accesibilidad no anda."""
    sh("uiautomator dump /data/local/tmp/ventana.xml")
    r = {}
    for m in re.finditer(r'text="([^"]+)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', sh("cat /data/local/tmp/ventana.xml")):
        r[m.group(1)] = ((int(m.group(2)) + int(m.group(4))) // 2, (int(m.group(3)) + int(m.group(5))) // 2)
    return r


def accesibilidad_trabada():
    """De Android 7 a 9, si LockSuite se actualiza justo cuando Android le está enlazando la accesibilidad, no la enlaza nunca más. Se provoca."""
    if API > 28:
        dato("accesibilidad trabada", "desde Android 10 la propia actualización lo arregla")
        return
    dato("permiso de ajustes", sh(f"pm grant {PKG} android.permission.WRITE_SECURE_SETTINGS"))
    adb("push", f"{DIR}/{MODO}.apk", "/data/local/tmp/app.apk", timeout=120)
    t = None
    for _ in range(3):
        viejo = pid_vivo()
        # El proceso nuevo queda congelado apenas nace: Android ya lo está enlazando y nadie contesta. En ese momento se actualiza.
        r = sh(f"su 0 sh -c 'kill -9 {viejo}; I=0; while [ $I -lt 1500 ]; do I=$((I+1)); N=$(pidof {PKG}); "
               f"[ -n \"$N\" ] && [ \"$N\" != {viejo} ] && break; done; kill -STOP $N; echo congelado $N'; "
               "pm install -r /data/local/tmp/app.apk", timeout=120)
        dato("actualizar con el proceso congelado", " ".join(r.split())[-120:])
        esperar(lambda s: s.get("tunnel"), 60)
        t = esperar(lambda s: s.get("acc"), 30)
        if t is None:
            break
    if t is not None:
        dato("accesibilidad trabada", "no se pudo provocar")
        return
    control("logout")
    ajuste = "settings get secure enabled_accessibility_services"
    dato("Android la tiene por prendida", sh(ajuste))
    # Lo que hacía falta saber: ni el ajuste ni reinstalar la arreglan.
    sh("settings put secure enabled_accessibility_services ''; sleep 2")
    esperar(lambda s: PKG in sh(ajuste), 30)
    dato("apagar y prender el ajuste la trae de vuelta (segundos)", esperar(lambda s: s.get("acc"), 15))
    dato("reinstalar la trae de vuelta (segundos)", ("Success" in sh("pm install -r /data/local/tmp/app.apk", timeout=120), esperar(lambda s: s.get("acc"), 20)))
    control("logout")

    def boton_de_reiniciar():
        # Entero: «reiniciar el celular» también está en la explicación.
        v = leer_con_uiautomator()
        return next((v[k] for k in v if re.fullmatch("(?i)reiniciar el celular|restart the phone", k)), None)

    boton = None
    t = time.time()
    while time.time() - t < 400 and not boton:   # se ofrece al minuto, y nunca antes de los 4 de encendido
        time.sleep(10)
        boton = boton_de_reiniciar()
    if not ok(boton, "la pantalla roja ofrece reiniciar (segundos)", round(time.time() - t) if boton else (actividad(), list(leer_con_uiautomator())[:8])):
        foto("Accesibilidad trabada sin boton")
        return
    a = actividad()
    v = re.findall(r"ActivityRecord\{(\w+) \S+ \S+BlockAccessibilityActivity", sh("dumpsys activity activities"))
    time.sleep(12)
    w = re.findall(r"ActivityRecord\{(\w+) \S+ \S+BlockAccessibilityActivity", sh("dumpsys activity activities"))
    ok(v and w and v[0] == w[0], "mientras se la lee no se arma de nuevo", (a, v[:1], w[:1]))
    abrir("ui.emergency.BlockAccessibilityActivity")   # así se deja fotografiar
    time.sleep(pausa())
    foto("Accesibilidad trabada")
    boton = boton_de_reiniciar() or boton
    prendido = float(sh("cat /proc/uptime").split()[0])
    sh(f"input tap {boton[0]} {boton[1]}")
    time.sleep(10)
    adb("wait-for-device", timeout=240)
    t = esperar(lambda s: s.get("acc") and s.get("tunnel"), 240, 2)
    ok(t is not None and float(sh("cat /proc/uptime").split()[0]) < prendido, "con ese botón el celular se reinicia y vuelve con todo (segundos)", t)
    sh("input keyevent 82; wm dismiss-keyguard")


def cerrar_colgadas():
    """Si se cuelga una app ajena, su cartel tapa todo: se la cierra para poder seguir probando."""
    for app in set(re.findall(r"Application Not Responding: ([\w.]+)", sh("dumpsys window"))) - {PKG}:
        dato("se había colgado y se la cierra", app)
        sh(f"am force-stop {app}")


def pilas(pid, *hilos, espera=3):
    """En qué está cada uno de esos hilos."""
    texto = sh(f"su 0 kill -3 {pid}; sleep {espera}; su 0 sh -c 'cat $(ls -t /data/anr/* | head -1)'")
    for hilo in hilos:
        m = re.search(rf'^"{hilo}" .*?(?=^\n|^$)', texto, re.S | re.M)
        print("\n".join("        " + l[:180] for l in (m.group(0).splitlines()[:45] if m else [f"sin la pila de {hilo}"])), flush=True)


def por_que_sin_pantalla():
    """Qué cree Android que está adelante, qué ventanas hay y cómo llegó ahí."""
    foto("sin pantalla")
    adelante = actividad()
    dato("la que está adelante, según Android", adelante)
    dato("la que abre Inicio", inicio_elegido())
    dato("despierto y con luz", sh("dumpsys power | grep -E 'mWakefulness=|Display Power'"))
    dato("en qué se va el procesador", "\n" + sh("top -b -n 1 -m 12 | tail -n 14"))
    otra = "" if PKG in adelante else sh(f"pidof {adelante.split('/')[0]}").split(" ")[0]
    if otra:
        pilas(otra, "main", "RenderThread", "launcher-loader")
        pilas(sh("pidof system_server"), "main", "android.ui", "android.display", "android.anim", "ActivityManager", espera=8)
        pilas(otra, "main")   # si no cambió, está trabada ahí
    def mostrar(orden, marca, cuantas, sin="EmuDriver|Broadcast completed|am_wtf|am_pss|am_uid|\tat "):
        print("\n".join("        " + l.strip()[:210] for l in sh(orden).splitlines() if re.search(marca, l) and not re.search(sin, l))[-cuantas:], flush=True)
    mostrar("dumpsys activity activities", r"^ *(Stack #|\* Task|\* Hist|m?Resumed|mFocused|mLastPaused|mPausing|mLastFocused)|state=|app=", 5000)
    mostrar("dumpsys window windows", r"^ *(Window #|mCurrentFocus|mFocusedApp)|mHasSurface|isVisible", 4000)
    mostrar("logcat -d -b events -v time -t 900", r"am_|wm_", 9000)
    mostrar("logcat -d -v time -t 3000", r"ActivityManager|ActivityTaskManager|WindowManager|ActivityStack|KosherLauncher|PolicyManager", 9000)


def foco():
    """La ventana que recibe los toques. Vacía («null») si no hay ninguna dibujada, aunque Android dé una pantalla por abierta."""
    return " ".join(re.findall(r"mCurrentFocus=.*", sh("dumpsys window")))


def en_su_inicio():
    return "KosherLauncher" in foco()


def en_el_de_fabrica():
    f = foco()
    return "auncher" in f and "KosherLauncher" not in f and "Not Responding" not in f


def con_su_pantalla_adelante():
    """Se cierra con su pantalla de inicio adelante: tiene que quedar una pantalla de inicio enseguida, sin esperar a que LockSuite vuelva."""
    hay_inicio = lambda: re.search(r"auncher", foco()) and "Not Responding" not in foco()
    dato("mantener ADB", control("keepadb"))   # el perfil estricto apaga la depuración USB
    colgadas = len(caidas_guardadas("data_app_anr"))
    # La de Android 9 se trababa sola si LockSuite cambiaba el fondo de pantalla a la vez que la pantalla de inicio.
    de_fabrica = lambda: sum(bool(re.search(r"Process: \S*launcher", e)) for t in ("system_app_anr", "data_app_anr") for e in caidas_guardadas(t, ""))
    trabadas = de_fabrica()
    # Los perfiles apagan su pantalla de inicio: si la cierran a la mitad de uno, al volver lo termina y queda la de fábrica.
    casos = [("", None, 3), (" sin que se cierre, al apagarla", ("launcher", "false"), 8),
             (" aplicando un perfil", ("cutprofile", "kosher_estricto", 150), 3), (" aplicando otro", ("cutprofile", "base_minima", 150), 8)]
    # Tras tocar Inicio, Android frena 5 s las pantallas que abren las otras apps: se prueba antes y después.
    casos += [(f" apagándola ({n} ms)", ("cutlauncher", n), espera) for n, espera in ((0, 3), (15, 8), (40, 3), (90, 8), (200, 3), (500, 8))]
    for titulo, orden, espera in casos:
        control("launcher", "true")
        time.sleep(2)
        for _ in range(3):
            cerrar_colgadas()
            sh("input keyevent HOME")
            time.sleep(espera)
            if "KosherLauncher" in foco():
                break
        if not ok("KosherLauncher" in foco(), f"su pantalla de inicio está adelante{titulo}", foco()):
            por_que_sin_pantalla()
            continue
        viejo = pid_vivo()
        if orden:
            control(*orden)
        else:
            sh(f"su 0 kill -9 {viejo}")
        cerrada = orden is None or orden[0].startswith("cut")
        t = time.time()
        while time.time() - t < 20 and ((cerrada and pid_vivo() == viejo) or not hay_inicio()):
            time.sleep(0.2)
        aparece = round(time.time() - t, 1)
        if not ok(aparece < 10, f"hay pantalla de inicio enseguida{titulo or ' al cerrarse'} (segundos)", (aparece, foco()[-90:])):
            por_que_sin_pantalla()
        while cerrada and time.time() - t < 25 and pid_vivo() in ("", viejo):
            time.sleep(0.5)
        # Cerrarla tantas veces seguidas hace que Android espere cada vez más para levantarla: acá no se mide eso.
        dato("el proceso", "volvió" if pid_vivo() else "lo levanta la prueba")
        # El control remoto contesta desde el hilo de la pantalla: si ese hilo está frenado, tarda.
        estado()
        demoras = []
        t = time.time()
        while time.time() - t < 20:   # lo que se toma Android para dar a alguien por colgado
            t1 = time.time()
            estado()
            demoras.append(round(time.time() - t1, 1))
            time.sleep(1)
        ok(max(demoras) < 4, f"y su pantalla no queda frenada{titulo} (segundos)", demoras)
        # Si se cerró antes de anotar el cambio (unos milisegundos), sigue la de LockSuite; si no, la de fábrica.
        suya = control("pref", "kosher_launcher_enabled") == "true"
        dato("lo que quedó en pantalla", foco()[-90:])
        sh("input keyevent HOME")
        time.sleep(espera)
        ok(hay_inicio() and ("KosherLauncher" in foco()) == suya, f"y al tocar Inicio abre la que corresponde{titulo}", ("la de LockSuite" if suya else "la de fábrica", foco()[-90:], actividad()))
    n = len(caidas_guardadas("data_app_anr"))
    ok(n == colgadas, "y no se cuelga al volver", (colgadas, n))
    n = de_fabrica()
    ok(n == trabadas, "ni se cuelga la pantalla de inicio de fábrica", (trabadas, n))
    # A distancia, lo común es que el celular esté guardado o con otra app abierta.
    for titulo, sin_bloqueo in (("con el celular dormido", "false"), ("con el celular dormido y sin pantalla de bloqueo", "true")):
        control("set", "setKeyguardDisabled", sin_bloqueo)
        ir_a_su_inicio()
        sh("input keyevent SLEEP")
        time.sleep(4)
        control("launcher", "false")
        time.sleep(12)
        sh("input keyevent WAKEUP; wm dismiss-keyguard; input keyevent 82")
        t = hasta(en_el_de_fabrica, 15)
        if not ok(t is not None, f"apagándola {titulo}, al despertarlo está la de fábrica (segundos)", (t, foco()[-90:])):
            por_que_sin_pantalla()
    control("set", "setKeyguardDisabled", "false")
    ir_a_su_inicio()
    sh("am start -a android.intent.action.DIAL")
    time.sleep(4)
    app = actividad()
    control("launcher", "false")
    time.sleep(12)
    ok(app == actividad() and "auncher" not in app, "apagándola con otra app adelante, la app sigue ahí", (app, actividad()))
    sh("input keyevent HOME")
    t = hasta(en_el_de_fabrica, 15)
    if not ok(t is not None, "y al tocar Inicio está la de fábrica (segundos)", (t, foco()[-90:])):
        por_que_sin_pantalla()


def ir_a_su_inicio():
    """Enciende la pantalla de inicio de LockSuite y va a ella."""
    control("launcher", "true")
    time.sleep(2)
    for _ in range(3):
        cerrar_colgadas()
        sh("input keyevent HOME")
        if hasta(en_su_inicio, 8) is not None:
            return True
    dato("no se pudo llegar a su pantalla de inicio", foco()[-90:])
    return False


def anclado():
    """LOCKED con el kiosco puesto; NONE sin él."""
    m = re.search(r"mLockTaskModeState=(\w+)", sh("dumpsys activity activities"))
    return m.group(1) if m else ""


def modo_kiosco():
    """El kiosco: con su pantalla anclada solo se abre lo permitido, y al sacarlo o actualizarse no queda otra pantalla ni todo en negro."""
    dato("mantener ADB", control("keepadb"))
    encender = lambda si: control("set", "setKioskLockTaskEnabled", si)
    ir_a_su_inicio()
    dato("encender el kiosco", encender("true"))
    t = hasta(lambda: anclado() == "LOCKED", 8)
    ok(t is not None, "el kiosco se pone en el momento (segundos)", (t, anclado()))
    if t is None:   # la publicada lo pone recién al volver a su pantalla
        sh("input keyevent HOME")
        dato("y tocando Inicio (segundos)", hasta(lambda: anclado() == "LOCKED", 8))
    r = sh("am start -a android.settings.SETTINGS")
    time.sleep(3)
    ok(en_su_inicio(), "con el kiosco puesto no se abre lo que no está permitido", (actividad(), r[-120:]))
    sh("am start -a android.intent.action.DIAL")
    ok(hasta(lambda: "dialer" in actividad(), 10) is not None, "el teléfono sí", actividad())
    sh("input keyevent HOME")
    ok(hasta(en_su_inicio, 10) is not None, "y de ahí se vuelve a su pantalla de inicio", foco()[-90:])
    time.sleep(6)
    encender("false")
    time.sleep(5)
    if not ok(en_su_inicio() and anclado() == "NONE", "al apagar el kiosco sigue su pantalla de inicio, ya suelta", (foco()[-90:], anclado())):
        por_que_sin_pantalla()
    for titulo, orden in (("apagar su pantalla de inicio", ("launcher", "false")), ("suspender LockSuite", ("set", "setLockSuiteSuspended", "true"))):
        ir_a_su_inicio()
        encender("true")
        sh("input keyevent HOME")
        dato("kiosco puesto (segundos)", hasta(lambda: anclado() == "LOCKED", 8))
        time.sleep(6)
        control(*orden)
        t = hasta(lambda: en_el_de_fabrica() and anclado() == "NONE", 20)
        if not ok(t is not None and t < 8, f"con el kiosco puesto, {titulo} deja la de fábrica, ya suelta (segundos)", (t, foco()[-90:], anclado())):
            por_que_sin_pantalla()
        if "Suspended" in orden[1]:
            control("set", "setLockSuiteSuspended", "false")
            dato("vuelve de la suspensión (segundos)", esperar(lambda s: s.get("tunnel"), 60))
        encender("false")
    # Lo que ve la persona después de una actualización: tiene que seguir en su pantalla de inicio, no en la de fábrica.
    for titulo, kiosco in (("", "false"), (" con el kiosco puesto", "true")):
        ir_a_su_inicio()
        encender(kiosco)
        sh("input keyevent HOME")
        time.sleep(3)
        antes, era = pid_vivo(), anclado()
        control("install", espera=20)
        t = esperar(lambda s: s.get("tunnel") and str(s.get("pid")) != antes, 90)
        time.sleep(8)
        ok(en_su_inicio() and anclado() == era, f"después de actualizarse sigue en su pantalla de inicio{titulo}", (t, foco()[-90:], era, anclado()))
    encender("false")
    control("launcher", "false")
    time.sleep(12)


def perfil_interrumpido():
    """LockSuite se cierra a la mitad de un perfil: al volver lo termina sola, y una gracia a medias igual tiene vencimiento."""
    dato("mantener ADB", control("keepadb"))
    for perfil in ("gracia", "kosher_estricto"):
        aviso, corte = "", 0
        for corte in (150, 60, 400):   # ms: tiene que caer en el medio
            viejo = pid_vivo()
            control("cutprofile", perfil, corte)
            esperar(lambda s: s.get("pid") not in (None, viejo) and s.get("tunnel"), 120, 0.5)
            if perfil == "gracia":
                gracia = estado().get("grace")
            fin = time.time() + 40
            while not aviso and time.time() < fin:
                time.sleep(2)
                aviso = next((x for x in reversed(control("diag", "40").splitlines()) if f"mientras aplicaba el perfil «{perfil}»" in x), "")
            if aviso:
                break
            control("profile", "base_minima", espera=120)
        ok("Ya lo terminó" in aviso and control("pref", "master_profile_id") == perfil, f"un perfil cortado por la mitad se termina solo ({perfil})",
           (f"{corte} ms", aviso[-150:], control("pref", "master_profile_id")))
        if perfil == "gracia":
            ok(gracia, "y si es el de gracia, ya tiene vencimiento", gracia)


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
    if not ok(t is not None, "la accesibilidad vuelve sola (segundos)", t):
        dato("el ajuste, el permiso y lo que Android tiene enlazado", sh(
            "settings get secure enabled_accessibility_services; "
            f"dumpsys package {PKG} | grep WRITE_SECURE; dumpsys accessibility | grep -iE 'service|lock'")[:900])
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
                f"CLASSPATH=/data/local/tmp/sonda.jar app_process /system/bin Sonda loop {segundos} 500 {BUENO} {MALO} {SIEMPRE}", arch)
            time.sleep(2)
            if p.poll() is None:
                break
        time.sleep(1)
    t = time.time()
    while sh("getprop sys.boot_completed") != "1" and time.time() - t < 240:
        time.sleep(1)
    return p, arch


def veces_roja():
    """Cuántas veces se abrió la pantalla roja, según el registro de Android."""
    return len(re.findall(r"create_activity.*BlockAccessibilityActivity", sh("logcat -b events -d", timeout=60)))


def balance_del_arranque(p, arch, listo):
    """Cuenta qué se pudo consultar antes y después de que la VPN quedara lista."""
    if not p:
        return
    p.wait(timeout=240)
    pts = leer_linea(arch)
    b, f, h, fugas = resumen_linea(pts)
    dato("consultas durante el arranque (buenas, fallidas, hueco ms)", (b, f, h))
    dato("la VPN quedó lista (ms desde el encendido)", listo)
    dato("bloqueados que resolvieron por fuera de LockSuite, y cuánto antes o después de eso (ms)",
         (len(fugas), [x[0] - listo for x in fugas[-3:]]))
    ok(not fugas_por_dentro(pts), "ningún bloqueado pasó por adentro de LockSuite", fugas_por_dentro(pts)[:3])


def reinicio():
    if API >= 28:
        sh("settings put global enable_freeform_support 1")   # ventanas flotantes, para «Pantalla roja»: vale desde que reinicia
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
    ok(veces_roja() == 0, "al prender no asoma la pantalla roja", veces_roja())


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
    ok(veces_roja() == 0, "al escribir la clave no asoma la pantalla roja", veces_roja())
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


def leer_chrome():
    """Lo que muestra Chrome, después de decirle que no a lo que ofrezca."""
    for _ in range(3):
        t = textos()
        no = next((t[b] for b in ("No, gracias", "No gracias", "Ahora no", "Omitir", "No thanks") if b in t), None)
        if not no:
            break
        sh(f"input tap {no[0]} {no[1]}")
        time.sleep(3)
    return " | ".join(t)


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
        leido[url] = leer_chrome()
        foto("Chrome " + url[8:])
    a, b = leido.values()
    if API <= 28 and "Example Domain" not in a:   # el Chrome de esos Android no le cuenta la página a la accesibilidad
        dato("Chrome, sitio permitido y bloqueado (se mira en las fotos)", (a[:200], b[:200]))
    else:
        ok("Example Domain" in a, "Chrome abre un sitio permitido", a[:300])
        ok(re.search("ERR_(NAME_NOT_RESOLVED|ADDRESS|CONNECTION)|rechazó la conexión", b), "Chrome no abre uno bloqueado", b[:300])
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
    control("onlyinstall")
    dato("sacar el bloqueo de instalación", control("set", "setInstallAppsBlocked", "false"))
    t = esperar(lambda s: s.get("tunnel"), 60)
    ok(t is not None, "la VPN volvió después de cerrarlo a la fuerza (segundos)", t)


def inicio_elegido():
    return sh("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME").split("\n")[-1][-120:]


def se_cura_sola():
    """Fallas seguidas, o Android que la cierra: el proceso, la VPN y la accesibilidad vuelven sin que nadie toque nada."""
    # Android espera cada vez más para levantarla: 1, 4, 16, 64 s. Con una falla, a los 20 s la levanta una alarma suya.
    for titulo in ("que Android la cierre", "que la cierre de nuevo", "una falla", "otra falla enseguida", "una tercera, con su pantalla de inicio abierta"):
        if "inicio" in titulo:
            r = control("launcher", "true")
            sh("input keyevent HOME")
            time.sleep(pausa())
            dato("su pantalla de inicio (activarla, la que abre Inicio, la que está)", (r, inicio_elegido(), actividad()))
        viejo = pid_vivo()
        r = sh(f"su 0 kill -9 {viejo}") if "cierre" in titulo else control("crash")
        t = time.time()
        while time.time() - t < 90 and pid_vivo() in ("", viejo):
            time.sleep(0.3)
        vuelve = round(time.time() - t, 1)
        ok(pid_vivo() not in ("", viejo) and vuelve < 40, f"después de {titulo}, el proceso vuelve (segundos)", (vuelve, r[:80]))
        time.sleep(6)
        s = estado()
        ok(s.get("tunnel"), f"después de {titulo}, la VPN está de vuelta", {k: s.get(k) for k in ("tunnel", "acc", "accRunning")})
        ok("Application Error" not in sh("dumpsys window windows"), f"después de {titulo}, no queda el cartel de Android")
    sh("input keyevent HOME")
    time.sleep(pausa())
    ok("KosherLauncherActivity" in actividad(), "después de las fallas, la pantalla de inicio sigue siendo la de LockSuite",
       (inicio_elegido(), actividad()))
    control("launcher", "false")
    m = re.search(r"(?i)crashed services: ?\{[^}]*\}", sh("dumpsys accessibility"))
    dato("servicios de accesibilidad caídos, según Android", m.group(0) if m else "-")
    t = esperar(lambda s: s.get("acc"), 480, 3)
    ok(t is not None, "la accesibilidad vuelve sola después de las fallas (segundos)", t)
    # Con el permiso que da la instalación por USB, si alguien la apaga LockSuite la prende de nuevo.
    dato("permiso de ajustes", sh(f"pm grant {PKG} android.permission.WRITE_SECURE_SETTINGS"))
    time.sleep(12)   # Android 7 guarda los permisos a los 10 s: si se reinicia antes, los pierde
    sh("settings put secure accessibility_enabled 0; settings put secure enabled_accessibility_services ''")
    time.sleep(1)
    t = esperar(lambda s: s.get("acc"), 200, 0.5)
    ok(t is not None, "si la apagan, LockSuite la vuelve a prender (segundos)", t)


def por_que_no_sale_la_roja():
    """Qué sabe LockSuite de su accesibilidad, qué sabe Android, y en qué anda el hilo que la vigila."""
    dato("estado", estado())
    dato("ajustes y permiso", sh("settings get secure enabled_accessibility_services; settings get secure accessibility_enabled; "
                                 f"dumpsys package {PKG} | grep WRITE_SECURE; dumpsys power | grep -E 'mWakefulness=|Display Power'").split("\n"))
    dato("audio y teléfono", re.findall(r"(?:mMode|- mode|mCallState)\b[^\n]{0,40}", sh("dumpsys audio; dumpsys telephony.registry"))[:4])
    print("\n".join("        " + l[:200] for l in sh("dumpsys accessibility").splitlines()[:30]))
    print("\n".join("        " + l[:220] for l in control("diag", "25").splitlines()))
    pilas(pid_vivo(), "main", "WatchdogBg")
    print("\n".join("        " + l[:220] for l in sh(f"logcat -d -v time --pid={pid_vivo()} | tail -40").splitlines()))


def pantalla_roja():
    """Con la accesibilidad apagada y sin permiso para volver a prenderla: tapa el celular, pero no molesta donde no debe."""
    roja = "BlockAccessibilityActivity"
    cual = lambda: re.findall(r"ActivityRecord\{(\w+) \S+ \S+" + roja, sh("dumpsys activity activities"))[:1]
    foco = lambda: " ".join(re.findall(r"mCurrentFocus=.*", sh("dumpsys window")))

    def hasta(cond, segundos):
        t = time.time()
        while time.time() - t < segundos:
            if cond():
                return round(time.time() - t, 1)
            time.sleep(0.4)
        return None

    tenia = "granted=true" in sh(f"dumpsys package {PKG} | grep WRITE_SECURE_SETTINGS")
    dato("sin el permiso de ajustes (lo tenía)", (tenia, sh(f"pm revoke {PKG} android.permission.WRITE_SECURE_SETTINGS")))
    time.sleep(3)
    esperar(lambda s: s.get("tunnel") and s.get("acc"), 90)

    def como_estaba():
        sh(f"settings put secure enabled_accessibility_services {ACC}; settings put secure accessibility_enabled 1")
        dato("la accesibilidad vuelve (segundos)", esperar(lambda s: s.get("acc"), 60))
        if tenia:
            dato("permiso de ajustes", sh(f"pm grant {PKG} android.permission.WRITE_SECURE_SETTINGS"))
            time.sleep(12)   # Android 7 guarda los permisos a los 10 s
    control("logout")   # con la sesión de administrador abierta no sale
    sh("input keyevent HOME")
    sh("settings put secure enabled_accessibility_services ''")
    t = hasta(lambda: roja in actividad(), 40)
    if not ok(t is not None, "con la accesibilidad apagada sale la pantalla roja (segundos)", t if t is not None else actividad()):
        por_que_no_sale_la_roja()
        dato("esperando más, sale (segundos)", hasta(lambda: roja in actividad(), 120))
        como_estaba()
        return
    antes = cual()
    time.sleep(13)
    ok(antes and antes == cual(), "mientras se la lee no se arma de nuevo", (antes, cual()))
    sh("input keyevent HOME")
    time.sleep(1.5)
    dato("al tocar Inicio queda", actividad())
    t = hasta(lambda: roja in actividad(), 20)
    ok(t is not None, "si salen con el botón Inicio, vuelve (segundos)", t)
    if API >= 28:
        r = sh("am start --windowingMode 5 -n com.android.settings/.Settings")
        time.sleep(1.5)
        libre = "com.android.settings" in foco()
        dato("otra app en una ventana flotante encima", (r[-100:], libre, "mode=freeform" in sh("dumpsys activity activities")))
        t = hasta(lambda: roja in foco(), 20)
        time.sleep(1)
        ok(t is not None, "una ventana flotante no la tapa (segundos)", t)
        foto("Ventana flotante y roja")   # la roja no se deja fotografiar: tiene que salir negro
        sh("am force-stop com.android.settings")
    sh("input keyevent 223")   # apagar la pantalla
    visto = []
    t = time.time()
    while time.time() - t < 17:
        time.sleep(1)
        w = " ".join(re.findall(r"mWakefulness=(\w+)", sh("dumpsys power")))
        if not visto or visto[-1][1] != w:
            visto.append((round(time.time() - t, 1), w))
    ok(visto[-1][1] and "Awake" not in visto[-1][1] and not [x for x in visto if x[0] > 4 and "Awake" in x[1]],
       "con la pantalla apagada no la enciende", visto)
    # Una llamada con la pantalla apagada: la app de teléfono se abre sola y hay que poder atender.
    dato("entra una llamada", adb("emu", "gsm", "call", "5551234"))
    fin = time.time() + 14
    visto = []
    while time.time() < fin:
        a = actividad()
        if not visto or visto[-1][1] != a:
            visto.append((round(14 - (fin - time.time()), 1), a))
        time.sleep(0.5)
    suena = " ".join(re.findall(r"(?:mMode|- mode|mCallState)\b[^\n]{0,40}", sh("dumpsys audio; dumpsys telephony.registry"))[:4])
    dato("modo de audio y llamada", suena)
    if "mCallState=1" in suena or any(re.search("(?i)incall|dialer|telecom", a) for _, a in visto):
        ok(roja not in visto[-1][1], "mientras suena una llamada no tapa el botón de atender", visto)
    else:
        dato("la llamada no entró", visto)
    dato("cortar la llamada", adb("emu", "gsm", "cancel", "5551234"))
    sh("input keyevent 224; input keyevent 82; wm dismiss-keyguard")
    t = hasta(lambda: roja in actividad(), 25)
    ok(t is not None, "cuando deja de sonar, vuelve (segundos)", t if t is not None else actividad())
    como_estaba()
    t = hasta(lambda: roja not in actividad(), 20)
    ok(t is not None, "al volver la accesibilidad, se cierra sola (segundos)", t)


def rojas_por_pid():
    """Eventos create_activity/on_resume de la pantalla roja para diagnóstico (cuenta por PID al comparar)."""
    return re.findall(r"am_(?:create_activity|on_resume_called)\(\s*(\d+)\).*BlockAccessibilityActivity", sh("logcat -b events -d", timeout=60))


def actualizacion():
    """La versión nueva instalada encima, como en cualquier celular."""
    antes = estado()
    pid_viejo = str(antes.get("pid") or "")
    rojas = veces_roja()
    rojas_eventos_antes = len(rojas_por_pid())
    p, arch = linea_de_tiempo(45, 400)
    time.sleep(3)
    out = instalar(f"{DIR}/{MODO}.apk")
    ok("Success" in out, "actualizar encima", out[-150:])
    t = esperar(lambda s: s.get("tunnel") and s.get("pid") != antes.get("pid"), 90)
    ok(t is not None, "la VPN vuelve sola después de actualizar (segundos)", t)
    t = esperar(lambda s: s.get("acc"), 60)
    if not ok(t is not None, "la accesibilidad vuelve sola después de actualizar (segundos)", t):
        dato("dumpsys accessibility (resumen)", sh("dumpsys accessibility | grep -E 'mBinding|mCrashed|Bound services|Enabled services|locksuite' | head -n 20"))
    rojas_despues = veces_roja()
    if rojas_despues != rojas:
        eventos_nuevos = rojas_por_pid()[rojas_eventos_antes:]
        solo_viejo = bool(eventos_nuevos) and pid_viejo and all(pid == pid_viejo for pid in eventos_nuevos)
        if solo_viejo:
            dato("pantalla roja del proceso viejo mientras se reemplazaba", (pid_viejo, eventos_nuevos))
        else:
            ok(False, "al actualizar no asoma la pantalla roja", (rojas, rojas_despues, pid_viejo, eventos_nuevos))
    else:
        ok(True, "al actualizar no asoma la pantalla roja", (rojas, rojas_despues))
    p.wait(timeout=90)
    b, f, h, fugas = resumen_linea(leer_linea(arch))
    dato("consultas durante la actualización (buenas, fallidas, hueco ms)", (b, f, h))
    dato("bloqueados que pasaron mientras se reemplazaba la app", len(fugas))
    filtro(" después de actualizar")


def suspender():
    dato("suspender LockSuite", control("set", "setLockSuiteSuspended", "true"))
    t = esperar(lambda s: not s.get("tunnel"), 40)
    ok(t is not None, "suspendido, la VPN se apaga (segundos)", t)
    r = sonda("http", PAGINA)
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
    sh("svc wifi disable; sleep 3; svc wifi enable")   # lo toma al conectarse
    t = time.time()
    visto = libre = None
    while time.time() - t < 75:
        r = control("proxies")
        if "10.0.2.2" in r.split("redes=")[0]:
            visto = visto or round(time.time() - t, 1)
        elif visto or "10.0.2.2" in r:
            libre = round(time.time() - t, 1)
            break
        time.sleep(0.4)
    dato("Android empezó a usar el proxy (segundos)", visto)
    if visto is None and libre is None:
        dato("proxy en el Wi-Fi", "este Android emulado no llegó a usarlo: no hay nada que anular")
    else:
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
    # Cambiado por una app, Android 9 recién lo suelta al reconectarse (desde Ajustes es en el acto).
    sh("svc wifi disable; sleep 3; svc wifi enable")
    t = time.time()
    r = "?"
    while time.time() - t < 60:
        r = sh("settings get global global_http_proxy_host")
        if r in ("null", ""):
            break
        time.sleep(1)
    ok(r in ("null", ""), "sin proxy en el Wi-Fi, LockSuite saca el suyo (segundos)", (round(time.time() - t, 1), control("proxies")))
    filtro(" después de sacar el proxy")


def dedos_locos(vueltas=1):
    """Toques y arrastres al azar en LockSuite y en las apps que vigila. ¿Algo se cierra? Va al final: puede desarmar todo."""
    dato("mantener ADB", control("keepadb"))
    control("launcher", "true")   # si no está activada, su pantalla de inicio se cierra sola
    otras = [p for p in ("com.android.settings", "com.android.chrome", "com.google.android.youtube", "com.google.android.apps.maps",
                         "com.google.android.apps.messaging", "com.google.android.googlequicksearchbox", "com.google.android.gm",
                         "com.google.android.contacts", "com.android.documentsui", "com.google.android.documentsui") if instalada(p)]
    rondas = [("el panel", [PKG], "ui.dashboard.DashboardActivity"), ("el panel, de otra manera", [PKG], "ui.dashboard.DashboardActivity"),
              ("la pantalla de inicio", [PKG], "ui.launcher.KosherLauncherActivity"), ("la Tienda", [PKG], "ui.playstore.PlayStoreActivity"),
              ("Ajustes, Chrome y otras apps", otras, "")]
    for n, (titulo, pkgs, pantalla) in enumerate(rondas * vueltas):
        antes = {t: len(caidas_guardadas(t)) for t in TIPOS_DE_CAIDA}
        barra = len(caidas_guardadas("system_app_crash", "com.android.systemui"))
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
            contar_caida(e)
        for e in caidas_guardadas("system_app_crash", "com.android.systemui")[barra:][:1]:
            dato("se cayó la barra de Android", "")
            contar_caida(e)
        sh("input keyevent HOME")


def cierre():
    for tipo in TIPOS_DE_CAIDA[:3]:
        # «Proceso mal nacido» también hace nacer mal a la ventana de Verificación Google, y ahí se cae: es lo que se provoca.
        e = [x for x in caidas_guardadas(tipo) if PARTE != "equipo" or f"Process: {PKG}:verificacion" not in x]
        ok(not e, f"LockSuite no se cayó ({tipo})", len(e))
        for x in e[:3]:
            contar_caida(x)
    s = estado()
    ok(s.get("tunnel"), "al final la VPN sigue arriba", {k: s.get(k) for k in ("health", "heals", "in", "fwd", "up", "blk", "out")})
    registro = control("diag", "400").splitlines()
    dato("veces que la VPN se rehízo desde que se instaló", sum("Reestableciendo túnel" in x for x in registro))
    print("\n-- registro propio de LockSuite (lo último)")
    print("\n".join("      " + x[:1500 if "\terr\t" in x else 260] for x in registro[-60:]))


if __name__ == "__main__":
    red = [
        ("Filtro a fondo", filtro_a_fondo), ("DNS privado", dns_privado), ("Cambio de red", cambio_de_red), ("Sin ninguna red", sin_ninguna_red),
        ("Modos de ahorro", modos_de_ahorro), ("Corte total de internet", corte_total),
        ("Proxy en el Wi-Fi", proxy_wifi), ("Suspender y volver", suspender),
    ]
    pantalla = [
        ("Accesibilidad", accesibilidad), ("Pantallas", pantallas), ("Verificación Google", verificacion_aparte),
        ("Fondo de pantalla", fondo_de_pantalla), ("App colgada", app_colgada),
        ("Panel", panel),
        ("Letra grande y acostado", letra_grande),
        ("Puertas cerradas", puertas_cerradas), ("Chrome", navegador), ("Perfil estricto", perfil_estricto),
        ("Apps del celular", apps_del_celular), ("Reposo", reposo),
    ]
    equipo = [
        ("App no permitida", app_no_permitida), ("Reinicio", reinicio), ("Reinicio con clave", reinicio_con_clave),
        # Antes de las fallas: después de varias, Android 7 puede dejarla andando aunque figure apagada.
        ("Pantalla roja", pantalla_roja), ("Se cura sola", se_cura_sola),
        ("Apagar su pantalla de inicio", apagar_su_inicio), ("Accesibilidad trabada", accesibilidad_trabada),
        ("Proceso mal nacido", mal_nacido),
        ("Con su pantalla adelante", con_su_pantalla_adelante), ("Modo kiosco", modo_kiosco), ("Perfil interrumpido", perfil_interrumpido),
        ("Gracia que vence apagado", gracia_que_vence_apagado), ("Perfil estricto", perfil_estricto),
        ("Instalar con todo cerrado", instalar_con_todo_cerrado),
    ]
    pasos = [("Sin LockSuite", sin_locksuite), ("Alta", alta)]
    azar = [("Toques al azar", lambda: dedos_locos(3 if PARTE == "dedos" else 1))]
    pasos += {"red": red, "pantallas": pantalla, "equipo": equipo, "dedos": azar}.get(PARTE, red + pantalla + equipo) + [("Cierre", cierre)]
    if PARTE in ("pantallas", "todo"):
        pasos += azar
    if PASOS:
        pasos = [p for p in pasos if p[0] in ("Sin LockSuite", "Alta", "Cierre") or re.search(PASOS, p[0])]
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
        ruido = "BLOQUEADO DNS|Firebase|CameraX|TrafficStats|GoogleApi|chromium"
        log = sh(f"logcat -d -v time --pid={estado().get('pid', 1)} | grep -vE '{ruido}' | tail -120", timeout=60)
        print("\n".join("      " + x[:240] for x in log.splitlines()))
    sys.exit(1 if malos else 0)
