package com.ejemplo.locksuite.service

import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.ParcelFileDescriptor
import android.os.Build
import android.system.OsConstants
import com.ejemplo.locksuite.dns.isBlockRule
import com.ejemplo.locksuite.mdm.PerAppInternetBlockPolicy
import com.ejemplo.locksuite.mdm.WebViewBlockManager
import com.ejemplo.locksuite.mdm.WebViewPolicy
import com.ejemplo.locksuite.util.AdBlocker
import com.ejemplo.locksuite.util.DnsPacketParser
import com.ejemplo.locksuite.util.IpPacketParser
import com.ejemplo.locksuite.util.NetworkForwarder
import com.ejemplo.locksuite.util.PrefsHelper
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.RejectedExecutionException

class KosherVpnService : VpnService() {

    companion object {
        /**
         * Logs del camino caliente (un log POR PAQUETE). Dejar en `false` en producción.
         *
         * Antes había tres `Log.i` incondicionales dentro del bucle de lectura del túnel:
         * uno por cada paquete leído, otro por cada paquete descartado y otro por cada
         * paquete que no era DNS. Abrir cualquier app dispara decenas de consultas, y
         * `Log.i` no es gratis: arma el string (concatenación + boxing de los enteros) y
         * hace una escritura al buffer de logs del sistema. Eso corría en el ÚNICO hilo
         * que lee del túnel, así que cada milisegundo gastado ahí es un milisegundo en el
         * que ninguna app del equipo puede resolver un dominio. Al ser `const val false`,
         * R8 elimina los bloques enteros de la versión final: no queda ni la rama.
         */
        private const val VERBOSE = false

        /**
         * MTU del túnel. Se sube por encima de los 1500 habituales a propósito.
         *
         * Por acá pasa SOLO tráfico DNS (el túnel es dividido: únicamente se enrutan las
         * IP de los resolutores). Con MTU 1500, una respuesta DNS grande —DNSSEC, un
         * dominio con muchos registros, EDNS0 anunciando 4096— generaba un paquete de
         * respuesta más grande que la interfaz, que el kernel descarta en silencio: la
         * consulta se quedaba sin respuesta y la app reintentaba o daba error. El
         * síntoma es "hay sitios puntuales que no cargan" con el resto funcionando.
         * Subir el MTU no afecta a ningún otro tráfico porque ningún otro tráfico pasa
         * por acá. Si `establish()` lo rechaza en algún equipo, se cae a 1500.
         */
        private const val TUNNEL_MTU = 4000
        private const val TUNNEL_MTU_FALLBACK = 1500

        // ──────────────────────────────────────────────────────────────────────────
        // DIRECCIONES DEL TÚNEL — FUENTE ÚNICA DE VERDAD
        //
        // Estaban escritas a mano acá y OTRA VEZ en `NetworkForwarder.TUNNEL_ADDRESSES`.
        // Ese duplicado ya costó una caída de internet entera: la lista de exclusión del
        // resolutor de salida tenía `10.0.0.1` pero NO `fd00::1`, así que el filtro podía
        // terminar mandándose las consultas a sí mismo (B.18, causa 1). Ahora hay un solo
        // lugar y `NetworkForwarder` lo lee de acá. Si algún día se cambian estos valores,
        // se cambian una vez y las dos puntas quedan sincronizadas por construcción.
        //
        // ⚠️ LA MÁSCARA /32 (y /128 en IPv6) NO ES UN PROBLEMA, por más que un informe
        // haya dicho lo contrario. MEDIDO el 6/9/2026 sobre el equipo del dueño (Galaxy
        // A06, Android 16 / SDK 36): tras un arranque limpio el sistema instala LAS DIEZ
        // rutas IPv4 pedidas, `10.0.0.1/32` incluida, con esta misma configuración:
        //     10.0.0.1 dev tun0 table 1056 proto static scope link
        // O sea que Android NO exige que el destino de una ruta on-link pertenezca a la
        // subred de la interfaz. NO cambiar esto a /24: además de no arreglar nada,
        // `10.0.0.0/24` es uno de los rangos LAN domésticos más comunes que existen (el
        // gateway por omisión de varios ISP es literalmente `10.0.0.1`), y enrutar el /24
        // entero al túnel —que descarta todo lo que no sea UDP/53— dejaría sin internet a
        // los equipos conectados a esas redes.
        // ──────────────────────────────────────────────────────────────────────────
        const val TUNNEL_DNS_V4 = "10.0.0.1"
        const val TUNNEL_ADDR_V4 = "10.0.0.2"
        const val TUNNEL_DNS_V6 = "fd00::1"
        const val TUNNEL_ADDR_V6 = "fd00::2"

        /**
         * Espera entre tirar abajo el túnel y volver a levantarlo.
         *
         * ⚠️ ESTA CONSTANTE ES EL ARREGLO DE LA CAUSA RAÍZ DE "SE CAE EL INTERNET".
         * No bajarla a 0 "porque así es más rápido": ver el comentario largo de
         * `scheduleRestart()`, que explica qué se rompe exactamente.
         */
        private const val RESTART_SETTLE_MS = 2_000L

        /** Igual que la anterior, pero para una auto-reparación: se da más margen. */
        private const val HEAL_SETTLE_MS = 3_500L

        private const val NOTIFICATION_ID = 9002
        private const val NETWORK_RESTART_DEBOUNCE_MS = 8_000L

        @Volatile private var instance: KosherVpnService? = null

        @JvmStatic
        fun syncForegroundIfRunning() {
            instance?.syncForegroundFromPolicy(resetFallback = true)
        }

        @JvmStatic
        fun syncHotPolicyCacheNow() {
            instance?.refreshHotPolicyCache()
        }

        private val GIF_TOKENS = setOf("tenor", "giphy", "gboard-stickers")
        private val WILDCARD_V4: InetAddress = InetAddress.getByAddress(ByteArray(4))
        private val WILDCARD_V6: InetAddress = InetAddress.getByAddress(ByteArray(16))

        // Resolutores DNS públicos más comunes y endpoints IP conocidos de DoH/DoT.
        // Capturarlos en /32 y /128 envía por el túnel tanto UDP/53 directo como los
        // intentos DoH/DoT por IP literal (que se descartan al no ser UDP/53).
        internal val KNOWN_PUBLIC_DNS_V4 = listOf(
            "8.8.8.8", "8.8.4.4",                           // Google
            "1.1.1.1", "1.0.0.1",                           // Cloudflare
            "1.1.1.2", "1.0.0.2", "1.1.1.3", "1.0.0.3",     // Cloudflare Security / Family
            "9.9.9.9", "149.112.112.112",                   // Quad9
            "9.9.9.10", "149.112.112.10",                   // Quad9 Unsecured
            "9.9.9.11", "149.112.112.11",                   // Quad9 ECS
            "208.67.222.222", "208.67.220.220",             // OpenDNS
            "208.67.222.123", "208.67.220.123",             // OpenDNS FamilyShield
            "94.140.14.14", "94.140.15.15",                 // AdGuard DNS
            "94.140.14.15", "94.140.15.16",                 // AdGuard Family
            "94.140.14.140", "94.140.14.141",               // AdGuard Unfiltered
            "45.90.28.0", "45.90.30.0",                     // NextDNS
            "185.228.168.9", "185.228.169.9",               // CleanBrowsing Security
            "185.228.168.10", "185.228.169.11",             // CleanBrowsing Adult
            "185.228.168.168", "185.228.169.168",           // CleanBrowsing Family
            "194.242.2.2", "194.242.2.3", "194.242.2.4",    // Mullvad
            "76.76.2.0", "76.76.10.0",                      // ControlD Unfiltered
            "76.76.2.1", "76.76.10.1",                      // ControlD Malware
            "76.76.2.2", "76.76.10.2",                      // ControlD Ads/Trackers
            "223.5.5.5", "223.6.6.6"                        // AliDNS
        )
        internal val KNOWN_PUBLIC_DNS_V6 = listOf(
            "2001:4860:4860::8888", "2001:4860:4860::8844", // Google
            "2001:4860:4860::6464", "2001:4860:4860::64",   // Google DNS64
            "2606:4700:4700::1111", "2606:4700:4700::1001", // Cloudflare
            "2606:4700:4700::1112", "2606:4700:4700::1002", // Cloudflare Security
            "2606:4700:4700::1113", "2606:4700:4700::1003", // Cloudflare Family
            "2620:fe::fe", "2620:fe::9",                    // Quad9
            "2620:fe::10", "2620:fe::fe:10",                // Quad9 Unsecured
            "2620:fe::11", "2620:fe::fe:11",                // Quad9 ECS
            "2620:119:35::35", "2620:119:53::53",           // OpenDNS
            "2620:119:35::123", "2620:119:53::123",         // OpenDNS FamilyShield
            "2a10:50c0::ad1:ff", "2a10:50c0::ad2:ff",       // AdGuard DNS
            "2a10:50c0::bad1:ff", "2a10:50c0::bad2:ff",     // AdGuard Family
            "2a10:50c0::1:ff", "2a10:50c0::2:ff",           // AdGuard Unfiltered
            "2a07:a8c0::", "2a07:a8c1::",                   // NextDNS
            "2a0d:2a00:1::", "2a0d:2a00:2::",               // CleanBrowsing Security
            "2a0d:2a00:1::1", "2a0d:2a00:2::1",             // CleanBrowsing Adult
            "2a0d:2a00:1::2", "2a0d:2a00:2::2",             // CleanBrowsing Family
            "2a07:e340::2", "2a07:e340::3", "2a07:e340::4", // Mullvad
            "2606:1a40::", "2606:1a40:1::",                 // ControlD
            "2400:3200::1", "2400:3200:baba::1"             // AliDNS
        )

        // ──────────────────────────────────────────────────────────────────────────
        // ANDROID AUTO FUERA DEL TÚNEL  (23/9/2026 — B.87)
        //
        // SÍNTOMA. Con LockSuite activa, Android Auto no conecta con el auto: "Error de
        // comunicación 21 - Conectarse a una VPN podría impedir que se inicie Android Auto".
        // El error 21 es una falla GENÉRICA de comunicación con el auto (también la da un
        // cable malo); la frase de la VPN es la sospecha que agrega Android Auto al ver una.
        //
        // POR QUÉ (revisado el 23/9 contra reportes de usuarios de varias VPN, ver B.87).
        // Android Auto CON CABLE funciona con VPN: va por USB y no usa la red. El
        // INALÁMBRICO no: usa el Bluetooth solo para encontrar la Wi-Fi del auto, y después
        // todo pasa por esa Wi-Fi. Android Auto tiene que abrir sus sockets sobre esa red, y
        // una VPN sin `allowBypass()` —esta— no deja que las apps que cubre elijan otra red
        // (Javadoc de `allowBypass`: "it is not possible for apps to side-step the VPN").
        // Que este túnel solo capture DNS no cambia nada: es la VPN permanente del equipo
        // (always-on), así que cubre a TODAS las apps, Android Auto incluida.
        //
        // ARREGLO. Sacar Android Auto del túnel con `addDisallowedApplication`, igual que
        // se saca LockSuite. Según la documentación de Android, una app excluida "usa la
        // red como si la VPN no estuviera": puede usar la Wi-Fi del auto y la VPN deja de
        // ser su red (es lo mismo que hace que el `registerDefaultNetworkCallback` de
        // LockSuite vea la red física y no la VPN). Es la salida que se recomienda para
        // cualquier VPN ("split tunneling" excluyendo Android Auto).
        //
        // ⚠️ FUNCIONA PORQUE LA VPN VA SIN LOCKDOWN: `setAlwaysOnVpnPackage(..., false)` en
        // PolicyManager, y DISALLOW_CONFIG_VPN (base de los tres perfiles) impide prenderlo
        // desde Ajustes. En los reportes, excluir Android Auto NO alcanzó mientras estaba
        // prendido el "kill switch" (el lockdown de Android), y anduvo en el acto al
        // apagarlo. Si algún día se pasa a lockdown=true (B.4), hay que volver a probar
        // Android Auto: la salida documentada es el `lockdownAllowlist` de
        // `setAlwaysOnVpnPackage` (Android 10+), y habría que medir cómo se comporta.
        //
        // COSTO PARA EL FILTRO: prácticamente nulo. Se excluye SOLO la app Android Auto,
        // que no tiene navegador ni WebView. Las apps que se proyectan al auto (Maps,
        // Waze, Spotify, WhatsApp, el Asistente) corren en SUS procesos y siguen
        // filtradas exactamente igual.
        //
        // ⚠️ NO AGREGAR `com.google.android.gms` A ESTA LISTA, aunque un informe o un foro
        // diga que Android Auto la necesita. En ese proceso corre "Gestionar tu cuenta de
        // Google" (`com.google.android.gms.accountsettings`), con el historial de YouTube
        // y Mi Actividad adentro: excluirlo reabre B.43 entero. Tampoco `allowBypass()`:
        // dejaría a CUALQUIER app salir del filtro con solo atarse a la Wi-Fi.
        //
        // UN EQUIPO SIN ANDROID AUTO NO PIERDE EL FILTRO (verificado en el código de Android
        // el 23/9, porque si `establish()` fallara por esto el equipo quedaría sin filtro):
        //  · La documentación dice que `addDisallowedApplication` tira NameNotFoundException
        //    si la app no está: se atrapa abajo y se sigue.
        //  · En Android 36, `Builder.verifyApp()` ni siquiera mira el resultado, así que no
        //    tira: el nombre viaja tal cual en la configuración.
        //  · El sistema (`Vpn.getAppUid()`/`getAppsUids()` en AOSP) lo convierte a UID con
        //    su propia identidad (`clearCallingIdentity`), devuelve -1 si no existe y lo
        //    SALTEA. `establish()` no falla. Y como resuelve el sistema, la visibilidad de
        //    paquetes de Android 11+ no interfiere (igual el manifiesto tiene
        //    QUERY_ALL_PACKAGES).
        // Si Android Auto se instala DESPUÉS de levantado el túnel, queda excluida a más
        // tardar en el próximo reestablecimiento (cambio de red, reparación o reinicio).
        // En Android 10+ viene preinstalada, así que en la práctica ya está.
        // ──────────────────────────────────────────────────────────────────────────
        private val ANDROID_AUTO_PACKAGES = listOf(
            "com.google.android.projection.gearhead" // Android Auto
        )

        /**
         * ¿El túnel está realmente leyendo paquetes en este proceso?
         *
         * 2/9/2026 (batería). `BootReceiver.ensureVpnRunning()` llamaba a
         * `startForegroundService(KosherVpnService)` en CADA ciclo de 20 s del Watchdog
         * mientras alguna política pidiera la VPN — o sea siempre, en el uso normal. Cada
         * llamada es una transacción Binder contra ActivityManagerService y un
         * `onStartCommand` que termina en `startVpn()`, que a su vez toma `lifecycleLock`
         * y sale por el `if (running) return` de la línea 166. Trabajo tirado 4.320 veces
         * por día, en el proceso que además tiene el hilo lector del túnel.
         *
         * Este espejo del campo `running` deja que quien va a arrancar el servicio lo
         * consulte SIN pagar el IPC. Es un espejo y no la fuente de verdad: se actualiza
         * junto a `running`, y si el proceso muere vuelve a `false` solo al recargarse la
         * clase — nunca puede quedar diciendo "está arriba" después de un reinicio.
         */
        @Volatile
        var isTunnelRunning: Boolean = false

        /**
         * Caché en memoria de los paquetes soportados con bloqueo de internet activo (B.127).
         * Se invalida al modificar la política o recargar reglas sin reiniciar el túnel.
         */
        @Volatile
        private var perAppBlockedPackagesCache: Set<String>? = null
        private val installedAppsEpoch = java.util.concurrent.atomic.AtomicLong(0L)

        @JvmStatic
        fun invalidatePerAppInternetCache() {
            perAppBlockedPackagesCache = null
            installedAppsEpoch.incrementAndGet()
        }

        @JvmStatic
        fun invalidateInstalledAppsCache() {
            installedAppsEpoch.incrementAndGet()
            perAppBlockedPackagesCache = null
        }

        // ══════════════════════════════════════════════════════════════════════════
        // SALUD DEL TÚNEL  (6/9/2026 — ver B.49)
        //
        // POR QUÉ EXISTE ESTO. Hasta hoy, "¿el filtro está funcionando?" se respondía
        // con `isTunnelRunning`, que solo dice si el HILO está vivo. Y el hilo puede
        // estar perfectamente vivo, bloqueado en `read()`, sobre un túnel al que el
        // sistema no le enruta ni un paquete: eso es exactamente lo que se midió el
        // 6/9/2026 en el Galaxy A06 (las reglas de la red VPN apuntaban a la tabla de
        // rutas de un `tun0` anterior, que ya no existía y estaba vacía). Para el
        // usuario eso es "se cayó internet"; para LockSuite, todo verde.
        //
        // El síntoma tuvo CINCO causas distintas a lo largo del proyecto (B.18 ×2,
        // B.20, B.21, B.24) y todas rompían este mismo punto único. La sexta iba a
        // pasar igual. Por eso acá no se agrega un parche más: se agrega la MEDICIÓN
        // que faltaba, para que la séptima se detecte y se repare sola.
        //
        // COSTO: dos contadores atómicos —uno por paquete leído, otro por respuesta
        // escrita— y una comparación dentro del ciclo de 20 s que el Watchdog YA hace.
        // Cero hilos nuevos, cero despertares nuevos, cero llamadas al sistema nuevas.
        // ══════════════════════════════════════════════════════════════════════════

        /** Paquetes leídos del túnel desde que se estableció el actual. */
        val tunnelPacketsIn = java.util.concurrent.atomic.AtomicLong(0L)

        /** Consultas DNS UDP/53 reales leídas del túnel desde que se estableció el actual. */
        val tunnelDnsQueriesIn = java.util.concurrent.atomic.AtomicLong(0L)

        /** Consultas DNS reenviadas al upstream que concluyeron intento en el túnel actual. */
        val tunnelForwardedQueriesIn = java.util.concurrent.atomic.AtomicLong(0L)

        /** Respuestas DNS reales recibidas del upstream y escritas al túnel. */
        val tunnelUpstreamResponsesOut = java.util.concurrent.atomic.AtomicLong(0L)

        /** Respuestas locales de bloqueo (0.0.0.0 / :: / NODATA) escritas al túnel. */
        val tunnelBlockedResponsesOut = java.util.concurrent.atomic.AtomicLong(0L)

        /** Respuestas DNS totales escritas de vuelta al túnel (legado). */
        val tunnelResponsesOut = java.util.concurrent.atomic.AtomicLong(0L)

        /** `elapsedRealtime` en que el bucle empezó a leer de verdad. 0 = no está leyendo. */
        @Volatile
        var tunnelReadyAtMs: Long = 0L

        /** Auto-reparaciones hechas en esta vida del proceso. Se reporta al panel. */
        @Volatile
        var tunnelHeals: Int = 0

        @Volatile
        private var lastHealAtMs: Long = 0L

        const val HEALTH_OK = "OK"
        const val HEALTH_OFF = "APAGADO"
        const val HEALTH_UNKNOWN = "SIN_DATOS"
        const val HEALTH_NO_CAPTURE = "SIN_CAPTURA"
        const val HEALTH_NO_UPSTREAM = "SIN_SALIDA"

        /**
         * Cuánto se espera antes de creerle a "no entró ni un paquete".
         *
         * Con la pantalla encendida y una red validada, un Android normal resuelve
         * dominios todo el tiempo solo (chequeos de conectividad, FCM, sincronizaciones).
         * Dos minutos y medio sin UN SOLO paquete en esas condiciones no es un equipo
         * tranquilo: es un túnel que no está recibiendo tráfico.
         */
        private const val CAPTURE_GRACE_MS = 150_000L

        /** Entre auto-reparaciones. Evita un ciclo de reinicios si el problema es otro. */
        private const val HEAL_COOLDOWN_MS = 300_000L

        /** La llama `NetworkForwarder` al concluir cada intento de consulta hacia upstream. */
        @JvmStatic
        fun noteUpstreamQuery() {
            tunnelForwardedQueriesIn.incrementAndGet()
        }

        /** La llama `NetworkForwarder` cuando escribe una respuesta real de upstream al túnel. */
        @JvmStatic
        fun noteUpstreamResponse() {
            tunnelUpstreamResponsesOut.incrementAndGet()
            tunnelResponsesOut.incrementAndGet()
        }

        /** La llama `NetworkForwarder` cuando escribe una respuesta local de bloqueo al túnel. */
        @JvmStatic
        fun noteBlockedResponse() {
            tunnelBlockedResponsesOut.incrementAndGet()
            tunnelResponsesOut.incrementAndGet()
        }

        /** Alias de compatibilidad hacia atrás para `noteUpstreamResponse()`. */
        @JvmStatic
        fun noteTunnelResponse() {
            noteUpstreamResponse()
        }

        internal fun evaluateTunnelHealth(
            tunnelRunning: Boolean,
            readyAtMs: Long,
            nowElapsedMs: Long,
            screenOn: Boolean,
            hasPhysicalNetwork: Boolean,
            packetsIn: Long,
            forwardedQueriesIn: Long,
            upstreamResponsesOut: Long
        ): String {
            if (!tunnelRunning) return HEALTH_OFF
            if (readyAtMs == 0L) return HEALTH_UNKNOWN
            if (nowElapsedMs - readyAtMs < CAPTURE_GRACE_MS) return HEALTH_UNKNOWN
            if (!screenOn) return HEALTH_UNKNOWN
            if (!hasPhysicalNetwork) return HEALTH_UNKNOWN

            if (packetsIn == 0L) return HEALTH_NO_CAPTURE
            if (forwardedQueriesIn > 0L && upstreamResponsesOut == 0L) return HEALTH_NO_UPSTREAM
            return HEALTH_OK
        }

        /**
         * ¿Está el túnel realmente filtrando?
         *
         * Devuelve `HEALTH_UNKNOWN` siempre que la pregunta no se pueda contestar con
         * honestidad — túnel recién levantado, pantalla apagada (el equipo puede estar
         * en Doze sin resolver nada, y eso es normal), o sin ninguna red física validada
         * (sin red no hay consultas que capturar). Es a propósito: un falso positivo acá
         * cuesta un reinicio de túnel, y un reinicio de túnel es un par de segundos sin
         * resolver para TODO el equipo. Mejor callarse que adivinar.
         */
        @JvmStatic
        fun tunnelHealth(context: android.content.Context): String = evaluateTunnelHealth(
            tunnelRunning = isTunnelRunning,
            readyAtMs = tunnelReadyAtMs,
            nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
            screenOn = isScreenOn(context),
            hasPhysicalNetwork = hasValidatedPhysicalNetwork(context),
            packetsIn = tunnelPacketsIn.get(),
            forwardedQueriesIn = tunnelForwardedQueriesIn.get(),
            upstreamResponsesOut = tunnelUpstreamResponsesOut.get()
        )

        /**
         * Si el túnel está roto, se repara solo: mismo apagar-y-prender que el dueño
         * viene haciendo a mano desde hace meses, pero automático y con la espera que
         * hace falta para que el sistema libere la interfaz vieja (ver `scheduleRestart`).
         *
         * La llama el ciclo de 20 s del `WatchdogForegroundService`.
         */
        // ── VENTANA DESLIZANTE (22/9/2026, cierra la mitad de B.51) ──────────────
        //
        // `tunnelHealth()` mira contadores ACUMULADOS desde que se levantó el túnel: en
        // cuanto pasó UNA respuesta, queda en OK para siempre. O sea que un túnel que
        // anduvo y DESPUÉS se rompió —las consultas entran pero ninguna vuelve— no se
        // reparaba solo nunca: para el usuario, "se trabó el internet" hasta apagar y
        // prender. Esto mide lo mismo pero sobre los últimos WINDOW_MS: si en esa
        // ventana entraron al menos WINDOW_MIN_QUERIES consultas hacia upstream y NO salió
        // ninguna respuesta upstream, el camino de salida está roto AHORA. Los bloqueos
        // locales (0.0.0.0) NO cuentan como respuestas upstream sanas.
        private const val WINDOW_MS = 120_000L
        private const val WINDOW_MIN_QUERIES = 8L
        @Volatile private var windowStartAtMs = 0L
        @Volatile private var windowPacketsAtStart = 0L
        @Volatile private var windowResponsesAtStart = 0L

        internal fun evaluateWindowedUpstreamBroken(now: Long, inNow: Long, outNow: Long): Boolean {
            // Contadores que bajaron = túnel nuevo: la ventana arranca de cero.
            if (windowStartAtMs == 0L || inNow < windowPacketsAtStart || outNow < windowResponsesAtStart) {
                windowStartAtMs = now
                windowPacketsAtStart = inNow
                windowResponsesAtStart = outNow
                return false
            }
            if (now - windowStartAtMs < WINDOW_MS) return false
            val entraron = inNow - windowPacketsAtStart
            val salieron = outNow - windowResponsesAtStart
            windowStartAtMs = now
            windowPacketsAtStart = inNow
            windowResponsesAtStart = outNow
            return entraron >= WINDOW_MIN_QUERIES && salieron == 0L
        }

        private fun windowedUpstreamBroken(): Boolean = evaluateWindowedUpstreamBroken(
            now = android.os.SystemClock.elapsedRealtime(),
            inNow = tunnelForwardedQueriesIn.get(),
            outNow = tunnelUpstreamResponsesOut.get()
        )

        internal fun resetTelemetryForTest() {
            tunnelPacketsIn.set(0L)
            tunnelDnsQueriesIn.set(0L)
            tunnelForwardedQueriesIn.set(0L)
            tunnelUpstreamResponsesOut.set(0L)
            tunnelBlockedResponsesOut.set(0L)
            tunnelResponsesOut.set(0L)
            windowStartAtMs = 0L
            windowPacketsAtStart = 0L
            windowResponsesAtStart = 0L
            tunnelReadyAtMs = 0L
        }

        @JvmStatic
        fun healIfBroken(context: android.content.Context) {
            if (!isTunnelRunning) {
                windowStartAtMs = 0L
                return
            }
            val nowFast = android.os.SystemClock.elapsedRealtime()
            val readyAt = tunnelReadyAtMs
            if (readyAt == 0L || nowFast - readyAt < CAPTURE_GRACE_MS) {
                windowStartAtMs = 0L
                return
            }
            val pktIn = tunnelPacketsIn.get()
            val fwdIn = tunnelForwardedQueriesIn.get()
            val upOut = tunnelUpstreamResponsesOut.get()
            // Camino rápido sin IPC: si ya capturó paquetes y el upstream no está en cero,
            // solo comprobamos la ventana deslizante (y si falla, confirmamos pantalla/red con tunnelHealth).
            var health: String
            if (pktIn > 0L && (fwdIn == 0L || upOut > 0L)) {
                if (!windowedUpstreamBroken()) return
                health = tunnelHealth(context)
                if (health != HEALTH_OK) {
                    windowStartAtMs = 0L
                    return
                }
                health = HEALTH_NO_UPSTREAM
                windowStartAtMs = 0L
            } else {
                health = tunnelHealth(context)
                if (health != HEALTH_OK) {
                    windowStartAtMs = 0L
                } else if (windowedUpstreamBroken()) {
                    health = HEALTH_NO_UPSTREAM
                    windowStartAtMs = 0L
                }
            }
            if (health != HEALTH_NO_CAPTURE && health != HEALTH_NO_UPSTREAM) return

            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastHealAtMs < HEAL_COOLDOWN_MS) return
            lastHealAtMs = now
            tunnelHeals++

            android.util.Log.w(
                "KosherVPN",
                "Tunel en mal estado ($health): paquetes=${tunnelPacketsIn.get()} " +
                    "upstreamIn=${tunnelForwardedQueriesIn.get()} " +
                    "upstreamOut=${tunnelUpstreamResponsesOut.get()} " +
                    "bloqueadas=${tunnelBlockedResponsesOut.get()}. Auto-reparacion #$tunnelHeals."
            )
            try {
                val intent = Intent(context, KosherVpnService::class.java).apply {
                    action = "HEAL_VPN"
                }
                com.ejemplo.locksuite.util.ManagedServiceStarter.start(context, intent)
            } catch (e: Exception) {
                android.util.Log.w("KosherVPN", "No se pudo pedir la auto-reparacion: ${e.message}")
            }
        }

