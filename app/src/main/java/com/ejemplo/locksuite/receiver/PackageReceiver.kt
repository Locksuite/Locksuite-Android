package com.ejemplo.locksuite.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.ejemplo.locksuite.mdm.AppController
import com.ejemplo.locksuite.util.FirebaseDeviceSync
import com.ejemplo.locksuite.util.PrefsHelper
import com.ejemplo.locksuite.util.UpdateFlowManager

class PackageReceiver : BroadcastReceiver() {

    companion object {
        /**
         * Paquete que la TIENDA ADMINISTRADA está instalando ahora (22/9/2026).
         *
         * `SelfUpdater.downloadAndInstallApk()` lo anota justo antes del commit. Sin esto,
         * con la instalación bloqueada, el bloque de "instalación no autorizada" de acá
         * abajo DESINSTALABA la app recién bajada de la Tienda: la Tienda instala paquetes
         * que están en `globalSettings/allowedPackages`, no en la lista local
         * `allowed_packages`, que es lo único que este receptor miraba.
         */
        const val KEY_STORE_INSTALL_PKG = "store_install_pkg"
        const val KEY_STORE_INSTALL_AT = "store_install_at"
        private const val KEY_STORE_INSTALL_PREFIX = "store_install_ts_"
        private const val STORE_INSTALL_WINDOW_MS = 15 * 60 * 1000L

        /** Registra un paquete que la Tienda o el instalador local está por instalar. */
        fun markStoreInstall(context: Context, packageName: String) {
            val now = System.currentTimeMillis()
            PrefsHelper.getMdmPrefs(context).edit()
                .putString(KEY_STORE_INSTALL_PKG, packageName)
                .putLong(KEY_STORE_INSTALL_AT, now)
                .putLong(KEY_STORE_INSTALL_PREFIX + packageName, now)
                .commit()
        }

        /** @param at el momento por el que se pregunta: ahora, o cuando la app quedó instalada. */
        fun isStoreInstalling(
            context: Context,
            packageName: String,
            at: Long = System.currentTimeMillis()
        ): Boolean {
            val prefs = PrefsHelper.getMdmPrefs(context)
            val perPkgAt = prefs.getLong(KEY_STORE_INSTALL_PREFIX + packageName, 0L)
            if (perPkgAt > 0L && Math.abs(at - perPkgAt) < STORE_INSTALL_WINDOW_MS) {
                return true
            }
            val storePkg = prefs.getString(KEY_STORE_INSTALL_PKG, null)
            val storeAt = prefs.getLong(KEY_STORE_INSTALL_AT, 0L)
            return storePkg == packageName && Math.abs(at - storeAt) < STORE_INSTALL_WINDOW_MS
        }

        /** Antirrebote: en algunos equipos el mismo evento llega dos veces seguidas. */
        @Volatile private var lastEventKey: String = ""
        @Volatile private var lastEventAt: Long = 0L
    }

    override fun onReceive(context: Context, intent: Intent) {
        handle(context, intent)
        // Recién después de atenderlo: si el proceso muere en el medio, el próximo arranque lo retoma.
        com.ejemplo.locksuite.mdm.MissedInstallSweep.note(context, intent)
    }

