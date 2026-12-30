package com.ejemplo.locksuite.emu

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.os.UserManager
import com.ejemplo.locksuite.LockSuiteApplication
import com.ejemplo.locksuite.dns.RuleType
import com.ejemplo.locksuite.mdm.EnrollmentProfiles
import com.ejemplo.locksuite.mdm.GracePeriodManager
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.receiver.BootReceiver
import com.ejemplo.locksuite.security.PinManager
import com.ejemplo.locksuite.security.SessionManager
import com.ejemplo.locksuite.service.KosherVpnService
import com.ejemplo.locksuite.service.LockSuiteAccessibilityService
import com.ejemplo.locksuite.service.WatchdogForegroundService
import com.ejemplo.locksuite.util.AccessibilityEnforcer
import com.ejemplo.locksuite.util.AdBlocker
import com.ejemplo.locksuite.util.PrefsHelper
import org.json.JSONObject
import java.io.File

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
        // Lo corto se contesta en el momento; lo largo se consulta después con `state`.
        Thread {
            worker.join(6_000L)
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
            "pin" -> { PinManager.saveAdminPin(ctx, a); PinManager.isPinConfigured(ctx).toString() }
            // Cualquier `setAlgo(Boolean)` de PolicyManager.
            "set" -> pm.javaClass.getMethod(a, Boolean::class.javaPrimitiveType).invoke(pm, b == "true").toString()
            "pref" -> PrefsHelper.getMdmPrefs(ctx).all[a].toString()
            "profile" -> applyProfile(pm, a).toString()
            "grace" -> pm.applyMasterProfile(EnrollmentProfiles.LEVEL_GRACE, a.toLong() * 1000L).toString()
            "harden" -> GracePeriodManager.checkAndHarden(ctx).toString()
            "reapply" -> { pm.reapplyAllRestrictions(); "OK" }
            "adblock" -> { AdBlocker.reloadAsync(ctx); "OK" }
            "open" -> {
                SessionManager.openSession()
                ctx.startActivity(
                    Intent().setClassName(ctx, a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
                "OK"
            }
            "diag" -> diag(ctx, a.toIntOrNull() ?: 40)
            else -> "orden desconocida: $cmd"
        }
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

    private fun diag(ctx: Context, lines: Int): String {
        val f = File(ctx.createDeviceProtectedStorageContext().filesDir, "diag_ring.log")
        return if (f.exists()) f.readLines().takeLast(lines).joinToString("\n") else "(sin registro)"
    }
}
