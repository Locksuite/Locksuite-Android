package com.ejemplo.locksuite.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.service.WatchdogForegroundService
import com.ejemplo.locksuite.ui.auth.LoginActivity
import com.ejemplo.locksuite.util.Constants
import com.ejemplo.locksuite.util.PrefsHelper

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // 7/11/2026 (B.112): onReceive corre en el hilo principal; una excepción acá mataba el proceso.
        com.ejemplo.locksuite.util.Safe.guard("BootReceiver.onReceive") {
            val action = intent.action
            if (action == null || action !in ALLOWED_ACTIONS) return

            // 19/11/2026 (B.125, T2): quién arrancó este proceso, anotado una sola vez.
            com.ejemplo.locksuite.diag.DiagLog.firstEntry("broadcast $action")
            // 6/11/2026 (B.110): rastro del arranque / actualización para el panel (anda también en
            // Arranque Directo: el registro vive en el almacenamiento protegido del dispositivo).
            com.ejemplo.locksuite.diag.DiagLog.i("boot", "Broadcast de sistema: $action")

            if (!com.ejemplo.locksuite.LockSuiteApplication.isStorageUnlocked(context)) {
                android.util.Log.i("BootReceiver", "Almacenamiento bloqueado (Direct Boot) en $action. Esperando ACTION_BOOT_COMPLETED.")
                return
            }
            // 7/11/2026 (B.112): si el proceso nació con el equipo bloqueado, completar la
            // inicialización antes de arrancar servicios. Ver LockSuiteApplication.ensureUnlockedInit.
            com.ejemplo.locksuite.LockSuiteApplication.ensureUnlockedInit(context, "BootReceiver $action")

            // Alarma de respaldo: si la ventana de arranque protegido venció sin que la VPN
            // o el Watchdog hayan podido confirmar el filtro, se libera el proxy huérfano.
            // healStuckProxy() verifica isGateProxyPresent() y que la ventana NO esté vigente
            // según reloj monotónico, por lo que un caller externo no puede liberar antes de tiempo.
            if (action == ACTION_BOOT_GATE_TIMEOUT) {
                if (!com.ejemplo.locksuite.util.BootGate.isActive(context) &&
                    !com.ejemplo.locksuite.util.BootGate.isGateProxyPresent(context)
                ) {
                    return
                }
                android.util.Log.w("BootReceiver", "Alarma de seguridad de arranque protegido disparada. Verificando proxy huérfano.")
                com.ejemplo.locksuite.util.BootGate.healStuckProxy(context, "alarma de seguridad")
                return
            }

            if (action != Intent.ACTION_BOOT_COMPLETED &&
                action != "android.intent.action.LOCKED_BOOT_COMPLETED" &&
                action != Intent.ACTION_MY_PACKAGE_REPLACED) return

            android.util.Log.i("BootReceiver", "Recibido broadcast de sistema: $action")

            if (com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context).getBoolean("locksuite_purged", false)) {
                android.util.Log.i("BootReceiver", "Dispositivo purgado de emergencia. Ignorando arranque.")
                return
            }

            try {
                com.ejemplo.locksuite.provisioning.RomAutoEnroll.applyIfNeeded(context, "BootReceiver $action")
            } catch (e: Exception) {
                android.util.Log.w("BootReceiver", "RomAutoEnroll.applyIfNeeded: ${e.message}")
            }
            try {
                com.ejemplo.locksuite.mdm.TempSuspendManager.checkAndExpire(context)
            } catch (e: Exception) {
                android.util.Log.w("BootReceiver", "TempSuspendManager.checkAndExpire: ${e.message}")
            }

            // 0. ARRANQUE PROTEGIDO — lo PRIMERO de todo al encender el equipo. En una
            // actualización en caliente (ACTION_MY_PACKAGE_REPLACED) el sistema ya está
            // arriba y Always-On VPN + ensureVpnRunning() levantan el túnel en milisegundos;
            // poner y sacar el proxy global ahí solo sacude ConnectivityService sin necesidad.
            try {
                if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    com.ejemplo.locksuite.util.BootGate.healStuckProxy(context, "actualizacion de paquete")
                } else {
                    com.ejemplo.locksuite.util.BootGate.engage(context)
                }
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Error activando el arranque protegido: ${e.message}")
            }

            // 0b. Reglas DNS
            try {
                com.ejemplo.locksuite.LockSuiteApplication.ensureDomainRulesLoaded(context)
            } catch (e: Exception) {
                android.util.Log.w("BootReceiver", "No se pudieron cargar las reglas DNS: ${e.message}")
            }

            // 1. Iniciar los servicios INMEDIATAMENTE (Watchdog, VPN, Watermark)
            // No postergamos esto detrás de la reconciliación pesada de políticas: el proceso
            // necesita que el Watchdog y la VPN arranquen de inmediato para no arriesgar
            // que el arranque protegido quede clavado ni que Android cierre el proceso por ANR.
            try {
                val serviceIntent = Intent(context, WatchdogForegroundService::class.java)
                com.ejemplo.locksuite.util.ManagedServiceStarter.start(context, serviceIntent)
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Error iniciando Watchdog: ${e.message}")
            }

            ensureVpnRunning(context)

            try {
                val policyManager = PolicyManager(context)
                val wantWatermark = com.ejemplo.locksuite.mdm.WatermarkConfig.isEnabled(context) ||
                    (!policyManager.isLockSuiteSuspended() && policyManager.isKosherLauncherEnabled())
                if (wantWatermark && android.provider.Settings.canDrawOverlays(context)) {
                    val watermarkIntent = Intent(context, com.ejemplo.locksuite.service.WatermarkService::class.java)
                    com.ejemplo.locksuite.util.ManagedServiceStarter.start(context, watermarkIntent)
                }
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Error iniciando WatermarkService en boot: ${e.message}")
            }

            // 2. Re-aplicar restricciones MDM y sincronizar FUERA del broadcast.
            //
            // 19/11/2026 (B.125, T1) — ⚠️ ESTO ERA `goAsync()` Y ERA EL ANR. `goAsync()` NO
            // alarga el plazo del broadcast: Android sigue exigiendo `finish()` en 10 s
            // (primer plano) o 60 s (segundo plano) y después muestra «LockSuite no responde →
            // Cerrar app». Adentro corría una pasada completa de reapplyAllRestrictions()
            // (15–20 s en un Qin F21) que además esperaba a la que ya había lanzado
            // LockSuiteApplication en el mismo arranque: dos pasadas enteras antes de soltar el
            // broadcast. Cuatro ANR en 8 días en un celular, y dos veces LockSuite quedó muerto
            // 52 h y 4,5 h después de tocar «Cerrar app».
            //
            // Ahora el pedido no bloquea nada: ReconcileScheduler decide (una sola pasada por
            // arranque) y corre en su propio hilo. El proceso sigue vivo porque arriba ya se
            // arrancó el Watchdog (servicio en primer plano).
            //
            // REGLA DEL PROYECTO: goAsync() solo para trabajo acotado (< 5 s) con finish() en
            // un `finally`. Todo lo que pueda tardar más va a ReconcileScheduler, al Watchdog o
            // a WorkManager.
            com.ejemplo.locksuite.util.ReconcileScheduler.request(
                context, "broadcast $action", startup = true, afterBoot = true
            )

            // 3. Si LockSuite se actualizó con su pantalla de inicio adelante (o con el kiosco
            //    encendido y el sistema lo soltó al matar el proceso), volver a abrirla y re-anclar.
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                val appCtx = context.applicationContext
                Thread({
                    try {
                        val pm = PolicyManager(appCtx)
                        pm.restoreKosherLauncherAfterUpdateIfNeeded()
                        Thread.sleep(1_500L)
                        if (pm.isKosherLauncherEnabled() && !pm.isLockSuiteSuspended() &&
                            !com.ejemplo.locksuite.ui.launcher.KosherLauncherActivity.isCurrentlyInFront()
                        ) {
                            pm.restoreKosherLauncherAfterUpdateIfNeeded()
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("BootReceiver", "restoreKosherLauncherAfterUpdateIfNeeded: ${e.message}")
                    }
                }, "LockSuite-RestoreLauncher").start()
            }
        }
    }

    companion object {
        const val ACTION_BOOT_GATE_TIMEOUT = "com.ejemplo.locksuite.action.BOOT_GATE_TIMEOUT"

        private val ALLOWED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.LOCKED_BOOT_COMPLETED",
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_BOOT_GATE_TIMEOUT
        )

        /**
         * Determina si alguna política activa requiere que la VPN Kosher esté
         * corriendo. Extraído a una función compartida (antes esta condición
         * vivía duplicada/implícita) para que este chequeo y el que hace el
         * Watchdog para re-imponer DNS Privado periódicamente usen exactamente
         * el mismo criterio y no se desincronicen con el tiempo.
         */
        fun shouldVpnBeRunning(context: Context): Boolean {
            return try {
                if (com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
                    return false
                }
                val prefs = try {
                    PrefsHelper.getMdmPrefs(context)
                } catch (e: Exception) {
                    null
                }

                // Con LockSuite suspendido no corre ningún filtro de red: la VPN
                // de DNS es una restricción más y tiene que quedar apagada, si no
                // el Watchdog la volvería a levantar cada 20 segundos.
                if (prefs?.getBoolean("locksuite_suspended", false) == true) return false

                if (prefs?.getBoolean("locksuite_purged", false) == true) {
                    return false
                }

                val isVpnConfigBlocked = prefs?.getBoolean(android.os.UserManager.DISALLOW_CONFIG_VPN, false) ?: false
                val hasInternetCut = prefs?.getBoolean(com.ejemplo.locksuite.mdm.InternetCutPolicy.PREF_KEY, false) == true
                val hasAdBlocking = prefs?.getBoolean("global_ad_blocking", false) ?: false
                val hasHageziLists = prefs?.getBoolean(com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_DOH_BYPASS, false) == true ||
                    prefs?.getBoolean(com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_NSFW, false) == true ||
                    prefs?.getBoolean(com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_GAMBLING_FAKE, false) == true
                val hasGifsBlocked = prefs?.getBoolean("block_gifs", false) ?: false
                val hasMapsImagesBlocked = prefs?.getBoolean(com.ejemplo.locksuite.mdm.MapsNoImagesPolicy.PREF_KEY, false) == true
                val hasWaMediaStrict = prefs?.getBoolean(com.ejemplo.locksuite.mdm.WhatsAppMediaPolicy.PREF_STRICT, false) == true
                val hasWaMediaBalanced = prefs?.getBoolean(com.ejemplo.locksuite.mdm.WhatsAppMediaPolicy.PREF_BALANCED, false) == true
                val hasMlClipsBlocked = prefs?.getBoolean(com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.PREF_KEY, false) == true
                val hasSheinImagesBlocked = prefs?.getBoolean(com.ejemplo.locksuite.mdm.ShopAppsNoImagesPolicy.PREF_SHEIN, false) == true
                val hasAliExpressImagesBlocked = prefs?.getBoolean(com.ejemplo.locksuite.mdm.ShopAppsNoImagesPolicy.PREF_ALIEXPRESS, false) == true
                val hasSpotifyImagesBlocked = prefs?.getBoolean(com.ejemplo.locksuite.mdm.SpotifyMediaPolicy.PREF_KEY, false) == true
                val hasCookidooImagesBlocked = prefs?.getBoolean(com.ejemplo.locksuite.mdm.CookidooMediaPolicy.PREF_KEY, false) == true
                val hasZonapropImagesBlocked = prefs?.getBoolean(com.ejemplo.locksuite.mdm.ZonapropMediaPolicy.PREF_KEY, false) == true
                val hasMyHeritageImagesBlocked = prefs?.getBoolean(com.ejemplo.locksuite.mdm.MyHeritageMediaPolicy.PREF_KEY, false) == true
                val hasWaGroupLinksBlocked = prefs?.getBoolean(com.ejemplo.locksuite.mdm.WhatsAppGroupLinkPolicy.PREF_KEY, false) == true
                val hasWebViewBlocked = try {
                    com.ejemplo.locksuite.mdm.WebViewBlockManager.getBlockedPackages(context).isNotEmpty()
                } catch (e: Exception) {
                    false
                }
                val hasPerAppInternetBlocked = try {
                    com.ejemplo.locksuite.mdm.PolicyManager(context)
                        .getPerAppInternetBlockedPackages()
                        .isNotEmpty()
                } catch (e: Exception) {
                    false
                }
                val hasMercadoPagoVpnBlock = try {
                    com.ejemplo.locksuite.mdm.PolicyManager(context)
                        .isMercadoPagoBlockOffersVpnEnabled()
                } catch (e: Exception) {
                    false
                }
                // Reglas DNS personalizadas (seccion DNS del dashboard): si hay
                // al menos una, la VPN tiene que estar corriendo para poder
                // aplicarla. Antes no se chequeaba esto y una regla podia
                // quedar guardada sin efecto real si ninguna otra politica
                // (webview/adblock/gifs) mantenia la VPN activa.
                val hasCustomDnsRules = try {
                    com.ejemplo.locksuite.LockSuiteApplication.domainRuleManager.getAllRules().isNotEmpty()
                } catch (e: Exception) {
                    false
                }
                val isWhitelistEnabled = try {
                    com.ejemplo.locksuite.mdm.WhitelistManager(context).isEnabled()
                } catch (e: Exception) {
                    false
                }
                val hasWhitelistBlockedApps = try {
                    com.ejemplo.locksuite.mdm.WhitelistManager(context)
                        .allDecisions()
                        .values
                        .any { it == com.ejemplo.locksuite.mdm.WhitelistManager.STATE_BLOCK }
                } catch (e: Exception) {
                    false
                }
                val hasPlayStoreNoImages = try {
                    com.ejemplo.locksuite.mdm.PolicyManager(context).isPlayStoreOpenNoImagesEffective()
                } catch (e: Exception) {
                    false
                }
                val hasSurgicalPlay = try {
                    com.ejemplo.locksuite.util.PlayStoreSurgicalManager.isActive(context)
                } catch (_: Exception) {
                    false
                }

                isVpnConfigBlocked || hasInternetCut || hasAdBlocking || hasHageziLists || hasGifsBlocked || hasMapsImagesBlocked ||
                    hasWaMediaStrict || hasWaMediaBalanced || hasMlClipsBlocked ||
                    hasSheinImagesBlocked || hasAliExpressImagesBlocked ||
                    hasSpotifyImagesBlocked || hasCookidooImagesBlocked ||
                    hasZonapropImagesBlocked || hasMyHeritageImagesBlocked ||
                    hasWaGroupLinksBlocked || hasWebViewBlocked ||
                    hasPerAppInternetBlocked || hasMercadoPagoVpnBlock || hasCustomDnsRules ||
                    isWhitelistEnabled || hasWhitelistBlockedApps || hasPlayStoreNoImages || hasSurgicalPlay
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Fallo evaluando shouldVpnBeRunning: ${e.message}")
                false
            }
        }

        /**
         * @param force `true` ignora el espejo `isTunnelRunning` y manda arrancar igual.
         *   Es la red de seguridad para el caso en que el servicio esté vivo pero el túnel
         *   roto (por ejemplo `establish()` devolvió null y nadie lo reintentó). El
         *   Watchdog lo fuerza cada pocos minutos; el resto de las llamadas no.
         */
        @JvmOverloads
        fun ensureVpnRunning(context: Context, force: Boolean = false) {
            try {
                // 2/9/2026 (batería). Sin esta guarda se hacía un
                // startForegroundService() cada 20 s durante todo el día para un servicio
                // que ya estaba corriendo: puro IPC contra ActivityManagerService, más un
                // onStartCommand → startVpn() que sale por su propio `if (running) return`.
                // Ver KosherVpnService.isTunnelRunning.
                if (!force && com.ejemplo.locksuite.service.KosherVpnService.isTunnelRunning) {
                    return
                }
                if (shouldVpnBeRunning(context)) {
                    val vpnIntent = Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java)
                    com.ejemplo.locksuite.util.ManagedServiceStarter.start(context, vpnIntent)
                    android.util.Log.i("BootReceiver", "Verificando KosherVpnService (shouldVpnBeRunning=true).")
                }
            } catch (e: Exception) {
                android.util.Log.e("BootReceiver", "Fallo al intentar iniciar KosherVpnService: ${e.message}")
            }
        }
    }
}
