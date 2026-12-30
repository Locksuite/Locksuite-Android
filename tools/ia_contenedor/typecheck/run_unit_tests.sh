#!/usr/bin/env bash
# Corre con JUnit, SIN Gradle, los tests unitarios que se pueden compilar sin Android (29/10/2026, B.101).
#
# Compila con el kotlinc de Gradle las clases de Kotlin "puro" que cubren los tests y los ejecuta
# con JUnitCore. Cubre 11 de los 15 archivos de test del proyecto (204 pruebas):
#   PlayStoreCatalogTest (49), EnrollmentProfilesStoreModeTest (11), PlayStoreUiLogicTest (22),
#   UpdateRoutePlannerTest, UpdateStepLogTest, PolicyReconcilerTest, GoogleVerificationPolicyTest,
#   DialerCodeScanTest, AndroidAutoStubsTest (91 entre todas) y, desde B.104 (1/11/2026),
#   PinCloudSyncPolicyTest (18) y SignInGateTest (13).
# NO cubre CommandMailboxTest, DnsPacketParserTest, NetworkForwarderTest ni QrLuminanceDecoderTest
# (necesitan más del entorno Android): esos solo corren con `gradlew testDebugUnitTest`.
#
# Uso:    bash tools/ia_contenedor/typecheck/run_unit_tests.sh [NombreDeTest ...]
#         (sin argumentos corre las 11; con argumentos, solo las que se nombran, p. ej. PlayStoreCatalogTest)
# Código de salida: 0 si todo pasa.
set -u
# shellcheck source=common.sh
source "$(dirname "${BASH_SOURCE[0]}")/common.sh" || exit $?

