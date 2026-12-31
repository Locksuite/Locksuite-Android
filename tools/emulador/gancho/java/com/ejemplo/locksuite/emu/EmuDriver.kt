package com.ejemplo.locksuite.emu

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.ProxyInfo
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import android.webkit.WebViewClient
import com.ejemplo.locksuite.LockSuiteApplication
import com.ejemplo.locksuite.dns.RuleType
import com.ejemplo.locksuite.mdm.EnrollmentProfiles
import com.ejemplo.locksuite.mdm.GracePeriodManager
import com.ejemplo.locksuite.mdm.Layer3Audit
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.provisioning.LocalProvisioningProbe
import com.ejemplo.locksuite.receiver.BootReceiver
import com.ejemplo.locksuite.security.PinManager
import com.ejemplo.locksuite.security.SessionManager
import com.ejemplo.locksuite.service.KosherVpnService
import com.ejemplo.locksuite.service.LockSuiteAccessibilityService
import com.ejemplo.locksuite.service.WatchdogForegroundService
import com.ejemplo.locksuite.util.AccessibilityEnforcer
import com.ejemplo.locksuite.util.AdBlocker
import com.ejemplo.locksuite.util.PrefsHelper
import com.ejemplo.locksuite.util.SelfUpdater
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.net.ProxySelector
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * El «control remoto» de la prueba en Android emulado. Vive en tools/emulador y se copia a la
 * variante release SOLO en la máquina que corre esa prueba: la app publicada no lo tiene.
 *
 * `adb shell am broadcast -n com.ejemplo.locksuite/.emu.EmuDriver --es cmd state`
 */
class EmuDriver : BroadcastReceiver() {