    private fun handle(context: Context, intent: Intent) {
        // 7/11/2026 (B.112): onReceive corre en el hilo principal; una excepción acá mataba el proceso.
        com.ejemplo.locksuite.util.Safe.guard("PackageReceiver.onReceive") {
            if (!com.ejemplo.locksuite.LockSuiteApplication.isStorageUnlocked(context)) return
            val action = intent.action
            Log.i("PackageReceiver", "Acción de paquete recibida: $action")

            // Mismo evento repetido en menos de 2 s (receptor de Manifest + el registrado en
            // tiempo de ejecución, o un fabricante que duplica el broadcast): se atiende una
            // sola vez. Desinstalar dos veces, o sincronizar dos veces, no suma nada.
            if (action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REMOVED ||
                action == Intent.ACTION_PACKAGE_REPLACED) {
                val key = "$action|${intent.data?.schemeSpecificPart}|${intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)}"
                val now = android.os.SystemClock.elapsedRealtime()
                synchronized(PackageReceiver::class.java) {
                    if (key == lastEventKey && now - lastEventAt < 2_000L) return
                    lastEventKey = key
                    lastEventAt = now
                }
                AppController.invalidateEligibleCache()
                com.ejemplo.locksuite.service.KosherVpnService.invalidateInstalledAppsCache()
                FirebaseDeviceSync.invalidateAppsSyncCache()
            }
        
            val prefs = PrefsHelper.getMdmPrefs(context)

            if (action == com.ejemplo.locksuite.mdm.TempInstallWindowManager.ACTION_EXPIRED) {
                Log.i("PackageReceiver", "🔒 Alarma de ventana temporal de instalación alcanzada. Cerrando...")
                try {
                    com.ejemplo.locksuite.mdm.TempInstallWindowManager.checkAndExpire(context)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                return
            }

            if (action == com.ejemplo.locksuite.mdm.TempSuspendManager.ACTION_EXPIRED) {
                Log.i("PackageReceiver", "🔒 Alarma de suspensión temporal alcanzada. Reanudando protección...")
                try {
                    com.ejemplo.locksuite.mdm.TempSuspendManager.checkAndExpire(context)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                return
            }

            try {
                com.ejemplo.locksuite.mdm.TempSuspendManager.checkAndExpire(context)
            } catch (_: Exception) {}

            if (action == "INSTALL_SAFETY_TIMEOUT") {
                Log.w("PackageReceiver", "⏰ Timeout de seguridad de instalación alcanzado. Restaurando restricciones MDM...")
                try {
                    if (!UpdateFlowManager.isRunning(context)) {
                        com.ejemplo.locksuite.util.SelfUpdater.resetActiveSystemCommits()
                        val policyManager = com.ejemplo.locksuite.mdm.PolicyManager(context)
                        policyManager.restoreInstallRestrictions()
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                return
            }

            if (action == UpdateFlowManager.ACTION_TIMEOUT) {
                Log.w("PackageReceiver", "⏳ Tiempo límite de actualización alcanzado. Cerrando el flujo y re-bloqueando...")
                UpdateFlowManager.forceCleanup(context, UpdateFlowManager.RESULT_TIMEOUT)
                return
            }
            if (action == com.ejemplo.locksuite.util.PlayStoreSurgicalManager.ACTION_TIMEOUT) {
                Log.w("PackageReceiver", "⏳ Tiempo límite de ventana quirúrgica alcanzado. Cerrando y re-bloqueando...")
                com.ejemplo.locksuite.util.PlayStoreSurgicalManager.finish(context, success = false, reason = "timeout")
                return
            }

            // Mientras LockSuite está suspendido no se re-suspende ni se desinstala
            // nada: el administrador levantó las restricciones a propósito.
            if (com.ejemplo.locksuite.mdm.PolicyManager(context).isLockSuiteSuspended()) {
                if (action == Intent.ACTION_PACKAGE_ADDED ||
                    action == Intent.ACTION_PACKAGE_REMOVED ||
                    action == Intent.ACTION_PACKAGE_REPLACED) {
                    try {
                        FirebaseDeviceSync.requestSync(context)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
                return
            }

            val packageName = intent.data?.schemeSpecificPart ?: return
            val isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)

            if (action == Intent.ACTION_PACKAGE_REMOVED && !isReplacing) {
                com.ejemplo.locksuite.mdm.AppUnhideGuard.clear(context, packageName)
            }

            val isIntentionalUnhide = action == Intent.ACTION_PACKAGE_ADDED &&
                com.ejemplo.locksuite.mdm.AppUnhideGuard.isIntentionalUnhideBroadcast(
                    isReplacing = isReplacing,
                    recentlyUnhidden = com.ejemplo.locksuite.mdm.AppUnhideGuard.isRecentlyUnhidden(context, packageName)
                )
            if (isIntentionalUnhide) {
                Log.i("PackageReceiver", "👁️ Paquete desocultado por LockSuite ($packageName): se omite auto-desinstalación y re-bloqueo.")
            }

            val updatingPkg = prefs.getString("updating_package", null)
            val openModeEffective = try {
                com.ejemplo.locksuite.mdm.PolicyManager(context).isPlayStoreOpenNoImagesEffective()
            } catch (_: Exception) {
                false
            }
            if (action == Intent.ACTION_PACKAGE_REPLACED || action == Intent.ACTION_PACKAGE_ADDED) {
                if (updatingPkg != null && updatingPkg == packageName) {
                    // Señal del sistema de que la instalación terminó de verdad.
                    // Todo el cierre (overlay, HOME, restaurar restricciones, cancelar
                    // la alarma) vive en un solo lugar para que no haya dos caminos de
                    // salida que se pisen ni ninguno que se olvide del overlay.
                    Log.i("PackageReceiver", "✅ Actualización/Instalación de $packageName completada. Cerrando el flujo...")
                    UpdateFlowManager.finish(context, UpdateFlowManager.RESULT_UPDATED, null)
                }
                if (com.ejemplo.locksuite.util.PlayStoreSurgicalManager.isTargetPackage(context, packageName)) {
                    com.ejemplo.locksuite.util.PlayStoreSurgicalManager.onPackageCompleted(context, packageName)
                }
            }

            if (action == Intent.ACTION_PACKAGE_ADDED && !isReplacing && !isIntentionalUnhide) {
                val isInstallBlockedAdmin = prefs.getBoolean("install_apps_blocked_admin", false)
                val isInstallBlockedProg = prefs.getBoolean("install_blocked_programmatic", false)
                val isTempInstallActive = com.ejemplo.locksuite.mdm.TempInstallWindowManager.isActive(context)
                val surgicalActive = com.ejemplo.locksuite.util.PlayStoreSurgicalManager.mustKeepPlayStoreOpen(context)
                if (com.ejemplo.locksuite.mdm.PlayStoreOpenModePolicy.shouldEnforcePackageAllowlist(
                        installAppsBlockedAdmin = isInstallBlockedAdmin,
                        installBlockedProgrammatic = isInstallBlockedProg,
                        openModeEffective = openModeEffective,
                        tempInstallActive = isTempInstallActive,
                        surgicalActive = surgicalActive
                    )
                ) {
                    val allowed = prefs.getStringSet("allowed_packages", null) ?: emptySet()
                    val appController = AppController(context)
                    val isSystemApp = try {
                        val ai = context.packageManager.getApplicationInfo(packageName, 0)
                        (ai.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                    } catch (_: Exception) {
                        false
                    }
                    val isWebViewOrTrichrome = packageName == "com.google.android.webview" ||
                        packageName == "com.android.webview" ||
                        packageName.startsWith("com.google.android.trichromelibrary")
                    val storeInstalling = isStoreInstalling(context, packageName)
                    val recentlyUpdated = UpdateFlowManager.wasRecentlyUpdated(context, packageName)
                    val wlDecision = try {
                        com.ejemplo.locksuite.mdm.WhitelistManager(context).allDecisions()[packageName]
                    } catch (_: Exception) { null }
                    // B.101 (29/10/2026): lo que la Tienda Play ofrece ahora no se desinstala. El
                    // flujo de instalación ya deja pasar a su paquete por `updating_package`; esto
                    // cubre el hueco entre que la sesión de instalación termina y el flujo cierra.
                    val offeredByStore = try {
                        com.ejemplo.locksuite.mdm.PlayStoreManager.isAllowedByStore(context, packageName)
                    } catch (_: Exception) { false }

                    val surgicalTarget = com.ejemplo.locksuite.util.PlayStoreSurgicalManager.isTargetPackage(context, packageName) ||
                        com.ejemplo.locksuite.util.PlayStoreSurgicalManager.wasRecentlyCompleted(context, packageName)

                    val isAllowed = allowed.contains(packageName) ||
                        wlDecision == com.ejemplo.locksuite.mdm.WhitelistManager.STATE_ALLOW ||
                        offeredByStore ||
                        packageName == context.packageName ||
                        packageName == updatingPkg ||
                        recentlyUpdated ||
                        surgicalTarget ||
                        storeInstalling ||
                        isSystemApp ||
                        isWebViewOrTrichrome ||
                        appController.isCritical(packageName) ||
                        appController.isPartialBlockOnly(packageName)
                    if (!isAllowed) {
                        val appLabel = try {
                            val ai = context.packageManager.getApplicationInfo(packageName, 0)
                            context.packageManager.getApplicationLabel(ai).toString().trim().ifEmpty { packageName }
                        } catch (_: Exception) {
                            packageName
                        }
                        Log.w("PackageReceiver", "🚫 Intento de instalación no autorizado: $packageName ($appLabel). Suspendiendo, ocultando y desinstalando...")
                        try {
                            com.ejemplo.locksuite.diag.DiagLog.i("pkg", "Instalación no autorizada desinstalada: $packageName ($appLabel)")
                        } catch (_: Exception) { }
                        try {
                            appController.lockAndUninstallUnauthorized(packageName)
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                        notifyUnauthorizedInstall(context, appLabel, packageName)
                        try {
                            FirebaseDeviceSync.requestSync(context)
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                        return
                    }
                }
            }

            // B.101: la Tienda Play anota qué instaló (y suelta lo que se desinstaló). Una
            // actualización (isReplacing) no cuenta: es la misma app.
            if (!isReplacing) {
                try {
                    if (action == Intent.ACTION_PACKAGE_ADDED && !isIntentionalUnhide) {
                        com.ejemplo.locksuite.mdm.PlayStoreManager.onPackageAdded(context, packageName)
                    } else if (action == Intent.ACTION_PACKAGE_REMOVED) {
                        com.ejemplo.locksuite.mdm.PlayStoreManager.onPackageRemoved(context, packageName)
                    }
                } catch (e: Exception) {
                    Log.w("PackageReceiver", "Tienda Play: no se pudo registrar el cambio de $packageName: ${e.message}")
                }
            }
            // B.132/B.134: Tienda reclama instalaciones nuevas, reconcilia tras updates silenciosos
            // y dispara stubs embebidos cuando se instala o actualiza Android Auto desde la Tienda.
            if (!isIntentionalUnhide && (action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REPLACED)) {
                try {
                    com.ejemplo.locksuite.mdm.AuroraStoreManager.onPackageInstalled(context, packageName, isReplacing)
                } catch (e: Exception) {
                    Log.w("PackageReceiver", "Tienda Aurora: no se pudo registrar $packageName: ${e.message}")
                }
                if (packageName == com.ejemplo.locksuite.mdm.AndroidAutoStubs.PKG_ANDROID_AUTO &&
                    (isStoreInstalling(context, packageName) ||
                        UpdateFlowManager.wasRecentlyUpdated(context, packageName) ||
                        com.ejemplo.locksuite.util.PlayStoreSurgicalManager.isTargetPackage(context, packageName) ||
                        com.ejemplo.locksuite.util.PlayStoreSurgicalManager.wasRecentlyCompleted(context, packageName) ||
                        openModeEffective)
                ) {
                    try {
                        com.ejemplo.locksuite.mdm.AndroidAutoStubInstaller.ensureInstalledForAndroidAuto(context)
                    } catch (e: Exception) {
                        Log.w("PackageReceiver", "AndroidAutoStubInstaller: ${e.message}")
                    }
                }
            }

            if (action == Intent.ACTION_PACKAGE_ADDED ||
                action == Intent.ACTION_PACKAGE_REMOVED ||
                action == Intent.ACTION_PACKAGE_REPLACED) {
            
                // ACTION_PACKAGE_REMOVED se dispara con EXTRA_REPLACING = true cuando se está actualizando la app.
                // Para evitar doble sincronización durante una actualización (quitar + añadir),
                // ignoramos el REMOVED si es parte de un reemplazo.
                if (action == Intent.ACTION_PACKAGE_REMOVED && isReplacing) {
                    return
                }

                prefs.edit().putLong("launcher_packages_version", System.currentTimeMillis()).apply()

                // 28/10/2026 (B.99) — ESTA ERA LA CAUSA DE "GOOGLE PLAY NO ESTABA AL FRENTE".
                // Destapar Play Store (lo hace el flujo de actualización para poder abrirla) es,
                // para Android, "instalarla": llega PACKAGE_ADDED de com.android.vending. Este
                // bloque la volvía a suspender y ocultar en el acto, Android la cerraba a los
                // 0,2 s y el flujo la reabría sin fin (logcat del QEMAY-QM01, 27/10: 81 cierres
                // "hiding pkg" en 2 minutos). Mientras dura una actualización por Google Play no
                // se toca: la vuelve a bloquear el cierre del flujo, como siempre.
                val playStoreDelFlujo = packageName == "com.android.vending" &&
                    com.ejemplo.locksuite.mdm.PolicyManager.mustKeepPlayStoreOpen(context)
                if (playStoreDelFlujo) {
                    Log.i("PackageReceiver", "Google Play destapada por actualización o ventana temporal: no se re-bloquea ahora")
                }

                // Re-suspender de forma inmediata el paquete si fue instalado o actualizado y debe estar suspendido
                if (!playStoreDelFlujo && !isIntentionalUnhide &&
                    (action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REPLACED)
                ) {
                    try {
                        val appController = AppController(context)
                        val policyManager = com.ejemplo.locksuite.mdm.PolicyManager(context)
                    
                        // 1. Si es Play Store y debe estar suspendida
                        if (packageName == "com.android.vending") {
                            val shouldSuspendPlayStore = prefs.getBoolean("suspend_com.android.vending", prefs.getBoolean("install_apps_blocked_admin", false))
                            if (shouldSuspendPlayStore) {
                                appController.suspendApp(packageName, true)
                            }
                        }
                    
                        // 2. Si es un navegador y los navegadores deben estar suspendidos
                        if (policyManager.areBrowsersSuspended() && isPackageBrowser(context, packageName)) {
                            appController.suspendApp(packageName, true)
                        }
                    
                        // 3. Si es Android System WebView y debe estar suspendido
                        val isWebView = packageName == "com.google.android.webview" || packageName == "com.android.webview"
                        if (isWebView && policyManager.isSystemWebViewSuspended()) {
                            appController.suspendApp(packageName, true)
                        }
                    
                        // 4. Si la app estaba suspendida individualmente por el administrador o es popular no kosher
                        val isPopularBlocked = policyManager.isBlockPopularNonKosherEnabled() &&
                            com.ejemplo.locksuite.mdm.PopularNonKosherApps.isPopularNonKosher(packageName)
                        val isDefaultBlocked = !prefs.contains("suspend_$packageName") &&
                            AppController.DEFAULT_BLOCKED_PACKAGES.contains(packageName)
                        val isIndividuallySuspended = prefs.getBoolean("suspend_$packageName", false)
                        if (isIndividuallySuspended || isPopularBlocked || isDefaultBlocked) {
                            appController.suspendApp(packageName, true)
                            if (policyManager.isHideSuspendedApps()) {
                                appController.hideApp(packageName, true)
                            }
                        }

                        // 5. Si la app estaba oculta explícitamente por el administrador
                        if (prefs.getBoolean("hide_$packageName", false)) {
                            appController.hideApp(packageName, true)
                        }

                        // 6. Auto-bloqueo de WebView en Waze y DiDi fijado por cualquier perfil
                        //    (aplica también cuando la app se instala después de activar el perfil).
                        if (prefs.getBoolean(com.ejemplo.locksuite.mdm.PolicyManager.KEY_PROFILE_AUTO_BLOCK_WAZE_DIDI, false) &&
                            packageName in com.ejemplo.locksuite.mdm.WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES &&
                            !prefs.getBoolean(com.ejemplo.locksuite.mdm.PolicyManager.KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + packageName, false)
                        ) {
                            com.ejemplo.locksuite.mdm.WebViewBlockManager.setBlocked(context, packageName, true)
                            com.ejemplo.locksuite.mdm.PlayStoreManager.releaseWebViewOwnership(context, setOf(packageName))
                            com.ejemplo.locksuite.mdm.ClassicStorePolicyManager.releaseWebViewOwnership(context, setOf(packageName))
                        }
                    } catch (e: Exception) {
                        Log.e("PackageReceiver", "Error al re-suspender paquete tras actualización: $packageName", e)
                    }
                }

                // Sincronizar bloqueo de red (datos móviles + VPN) tanto tras instalación/actualización
                // como tras des-ocultar una app que ya tenía restricciones de red guardadas.
                if (action == Intent.ACTION_PACKAGE_ADDED || action == Intent.ACTION_PACKAGE_REPLACED) {
                    try {
                        val policyManager = com.ejemplo.locksuite.mdm.PolicyManager(context)
                        if (policyManager.isPerAppInternetBlocked(packageName)) {
                            policyManager.syncMeteredDataDisabledPackages()
                            BootReceiver.ensureVpnRunning(context)
                        }
                        if (com.ejemplo.locksuite.mdm.WebViewBlockManager.isBlocked(context, packageName)) {
                            BootReceiver.ensureVpnRunning(context)
                        }
                    } catch (e: Exception) {
                        Log.w("PackageReceiver", "Error sincronizando bloqueo de red para $packageName: ${e.message}")
                    }
                }

                try {
                    Log.i("PackageReceiver", "Sincronizando información de apps tras cambio en los paquetes.")
                    // Coalescida: una actualización de Play Store o una restauración dispara
                    // decenas de eventos seguidos, y cada syncDeviceInfo enumera TODAS las apps.
                    FirebaseDeviceSync.requestSync(context)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    private fun notifyUnauthorizedInstall(context: Context, appLabel: String, packageName: String) {
        try {
            val lang = com.ejemplo.locksuite.util.LocaleManager.getLang()
            val title = com.ejemplo.locksuite.ui.playstore.PlayStoreText.t(
                com.ejemplo.locksuite.ui.playstore.PlayStoreText.Key.UNAUTHORIZED_APP_TITLE,
                lang
            )
            val body = String.format(
                java.util.Locale.US,
                com.ejemplo.locksuite.ui.playstore.PlayStoreText.t(
                    com.ejemplo.locksuite.ui.playstore.PlayStoreText.Key.UNAUTHORIZED_APP_BODY_FMT,
                    lang
                ),
                appLabel
            )
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    android.widget.Toast.makeText(context.applicationContext, body, android.widget.Toast.LENGTH_LONG).show()
                } catch (_: Exception) { }
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            val channelId = "locksuite_install_block"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val channel = android.app.NotificationChannel(
                    channelId,
                    title,
                    android.app.NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(channel)
            }
            val storeIntent = com.ejemplo.locksuite.ui.playstore.PlayStoreActivity.intent(context)
            val piFlags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            } else {
                android.app.PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = android.app.PendingIntent.getActivity(
                context,
                ("unauth_$packageName").hashCode(),
                storeIntent,
                piFlags
            )
            val notif = androidx.core.app.NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(("unauth_$packageName").hashCode(), notif)
        } catch (e: Exception) {
            Log.w("PackageReceiver", "No se pudo mostrar aviso de app no autorizada: ${e.message}")
        }
    }

    private fun isPackageBrowser(context: Context, packageName: String): Boolean {
        if (packageName in com.ejemplo.locksuite.mdm.PolicyManager.KNOWN_BROWSER_PACKAGES) {
            return true
        }
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com"))
        val list = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, android.content.pm.PackageManager.ResolveInfoFlags.of(android.content.pm.PackageManager.MATCH_ALL.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_ALL)
        }
        return list.any { it.activityInfo.packageName == packageName }
    }

}
