package com.ejemplo.locksuite.receiver

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.Base64
import android.util.Log
import com.ejemplo.locksuite.mdm.GracePeriodManager
import com.ejemplo.locksuite.mdm.PlayStoreManager
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.mdm.StealthModeManager
import com.ejemplo.locksuite.security.PinManager
import com.ejemplo.locksuite.util.FirebaseDeviceSync
import com.ejemplo.locksuite.util.PrefsHelper
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Recibe un preset `.locksuite` firmado desde WebADB / ADB durante la instalación inicial.
 * Protegido por `android.permission.WRITE_SECURE_SETTINGS` para que apps comunes no puedan invocarlo.
 *
 * Respuesta síncrona del broadcast:
 *  - `result = 1`, `data = "OK:preset=<nombre>|pin=<SEEDED|ALREADY_SET|INVALID|NONE>"`
 *  - `result = 2`, `data = "ERR:<MOTIVO>"`
 */
class PresetProvisioningReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_APPLY_INSTALL_PRESET) return
        val pending = goAsync()
        val appCtx = context.applicationContext

        Thread({
            var code = RESULT_ERR
            var resultData = "ERR:UNKNOWN"
            var tempFileToDelete: File? = null
            try {
                val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                if (!dpm.isDeviceOwnerApp(appCtx.packageName)) {
                    code = RESULT_ERR
                    resultData = "ERR:NOT_DEVICE_OWNER"
                    return@Thread
                }

                val b64 = intent.getStringExtra(EXTRA_PRESET_B64)
                val pathExtra = intent.getStringExtra(EXTRA_PRESET_PATH)
                val expectedSha = intent.getStringExtra(EXTRA_PRESET_SHA256)

                val jsonString: String = if (!b64.isNullOrBlank()) {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    if (bytes.size > MAX_PRESET_BYTES) {
                        code = RESULT_ERR
                        resultData = "ERR:PRESET_TOO_LARGE"
                        return@Thread
                    }
                    String(bytes, Charsets.UTF_8)
                } else if (!pathExtra.isNullOrBlank() && !expectedSha.isNullOrBlank()) {
                    val extDir = appCtx.getExternalFilesDir(null)?.canonicalFile
                    val target = File(pathExtra).canonicalFile
                    if (extDir == null || !target.path.startsWith(extDir.path + File.separator) || !target.isFile) {
                        code = RESULT_ERR
                        resultData = "ERR:INVALID_PATH"
                        return@Thread
                    }
                    tempFileToDelete = target
                    if (target.length() > MAX_PRESET_BYTES) {
                        code = RESULT_ERR
                        resultData = "ERR:PRESET_TOO_LARGE"
                        return@Thread
                    }
                    val bytes = target.readBytes()
                    val actualSha = sha256Hex(bytes)
                    if (!constantTimeEquals(actualSha, expectedSha.trim().lowercase(Locale.ROOT))) {
                        code = RESULT_ERR
                        resultData = "ERR:SHA256_MISMATCH"
                        return@Thread
                    }
                    String(bytes, Charsets.UTF_8)
                } else {
                    code = RESULT_ERR
                    resultData = "ERR:MISSING_PRESET"
                    return@Thread
                }

                val pm = PolicyManager(appCtx)
                if (!pm.verifyPresetSignature(jsonString)) {
                    Log.e(TAG, "Firma HMAC de preset rechazada")
                    code = RESULT_ERR
                    resultData = "ERR:SIGNATURE_INVALID"
                    return@Thread
                }

                val rootObj = JSONObject(jsonString)
                val dataObj = rootObj.getJSONObject("data")
                val presetName = rootObj.optString("presetName", "Preset Personalizado")
                    .trim()
                    .ifEmpty { "Preset Personalizado" }
                    .take(80)

                pm.ensureInitialAutoProvisioning(activateVpnBlock = false)

                val wantsAdbBlock = dataObj.optJSONObject("restrictions")
                    ?.optBoolean(UserManager.DISALLOW_DEBUGGING_FEATURES, false) == true

                val applied = pm.importPolicyPresetJson(
                    jsonString = jsonString,
                    applyDefaultWebViewBlocks = true,
                    deferDebuggingRestriction = true
                )
                if (!applied) {
                    code = RESULT_ERR
                    resultData = "ERR:IMPORT_FAILED"
                    return@Thread
                }

                if (wantsAdbBlock) {
                    // Esperar 15 s para que WebADB termine de abrir la app y correr su verificación
                    // antes de que DISALLOW_DEBUGGING_FEATURES corte el canal USB ADB.
                    Handler(Looper.getMainLooper()).postDelayed({
                        try {
                            PolicyManager(appCtx).setDebuggingFeaturesBlocked(true)
                        } catch (t: Throwable) {
                            Log.w(TAG, "Bloqueo diferido de depuración falló: ${t.message}")
                        }
                    }, 15_000L)
                }

                if (dataObj.has("stealthModeEnabled")) {
                    StealthModeManager.setStealthEnabled(
                        appCtx,
                        dataObj.optBoolean("stealthModeEnabled", false),
                        applyNowIfSafe = true
                    )
                }

                dataObj.optJSONArray("playStoreExtras")?.let { extrasArr ->
                    PlayStoreManager.replaceExtras(appCtx, extrasArr.toString())
                }

                GracePeriodManager.cancel(appCtx, "preset de instalación aplicado")
                val prefs = PrefsHelper.getMdmPrefs(appCtx)
                val edit = prefs.edit()
                    .putBoolean("grace_ever_started", true)
                    .putBoolean("initial_profile_setup_done", true)
                if (prefs.getString("master_profile_id", "").isNullOrBlank()) {
                    val masterId = dataObj.optString("masterProfileId", "")
                        .trim()
                        .ifEmpty { "preset_personalizado" }
                    edit.putString("master_profile_id", masterId)
                }
                edit.apply()

                pm.saveLocalPreset(presetName, jsonString)

                var pinStatus = "NONE"
                val pinObj = dataObj.optJSONObject("adminPin")
                if (pinObj != null) {
                    val rawPinHash = pinObj.optString("pinHash", "").trim()
                    val rawPinSalt = pinObj.optString("pinSalt", "").trim()
                    val rawLocalHash = pinObj.optString("pinLocalHash", "").trim()
                    val rawLocalSalt = pinObj.optString("pinLocalSalt", "").trim()

                    val shaHash = if (PinManager.isPbkdf2Format(rawPinHash)) null else rawPinHash.ifEmpty { null }
                    val shaSalt = if (PinManager.isPbkdf2Format(rawPinHash)) null else rawPinSalt.ifEmpty { null }
                    val localHash = when {
                        rawLocalHash.isNotEmpty() -> rawLocalHash
                        PinManager.isPbkdf2Format(rawPinHash) -> rawPinHash
                        else -> null
                    }
                    val localSalt = when {
                        rawLocalSalt.isNotEmpty() -> rawLocalSalt
                        PinManager.isPbkdf2Format(rawPinHash) -> rawPinSalt
                        else -> null
                    }

                    pinStatus = when (
                        PinManager.seedPrehashedAdminPinBundleIfAbsent(
                            appCtx,
                            shaHash,
                            shaSalt,
                            localHash,
                            localSalt
                        )
                    ) {
                        PinManager.SeedPinResult.SEEDED -> "SEEDED"
                        PinManager.SeedPinResult.ALREADY_SET -> "ALREADY_SET"
                        PinManager.SeedPinResult.INVALID -> "INVALID"
                    }
                }

                try {
                    FirebaseDeviceSync.requestSync(appCtx)
                } catch (_: Throwable) {}

                val safeName = presetName.replace("|", " ").replace("\n", " ").trim()
                code = RESULT_OK
                resultData = "OK:preset=$safeName|pin=$pinStatus"
                Log.i(TAG, "Preset de instalación aplicado: $resultData")
            } catch (se: SecurityException) {
                Log.e(TAG, "Firma de preset rechazada: ${se.message}")
                code = RESULT_ERR
                resultData = "ERR:SIGNATURE_INVALID"
            } catch (t: Throwable) {
                Log.e(TAG, "Falló el aprovisionamiento del preset: ${t.message}", t)
                code = RESULT_ERR
                resultData = "ERR:${t.javaClass.simpleName}"
            } finally {
                try {
                    tempFileToDelete?.delete()
                } catch (_: Throwable) {}
                try {
                    pending.setResultCode(code)
                    pending.setResultData(resultData)
                    pending.finish()
                } catch (_: Throwable) {}
            }
        }, "LockSuitePresetProvision").apply { isDaemon = false }.start()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 16) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    companion object {
        private const val TAG = "PresetProvision"
        const val ACTION_APPLY_INSTALL_PRESET = "com.ejemplo.locksuite.action.APPLY_INSTALL_PRESET"
        const val EXTRA_PRESET_B64 = "preset_b64"
        const val EXTRA_PRESET_PATH = "preset_path"
        const val EXTRA_PRESET_SHA256 = "preset_sha256"
        private const val MAX_PRESET_BYTES = 512 * 1024
        private const val RESULT_OK = Activity.RESULT_FIRST_USER // 1
        private const val RESULT_ERR = Activity.RESULT_FIRST_USER + 1 // 2
    }
}