    companion object {
        @Volatile private var busy: String? = null
        @Volatile private var last: String = ""
    }

    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val cmd = intent.getStringExtra("cmd") ?: "state"
        val a = intent.getStringExtra("a") ?: ""
        val b = intent.getStringExtra("b") ?: ""
        if (cmd == "state") {
            resultData = state(ctx).toString()
            return
        }
        busy = cmd
        last = ""
        val pending = goAsync()
        val worker = Thread({
            last = try {
                run(ctx, cmd, a, b)
            } catch (t: Throwable) {
                "ERROR $t"
            }
            busy = null
        }, "EmuDriver")
        worker.start()
        // Lo corto se contesta en el momento; lo largo se consulta después con `state`. Android da 10 s en total, y el
        // hilo de la pantalla puede haber estado 5 esperando a una app colgada antes de llegar acá.
        Thread {
            worker.join(3_000L)
            pending.setResultData(if (worker.isAlive) "EN_CURSO" else last)
            pending.finish()
        }.start()
    }

    private fun state(ctx: Context): JSONObject {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
        val now = SystemClock.elapsedRealtime()
        return JSONObject()
            .put("pid", android.os.Process.myPid())
            .put("owner", dpm.isDeviceOwnerApp(ctx.packageName))
            .put("tunnel", KosherVpnService.isTunnelRunning)
            .put("health", KosherVpnService.tunnelHealth(ctx))
            .put("readyAt", KosherVpnService.tunnelReadyAtMs)
            .put("heals", KosherVpnService.tunnelHeals)
            .put("in", KosherVpnService.tunnelPacketsIn.get())
            .put("fwd", KosherVpnService.tunnelForwardedQueriesIn.get())
            .put("up", KosherVpnService.tunnelUpstreamResponsesOut.get())
            .put("blk", KosherVpnService.tunnelBlockedResponsesOut.get())
            .put("out", KosherVpnService.tunnelResponsesOut.get())
            .put("vpnWanted", BootReceiver.shouldVpnBeRunning(ctx))
            .put("watchdog", WatchdogForegroundService.isRunning())
            .put("acc", LockSuiteAccessibilityService.instance != null)
            .put("accRunning", AccessibilityEnforcer.isServiceRunning(ctx))
            .put("accVerdict", AccessibilityEnforcer.lastVerdict.name)
            .put("rules", LockSuiteApplication.domainRuleManager.getAllRules().size)
            .put("pin", PinManager.isPinConfigured(ctx))
            .put("grace", GracePeriodManager.isActive(ctx))
            .put("now", now)
            .put("busy", busy ?: "")
            .put("last", last)
    }

    private fun run(ctx: Context, cmd: String, a: String, b: String): String {
        val pm = PolicyManager(ctx)
        return when (cmd) {
            "rule" -> LockSuiteApplication.domainRuleManager.setRule(a, RuleType.valueOf(b)).toString()
            "unrule" -> { LockSuiteApplication.domainRuleManager.clearRule(a); "OK" }
            "internet" -> pm.setInternetBlocked(a == "off").toString()
            "vpn" -> pm.setVpnConfigBlocked(a == "on").toString()
            "trypin" -> {
                // `tryPin` es de la versión nueva; la publicada tiene solo `verifyPin`.
                val m = PinManager.javaClass.methods.firstOrNull { it.name == "tryPin" }
                if (m == null) PinManager.verifyPin(ctx, a).toString()
                else m.invoke(PinManager, ctx, a)!!.javaClass.simpleName
            }
            "pin" -> { PinManager.saveAdminPin(ctx, a); PinManager.isPinConfigured(ctx).toString() }
            // Cualquier `setAlgo(Boolean)` de PolicyManager.
            "set" -> pm.javaClass.getMethod(a, Boolean::class.javaPrimitiveType).invoke(pm, b == "true").toString()
            "pref" -> PrefsHelper.getMdmPrefs(ctx).all[a].toString()
            "profile" -> applyProfile(pm, a).toString()
            "grace" -> pm.applyMasterProfile(EnrollmentProfiles.LEVEL_GRACE, a.toLong() * 1000L).toString()
            // Un perfil maestro que se corta: el proceso muere a los [b] ms, como si se apagara el celular.
            "cutprofile" -> {
                Thread { SystemClock.sleep(b.toLong()); android.os.Process.killProcess(android.os.Process.myPid()) }.start()
                pm.applyMasterProfile(a, if (a == EnrollmentProfiles.LEVEL_GRACE) 600_000L else 0L).toString()
            }
            // Lo mismo, justo al apagar su pantalla de inicio: el proceso muere a los [a] ms de empezar.
            "cutlauncher" -> {
                Thread { SystemClock.sleep(a.toLong()); android.os.Process.killProcess(android.os.Process.myPid()) }.start()
                pm.setKosherLauncherEnabled(false).toString()
            }
            "harden" -> GracePeriodManager.checkAndHarden(ctx).toString()
            "reapply" -> { pm.reapplyAllRestrictions(); "OK" }
            "adblock" -> { AdBlocker.reloadAsync(ctx); "OK" }
            "open" -> {
                SessionManager.openSession()
                allowPhotos(ctx as Application)
                // Varias pantallas (compras, lanzador) están apagadas hasta que se prende su interruptor.
                ctx.packageManager.setComponentEnabledSetting(
                    ComponentName(ctx.packageName, a),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP
                )
                val open = Intent().setClassName(ctx, a)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                if (b.isNotEmpty()) open.putExtra("verification_url", b)
                ctx.startActivity(open)
                "OK"
            }
            "diag" -> diag(ctx, a.toIntOrNull() ?: 40)
            "texts" -> texts()
            "logout" -> { SessionManager.closeSession(); "OK" }
            "launcher" -> pm.setKosherLauncherEnabled(a == "true", false).toString()
            // Lo mismo desde el hilo de la pantalla, como el interruptor del panel: cuántos ms lo deja ocupado.
            "launcherui" -> {
                val took = AtomicReference("vencido")
                val done = CountDownLatch(1)
                Handler(Looper.getMainLooper()).post {
                    val t = SystemClock.elapsedRealtime()
                    pm.setKosherLauncherEnabled(a == "true", false)
                    took.set("${SystemClock.elapsedRealtime() - t}")
                    done.countDown()
                }
                done.await(60, TimeUnit.SECONDS)
                took.get()
            }
            // Avisos seguidos de la app [a] durante [b] segundos: cuánto deja cada uno ocupado el hilo de la pantalla.
            "notices" -> notices(a, b.toLong() * 1_000L)
            // Una falla de verdad en el hilo principal, un instante después de contestar.
            "crash" -> {
                Handler(Looper.getMainLooper()).postDelayed({ throw IllegalStateException("falla de prueba") }, 500L)
                "OK"
            }
            // Desde el próximo arranque, el proceso nace como a veces en Android 11 (ver BadStart). Con «ver», cómo está este.
            "badstart" -> {
                if (a == "on") BadStart.flag(ctx).createNewFile() else if (a == "off") BadStart.flag(ctx).delete()
                BadStart.check(ctx)
            }
            "audit" -> Layer3Audit.instantanea(ctx).joinToString(" / ") { "${it.origen}: ${it.motivo}" }
            "restrictions" -> {
                val r = ctx.getSystemService(UserManager::class.java).userRestrictions
                r.keySet().filter { r.getBoolean(it) }.sorted().joinToString(" ")
            }
            // La activación desde el propio celular le pregunta cosas a la consola de Android.
            "probe" -> {
                val sdk = LocalProvisioningProbe.readProcessOutputBounded(
                    ProcessBuilder("getprop", "ro.build.version.sdk").start(), 3_000L
                )
                "sdk=${sdk?.trim()} ${runBlocking { LocalProvisioningProbe.run(ctx) }.recommendedPath}"
            }
            // Deja instalar solo [a]: es el modo en que filtra PackageReceiver y no el sistema. Sin [a], nada.
            "onlyinstall" -> {
                PrefsHelper.getMdmPrefs(ctx).edit()
                    .putStringSet("allowed_packages", if (a.isEmpty()) emptySet() else setOf(a)).commit()
                pm.setInstallAppsBlocked(true).toString()
            }
            "install" -> install(ctx, a)
            "keepadb" -> { EmuKeeper.start(ctx, remember = true); "OK" }
            "wifiproxy" -> wifiProxy(ctx, a)
            "proxies" -> proxies(ctx)
            "web" -> web(ctx, a)
            else -> "orden desconocida: $cmd"
        }
    }

    /** Devuelve «peor, suma de las de más de 1 s, total» en ms, y cuántos avisos fueron. */
    private fun notices(pkg: String, ms: Long): String {
        val main = Handler(Looper.getMainLooper())
        val start = SystemClock.elapsedRealtime()
        var worst = 0L
        var busyMs = 0L
        var count = 0
        while (SystemClock.elapsedRealtime() - start < ms) {
            val sent = SystemClock.elapsedRealtime()
            val done = CountDownLatch(1)
            main.post {
                val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                event.packageName = pkg
                LockSuiteAccessibilityService.instance?.onAccessibilityEvent(event)
                done.countDown()
            }
            done.await()
            val took = SystemClock.elapsedRealtime() - sent
            worst = maxOf(worst, took)
            if (took > 1_000L) busyMs += took
            count++
            Thread.sleep(400L)
        }
        return "$worst $busyMs ${SystemClock.elapsedRealtime() - start} $count"
    }

    /** Instala por el mismo camino que la Tienda y las actualizaciones. Sin [apk], LockSuite se reinstala a sí misma. */
    private fun install(ctx: Context, apk: String): String {
        val own = apk.isEmpty()
        val copy = File(ctx.cacheDir, "prueba.apk")
        File(if (own) ctx.applicationInfo.sourceDir else apk).copyTo(copy, overwrite = true)
        val pkg = if (own) ctx.packageName else ctx.packageManager.getPackageArchiveInfo(copy.path, 0)!!.packageName
        return runBlocking { SelfUpdater.commitLocalApkFiles(ctx, pkg, "Prueba", listOf("base.apk" to copy)) } ?: "OK"
    }

    /** El perfil entero menos el bloqueo de depuración, que dejaría a la prueba sin ADB. */
    private fun applyProfile(pm: PolicyManager, level: String): Boolean {
        val data = EnrollmentProfiles.buildData(level) ?: return false
        (data.optJSONObject("restrictions") ?: JSONObject().also { data.put("restrictions", it) })
            .put(UserManager.DISALLOW_DEBUGGING_FEATURES, false)
        val canon = pm.javaClass.getDeclaredMethod("canonicalizeJson", Any::class.java).apply { isAccessible = true }
        val sign = pm.javaClass.getDeclaredMethod("computeHmacSha256", String::class.java).apply { isAccessible = true }
        val root = JSONObject()
            .put("presetName", "Prueba $level")
            .put("createdAt", System.currentTimeMillis())
            .put("version", 1)
            .put("data", data)
            .put("signature", sign.invoke(pm, canon.invoke(pm, data) as String) as String)
        return pm.importPolicyPresetJson(root.toString())
    }

    /** Le pone (o le saca, con «no») un proxy al Wi-Fi del emulador, como quien lo escribe en Ajustes. */
    @Suppress("DEPRECATION")
    private fun wifiProxy(ctx: Context, hostPort: String): String {
        val wifi = ctx.getSystemService(WifiManager::class.java)
        val conf = WifiConfiguration().apply {
            SSID = "\"AndroidWifi\""
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
            // Sin decirle nada, Android deja el que estaba: para sacarlo hay que pasarle null.
            httpProxy = if (hostPort == "no") null
                else ProxyInfo.buildDirectProxy(hostPort.substringBefore(':'), hostPort.substringAfter(':').toInt())
        }
        val id = wifi.addNetwork(conf)
        val on = id >= 0 && wifi.enableNetwork(id, true)
        wifi.reconnect()
        return "red=$id activada=$on"
    }

    private fun proxies(ctx: Context): String {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val nets = cm.allNetworks.joinToString { "${cm.getLinkProperties(it)?.interfaceName}=${cm.getLinkProperties(it)?.httpProxy}" }
        return "elegido=${ProxySelector.getDefault().select(URI("http://neverssl.com/"))} propiedad=${System.getProperty("http.proxyHost")}" +
            " redes=[$nets]"
    }

    /** Abre [url] en un WebView (el motor de Chrome) y cuenta cómo terminó. */
    private fun web(ctx: Context, url: String): String {
        val done = CountDownLatch(1)
        val result = AtomicReference("vencido")
        Handler(Looper.getMainLooper()).post {
            val view = WebView(ctx)
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, u: String) {
                    result.compareAndSet("vencido", "titulo=${v.title}")
                    done.countDown()
                }

                @Deprecated("Deprecated in Java")
                override fun onReceivedError(v: WebView, code: Int, text: String?, failing: String?) {
                    result.set("error $code $text")
                    done.countDown()
                }
            }
            view.loadUrl(url)
        }
        done.await(25, TimeUnit.SECONDS)
        return result.get()
    }

    /**
     * Lo que se lee en la pantalla: «texto, x, y» por renglón. Lo lee el servicio de LockSuite porque
     * `uiautomator` desconecta un rato a los demás servicios de accesibilidad, y el nuestro es uno.
     */
    private fun texts(): String {
        val root = LockSuiteAccessibilityService.instance?.rootInActiveWindow ?: return "SIN_SERVICIO"
        val out = StringBuilder()
        val r = Rect()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            val text = (node.text ?: node.contentDescription)?.toString()?.trim().orEmpty()
            if (text.isNotEmpty() && node.isVisibleToUser) {
                node.getBoundsInScreen(r)
                out.append(text.take(200).replace(Regex("[\\s\"]+"), " "))
                    .append('\t').append(r.centerX()).append('\t').append(r.centerY()).append('\n')
            }
            if (depth < 60) for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return out.toString()
    }

    private fun diag(ctx: Context, lines: Int): String {
        val f = File(ctx.createDeviceProtectedStorageContext().filesDir, "diag_ring.log")
        return if (f.exists()) f.readLines().takeLast(lines).joinToString("\n") else "(sin registro)"
    }
}