        /** `isInteractive` existe desde API 20 y el `minSdk` del proyecto es 24: sin ramas. */
        private fun isScreenOn(context: android.content.Context): Boolean = try {
            context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
        } catch (e: Exception) {
            false
        }

        /**
         * ¿Hay alguna red física (no VPN) que el sistema haya VALIDADO?
         *
         * Se descarta `TRANSPORT_VPN` a propósito y no se usa `cm.activeNetwork` a secas:
         * esa es justamente la trampa que causó la causa 1 de B.18.
         */
        private fun hasValidatedPhysicalNetwork(context: android.content.Context): Boolean = try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            var found = false
            if (cm != null) {
                @Suppress("DEPRECATION")
                for (net in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                    if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        found = true
                        break
                    }
                }
            }
            found
        } catch (e: Exception) {
            false
        }

        internal fun isEligiblePhysicalNetworkChange(
            hasCaps: Boolean,
            isVpnTransport: Boolean,
            handle: Long,
            lastHandle: Long
        ): Boolean {
            if (!hasCaps || isVpnTransport) return false
            if (handle == 0L || handle == lastHandle) return false
            return true
        }

        internal fun shouldTriggerTrailingRestart(
            targetHandle: Long,
            lastHandle: Long,
            livePhysicalHandle: Long
        ): Boolean {
            if (targetHandle == 0L || targetHandle == lastHandle) return false
            if (livePhysicalHandle != 0L &&
                (livePhysicalHandle == lastHandle || livePhysicalHandle != targetHandle)
            ) {
                return false
            }
            return true
        }
    }

    @Volatile private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile private var running = false
    @Volatile private var destroyed = false
    @Volatile private var promotedByFallback = false
    @Volatile private var activeMtu: Int = TUNNEL_MTU
    private val lifecycleLock = Any()
    private lateinit var connectivityManager: ConnectivityManager
    private var dnsExecutor: java.util.concurrent.ExecutorService? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastNetworkRestartAtMs: Long = 0L
    @Volatile private var pendingNetworkHandle: Long = 0L

    /** Para la espera entre bajar y subir el túnel. Ver `scheduleRestart()`. */
    private val restartHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Hasta cuándo hay un reestablecimiento en curso.
     *
     * Sin esto la espera de `scheduleRestart()` se puede saltear sola: durante esos
     * segundos `isTunnelRunning` vale `false`, así que si el ciclo de 20 s del Watchdog
     * cae justo en la ventana, `BootReceiver.ensureVpnRunning()` arranca el servicio y
     * el túnel se crea ANTES de tiempo — o sea, otra vez encima de la interfaz que se
     * está muriendo, que es exactamente el bug que la espera viene a evitar. Con la
     * marca, `startVpn()` se niega a arrancar mientras la espera esté corriendo.
     */
    @Volatile private var restartPendingUntilMs: Long = 0L

    private val pendingStart = Runnable {
        restartPendingUntilMs = 0L
        if (destroyed) return@Runnable
        try {
            startVpn()
        } catch (e: Exception) {
            android.util.Log.e("KosherVPN", "Fallo al reestablecer el tunel tras la espera: ${e.message}")
        }
    }

    private val trailingNetworkRestart = Runnable {
        val targetHandle = pendingNetworkHandle
        pendingNetworkHandle = 0L
        if (destroyed) return@Runnable
        val livePhysHandle = currentPhysicalNetworkHandle()
        if (!shouldTriggerTrailingRestart(targetHandle, lastNetworkHandle, livePhysHandle)) {
            return@Runnable
        }
        val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
        if (!isCurrentlyRunning) return@Runnable
        if (!com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(this)) return@Runnable
        android.util.Log.i("KosherVPN", "Aplicando reestablecimiento diferido tras ráfaga de cambios de red.")
        lastNetworkRestartAtMs = android.os.SystemClock.elapsedRealtime()
        lastNetworkHandle = targetHandle
        val transport = describePhysicalTransport(targetHandle)
        val reason = if (transport != null) {
            "cambio de conectividad ($transport, diferido)"
        } else {
            "cambio de conectividad (diferido)"
        }
        scheduleRestart(RESTART_SETTLE_MS, reason)
    }

    private fun isVpnOrUnknownNetwork(network: Network): Boolean {
        val caps = try {
            connectivityManager.getNetworkCapabilities(network)
        } catch (_: Exception) {
            null
        }
        return caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun currentPhysicalNetworkHandle(): Long {
        try {
            connectivityManager.activeNetwork?.let { active ->
                val caps = connectivityManager.getNetworkCapabilities(active)
                if (caps != null && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                    val h = active.networkHandle
                    if (h != 0L) return h
                }
            }
            var fallbackInternetHandle = 0L
            @Suppress("DEPRECATION")
            for (net in connectivityManager.allNetworks) {
                val caps = connectivityManager.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val h = net.networkHandle
                if (h == 0L) continue
                if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    return h
                }
                if (fallbackInternetHandle == 0L) {
                    fallbackInternetHandle = h
                }
            }
            return fallbackInternetHandle
        } catch (_: Exception) {
            return 0L
        }
    }

    private fun describePhysicalTransport(preferredHandle: Long): String? {
        return try {
            val active = connectivityManager.activeNetwork
            val activeCaps = active?.let { connectivityManager.getNetworkCapabilities(it) }
                ?.takeUnless { it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) }

            @Suppress("DEPRECATION")
            val byHandleCaps = if (preferredHandle != 0L) {
                connectivityManager.allNetworks
                    .firstOrNull { net ->
                        try { net.networkHandle == preferredHandle } catch (_: Exception) { false }
                    }
                    ?.let { connectivityManager.getNetworkCapabilities(it) }
                    ?.takeUnless { it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) }
            } else {
                null
            }

            @Suppress("DEPRECATION")
            val chosenCaps = byHandleCaps ?: activeCaps ?: connectivityManager.allNetworks
                .asSequence()
                .mapNotNull { connectivityManager.getNetworkCapabilities(it) }
                .firstOrNull { caps ->
                    !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) &&
                        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }

            chosenCaps?.let { NetworkForwarder.transportLabelForCaps(it) }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Identificador de la última red física vista. Sirve para NO reestablecer el túnel
     * cuando `onAvailable` se dispara por la misma red de siempre — pasa muy seguido
     * (revalidaciones, cambios de capacidades) y cada reestablecimiento innecesario es
     * un par de segundos sin poder resolver dominios.
     */
    @Volatile private var lastNetworkHandle: Long = 0L

    /** ¿Ya llegó el primer onAvailable desde que se registró el callback? */
    @Volatile private var firstDefaultNetworkSeen = false

    /**
     * Instancias caras que antes se construían en CADA consulta DNS. `PolicyManager`
     * resuelve el DevicePolicyManager y arma un ComponentName en su constructor, y
     * `getMdmPrefs` toca el gestor de SharedPreferences. Con una app abriéndose eso son
     * decenas de construcciones por segundo, en los hilos que tienen que responder DNS
     * rápido. Se leen igual siempre frescas: PolicyManager consulta las preferencias en
     * cada getter.
     */
    private val policyManager by lazy { com.ejemplo.locksuite.mdm.PolicyManager(applicationContext) }
    private val mdmPrefs by lazy { PrefsHelper.getMdmPrefs(applicationContext) }

    /**
     * ¿Hace falta averiguar qué app hizo cada consulta?
     *
     * Resolver el UID dueño del socket cuesta hasta cuatro llamadas al sistema por
     * consulta, y solo sirve si hay alguna regla POR APP configurada. Si no hay ninguna
     * —que es la configuración más común— el resultado se descarta igual y se aplica la
     * lista global. Se cachea con TTL corto para no releer preferencias por consulta.
     */
    @Volatile private var needsUidLookup = false
    @Volatile private var needsUidLookupAt = 0L
    @Volatile private var needsUidLookupEpoch = -1L
    @Volatile private var perAppCacheEpoch = -1L

    @Volatile private var cachedAdBlocking = false
    @Volatile private var cachedHageziDohBypass = com.ejemplo.locksuite.mdm.HageziListsPolicy.DEFAULT_DOH_BYPASS
    @Volatile private var cachedHageziNsfw = com.ejemplo.locksuite.mdm.HageziListsPolicy.DEFAULT_NSFW
    @Volatile private var cachedHageziGamblingFake = com.ejemplo.locksuite.mdm.HageziListsPolicy.DEFAULT_GAMBLING_FAKE
    @Volatile private var cachedGifsBlocked = false
    @Volatile private var cachedGoogleAccountWebBlocked = true
    @Volatile private var cachedGoogleAccountStrict = false
    @Volatile private var cachedMpOffersVpn = false
    @Volatile private var cachedPlayStoreNoImages = false
    @Volatile private var cachedMapsImagesBlocked = com.ejemplo.locksuite.mdm.MapsNoImagesPolicy.DEFAULT_ENABLED
    @Volatile private var cachedWaMediaStrict = com.ejemplo.locksuite.mdm.WhatsAppMediaPolicy.DEFAULT_STRICT
    @Volatile private var cachedWaMediaBalanced = com.ejemplo.locksuite.mdm.WhatsAppMediaPolicy.DEFAULT_BALANCED
    @Volatile private var cachedMlClipsBlocked = com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.DEFAULT_ENABLED
    @Volatile private var cachedSheinImagesBlocked = com.ejemplo.locksuite.mdm.ShopAppsNoImagesPolicy.DEFAULT_SHEIN
    @Volatile private var cachedAliExpressImagesBlocked = com.ejemplo.locksuite.mdm.ShopAppsNoImagesPolicy.DEFAULT_ALIEXPRESS
    @Volatile private var cachedSpotifyImagesBlocked = com.ejemplo.locksuite.mdm.SpotifyMediaPolicy.DEFAULT_ENABLED
    @Volatile private var cachedCookidooImagesBlocked = com.ejemplo.locksuite.mdm.CookidooMediaPolicy.DEFAULT_ENABLED
    @Volatile private var cachedZonapropImagesBlocked = com.ejemplo.locksuite.mdm.ZonapropMediaPolicy.DEFAULT_ENABLED
    @Volatile private var cachedMyHeritageImagesBlocked = com.ejemplo.locksuite.mdm.MyHeritageMediaPolicy.DEFAULT_ENABLED
    @Volatile private var cachedWaGroupLinksBlocked = com.ejemplo.locksuite.mdm.WhatsAppGroupLinkPolicy.DEFAULT_ENABLED
    @Volatile private var cachedSurgicalPlayActive = false
    private val validatedByNetworkHandle = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
    private var hotPrefsListenerRegistered = false
    private val hotPrefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        val isHageziKey = key == "global_ad_blocking" ||
            key == com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_DOH_BYPASS ||
            key == com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_NSFW ||
            key == com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_GAMBLING_FAKE
        if (key == null ||
            isHageziKey ||
            key == "block_gifs" ||
            key == "block_google_account_web" ||
            key == com.ejemplo.locksuite.mdm.GoogleAccountWebPolicy.KEY_MODE ||
            key == "mercadopago_block_offers_vpn" ||
            key == com.ejemplo.locksuite.mdm.PlayStoreOpenModePolicy.PREF_KEY ||
            key == com.ejemplo.locksuite.mdm.MapsNoImagesPolicy.PREF_KEY ||
            key == com.ejemplo.locksuite.mdm.WhatsAppMediaPolicy.PREF_STRICT ||
            key == com.ejemplo.locksuite.mdm.WhatsAppMediaPolicy.PREF_BALANCED ||
            key == com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.PREF_KEY ||
            key == com.ejemplo.locksuite.mdm.ShopAppsNoImagesPolicy.PREF_SHEIN ||
            key == com.ejemplo.locksuite.mdm.ShopAppsNoImagesPolicy.PREF_ALIEXPRESS ||
            key == com.ejemplo.locksuite.mdm.SpotifyMediaPolicy.PREF_KEY ||
            key == com.ejemplo.locksuite.mdm.CookidooMediaPolicy.PREF_KEY ||
            key == com.ejemplo.locksuite.mdm.ZonapropMediaPolicy.PREF_KEY ||
            key == com.ejemplo.locksuite.mdm.MyHeritageMediaPolicy.PREF_KEY ||
            key == com.ejemplo.locksuite.mdm.WhatsAppGroupLinkPolicy.PREF_KEY ||
            key == "surgical_play_active" ||
            key == "play_store_mode" ||
            key == "locksuite_suspended"
        ) {
            refreshHotPolicyCache()
            if (isHageziKey || key == null) {
                AdBlocker.reloadAsync(applicationContext)
            }
        }
    }

    private fun refreshHotPolicyCache() {
        try {
            cachedAdBlocking = mdmPrefs.getBoolean("global_ad_blocking", false)
            cachedHageziDohBypass = mdmPrefs.getBoolean(
                com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_DOH_BYPASS,
                com.ejemplo.locksuite.mdm.HageziListsPolicy.DEFAULT_DOH_BYPASS
            )
            cachedHageziNsfw = mdmPrefs.getBoolean(
                com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_NSFW,
                com.ejemplo.locksuite.mdm.HageziListsPolicy.DEFAULT_NSFW
            )
            cachedHageziGamblingFake = mdmPrefs.getBoolean(
                com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_GAMBLING_FAKE,
                com.ejemplo.locksuite.mdm.HageziListsPolicy.DEFAULT_GAMBLING_FAKE
            )
            cachedGifsBlocked = mdmPrefs.getBoolean("block_gifs", false)
            cachedGoogleAccountWebBlocked = mdmPrefs.getBoolean("block_google_account_web", true)
            cachedGoogleAccountStrict = com.ejemplo.locksuite.mdm.GoogleAccountWebPolicy.isStrict(
                mdmPrefs.getString(
                    com.ejemplo.locksuite.mdm.GoogleAccountWebPolicy.KEY_MODE,
                    com.ejemplo.locksuite.mdm.GoogleAccountWebPolicy.MODE_NORMAL
                )
            )
            cachedMpOffersVpn = policyManager.isMercadoPagoBlockOffersVpnEnabled()
            cachedPlayStoreNoImages = policyManager.isPlayStoreOpenNoImagesEffective()
            cachedMapsImagesBlocked = policyManager.isMapsImagesBlockedEffective()
            cachedWaMediaStrict = policyManager.isWhatsAppMediaStrictBlocked()
            cachedWaMediaBalanced = policyManager.isWhatsAppMediaBalancedBlocked()
            cachedMlClipsBlocked = policyManager.isMercadoLibreClipsBlocked()
            cachedSheinImagesBlocked = policyManager.isSheinImagesBlockedEffective()
            cachedAliExpressImagesBlocked = policyManager.isAliExpressImagesBlockedEffective()
            cachedSpotifyImagesBlocked = policyManager.isSpotifyImagesBlockedEffective()
            cachedCookidooImagesBlocked = policyManager.isCookidooImagesBlockedEffective()
            cachedZonapropImagesBlocked = policyManager.isZonapropImagesBlockedEffective()
            cachedMyHeritageImagesBlocked = policyManager.isMyHeritageImagesBlockedEffective()
            cachedWaGroupLinksBlocked = policyManager.isWhatsAppGroupLinksBlockedEffective()
            cachedSurgicalPlayActive = com.ejemplo.locksuite.util.PlayStoreSurgicalManager.isActive(this)
        } catch (_: Exception) { }
    }

    private fun isPackageInstalled(pkg: String): Boolean = try {
        packageManager.getApplicationInfo(pkg, 0)
        true
    } catch (_: Exception) {
        false
    }

    private fun activePerAppInternetBlocked(): Set<String> {
        val curEpoch = installedAppsEpoch.get()
        val cached = perAppBlockedPackagesCache
        if (cached != null && perAppCacheEpoch == curEpoch) return cached
        val fresh = try {
            policyManager.getPerAppInternetBlockedPackages()
                .filterTo(LinkedHashSet()) { isPackageInstalled(it) }
        } catch (e: Exception) {
            emptySet()
        }
        perAppCacheEpoch = curEpoch
        perAppBlockedPackagesCache = fresh
        return fresh
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 7/11/2026 (B.112): la VPN siempre activa la arranca el sistema al desbloquear; si el
        // proceso nació bloqueado, completar la inicialización. Ver LockSuiteApplication.
        com.ejemplo.locksuite.LockSuiteApplication.ensureUnlockedInit(this, "VPN creada")
        val policyEnabled = com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.isEnabled(this)
        val pendingFg = com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.consumePendingForegroundStart(
            KosherVpnService::class.java.name
        )
        promotedByFallback = !policyEnabled && pendingFg
        if (policyEnabled || pendingFg) {
            ensureForeground()
        }
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        refreshHotPolicyCache()
        if (!hotPrefsListenerRegistered) {
            try {
                mdmPrefs.registerOnSharedPreferenceChangeListener(hotPrefsListener)
                hotPrefsListenerRegistered = true
            } catch (_: Exception) { }
        }
        // Cargar la lista de bloqueo de anuncios de forma asíncrona al iniciar
        AdBlocker.loadAsync(applicationContext)
        // Detectar cambios de red (Wi-Fi <-> datos moviles) para reestablecer
        // el tunel proactivamente; ver registerNetworkWatcher() mas abajo.
        registerNetworkWatcher()
    }

    private fun ensureForeground() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) { }
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) { }
        try {
            getSystemService(android.app.NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (_: Exception) { }
    }

    /**
     * Decide entre promover a primer plano (notificación persistente) o correr en modo
     * silencioso según `persistentNotificationsEnabled` y el estado de fallback del llamador.
     */
    fun syncForegroundFromPolicy(resetFallback: Boolean = false) {
        if (resetFallback) promotedByFallback = false
        val policyEnabled = com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.isEnabled(this)
        when (com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.computeForegroundAction(
            policyEnabled = policyEnabled,
            requiredByCallerFallback = promotedByFallback
        )) {
            com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.ForegroundAction.PROMOTE_FOREGROUND -> {
                ensureForeground()
            }
            com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.ForegroundAction.RUN_BACKGROUND_REMOVE_NOTIFICATION -> {
                stopForegroundCompat()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && intent.action != android.net.VpnService.SERVICE_INTERFACE &&
            !com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.isActionSync(intent)
        ) {
            promotedByFallback = intent.getBooleanExtra(
                com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.EXTRA_REQUIRE_FOREGROUND,
                false
            )
        } else if (intent?.action == android.net.VpnService.SERVICE_INTERFACE) {
            promotedByFallback = false
        }
        syncForegroundFromPolicy()
        val action = intent?.action
        // 19/11/2026 (B.125, T2.2): quién arrancó este proceso (el sistema por VPN siempre
        // activa, un reinicio START_STICKY, o un pedido nuestro).
        com.ejemplo.locksuite.diag.DiagLog.firstEntry(
            when {
                intent == null -> "reinicio START_STICKY de la VPN"
                action == android.net.VpnService.SERVICE_INTERFACE -> "VPN siempre activa (sistema)"
                else -> "inicio de la VPN"
            }
        )
        if (intent == null && !com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(this)) {
            android.util.Log.i("KosherVPN", "Reinicio START_STICKY ignorado: ninguna política requiere la VPN.")
            stopVpn()
            stopSelf()
            return START_NOT_STICKY
        }
        if (action == "STOP_VPN") {
            stopVpn()
            stopSelf()
            return START_NOT_STICKY
        } else if (action == "RELOAD_RULES") {
            // 6/9/2026 (B.49). Antes esto era un RESTART_VPN: cada vez que el
            // administrador tocaba UNA regla DNS se tiraba abajo el túnel entero y se
            // volvía a levantar. Rehacer el túnel para recargar un Trie que se lee en
            // memoria en cada consulta no aporta nada, y sí paga el precio completo:
            // unos segundos en los que NINGUNA app del equipo puede resolver un dominio,
            // más el riesgo de dejar la red VPN apuntando a la tabla de rutas del túnel
            // viejo (ver scheduleRestart()). Era, además, el disparador más frecuente de
            // los tres, y el que más chances tenía de saltar mientras alguien configuraba.
            val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
            if (isCurrentlyRunning) {
                try {
                    com.ejemplo.locksuite.LockSuiteApplication.domainRuleManager.loadRules()
                    com.ejemplo.locksuite.mdm.WhitelistManager(applicationContext).reload()
                    invalidatePerAppInternetCache()
                    refreshHotPolicyCache()
                    AdBlocker.loadAsync(applicationContext)
                    android.util.Log.i("KosherVPN", "Reglas DNS recargadas en caliente (sin rehacer el tunel).")
                } catch (e: Exception) {
                    android.util.Log.w("KosherVPN", "No se pudieron recargar reglas DNS: ${e.message}")
                }
            } else {
                startVpn()
            }
        } else if (action == "HEAL_VPN") {
            val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
            if (isCurrentlyRunning) {
                scheduleRestart(HEAL_SETTLE_MS, "auto-reparacion por tunel sin trafico")
            } else {
                startVpn()
            }
        } else if (action == "RESTART_VPN") {
            val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
            if (isCurrentlyRunning) {
                scheduleRestart(RESTART_SETTLE_MS, "reinicio pedido explicitamente")
            } else {
                startVpn()
            }
        } else {
            startVpn()
        }
        return START_STICKY
    }

    private fun buildNotification(): android.app.Notification {
        val channelId = "locksuite_vpn_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "Servicio de VPN Kosher",
                android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Filtro de seguridad DNS de LockSuite"
                setShowBadge(false)
            }
            val manager = getSystemService(android.app.NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
        return androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setContentTitle("Filtro de Contenido LockSuite")
            .setContentText("Filtrando conexiones a internet.")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    private fun startVpn() {
        synchronized(lifecycleLock) {
            if (destroyed || running) return
        }
        // Hay un reestablecimiento con espera en curso: no adelantarse. Ver
        // `restartPendingUntilMs` y el comentario largo de `scheduleRestart()`.
        val pendingUntil = restartPendingUntilMs
        if (pendingUntil != 0L && android.os.SystemClock.elapsedRealtime() < pendingUntil) {
            android.util.Log.i(
                "KosherVPN",
                "Arranque ignorado: hay un reestablecimiento en curso esperando que se " +
                    "libere la interfaz anterior."
            )
            return
        }
        try {
            syncForegroundFromPolicy()

            // Recargar reglas DNS, lista blanca, bloqueo por app y adblocker desde SharedPrefs al (re)iniciar la VPN
            try {
                com.ejemplo.locksuite.LockSuiteApplication.domainRuleManager.loadRules()
                com.ejemplo.locksuite.mdm.WhitelistManager(applicationContext).reload()
                invalidatePerAppInternetCache()
                refreshHotPolicyCache()
                AdBlocker.loadAsync(applicationContext)
            } catch (e: Exception) {
                android.util.Log.w("KosherVPN", "No se pudieron recargar reglas DNS: ${e.message}")
            }

            // Desactivar DNS privado para evitar que Android envíe consultas cifradas por TCP 853 saltándose la VPN
            try {
                policyManager.disablePrivateDns()
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // El resolutor de salida se vuelve a calcular al establecer el túnel: la red
            // pudo haber cambiado desde la última vez, y quedarse con un DNS viejo es la
            // forma más rápida de dejar el equipo sin resolver nada.
            NetworkForwarder.invalidateUpstreamCache()

            // Revalidar antes de llamar a establish() por si onDestroy() corrió en paralelo.
            synchronized(lifecycleLock) {
                if (destroyed || running) return
            }

            // Se intenta primero con el MTU grande y, SI Y SOLO SI el sistema lo
            // rechaza, se rehace el túnel con 1500. Sin este reintento, un equipo que no
            // aceptara el MTU grande devolvería null en establish() y se quedaría
            // directamente SIN FILTRO — mucho peor que perder alguna respuesta DNS
            // grande. Vale la pena el par de líneas.
            var establishedMtu = TUNNEL_MTU
            var establishedInterface = try {
                buildTunnel(TUNNEL_MTU).establish()
            } catch (e: Exception) {
                android.util.Log.w("KosherVPN", "establish() con MTU $TUNNEL_MTU lanzó: ${e.message}")
                null
            }
            if (establishedInterface == null) {
                android.util.Log.w(
                    "KosherVPN",
                    "El sistema no aceptó el túnel con MTU $TUNNEL_MTU; reintentando con $TUNNEL_MTU_FALLBACK."
                )
                establishedMtu = TUNNEL_MTU_FALLBACK
                establishedInterface = try {
                    buildTunnel(TUNNEL_MTU_FALLBACK).establish()
                } catch (e: Exception) {
                    android.util.Log.w("KosherVPN", "establish() con MTU $TUNNEL_MTU_FALLBACK lanzó: ${e.message}")
                    null
                }
            }
            if (establishedInterface == null) {
                android.util.Log.e("KosherVPN", "Android did not authorize the VPN interface; filter not started.")
                com.ejemplo.locksuite.diag.DiagLog.e("vpn", "Android no autorizó la interfaz VPN: el filtro DNS NO arrancó")
                // ARREGLO 1/9/2026 (V-7): si el túnel no levanta, el arranque protegido se
                // entera recién cuando vence su techo de 120 s — dos minutos sin internet
                // evitables. Acá ya sabemos que no va a haber filtro.
                try {
                    com.ejemplo.locksuite.util.BootGate.release(applicationContext, "el sistema no autorizo el tunel")
                } catch (ignored: Exception) { }
                stopForegroundCompat()
                stopSelf()
                return
            }

            // ──────────────────────────────────────────────────────────────────
            // EL POOL QUE RESUELVE LAS CONSULTAS
            //
            // ⚠️ SEGUNDA CAUSA DEL SÍNTOMA "SE CAE INTERNET ENTERO".
            //
            // Antes este pool usaba `CallerRunsPolicy`: cuando la cola se llenaba, la
            // consulta la ejecutaba EL HILO QUE LLAMÓ. Y el que llama es el único hilo
            // que lee del túnel. O sea que ante una ráfaga —abrir una app que consulta
            // treinta dominios de golpe, o una red lenta— el hilo lector se ponía a
            // esperar una respuesta de red de hasta 3,5 segundos y DEJABA DE LEER el
            // túnel. Mientras tanto ninguna consulta de ninguna app del equipo entraba
            // al filtro. Se realimenta solo: la cola sigue llena, el lector vuelve a
            // frenarse, y el equipo queda "sin internet" hasta que algo lo destraba.
            //
            // Ahora el lector NUNCA se bloquea. Pool fijo de 8 hilos con expiración por
            // inactividad (`allowCoreThreadTimeOut(true)`) y cola acotada con
            // `DiscardPolicy`: el cliente DNS reintenta por protocolo en ~1 s sin
            // congelar el lector ni mantener 8 hilos fijos en reposo.
            // ──────────────────────────────────────────────────────────────────
            val newExecutor = java.util.concurrent.ThreadPoolExecutor(
                8, 8, 30L, java.util.concurrent.TimeUnit.SECONDS,
                java.util.concurrent.ArrayBlockingQueue(256),
                java.util.concurrent.ThreadPoolExecutor.DiscardPolicy()
            ).apply {
                allowCoreThreadTimeOut(true)
            }

            var abortedByLifecycle = false
            synchronized(lifecycleLock) {
                if (destroyed || running) {
                    abortedByLifecycle = true
                } else {
                    vpnInterface = establishedInterface
                    dnsExecutor = newExecutor
                    activeMtu = establishedMtu
                    running = true
                    isTunnelRunning = true
                }
            }
            if (abortedByLifecycle) {
                try { newExecutor.shutdownNow() } catch (_: Exception) { }
                try { establishedInterface.close() } catch (_: Exception) { }
                return
            }

            val establishedPhysHandle = currentPhysicalNetworkHandle()
            if (establishedPhysHandle != 0L) {
                lastNetworkHandle = establishedPhysHandle
                firstDefaultNetworkSeen = true
            }
            restartHandler.removeCallbacks(trailingNetworkRestart)
            pendingNetworkHandle = 0L
            lastNetworkRestartAtMs = android.os.SystemClock.elapsedRealtime()
            Thread({ runFilterLoop(establishedInterface, newExecutor, establishedMtu) }, "LockSuiteDnsFilter").start()
            android.util.Log.i("KosherVPN", "Servicio VPN iniciado exitosamente (MTU=$establishedMtu).")
            com.ejemplo.locksuite.diag.DiagLog.i("vpn", "Túnel DNS establecido (MTU=$establishedMtu)")
        } catch (e: Exception) {
            android.util.Log.e("KosherVPN", "Error al iniciar VPN: ${e.message}")
            com.ejemplo.locksuite.diag.DiagLog.e("vpn", "Error al iniciar la VPN", e)
            try {
                com.ejemplo.locksuite.util.BootGate.release(applicationContext, "error al iniciar la VPN")
            } catch (_: Exception) { }
            stopVpn()
            stopSelf()
        }
    }

    /**
     * Arma el túnel dividido con el MTU indicado. Extraído a una función porque hay que
     * poder construirlo dos veces (ver el reintento de MTU en startVpn()): un
     * `VpnService.Builder` no se puede reutilizar después de un `establish()` fallido.
     */
    private fun buildTunnel(mtu: Int): Builder {
        val builder = Builder()
            .setSession("Filtro Kosher DNS")
            .addAddress(TUNNEL_ADDR_V4, 32)
            .addDnsServer(TUNNEL_DNS_V4)
            .addRoute(TUNNEL_DNS_V4, 32) // Captura todas las consultas dirigidas al DNS virtual IPv4
            .addAddress(TUNNEL_ADDR_V6, 128)
            .addDnsServer(TUNNEL_DNS_V6)
            .addRoute(TUNNEL_DNS_V6, 128) // Captura todas las consultas dirigidas al DNS virtual IPv6
            .setBlocking(true)
            .setMtu(mtu)

        // Capturar también consultas dirigidas directo a resolutores públicos conocidos
        // (ver comentario en la declaración de KNOWN_PUBLIC_DNS_V4/V6 más arriba).
        KNOWN_PUBLIC_DNS_V4.forEach { dns ->
            try {
                builder.addRoute(dns, 32)
            } catch (e: Exception) {
                android.util.Log.w("KosherVPN", "No se pudo agregar ruta DNS pública $dns: ${e.message}")
            }
        }
        KNOWN_PUBLIC_DNS_V6.forEach { dns ->
            try {
                builder.addRoute(dns, 128)
            } catch (e: Exception) {
                android.util.Log.w("KosherVPN", "No se pudo agregar ruta DNS pública $dns: ${e.message}")
            }
        }

        // Excluir la propia app LockSuite para que sus peticiones upstream/FCM no pasen
        // por el túnel. Esto también es lo que hace que `registerDefaultNetworkCallback`
        // vea la red FÍSICA y no la nuestra.
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Exception) {
            android.util.Log.w("KosherVPN", "No se pudo desautorizar la propia app de la VPN: ${e.message}")
        }

        // Android Auto también queda afuera: con la VPN encima, el inalámbrico no puede
        // usar la Wi-Fi del auto ("error 21"). El porqué, la condición de que no haya
        // lockdown, y por qué NO se agrega Google Play Services, en ANDROID_AUTO_PACKAGES.
        ANDROID_AUTO_PACKAGES.forEach { pkg ->
            try {
                builder.addDisallowedApplication(pkg)
            } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
                // No está instalada en este equipo: no hay nada que excluir, así que no es
                // una advertencia. (En Android 36 ni siquiera se llega acá: ver arriba.)
            } catch (e: Exception) {
                android.util.Log.w("KosherVPN", "No se pudo excluir $pkg de la VPN: ${e.message}")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                builder.setUnderlyingNetworks(null) // Usar las redes físicas activas del sistema (Wi-Fi / Móvil)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return builder
    }

    private fun runFilterLoop(
        iface: ParcelFileDescriptor,
        executor: java.util.concurrent.ExecutorService,
        tunnelMtu: Int
    ) {
        var input: FileInputStream? = null
        var output: FileOutputStream? = null
        val maxResponseBytes = tunnelMtu - 48

        try {
            val stillActive = synchronized(lifecycleLock) {
                running && !destroyed && vpnInterface === iface && dnsExecutor === executor
            }
            if (!stillActive) return

            val tunnelInput = FileInputStream(iface.fileDescriptor)
            val tunnelOutput = FileOutputStream(iface.fileDescriptor)
            input = tunnelInput
            output = tunnelOutput
            val buffer = ByteArray(TUNNEL_MTU)

            // El túnel ya está leyendo: recién ahora el filtro es real. Se avisa al
            // arranque protegido para que levante el bloqueo preventivo de red.
            com.ejemplo.locksuite.util.BootGate.onFilterReady(applicationContext)

            // Los contadores de salud arrancan de cero con CADA túnel, y el reloj de
            // gracia arranca acá y no en establish(): lo que hay que medir es "desde que
            // este túnel está leyendo", no "desde que el servicio arrancó". Ver el bloque
            // SALUD DEL TÚNEL del companion.
            tunnelPacketsIn.set(0L)
            tunnelDnsQueriesIn.set(0L)
            tunnelForwardedQueriesIn.set(0L)
            tunnelUpstreamResponsesOut.set(0L)
            tunnelBlockedResponsesOut.set(0L)
            tunnelResponsesOut.set(0L)
            windowStartAtMs = 0L
            tunnelReadyAtMs = android.os.SystemClock.elapsedRealtime()

            while (running && !destroyed && vpnInterface === iface) {
                val length = tunnelInput.read(buffer)
                if (length < 0) {
                    android.util.Log.i("KosherVPN", "TUN EOF recibido (length < 0), saliendo del bucle")
                    break
                }
                if (length == 0) {
                    try {
                        Thread.sleep(30) // Evitar ocupación inútil de CPU y salvar batería
                    } catch (e: InterruptedException) {
                        if (!running || destroyed) break
                    }
                    continue
                }

                // Se cuenta ANTES de parsear, y se cuentan TODOS los paquetes, no solo los
                // DNS: lo que este contador tiene que probar es que el sistema le está
                // enrutando tráfico a la interfaz. Si el número se queda en cero, el
                // problema no es el filtro sino el enrutamiento (ver SALUD DEL TÚNEL).
                tunnelPacketsIn.incrementAndGet()

                if (VERBOSE) {
                    android.util.Log.i("KosherVPN", "TUN_READ: len=$length version=${(buffer[0].toInt() and 0xFF) shr 4}")
                }

                // Solo decodificar paquetes UDP dirigidos al puerto 53 (DNS)
                val packet = IpPacketParser.parse(buffer, length)
                if (packet == null) {
                    if (VERBOSE) android.util.Log.i("KosherVPN", "TUN_READ: IpPacketParser.parse devolvio null")
                    continue
                }
                if (packet.protocol != IpPacketParser.PROTO_UDP || packet.destPort != 53) {
                    if (VERBOSE) {
                        android.util.Log.i("KosherVPN", "TUN_READ: No es UDP port 53 (proto=${packet.protocol} port=${packet.destPort})")
                    }
                    continue
                }
                tunnelDnsQueriesIn.incrementAndGet()

                if (!running || destroyed || executor.isShutdown) {
                    break
                }
                // Si el pool está saturado, DiscardPolicy tira la consulta sin bloquear este hilo;
                // si se cerró concurrentemente durante teardown, descartar sin caer al hilo lector.
                try {
                    executor.execute {
                        try {
                            handleDnsQuery(packet, tunnelOutput, maxResponseBytes)
                        } catch (e: Exception) {
                            android.util.Log.e("KosherVPN", "Error en consulta DNS asíncrona: ${e.message}")
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    if (!running || destroyed || executor.isShutdown) break
                }
            }
        } catch (e: Exception) {
            if (running && !destroyed) {
                android.util.Log.e("KosherVPN", "Error en bucle de filtrado VPN: ${e.message}")
            }
        } finally {
            // Si el hilo termina inesperadamente, no dejar el servicio marcado como
            // activo. Así el watchdog puede iniciarlo de nuevo en vez de conservar
            // una notificación sin filtro real.
            val shouldStopService = synchronized(lifecycleLock) {
                if (vpnInterface === iface) {
                    running = false
                    isTunnelRunning = false
                    tunnelReadyAtMs = 0L
                    vpnInterface = null
                    dnsExecutor?.shutdownNow()
                    dnsExecutor = null
                    true
                } else {
                    false
                }
            }

            // ⚠️ EL CIERRE VA DESPUÉS DE LA COMPROBACIÓN DE IDENTIDAD, Y SOLO SI SEGUIMOS
            // SIENDO EL TÚNEL ACTUAL. `input`/`output` envuelven el descriptor crudo de
            // `iface` sin duplicarlo. Si este hilo es el de un túnel VIEJO —que es
            // exactamente lo que pasa en un reestablecimiento— la `ParcelFileDescriptor`
            // ya la cerró `stopVpn()`, y el sistema puede haberle reasignado ese mismo
            // número de descriptor al túnel NUEVO: cerrarlo acá cerraría el túnel bueno.
            // No cerrar no filtra nada, porque el descriptor real ya está cerrado y estos
            // dos envoltorios quedan como basura para el recolector.
            if (shouldStopService) {
                try {
                    input?.close()
                    output?.close()
                } catch (e: Exception) {
                    android.util.Log.w("KosherVPN", "Error cerrando la interfaz VPN", e)
                }
                try {
                    iface.close()
                } catch (e: Exception) { }
                if (!destroyed && restartPendingUntilMs == 0L) {
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }
    }

    private fun handleDnsQuery(
        packet: IpPacketParser.ParsedPacket,
        output: FileOutputStream,
        maxResponseBytes: Int
    ) {
        val queriedDomain = DnsPacketParser.extractQueriedDomain(packet.payload)?.lowercase(java.util.Locale.ROOT)?.trimEnd('.')
        if (queriedDomain.isNullOrEmpty()) {
            // 22/9/2026 — era el ÚNICO camino del filtro que fallaba ABIERTO (B.10): una
            // consulta cuyo nombre no se podía leer se reenviaba sin filtrar. El
            // resolutor del sistema nunca arma consultas así (sin nombre, con un
            // puntero de compresión en la pregunta, o truncadas); solo una app que
            // arma el paquete a mano para esquivar el filtro. Se contesta como
            // bloqueada, que es instantáneo y no deja a nadie esperando un timeout.
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        if (!com.ejemplo.locksuite.mdm.WhitelistManager.isLoaded()) {
            try {
                com.ejemplo.locksuite.mdm.WhitelistManager(applicationContext).reload()
            } catch (e: Exception) { }
        }

        var logPackage = "desconocido"

        // Reglas DNS personalizadas: FORCE_BLOCK/FORCE_ALLOW le ganan a
        // cualquier otra politica (webview, adblock, gifs, etc.) y se
        // resuelven ahora mismo. BLOCK/ALLOW "normales" NO se resuelven aca:
        // quedan en normalCustomRule y solo se aplican mas abajo, como
        // ultimo recurso, si ninguna otra politica ya decidio algo para este
        // dominio (ver "otherPolicyDecided" mas abajo).
        val customRule = com.ejemplo.locksuite.LockSuiteApplication.domainRuleEngine.effectiveRule(queriedDomain)
        var normalCustomRule: com.ejemplo.locksuite.dns.RuleType? = null
        when (customRule) {
            com.ejemplo.locksuite.dns.RuleType.FORCE_BLOCK -> {
                android.util.Log.i("KosherVPN", "🚫 BLOQUEADO DNS CUSTOM FORZADO 0.0.0.0 dominio=$queriedDomain de la app=$logPackage")
                com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.BLOCKED)
                NetworkForwarder.sendBlockedDnsResponse(packet, output)
                return
            }
            com.ejemplo.locksuite.dns.RuleType.FORCE_ALLOW -> {
                android.util.Log.i("KosherVPN", "✅ PERMITIDO DNS CUSTOM FORZADO dominio=$queriedDomain de la app=$logPackage")
                com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.ALLOWED)
                NetworkForwarder.forwardDnsQuery(packet, output, this, maxResponseBytes)
                return
            }
            else -> normalCustomRule = customRule
        }

        // Bloqueo de internet por dominios para apps soportadas (B.127: Pulsar y Subway Surfers).
        // Corre después de FORCE_BLOCK/FORCE_ALLOW (para conservar salida manual de emergencia)
        // y antes de WhitelistCatalog.INFRASTRUCTURE (solo para subdominios puntuales de telemetría).
        val activePerAppBlocked = activePerAppInternetBlocked()
        if (activePerAppBlocked.isNotEmpty()) {
            val matchedPerAppPkg = PerAppInternetBlockPolicy.matchedPackageForDomain(
                queriedDomain,
                activePerAppBlocked
            )
            if (matchedPerAppPkg != null) {
                android.util.Log.i(
                    "KosherVPN",
                    "🚫 BLOQUEADO INTERNET POR DOMINIOS ($matchedPerAppPkg): $queriedDomain (solicitante=$logPackage)"
                )
                com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                    queriedDomain,
                    matchedPerAppPkg,
                    com.ejemplo.locksuite.dns.DnsAction.BLOCKED
                )
                NetworkForwarder.sendBlockedDnsResponse(packet, output)
                return
            }
        }

        // Modo Play Store abierta sin imágenes (B.156) y guardia de ficha sin imágenes (B.164):
        // debe correr ANTES de INFRASTRUCTURE (googleusercontent.com es FORCE_ALLOW) y después de
        // FORCE_BLOCK/FORCE_ALLOW custom. Los hosts extra de sesión se bloquean solo mientras la
        // guardia de ficha está activa para no afectar el resto del uso normal.
        val blockPlayMedia = (cachedPlayStoreNoImages &&
            com.ejemplo.locksuite.mdm.PlayStoreOpenModePolicy.isBlockedMediaDomain(queriedDomain)) ||
            (cachedSurgicalPlayActive && (
                com.ejemplo.locksuite.mdm.PlayStoreOpenModePolicy.isBlockedMediaDomain(queriedDomain) ||
                    com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy.isExtraSessionMediaDomain(queriedDomain)
                ))
        if (blockPlayMedia) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO MEDIA PLAY STORE (sin imágenes): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de imágenes, miniaturas y Street View en Google Maps (B.159): debe correr
        // ANTES de INFRASTRUCTURE (googleusercontent.com / ggpht.com / googleapis.com / gstatic.com)
        // y después de FORCE_BLOCK/FORCE_ALLOW custom (escape manual por dominio).
        if (cachedMapsImagesBlocked &&
            com.ejemplo.locksuite.mdm.MapsNoImagesPolicy.isBlockedImageDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO IMÁGENES MAPS (DNS): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de WhatsApp Media (B.163-B): antes de INFRASTRUCTURE y después de FORCE_ALLOW.
        if (cachedWaMediaStrict &&
            com.ejemplo.locksuite.mdm.WhatsAppMediaPolicy.isStrictBlockedDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO WHATSAPP MEDIA (ESTRICTO): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }
        if (cachedWaMediaBalanced &&
            com.ejemplo.locksuite.mdm.WhatsAppMediaPolicy.isBalancedBlockedGifDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO WHATSAPP GIF (EQUILIBRADO): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de Mercado Play (B.163-C): nunca toca mlstatic.com ni login/captcha.
        if (cachedMlClipsBlocked &&
            com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.isBlockedPlayDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO MERCADO PLAY (DNS): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de imágenes y videos en app nativa SHEIN (solo subdominios de medios).
        if (cachedSheinImagesBlocked &&
            com.ejemplo.locksuite.mdm.ShopAppsNoImagesPolicy.isSheinBlockedMediaDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO IMÁGENES SHEIN (DNS): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de imágenes y videos en app nativa AliExpress (solo subdominios de medios).
        if (cachedAliExpressImagesBlocked &&
            com.ejemplo.locksuite.mdm.ShopAppsNoImagesPolicy.isAliExpressBlockedMediaDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO IMÁGENES ALIEXPRESS (DNS): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de portadas, videos y Canvas en Spotify (conserva el audio en scdn.co).
        if (cachedSpotifyImagesBlocked &&
            com.ejemplo.locksuite.mdm.SpotifyMediaPolicy.isBlockedMediaDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO IMÁGENES SPOTIFY (DNS): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de fotos y videos en Cookidoo / Thermomix (`assets.tmecosys.com`).
        if (cachedCookidooImagesBlocked &&
            com.ejemplo.locksuite.mdm.CookidooMediaPolicy.isBlockedMediaDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO IMÁGENES COOKIDOO (DNS): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de fotos, banners y tours 360° en ZonaProp.
        if (cachedZonapropImagesBlocked &&
            com.ejemplo.locksuite.mdm.ZonapropMediaPolicy.isBlockedMediaDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO IMÁGENES ZONAPROP (DNS): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de fotos de árboles/registros y galería IA en MyHeritage (preserva `cf.mhcache.com`).
        if (cachedMyHeritageImagesBlocked &&
            com.ejemplo.locksuite.mdm.MyHeritageMediaPolicy.isBlockedMediaDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO IMÁGENES MYHERITAGE (DNS): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // Bloqueo DNS de enlaces de invitación a grupos de WhatsApp (chat.whatsapp.com).
        if (cachedWaGroupLinksBlocked &&
            com.ejemplo.locksuite.mdm.WhatsAppGroupLinkPolicy.isBlockedDomain(queriedDomain)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO ENLACE DE GRUPO WHATSAPP (DNS): $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
                queriedDomain,
                logPackage,
                com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            )
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // ─────────────────────────────────────────────────────────────────────
        // MODO LISTA BLANCA (8/9/2026). Ver mdm/WhitelistManager.kt.
        // ─────────────────────────────────────────────────────────────────────
        val whitelistDecision = com.ejemplo.locksuite.mdm.WhitelistManager.decide(queriedDomain)
        val whitelistOn = com.ejemplo.locksuite.mdm.WhitelistManager.isEnabledCached()
        val whitelistSimulating = com.ejemplo.locksuite.mdm.WhitelistManager.isSimulationCached()

        if (whitelistDecision?.isBlockRule == true) {
            // Dominio de una app prohibida, o un bloqueo fijo (Tenor, YouTube por API, DoH/proxy).
            // Rige tenga o no encendido el modo: prohibir una app tiene que servir por
            // sí solo, sin obligar a activar el filtro estricto de todo el equipo.
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO LISTA BLANCA dominio=$queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.BLOCKED)
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        if (whitelistDecision == com.ejemplo.locksuite.dns.RuleType.FORCE_ALLOW) {
            // Infraestructura: FCM, Play Store y sus CDN, portal cautivo, hora,
            // certificados, el propio panel. Se deja pasar SIEMPRE, con el modo
            // encendido o apagado, porque sin esto el equipo deja de ser rescatable.
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.ALLOWED)
            NetworkForwarder.forwardDnsQuery(packet, output, this, maxResponseBytes)
            return
        }

        // 1. Listas HaGeZi autoactualizables (anuncios, DoH/VPN bypass, NSFW, apuestas/estafas)
        if (cachedAdBlocking || cachedHageziDohBypass || cachedHageziNsfw || cachedHageziGamblingFake) {
            if (!AdBlocker.isReady) {
                AdBlocker.loadAsync(applicationContext)
            } else if (AdBlocker.isBlocked(queriedDomain)) {
                android.util.Log.i("KosherVPN", "BLOQUEADO HAGEZI DNS: $queriedDomain")
                com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.BLOCKED)
                NetworkForwarder.sendBlockedDnsResponse(packet, output)
                return
            }
        }

        // 2. Bloqueo global de GIFs/Tenor si la opción está activa por el administrador
        if (cachedGifsBlocked) {
            val labels = queriedDomain.split(".")
            val isTenorOrGiphy = GIF_TOKENS.any { token ->
                labels.any { label -> label == token || label.split("-").contains(token) }
            }
            if (isTenorOrGiphy) {
                android.util.Log.i("KosherVPN", "🚫 BLOQUEADO GIFS/STICKERS/TENOR: $queriedDomain")
                com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.BLOCKED)
                NetworkForwarder.sendBlockedDnsResponse(packet, output)
                return
            }
        }

        // 3. Ajustes/actividad de la cuenta de Google  (4/9/2026, interruptor por
        //    defecto ENCENDIDO — ver mdm/GoogleAccountWebPolicy.kt).
        if (cachedGoogleAccountWebBlocked &&
            com.ejemplo.locksuite.mdm.GoogleAccountWebPolicy.isBlockedHost(queriedDomain, cachedGoogleAccountStrict)
        ) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO CUENTA/ACTIVIDAD GOOGLE: $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.BLOCKED)
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        // 4. Bloqueo global de ofertas de Mercado Pago si está activo
        if (cachedMpOffersVpn && WebViewPolicy.isMercadoPagoOffersDomain(queriedDomain)) {
            android.util.Log.i("KosherVPN", "🚫 BLOQUEADO OFERTAS MERCADO PAGO: $queriedDomain")
            com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.BLOCKED)
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
            return
        }

        if (whitelistOn) {
            if (whitelistDecision == com.ejemplo.locksuite.dns.RuleType.ALLOW) {
                if (!whitelistSimulating) {
                    // Dominio de una app permitida (que no cayó en anuncios, GIFs, cuenta Google ni ofertas MP)
                    com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.ALLOWED)
                    NetworkForwarder.forwardDnsQuery(packet, output, this, maxResponseBytes)
                    return
                }
                // En modo simulación NO cortocircuitamos ALLOW: continuamos para aplicar
                // WebViewPolicy y reglas DNS normales exactamente como sin lista blanca.
            } else {
                // No figura en ninguna lista. Acá es donde el modo hace lo suyo.
                com.ejemplo.locksuite.mdm.WhitelistManager.recordAudit(queriedDomain)
                if (whitelistSimulating) {
                    if (VERBOSE) {
                        android.util.Log.d("KosherVPN", "LISTA BLANCA (simulación) habría bloqueado: $queriedDomain")
                    }
                } else {
                    android.util.Log.i("KosherVPN", "🚫 BLOQUEADO LISTA BLANCA (no listado) dominio=$queriedDomain de la app=$logPackage")
                    com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(queriedDomain, logPackage, com.ejemplo.locksuite.dns.DnsAction.BLOCKED)
                    NetworkForwarder.sendBlockedDnsResponse(packet, output)
                    return
                }
            }
        }

        // Resolver el UID y paquete dueño del socket recién aquí, justo antes de evaluar
        // WebViewBlockManager: evita hasta cuatro syscalls por consulta para todas las ramas
        // globales anteriores. Cualquier UID < 10000 pertenece a netd/sistema (no a una app).
        var ownerUid = android.os.Process.INVALID_UID
        if (needsUidLookup()) {
            ownerUid = resolveOwnerUid(packet)
            if (ownerUid != android.os.Process.INVALID_UID && ownerUid >= 10000) {
                val packageName = packageManager.getPackagesForUid(ownerUid)?.firstOrNull()
                if (packageName != null) {
                    logPackage = packageName
                }
            }
        }

        var isBlocked = false
        // Marca si alguna politica especifica (no las reglas DNS "normales")
        // ya tomo una decision real para este dominio. Una regla BLOCK/ALLOW
        // normal (no forzada) solo se aplica mas abajo cuando esto sigue en
        // false - es el modo "no sobreescribe otra cosa" pedido, a diferencia
        // de FORCE_BLOCK/FORCE_ALLOW que ya se resolvieron mas arriba.
        var otherPolicyDecided = false

        if (logPackage != "desconocido") {
            if (WebViewBlockManager.isBlocked(this, logPackage)) {
                // El bloqueo de WebView, una vez activo para esta app, gobierna
                // TODOS sus dominios (permitidos o no) - cuenta como decision
                // propia aunque el resultado puntual sea "permitir".
                otherPolicyDecided = true
                val coreDomains = WebViewPolicy.getCoreDomainsFor(logPackage)
                if (coreDomains != null) {
                    // Whitelist estricta para apps conocidas (ej. Waze/DiDi)
                    val isCore = coreDomains.any { queriedDomain == it || queriedDomain.endsWith(".$it") }
                    isBlocked = !isCore
                } else {
                    // Auto-Whitelist dinámica basada en packageName + infraestructura común para cualquier app genérica,
                    // exigiendo además que el host no esté en la lista negra global (evita bypass en WebView embebido).
                    val isAllowed = !WebViewPolicy.isGloballyBlacklisted(queriedDomain) &&
                        WebViewPolicy.isDomainAllowedForGenericApp(logPackage, queriedDomain)
                    isBlocked = !isAllowed
                }
            } else if (WebViewPolicy.isGloballyBlacklisted(queriedDomain)) {
                isBlocked = true
                otherPolicyDecided = true
            }
            // ⚠️ ACÁ HUBO UNA RAMA PARA `com.android.captiveportallogin` Y SE QUITÓ EL
            // 5/9/2026. NO VOLVER A PONERLA: no es que estuviera mal escrita, es que
            // NO PUEDE FUNCIONAR. `CaptivePortalLoginActivity` llama a
            // `bindProcessToNetwork()` (y a `setDelegateUid()` en modo Custom Tabs), o
            // sea que fija su tráfico a la red física y esquiva la VPN por diseño de
            // Android — ni una sola consulta suya llega a este túnel. Encima la rama
            // vivía detrás de `logPackage != "desconocido"`, y las consultas salen por
            // `netd` (B.10), así que tenía dos motivos independientes para no
            // ejecutarse nunca. Lo que sí se puede hacer está en
            // `mdm/CaptivePortalPolicy.kt` y es todo Capa 3. Ver B.46.
        } else {
            // Fallback: Si no se pudo obtener el UID del socket (carrera de hilos / netd), aplicamos la blacklist global
            isBlocked = WebViewPolicy.isGloballyBlacklisted(queriedDomain)
            if (isBlocked) otherPolicyDecided = true
            logPackage = "fallback-global"
        }

        // Reglas DNS "normales" (no forzadas): solo entran en juego si ninguna
        // otra politica de arriba ya decidio algo para este dominio.
        if (!otherPolicyDecided && normalCustomRule != null) {
            isBlocked = (normalCustomRule == com.ejemplo.locksuite.dns.RuleType.BLOCK)
            android.util.Log.i("KosherVPN", "Regla DNS normal aplicada (sin otra politica activa) dominio=$queriedDomain regla=$normalCustomRule")
        }

        // Registrar en el buffer de actividad
        com.ejemplo.locksuite.LockSuiteApplication.dnsActivityBuffer.record(
            queriedDomain,
            logPackage,
            if (isBlocked) com.ejemplo.locksuite.dns.DnsAction.BLOCKED
            else com.ejemplo.locksuite.dns.DnsAction.ALLOWED
        )

        if (VERBOSE) {
            android.util.Log.d(
                "KosherVPN",
                "pkg=$logPackage uid=$ownerUid dominio=$queriedDomain bloqueado=$isBlocked"
            )
        }

        if (isBlocked) {
            // Retorna una respuesta 0.0.0.0 inmediatamente a la app (0ms) para que el Webview/Socket falle de inmediato
            if (VERBOSE) {
                android.util.Log.i("KosherVPN", "BLOQUEADO VPN 0.0.0.0 dominio=$queriedDomain de la app=$logPackage")
            }
            NetworkForwarder.sendBlockedDnsResponse(packet, output)
        } else {
            NetworkForwarder.forwardDnsQuery(packet, output, this, maxResponseBytes)
        }
    }

    /**
     * ¿Hay alguna regla que dependa de saber QUÉ APP hizo la consulta?
     *
     * Si no la hay, se saltea `resolveOwnerUid()` por completo. Ese método hace hasta
     * cuatro `getConnectionOwnerUid()` (llamadas al sistema) y antes además dormía 15 ms
     * en el medio — todo eso por consulta, en los hilos que tienen que contestar rápido.
     * Sin reglas por app el resultado no cambia ninguna decisión: se aplica igual la
     * rama global. El valor se recalcula cada 10 s como mucho.
     */
    private fun needsUidLookup(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val curEpoch = installedAppsEpoch.get()
        if (needsUidLookupAt != 0L && needsUidLookupEpoch == curEpoch && now - needsUidLookupAt < 10_000L) {
            return needsUidLookup
        }
        val fresh = try {
            WebViewBlockManager.getBlockedPackages(applicationContext)
                .any { isPackageInstalled(it) }
        } catch (e: Exception) {
            true // ante la duda, resolver: es más lento pero no cambia el resultado
        }
        needsUidLookup = fresh
        needsUidLookupEpoch = curEpoch
        needsUidLookupAt = now
        return fresh
    }

    /**
     * Resuelve el UID del socket UDP asociando el puerto de origen.
     * Usa la dirección comodín de la familia correspondiente ("0.0.0.0" en IPv4 o "::" en IPv6)
     * ya que los sockets UDP de DNS locales no suelen estar conectados a una IP específica.
     */
    private fun resolveOwnerUid(packet: IpPacketParser.ParsedPacket): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return android.os.Process.INVALID_UID
        }
        val destAddr = InetSocketAddress(packet.destIp, packet.destPort)
        val wildcardIp = if (packet.isIpv6) WILDCARD_V6 else WILDCARD_V4

        // Candidatos de dirección local para la consulta del socket
        val localCandidates = listOf(
            InetSocketAddress(wildcardIp, packet.sourcePort),
            InetSocketAddress(packet.sourceIp, packet.sourcePort)
        )

        // Dos intentos, SIN dormir en el medio.
        //
        // Antes había un `Thread.sleep(15)` entre los dos intentos "para esperar a que el
        // kernel actualice la tabla". El problema es dónde corría: en los hilos del pool
        // que resuelven DNS, que son pocos. Con el pool anterior (2 a 4 hilos), dormir
        // 15 ms por consulta fallida limitaba el equipo a unas 130 consultas por segundo
        // en el mejor caso, y era lo que llenaba la cola y disparaba el freno del hilo
        // lector (ver el comentario del pool en startVpn()). Las cuatro llamadas al
        // sistema que hace el propio bucle ya toman más que esos 15 ms de espera, así
        // que el segundo intento sigue llegando "tarde" igual, pero sin frenar a nadie.
        repeat(2) {
            for (local in localCandidates) {
                try {
                    val uid = connectivityManager.getConnectionOwnerUid(
                        OsConstants.IPPROTO_UDP,
                        local,
                        destAddr
                    )
                    if (uid != android.os.Process.INVALID_UID) {
                        return uid
                    }
                } catch (e: Exception) {
                    // Ignorar fallos de llamadas de red locales
                }
            }
        }
        return android.os.Process.INVALID_UID
    }

    /**
     * ══════════════════════════════════════════════════════════════════════════════
     * REESTABLECER EL TÚNEL CON UNA ESPERA EN EL MEDIO.
     *
     * ⚠️ ESTE ES EL ARREGLO DE LA CAUSA RAÍZ DE "A VECES SE CAE EL INTERNET".
     * Si alguien viene a "simplificar" esto de vuelta a `stopVpn(); startVpn()`, va a
     * reintroducir el bug. Vale la pena leer el porqué completo, porque no es obvio.
     *
     * QUÉ PASABA. `stopVpn()` cierra el descriptor del túnel, y a partir de ahí el
     * sistema destruye `tun0` de forma ASINCRÓNICA. `startVpn()` llamaba a `establish()`
     * en la misma línea, así que el túnel nuevo se creaba mientras el viejo todavía se
     * estaba muriendo. Android numera la tabla de rutas de cada red como
     * `1000 + índice de la interfaz`, y ese índice cambia con cada `tun0` nuevo: el
     * sistema calculaba el número de tabla en un momento y enganchaba la interfaz en
     * otro. Resultado medido el 6/9/2026 sobre el equipo del dueño (Galaxy A06,
     * Android 16):
     *
     *     58: tun0            ← la interfaz viva tiene índice 58, o sea tabla 1058
     *     13000: ... uidrange 0-10222  lookup 1057   ← las reglas apuntan a la 1057
     *     (la tabla 1057 no aparece ni una vez en `ip route show table all`)
     *
     * O sea: TODAS las apps del equipo quedan en la red VPN, buscan ruta en una tabla
     * vacía, caen por descarte a la Wi-Fi, y la consulta al DNS virtual sale por
     * `wlan0` hacia el router doméstico, que la descarta por ser una IP que no existe
     * en su LAN. Doce a dieciocho segundos de timeout, todas las consultas, todas las
     * apps. Ping y TCP por IP directa siguen andando perfecto —la ruta por omisión no
     * se toca— y LockSuite tampoco se entera, porque está excluida del túnel.
     *
     * POR QUÉ ESTO EXPLICA EL DETALLE QUE NADIE PODÍA EXPLICAR. El dueño reportó desde
     * el primer día que "vuelve apagando y prendiendo la VPN". A mano pasan segundos
     * entre las dos cosas: la interfaz vieja termina de irse, la nueva se crea sola, y
     * los dos números coinciden. Por eso siempre funcionó y por eso nunca se pudo
     * reproducir a pedido: es una carrera.
     *
     * QUÉ SE HACE AHORA. Se baja el túnel, se deja que el sistema termine de soltar la
     * interfaz, y RECIÉN AHÍ se levanta el nuevo. La espera es de segundos y ocurre
     * solo en un cambio de red, una revocación o una reparación: no cuesta batería.
     *
     * `keepForeground` existe para no soltar la notificación de primer plano durante
     * la espera. Sin eso el proceso queda unos segundos como servicio común y el
     * sistema lo puede degradar justo en el peor momento.
     * ══════════════════════════════════════════════════════════════════════════════
     */
    private fun scheduleRestart(settleMs: Long, reason: String) {
        if (destroyed) return
        android.util.Log.i(
            "KosherVPN",
            "Reestableciendo tunel ($reason). Espera de $settleMs ms para que el sistema " +
                "libere la interfaz anterior antes de crear la nueva."
        )
        com.ejemplo.locksuite.diag.DiagLog.i("vpn", "Reestableciendo túnel ($reason)")
        restartHandler.removeCallbacks(trailingNetworkRestart)
        pendingNetworkHandle = 0L
        restartPendingUntilMs = android.os.SystemClock.elapsedRealtime() + settleMs
        restartHandler.removeCallbacks(pendingStart)
        stopVpn(keepForeground = true)
        if (!destroyed) {
            restartHandler.postDelayed(pendingStart, settleMs)
        } else {
            restartPendingUntilMs = 0L
        }
    }

    private fun stopVpn(keepForeground: Boolean = false) {
        val interfaceToClose: ParcelFileDescriptor?
        val executorToStop: java.util.concurrent.ExecutorService?
        synchronized(lifecycleLock) {
            running = false
            isTunnelRunning = false
            tunnelReadyAtMs = 0L
            executorToStop = dnsExecutor
            dnsExecutor = null
            interfaceToClose = vpnInterface
            vpnInterface = null
        }
        try {
            executorToStop?.shutdownNow()
        } catch (e: Exception) {
            android.util.Log.w("KosherVPN", "Error cerrando ejecutor DNS", e)
        }
        try {
            interfaceToClose?.close()
        } catch (e: Exception) {
            android.util.Log.w("KosherVPN", "Error cerrando interfaz VPN", e)
        }
        if (!keepForeground) {
            promotedByFallback = false
            stopForegroundCompat()
        }
        android.util.Log.i("KosherVPN", "Servicio VPN detenido.")
    }

    /**
     * Registra un monitor de la red fisica por defecto para reestablecer el
     * tunel VPN ante cambios de conectividad (Wi-Fi <-> datos moviles,
     * reconexion tras un corte, etc.). Se apoya en que esta misma app ya se
     * excluye de su propio tunel (ver addDisallowedApplication mas arriba en
     * startVpn()), asi que su "red por defecto" refleja la red fisica real y
     * no la VPN propia.
     *
     * Motivo: un cambio de red puede dejar la interfaz TUN "viva" pero
     * efectivamente muerta (deja de enrutar trafico) sin lanzar ninguna
     * excepcion dentro de runFilterLoop(), asi que el Watchdog externo (que
     * solo verifica si el servicio sigue en pie) no lo detecta. Reestablecer
     * la VPN proactivamente en cada cambio de red cierra ese hueco.
     */
    private fun registerNetworkWatcher() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = try {
                        connectivityManager.getNetworkCapabilities(network)
                    } catch (_: Exception) {
                        null
                    }
                    if (caps == null || caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                        return
                    }

                    // El resolutor de salida SIEMPRE se recalcula: es barato y es lo que
                    // evita quedarse hablando con el DNS de una red que ya no existe.
                    NetworkForwarder.invalidateUpstreamCache()

                    // Reestablecer el túnel, en cambio, solo si la red es OTRA.
                    //
                    // `onAvailable` no significa "cambiaste de red": el sistema lo llama
                    // también al revalidar la misma red, al recuperar señal, al cambiar
                    // de celda. Antes cada una de esas llamadas tiraba abajo el túnel y
                    // lo levantaba de nuevo, y durante ese hueco ninguna app podía
                    // resolver un dominio: para el usuario, "se cortó internet un rato".
                    val handle = try {
                        network.networkHandle
                    } catch (e: Exception) {
                        0L
                    }
                    if (handle == 0L) return
                    if (handle == lastNetworkHandle) {
                        if (pendingNetworkHandle != 0L) {
                            restartHandler.removeCallbacks(trailingNetworkRestart)
                            pendingNetworkHandle = 0L
                        }
                        if (VERBOSE) android.util.Log.i("KosherVPN", "onAvailable de la misma red; no se reestablece el tunel.")
                        return
                    }
                    // 22/9/2026 — el PRIMER aviso después de registrar el callback no es un
                    // cambio de red: Android lo manda siempre, con la red por defecto de ese
                    // momento, que es la misma sobre la que el túnel se está levantando (o
                    // ya se levantó). Antes, si llegaba con el túnel ya arriba —pasa en
                    // equipos lentos—, disparaba un reestablecimiento en CADA arranque del
                    // servicio: 2-3 s con el túnel abajo, o sea DNS sin filtrar, más el
                    // riesgo de la carrera de tablas de rutas de B.49. Se anota y listo.
                    if (!firstDefaultNetworkSeen) {
                        firstDefaultNetworkSeen = true
                        lastNetworkHandle = handle
                        return
                    }
                    if (!isEligiblePhysicalNetworkChange(
                            hasCaps = true,
                            isVpnTransport = false,
                            handle = handle,
                            lastHandle = lastNetworkHandle
                        )
                    ) {
                        return
                    }
                    android.util.Log.i("KosherVPN", "Cambio la red fisica por defecto; reestableciendo tunel VPN.")
                    // ARREGLO 1/9/2026 (V-3): el handle se anota SOLO si el
                    // reestablecimiento efectivamente ocurrió o quedó agendado.
                    // 7/11/2026 (B.112): este callback corre en el ConnectivityThread (un hilo CON
                    // Looper): una excepción acá mataba el proceso. Ver util/CrashNetPolicy.kt.
                    val reestablecido = try {
                        restartVpn(handle)
                    } catch (t: Throwable) {
                        com.ejemplo.locksuite.util.Safe.report("vpn.onAvailable", t)
                        false
                    }
                    if (reestablecido) {
                        lastNetworkHandle = handle
                    }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: android.net.NetworkCapabilities) {
                    if (networkCapabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return
                    val handle = try { network.networkHandle } catch (_: Exception) { 0L }
                    val isValidated = networkCapabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (handle != 0L) {
                        val prev = validatedByNetworkHandle.put(handle, isValidated)
                        if (prev != isValidated) {
                            NetworkForwarder.invalidateUpstreamCache()
                        }
                    } else if (isValidated) {
                        NetworkForwarder.invalidateUpstreamCache()
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) {
                    if (isVpnOrUnknownNetwork(network)) return
                    // Los servidores DNS de una red cambian sin que la red cambie. No hace
                    // falta rehacer el túnel: alcanza con volver a elegir el resolutor.
                    NetworkForwarder.invalidateUpstreamCache()
                }

                override fun onLost(network: Network) {
                    // Al perder la red, el resolutor cacheado deja de servir.
                    // No borramos lastNetworkHandle para que un onLost/onAvailable espúreo de la misma
                    // red (mismo handle) durante establish() no simule un cambio de red en bucle.
                    val lostHandle = try { network.networkHandle } catch (e: Exception) { 0L }
                    if (lostHandle != 0L) validatedByNetworkHandle.remove(lostHandle)
                    if (lostHandle == 0L || lostHandle == lastNetworkHandle) {
                        NetworkForwarder.invalidateUpstreamCache()
                    }
                    if (lostHandle != 0L && lostHandle == pendingNetworkHandle) {
                        restartHandler.removeCallbacks(trailingNetworkRestart)
                        pendingNetworkHandle = 0L
                    }
                }
            }
            connectivityManager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: Exception) {
            android.util.Log.w("KosherVPN", "No se pudo registrar el monitor de red: ${e.message}")
        }
    }

    private fun unregisterNetworkWatcher() {
        try {
            networkCallback?.let { connectivityManager.unregisterNetworkCallback(it) }
        } catch (e: Exception) {
            // Ignorar: puede fallar si nunca llego a registrarse correctamente.
        }
        networkCallback = null
    }

    /**
     * Reestablece el tunel sin depender de que el Watchdog externo lo note.
     * Tiene un debounce de 8s con trailing-edge restart para no perder el último
     * cambio de red en una ráfaga rápida (Wi-Fi <-> datos móviles).
     */
    private fun restartVpn(newNetworkHandle: Long): Boolean {
        if (newNetworkHandle == 0L || newNetworkHandle == lastNetworkHandle) return false
        val isCurrentlyRunning = synchronized(lifecycleLock) { running && !destroyed }
        if (!isCurrentlyRunning) {
            if (restartPendingUntilMs > android.os.SystemClock.elapsedRealtime() && newNetworkHandle != 0L) {
                lastNetworkHandle = newNetworkHandle
            }
            return false // La VPN no esta activa; no reiniciar por cuenta propia.
        }

        val now = android.os.SystemClock.elapsedRealtime()
        val elapsed = now - lastNetworkRestartAtMs
        if (elapsed < NETWORK_RESTART_DEBOUNCE_MS) {
            val remainingMs = (NETWORK_RESTART_DEBOUNCE_MS - elapsed).coerceAtLeast(250L)
            pendingNetworkHandle = newNetworkHandle
            restartHandler.removeCallbacks(trailingNetworkRestart)
            if (!destroyed) {
                restartHandler.postDelayed(trailingNetworkRestart, remainingMs)
            }
            return false
        }
        restartHandler.removeCallbacks(trailingNetworkRestart)
        pendingNetworkHandle = 0L
        lastNetworkRestartAtMs = now

        // 6/9/2026: antes acá había un `stopVpn(); startVpn()` pegados. Ese par era la
        // causa raíz de "se cae el internet": ver el comentario largo de scheduleRestart().
        val transport = describePhysicalTransport(newNetworkHandle)
        val reason = if (transport != null) "cambio de conectividad ($transport)" else "cambio de conectividad"
        scheduleRestart(RESTART_SETTLE_MS, reason)
        return true
    }

    /**
     * Android invoca esto cuando revoca el permiso de VPN de la app (otra VPN
     * toma el control, o el sistema fuerza la desconexion). La implementacion
     * por defecto solo detiene el servicio; aca se reintenta reestablecer de
     * inmediato si aún hay políticas activas que requieran la VPN.
     */
    override fun onRevoke() {
        if (destroyed || !com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(this)) {
            android.util.Log.i("KosherVPN", "onRevoke(): sin políticas activas (o destruido); deteniendo VPN sin reintentar.")
            com.ejemplo.locksuite.diag.DiagLog.i("vpn", "VPN revocada sin políticas activas; se detiene")
            stopVpn()
            stopSelf()
            return
        }
        // 6/9/2026: acá también estaba el `stopVpn(); startVpn()` pegado. Y este caso es
        // el PEOR de los tres para hacerlo así, porque `onRevoke()` significa que el
        // sistema ya está desmontando la interfaz por su cuenta: crear la nueva encima
        // es pisarse con el propio desmontaje. Ver scheduleRestart().
        android.util.Log.w("KosherVPN", "onRevoke(): la VPN fue revocada externamente. Reestableciendo.")
        com.ejemplo.locksuite.diag.DiagLog.w("vpn", "La VPN fue revocada externamente (otra VPN o el sistema); se reintenta")
        scheduleRestart(RESTART_SETTLE_MS, "la VPN fue revocada externamente")
    }

    override fun onDestroy() {
        destroyed = true
        if (instance === this) instance = null
        com.ejemplo.locksuite.diag.DiagLog.i("vpn", "Servicio VPN destruido (onDestroy)")
        restartHandler.removeCallbacksAndMessages(null)
        pendingNetworkHandle = 0L
        restartPendingUntilMs = 0L
        validatedByNetworkHandle.clear()
        if (hotPrefsListenerRegistered) {
            try { mdmPrefs.unregisterOnSharedPreferenceChangeListener(hotPrefsListener) } catch (_: Exception) { }
            hotPrefsListenerRegistered = false
        }
        unregisterNetworkWatcher()
        stopVpn()
        super.onDestroy()
    }
}