# Cada línea: <clase de test completa>|<fuentes bajo app/src/main/java/com/ejemplo/locksuite>|<test bajo app/src/test/java/com/ejemplo/locksuite>
SUITES=(
  "com.ejemplo.locksuite.mdm.PlayStoreCatalogTest|mdm/PlayStoreCatalog.kt|mdm/PlayStoreCatalogTest.kt"
  "com.ejemplo.locksuite.mdm.EnrollmentProfilesStoreModeTest|dns/DomainRuleTrie.kt mdm/WhitelistCatalog.kt mdm/MercadoPagoOffersPolicy.kt mdm/PlayStoreCatalog.kt mdm/WebViewPolicy.kt mdm/GoogleAccountWebPolicy.kt mdm/SantanderBlockPolicy.kt mdm/EmbeddedBrowserDetector.kt mdm/EnrollmentProfiles.kt|mdm/EnrollmentProfilesStoreModeTest.kt"
  "com.ejemplo.locksuite.mdm.EmbeddedBrowserDetectorTest|dns/DomainRuleTrie.kt mdm/WhitelistCatalog.kt mdm/MercadoPagoOffersPolicy.kt mdm/PlayStoreCatalog.kt mdm/WebViewPolicy.kt mdm/GoogleAccountWebPolicy.kt mdm/SantanderBlockPolicy.kt mdm/EmbeddedBrowserDetector.kt|mdm/EmbeddedBrowserDetectorTest.kt"
  "com.ejemplo.locksuite.ui.playstore.PlayStoreUiLogicTest|mdm/PlayStoreCatalog.kt mdm/AppRequestManager.kt ui/playstore/PlayStoreText.kt ui/playstore/PlayStoreRows.kt|ui/playstore/PlayStoreUiLogicTest.kt"
  "com.ejemplo.locksuite.mdm.UpdateRoutePlannerTest|mdm/UpdateRoutePlanner.kt|mdm/UpdateRoutePlannerTest.kt"
  "com.ejemplo.locksuite.mdm.UpdateStepLogTest|mdm/UpdateStepLog.kt|mdm/UpdateStepLogTest.kt"
  "com.ejemplo.locksuite.mdm.PolicyReconcilerTest|mdm/PolicyReconciler.kt|mdm/PolicyReconcilerTest.kt"
  "com.ejemplo.locksuite.mdm.GoogleVerificationPolicyTest|mdm/GoogleVerificationPolicy.kt|mdm/GoogleVerificationPolicyTest.kt"
  "com.ejemplo.locksuite.mdm.DialerCodeScanTest|mdm/DialerCodeScan.kt|mdm/DialerCodeScanTest.kt"
  "com.ejemplo.locksuite.mdm.AndroidAutoStubsTest|mdm/AndroidAutoStubs.kt|mdm/AndroidAutoStubsTest.kt"
  "com.ejemplo.locksuite.mdm.PinCloudSyncPolicyTest|mdm/PinCloudSyncPolicy.kt|mdm/PinCloudSyncPolicyTest.kt"
  "com.ejemplo.locksuite.util.SignInGateTest|util/SignInGate.kt|util/SignInGateTest.kt"
  "com.ejemplo.locksuite.provisioning.MultimediaProvisioningTest|provisioning/adb/AdbProtocol.kt provisioning/adb/AdbFrameStream.kt provisioning/adb/AdbAuthKey.kt provisioning/adb/AccountAuthenticatorGateScript.kt provisioning/adb/Ed25519Group.kt provisioning/adb/Spake2Context.kt provisioning/adb/AdbPairingCipher.kt provisioning/adb/AdbPairingCodec.kt provisioning/adb/WirelessDebugLocator.kt provisioning/adb/WirelessProvisioningState.kt|provisioning/MultimediaProvisioningTest.kt"
  "com.ejemplo.locksuite.provisioning.SetupStateBypassScriptTest|provisioning/adb/AdbProtocol.kt provisioning/adb/SetupStateBypassScript.kt|provisioning/SetupStateBypassScriptTest.kt"
  # 6/11/2026 (B.110) — registro de diagnóstico remoto (paquete diag, solo la parte pura)
  "com.ejemplo.locksuite.diag.DiagEventTest|diag/DiagEvent.kt|diag/DiagEventTest.kt"
  "com.ejemplo.locksuite.diag.DiagSanitizerTest|diag/DiagSanitizer.kt|diag/DiagSanitizerTest.kt"
  "com.ejemplo.locksuite.diag.DiagRingAndLimiterTest|diag/DiagEvent.kt diag/DiagRing.kt diag/DiagRateLimiter.kt|diag/DiagRingAndLimiterTest.kt"
  "com.ejemplo.locksuite.diag.DiagUploadPolicyTest|diag/DiagEvent.kt diag/DiagUploadPolicy.kt|diag/DiagUploadPolicyTest.kt"
  "com.ejemplo.locksuite.diag.DiagExitsAndLogcatTest|diag/DiagEvent.kt diag/DiagSanitizer.kt diag/DiagExits.kt diag/DiagLogcatParser.kt|diag/DiagExitsAndLogcatTest.kt"
  "com.ejemplo.locksuite.diag.StackTraceGrouperTest|diag/StackTraceGrouper.kt|diag/StackTraceGrouperTest.kt"
  # 7/11/2026 (B.112) — autorreparación del zombi de accesibilidad y red para hilos de trabajo
  "com.ejemplo.locksuite.util.ZombieHealPolicyTest|util/ZombieHealPolicy.kt|util/ZombieHealPolicyTest.kt"
  "com.ejemplo.locksuite.util.CrashNetPolicyTest|util/CrashNetPolicy.kt|util/CrashNetPolicyTest.kt"
  # 24/11/2026 (B.128) — Split APKs (.apks, .xapk, .apkm) en tienda clásica y ruta silenciosa
  "com.ejemplo.locksuite.mdm.SplitApkBundleTest|mdm/BinaryManifestParser.kt mdm/UpdateRoutePlanner.kt mdm/SplitApkBundle.kt|mdm/SplitApkBundleTest.kt"
  # 24/11/2026 (B.129) — Auto-reencendido de accesibilidad y rebote selectivo en Ajustes
  "com.ejemplo.locksuite.mdm.AccessibilityBouncePolicyTest|mdm/AccessibilityBouncePolicy.kt|mdm/AccessibilityBouncePolicyTest.kt"
  "com.ejemplo.locksuite.mdm.WebViewProfileDefaultsTest|mdm/WebViewPolicy.kt mdm/PlayStoreCatalog.kt|mdm/WebViewProfileDefaultsTest.kt"
  # 26/11/2026 (B.132) — Tienda Aurora (tercera tienda silenciosa)
  "com.ejemplo.locksuite.mdm.AuroraStoreCatalogTest|mdm/PlayStoreCatalog.kt mdm/AuroraStoreCatalog.kt|mdm/AuroraStoreCatalogTest.kt"
  "com.ejemplo.locksuite.ui.aurora.AuroraStoreUiLogicTest|mdm/PlayStoreCatalog.kt ui/aurora/AuroraStoreText.kt|ui/aurora/AuroraStoreUiLogicTest.kt"
  # 2/12/2026 — Resolución multi-servidor OTA y Tienda (locksuite.download + Google)
  "com.ejemplo.locksuite.mdm.OtaUrlResolverTest|mdm/OtaUrlResolver.kt|mdm/OtaUrlResolverTest.kt"
  # B.156 / B.157 — Play Store confinada sin imágenes + Ventana Quirúrgica + Origen de descarga
  "com.ejemplo.locksuite.mdm.PlayStoreOpenModePolicyTest|mdm/PlayStoreOpenModePolicy.kt|mdm/PlayStoreOpenModePolicyTest.kt"
  "com.ejemplo.locksuite.mdm.PlayStoreDownloadSourcePolicyTest|mdm/PlayStoreDownloadSourcePolicy.kt|mdm/PlayStoreDownloadSourcePolicyTest.kt"
  "com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicyTest|mdm/PlayStoreSurgicalPolicy.kt|mdm/PlayStoreSurgicalPolicyTest.kt"
  # B.159 — Bloqueo DNS de imágenes y Street View en Google Maps
  "com.ejemplo.locksuite.mdm.MapsNoImagesPolicyTest|mdm/MapsNoImagesPolicy.kt|mdm/MapsNoImagesPolicyTest.kt"
  # B.160–B.163 — Canal Beta, Chrome DO, HaGeZi, Asistente, WhatsApp Media, ML Clips
  "com.ejemplo.locksuite.mdm.BetaUpdatePolicyTest|mdm/BetaUpdatePolicy.kt|mdm/BetaUpdatePolicyTest.kt"
  "com.ejemplo.locksuite.mdm.ChromePolicyTest|mdm/MercadoPagoOffersPolicy.kt mdm/MercadoLibreClipsPolicy.kt mdm/ChromePolicy.kt|mdm/ChromePolicyTest.kt"
  "com.ejemplo.locksuite.mdm.HageziListsPolicyTest|mdm/BetaUpdatePolicy.kt mdm/OtaUrlResolver.kt mdm/HageziListsPolicy.kt|mdm/HageziListsPolicyTest.kt"
  "com.ejemplo.locksuite.mdm.AssistantBlockPolicyTest|mdm/AssistantBlockPolicy.kt|mdm/AssistantBlockPolicyTest.kt"
  "com.ejemplo.locksuite.mdm.WhatsAppMediaPolicyTest|mdm/MercadoPagoOffersPolicy.kt mdm/WhatsAppPolicy.kt mdm/WhatsAppMediaPolicy.kt|mdm/WhatsAppMediaPolicyTest.kt"
  "com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicyTest|mdm/MercadoPagoOffersPolicy.kt mdm/MercadoLibreClipsPolicy.kt|mdm/MercadoLibreClipsPolicyTest.kt"
  # B.168 — Tienda Camino A (Google Play FDFE directo, pure Kotlin)
  "com.ejemplo.locksuite.store.fdfe.ProtoWireTest|store/fdfe/ProtoWire.kt store/fdfe/FdfeModels.kt store/fdfe/PlayDirectUrlPolicy.kt store/fdfe/FdfeDeliveryParser.kt|store/fdfe/ProtoWireTest.kt"
  "com.ejemplo.locksuite.store.fdfe.FdfeDeliveryParserTest|store/fdfe/ProtoWire.kt store/fdfe/FdfeModels.kt store/fdfe/PlayDirectUrlPolicy.kt store/fdfe/FdfeDeliveryParser.kt|store/fdfe/FdfeDeliveryParserTest.kt"
  "com.ejemplo.locksuite.store.fdfe.PlayDirectUrlPolicyTest|store/fdfe/FdfeModels.kt store/fdfe/FdfeHeaders.kt store/fdfe/PlayDirectUrlPolicy.kt|store/fdfe/PlayDirectUrlPolicyTest.kt"
  # B.170 — Íconos de lanzador configurables por el usuario (Google Verify y Tienda)
  "com.ejemplo.locksuite.mdm.LauncherIconsPolicyTest|mdm/LauncherIconsPolicy.kt|mdm/LauncherIconsPolicyTest.kt"
  # B.171 — Bloqueo DNS de imágenes/videos en Cookidoo, ZonaProp y MyHeritage
  "com.ejemplo.locksuite.mdm.CookidooMediaPolicyTest|mdm/MercadoPagoOffersPolicy.kt mdm/CookidooMediaPolicy.kt|mdm/CookidooMediaPolicyTest.kt"
  "com.ejemplo.locksuite.mdm.ZonapropMediaPolicyTest|mdm/MercadoPagoOffersPolicy.kt mdm/ZonapropMediaPolicy.kt|mdm/ZonapropMediaPolicyTest.kt"
  "com.ejemplo.locksuite.mdm.MyHeritageMediaPolicyTest|mdm/MercadoPagoOffersPolicy.kt mdm/MyHeritageMediaPolicy.kt|mdm/MyHeritageMediaPolicyTest.kt"
)

