package com.ejemplo.locksuite.provisioning

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import com.ejemplo.locksuite.provisioning.adb.ClassicAdbChannelOpener
import com.ejemplo.locksuite.provisioning.adb.SetupStateBypassScript
import com.ejemplo.locksuite.provisioning.adb.WirelessDebugLocator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

object LocalProvisioningProbe {

    enum class RecommendedPath {
        ALREADY_ACTIVE,
        ROOT_SU,
        LOCAL_ADB_READY,
        NEEDS_ADB_SETUP
    }

    data class Report(
        val isAlreadyDeviceOwner: Boolean,
        val rootAvailable: Boolean,
        val adbOpenPort: Int?,
        val adbConfiguredPort: Int?,
        val adbEnabledInSettings: Boolean,
        val wirelessDebugSupported: Boolean = WirelessDebugLocator.isSupported(),
        val wirelessDebugEnabled: Boolean = false,
        val wifiConnected: Boolean = true,
        val deviceAdminSupported: Boolean = true,
        val setupStateBypassSupported: Boolean = SetupStateBypassScript.canUseSetupStateBypass(Build.VERSION.SDK_INT)
    ) {
        val recommendedPath: RecommendedPath
            get() = when {
                isAlreadyDeviceOwner -> RecommendedPath.ALREADY_ACTIVE
                rootAvailable -> RecommendedPath.ROOT_SU
                adbOpenPort != null -> RecommendedPath.LOCAL_ADB_READY
                else -> RecommendedPath.NEEDS_ADB_SETUP
            }
    }

    suspend fun run(context: Context): Report = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val isDo = dpm.isDeviceOwnerApp(appContext.packageName)
        val snap = ClassicAdbChannelOpener.inspect(appContext)
        val rootOk = if (snap.suBinaryPresent) testRootId() else false

        val wifiDebugEnabled = try {
            Settings.Global.getInt(appContext.contentResolver, "adb_wifi_enabled", 0) == 1
        } catch (_: Exception) {
            false
        }
        val wifiConnected = isWifiConnected(appContext)
        val deviceAdminSupported = try {
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_DEVICE_ADMIN)
        } catch (_: Exception) {
            true
        }
        Report(
            isAlreadyDeviceOwner = isDo,
            rootAvailable = rootOk,
            adbOpenPort = snap.openPort,
            adbConfiguredPort = snap.configuredPort,
            adbEnabledInSettings = snap.adbEnabledInSettings,
            wirelessDebugSupported = WirelessDebugLocator.isSupported(),
            wirelessDebugEnabled = wifiDebugEnabled,
            wifiConnected = wifiConnected,
            deviceAdminSupported = deviceAdminSupported,
            setupStateBypassSupported = SetupStateBypassScript.canUseSetupStateBypass(Build.VERSION.SDK_INT)
        )
    }

    private fun isWifiConnected(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Exception) {
            false
        }
    }

    internal fun readProcessOutputBounded(
        proc: Process,
        timeoutMs: Long,
        maxBytes: Int = 262_144
    ): String? {
        val output = java.io.ByteArrayOutputStream()
        val reader = Thread({
            try {
                val buf = ByteArray(4096)
                var total = 0
                proc.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        val remaining = maxBytes - total
                        if (remaining > 0) {
                            val toWrite = minOf(n, remaining)
                            output.write(buf, 0, toWrite)
                            total += toWrite
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }, "LockSuite-ProcDrain").apply {
            isDaemon = true
            start()
        }
        if (!waitForExit(proc, timeoutMs)) {
            proc.destroy()
            reader.join(2_000L)
            return null
        }
        reader.join(2_000L)
        return output.toString(Charsets.UTF_8.name())
    }

    /**
     * Espera a que [proc] termine, como mucho [timeoutMs]. No usa `Process.waitFor(tiempo)` ni
     * `destroyForcibly()` porque recién existen en Android 8: en 7.0 y 7.1 lanzaban `NoSuchMethodError`, que
     * ningún `catch (Exception)` atrapa, y LockSuite se cerraba al activarse desde el propio celular (B.173).
     */
    private fun waitForExit(proc: Process, timeoutMs: Long): Boolean {
        val start = System.nanoTime()
        while (true) {
            try {
                proc.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                if (System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(timeoutMs)) return false
                Thread.sleep(20L)
            }
        }
    }

    private fun testRootId(): Boolean {
        return try {
            val proc = ProcessBuilder("su", "-c", "id")
                .redirectErrorStream(true)
                .start()
            val out = readProcessOutputBounded(proc, 3_000L) ?: return false
            out.contains("uid=0")
        } catch (_: Exception) {
            false
        }
    }

    fun hasWriteSecureSettings(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
}