declare -A SEEN=()
FILES=(); CLASSES=()
for line in "${SUITES[@]}"; do
  IFS='|' read -r cls srcs tst <<< "$line"
  if [ "$#" -gt 0 ]; then
    keep=0; for a in "$@"; do [ "${cls##*.}" = "$a" ] && keep=1; done
    [ "$keep" -eq 1 ] || continue
  fi
  CLASSES+=("$cls")
  for s in $srcs; do
    f="$SRC/com/ejemplo/locksuite/$s"
    [ -n "${SEEN[$f]:-}" ] || { SEEN[$f]=1; FILES+=("$f"); }
  done
  FILES+=("$TESTS/com/ejemplo/locksuite/$tst")
done
[ "${#CLASSES[@]}" -gt 0 ] || { echo "Ningún test coincide con: $*" >&2; exit 2; }

OUT="$TC_WORK/unit-out"
rm -rf "$OUT"; mkdir -p "$OUT"
java -cp "$CP_COMPILER" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -nowarn -no-stdlib -no-reflect -jvm-target 17 \
  -cp "$CP_STDLIB:$CP_JUNIT:$ANDROID_JAR" -d "$OUT" "${FILES[@]}" 2>&1 | tc_quiet
[ "${PIPESTATUS[0]}" -eq 0 ] || { echo "No compiló." >&2; exit 1; }

java -cp "$OUT:$CP_STDLIB:$CP_JUNIT:$ANDROID_JAR" org.junit.runner.JUnitCore "${CLASSES[@]}" 2>&1 | tc_quiet | tail -40
exit "${PIPESTATUS[0]}"
