package com.ejemplo.locksuite.provisioning.adb

object AccountAuthenticatorGateScript {
    const val SNAPSHOT_PATH = "/data/local/tmp/.locksuite_authgate"
    const val SNAPSHOT_TMP_PATH = "/data/local/tmp/.locksuite_authgate.tmp"

    const val MARKER_RECOVERED_PREFIX = "__LS_RECOVERED__:"
    const val MARKER_DISABLED_PREFIX = "__LS_DISABLED__:"
    const val MARKER_DISABLE_SKIPPED_PREFIX = "__LS_DISABLE_SKIPPED__:"
    const val MARKER_ENABLED_PREFIX = "__LS_ENABLED__:"
    const val MARKER_RESTORE_FAILED_PREFIX = "__LS_RESTORE_FAILED__:"
    const val MARKER_DISABLE_ABORTED = "__LS_DISABLE_ABORTED__"
    const val MARKER_MULTI_USER_ABORT = "__LS_MULTI_USER_ABORT__:"
    const val MARKER_DPM_EXIT_PREFIX = "__LS_DPM_EXIT__:"
    const val MARKER_PRIV_GRANT_DONE = "__LS_PRIV_GRANT_DONE__"

    data class ParsedOutput(
        val dpmOutput: String,
        val dpmExitCode: Int?,
        val disabledPackages: List<String>,
        val reenabledPackages: List<String>,
        val failedToReenablePackages: List<String>,
        val recoveredFromPreviousRun: List<String>,
        val disableAbortedBeforeDpm: Boolean,
        val multiUserCount: Int?,
        val skippedDisablePackages: List<String> = emptyList()
    ) {
        val restorationClean: Boolean
            get() = failedToReenablePackages.isEmpty() &&
                disabledPackages.all { reenabledPackages.contains(it) }
    }

    private fun validateComponent(packageName: String, adminComponent: String) {
        validatePackageName(packageName)
        require(adminComponent.matches(Regex("^[a-zA-Z0-9_./\\$]+$"))) {
            "Componente admin inválido: $adminComponent"
        }
    }

    private fun validatePackageName(packageName: String) {
        require(packageName.matches(Regex("^[a-zA-Z0-9_.]+$"))) {
            "Nombre de paquete inválido: $packageName"
        }
    }

    /**
     * Nivel 1 (sin deshabilitar ninguna app): recupera cualquier snapshot previo huérfano,
     * cuenta usuarios reales (ignorando `pre-created`/`for_testing`) e intenta
     * `dpm set-device-owner` con fallback a `cmd device_policy`. Si activa, concede permisos.
     */
    fun buildDirectDpmAttempt(packageName: String, adminComponent: String): String {
        validateComponent(packageName, adminComponent)
        return buildString {
            append("SNAPSHOT='").append(SNAPSHOT_PATH).append("'; ")
            append("SELF='").append(packageName).append("'; ")
            append("ADMIN='").append(adminComponent).append("'; ")
            append(
                "if [ -f \"\$SNAPSHOT\" ]; then " +
                    "AF=0; " +
                    "while IFS= read -r p; do " +
                    "[ -z \"\$p\" ] && continue; " +
                    "pm enable --user 0 \"\$p\" >/dev/null 2>&1; " +
                    "if ! pm list packages --user 0 -d 2>/dev/null | grep -Fqx \"package:\$p\"; then " +
                    "echo \""
            ).append(MARKER_RECOVERED_PREFIX).append("\$p\"; " +
                "else echo \"").append(MARKER_RESTORE_FAILED_PREFIX).append("\$p\"; AF=1; fi; " +
                "done < \"\$SNAPSHOT\"; " +
                "[ \"\$AF\" -eq 0 ] && rm -f \"\$SNAPSHOT\"; " +
                "if [ -f \"\$SNAPSHOT\" ]; then echo \"").append(MARKER_DISABLE_ABORTED).append("\"; exit 70; fi; " +
                "fi; ")
            append(
                "USERS=\$(pm list users 2>/dev/null | grep 'UserInfo{' | grep -Eiv 'pre-created|for_testing' | wc -l | tr -d ' '); " +
                    "if [ -n \"\$USERS\" ] && [ \"\$USERS\" -gt 1 ]; then echo \""
            ).append(MARKER_MULTI_USER_ABORT).append("\$USERS\"; exit 72; fi; ")
            append(
                "DPM_OUT=\$(dpm set-device-owner \"\$ADMIN\" 2>&1); DPM_RC=\$?; " +
                    "case \"\$DPM_OUT\" in *\"not found\"*|*\"No such file\"*|*\"inaccessible\"*) " +
                    "DPM_OUT=\$(cmd device_policy set-device-owner \"\$ADMIN\" 2>&1); DPM_RC=\$? ;; esac; " +
                    "printf '%s\\n' \"\$DPM_OUT\"; " +
                    "echo \""
            ).append(MARKER_DPM_EXIT_PREFIX).append("\$DPM_RC\"; " +
                "if [ \"\$DPM_RC\" -eq 0 ]; then ")
            appendPostActivationPrivileges()
            append("fi; exit \"\$DPM_RC\"")
        }
    }

    /**
     * Nivel 3 (clásico Android <= 13 / Android 14–15 sin parche `CVE-2025-48633`):
     * pausa autenticadores temporalmente con snapshot seguro, protege teclados y paquetes
     * críticos de sistema/Xiaomi, ejecuta `dpm set-device-owner` (con fallback a
     * `cmd device_policy`) y restaura todo antes de salir.
     *
     * El tamaño total `"shell:$script\u0000"` debe mantenerse < `AdbProtocol.MAX_DATA` (4096 B).
     */
    fun buildActivation(packageName: String, adminComponent: String): String {
        validateComponent(packageName, adminComponent)
        return buildString {
            append("SNAPSHOT='").append(SNAPSHOT_PATH).append("'; ")
            append("SNAPSHOT_TMP='").append(SNAPSHOT_TMP_PATH).append("'; ")
            append("SELF='").append(packageName).append("'; ")
            append("ADMIN='").append(adminComponent).append("'; ")
            append(
                "restore_snapshot() { " +
                    "MODE=\"\$1\"; ANY_FAIL=0; " +
                    "if [ -f \"\$SNAPSHOT\" ]; then " +
                    "while IFS= read -r p; do [ -z \"\$p\" ] && continue; " +
                    "pm enable --user 0 \"\$p\" >/dev/null 2>&1; " +
                    "if ! pm list packages --user 0 -d 2>/dev/null | grep -Fqx \"package:\$p\"; then " +
                    "if [ \"\$MODE\" = 'recover' ]; then echo \""
            ).append(MARKER_RECOVERED_PREFIX).append("\$p\"; else echo \"")
                .append(MARKER_ENABLED_PREFIX).append("\$p\"; fi; " +
                    "else echo \"").append(MARKER_RESTORE_FAILED_PREFIX)
                .append("\$p\"; ANY_FAIL=1; fi; " +
                    "done < \"\$SNAPSHOT\"; " +
                    "[ \"\$ANY_FAIL\" -eq 0 ] && rm -f \"\$SNAPSHOT\"; " +
                    "fi; return \"\$ANY_FAIL\"; }; ")
            append("restore_snapshot recover; ")
            append("if [ -f \"\$SNAPSHOT\" ]; then echo \"")
                .append(MARKER_DISABLE_ABORTED).append("\"; exit 70; fi; ")
            append(
                "USERS=\$(pm list users 2>/dev/null | grep 'UserInfo{' | grep -Eiv 'pre-created|for_testing' | wc -l | tr -d ' '); " +
                    "if [ -n \"\$USERS\" ] && [ \"\$USERS\" -gt 1 ]; then echo \""
            ).append(MARKER_MULTI_USER_ABORT).append("\$USERS\"; exit 72; fi; ")
            append("rm -f \"\$SNAPSHOT_TMP\"; ")
            append(
                "PKGS=\$(cmd package query-services -a android.accounts.AccountAuthenticator 2>/dev/null " +
                    "| sed -n 's/.*packageName=\\([^ ,}]*\\).*/\\1/p' | sort -u); "
            )
            append(
                "for p in \$PKGS; do [ -z \"\$p\" ] && continue; " +
                    "case \"\$p\" in \"\$SELF\"|com.android.systemui|com.android.settings|com.xiaomi.account|com.xiaomi.finddevice|*inputmethod*|*gboard*|*honeyboard*|*swiftkey*) continue ;; esac; " +
                    "if pm list packages --user 0 -e 2>/dev/null | grep -Fqx \"package:\$p\"; then " +
                    "echo \"\$p\" >> \"\$SNAPSHOT_TMP\"; " +
                    "cp \"\$SNAPSHOT_TMP\" \"\$SNAPSHOT\" 2>/dev/null || true; " +
                    "if pm disable-user --user 0 \"\$p\" >/dev/null 2>&1; then echo \""
            ).append(MARKER_DISABLED_PREFIX).append("\$p\"; else echo \"")
                .append(MARKER_DISABLE_SKIPPED_PREFIX).append("\$p\"; " +
                    "grep -Fvx \"\$p\" \"\$SNAPSHOT_TMP\" > \"\$SNAPSHOT_TMP.ok\" 2>/dev/null || true; " +
                    "mv -f \"\$SNAPSHOT_TMP.ok\" \"\$SNAPSHOT_TMP\" 2>/dev/null || true; " +
                    "if [ -s \"\$SNAPSHOT_TMP\" ]; then cp \"\$SNAPSHOT_TMP\" \"\$SNAPSHOT\" 2>/dev/null || true; else rm -f \"\$SNAPSHOT\"; fi; " +
                    "fi; fi; done; rm -f \"\$SNAPSHOT_TMP\" \"\$SNAPSHOT_TMP.ok\"; ")
            append(
                "pm grant \"\$SELF\" android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 || true; " +
                    "appops set \"\$SELF\" 10008 allow >/dev/null 2>&1 || true; " +
                    "DPM_OUT=\$(dpm set-device-owner \"\$ADMIN\" 2>&1); DPM_RC=\$?; " +
                    "case \"\$DPM_OUT\" in *\"not found\"*|*\"No such file\"*|*\"inaccessible\"*) " +
                    "DPM_OUT=\$(cmd device_policy set-device-owner \"\$ADMIN\" 2>&1); DPM_RC=\$? ;; esac; " +
                    "printf '%s\\n' \"\$DPM_OUT\"; echo \""
            ).append(MARKER_DPM_EXIT_PREFIX).append("\$DPM_RC\"; " +
                "restore_snapshot active; if [ \"\$DPM_RC\" -eq 0 ]; then ")
            appendPostActivationPrivileges()
            append("fi; exit \"\$DPM_RC\"")
        }
    }

    /**
     * Genera solo la concesión de permisos privilegiados (`WRITE_SECURE_SETTINGS`, `ACTIVATE_VPN`,
     * `ACCESS_RESTRICTED_SETTINGS`, accesibilidad y optimización de batería) para equipos que ya
     * son Device Owner (p. ej., enrolamiento por QR o post-activación Setup-State).
     */
    fun buildPrivilegedGrantOnly(packageName: String): String {
        validatePackageName(packageName)
        return buildString {
            append("SELF='").append(packageName).append("'; ")
            append("appops set \"\$SELF\" 10008 allow >/dev/null 2>&1 || true; ")
            appendPostActivationPrivileges()
            append("echo \"").append(MARKER_PRIV_GRANT_DONE).append("\"; exit 0")
        }
    }

    private fun StringBuilder.appendPostActivationPrivileges() {
        append(
            "q(){ \"\$@\" >/dev/null 2>&1 || true; }; " +
                "q appops set \"\$SELF\" ACCESS_RESTRICTED_SETTINGS allow; " +
                "q pm grant \"\$SELF\" android.permission.WRITE_SECURE_SETTINGS; " +
                "q pm grant \"\$SELF\" android.permission.PACKAGE_USAGE_STATS; " +
                "q appops set \"\$SELF\" GET_USAGE_STATS allow; " +
                "q appops set \"\$SELF\" PACKAGE_USAGE_STATS allow; " +
                "q appops set \"\$SELF\" SYSTEM_ALERT_WINDOW allow; " +
                "q appops set \"\$SELF\" WRITE_SETTINGS allow; " +
                "q appops set \"\$SELF\" REQUEST_INSTALL_PACKAGES allow; " +
                "q appops set \"\$SELF\" ACTIVATE_VPN allow; " +
                "q pm grant \"\$SELF\" android.permission.POST_NOTIFICATIONS; " +
                "q pm grant \"\$SELF\" android.permission.CAMERA; " +
                "q dumpsys deviceidle whitelist +\"\$SELF\"; " +
                "q cmd deviceidle whitelist +\"\$SELF\"; " +
                "COMP=\"\$SELF/\$SELF.service.LockSuiteAccessibilityService\"; " +
                "CUR_A11Y=\$(settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\\r'); " +
                "if [ -z \"\$CUR_A11Y\" ] || [ \"\$CUR_A11Y\" = 'null' ]; then " +
                "q settings put secure enabled_accessibility_services \"\$COMP\"; " +
                "else case \":\$CUR_A11Y:\" in *\":\$COMP:\"*|*\":\$SELF/.service.LockSuiteAccessibilityService:\"*) ;; " +
                "*) q settings put secure enabled_accessibility_services \"\$CUR_A11Y:\$COMP\" ;; esac; fi; " +
                "q settings put secure accessibility_enabled 1; " +
                "(am start-foreground-service -n \"\$SELF/.service.WatchdogForegroundService\" >/dev/null 2>&1 || " +
                "am startservice -n \"\$SELF/.service.WatchdogForegroundService\" >/dev/null 2>&1 || true); "
        )
    }

    fun buildRestoration(extraPackages: Collection<String> = emptyList()): String {
        val validExtras = extraPackages.filter { it.matches(Regex("^[a-zA-Z0-9_.]+$")) }
        return buildString {
            append("SNAPSHOT='").append(SNAPSHOT_PATH).append("'; ")
            append("ANY_FAIL=0; ")
            append("enable_pkg() { p=\"\$1\"; [ -z \"\$p\" ] && return 0; ")
            append("pm enable --user 0 \"\$p\" >/dev/null 2>&1; ")
            append("if ! pm list packages --user 0 -d 2>/dev/null | grep -Fqx \"package:\$p\"; then ")
            append("echo \"").append(MARKER_ENABLED_PREFIX).append("\$p\"; ")
            append("else echo \"").append(MARKER_RESTORE_FAILED_PREFIX)
                .append("\$p\"; ANY_FAIL=1; fi; }; ")
            append(
                "if [ -f \"\$SNAPSHOT\" ]; then " +
                    "while IFS= read -r p; do enable_pkg \"\$p\"; done < \"\$SNAPSHOT\"; " +
                    "fi; "
            )
            for (pkg in validExtras) {
                append("enable_pkg '").append(pkg).append("'; ")
            }
            append("[ \"\$ANY_FAIL\" -eq 0 ] && rm -f \"\$SNAPSHOT\"; ")
            append("exit \"\$ANY_FAIL\"")
        }
    }

    fun parse(rawOutput: String): ParsedOutput {
        val disabled = mutableListOf<String>()
        val skippedDisable = mutableListOf<String>()
        val enabled = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val recovered = mutableListOf<String>()
        val dpmLines = mutableListOf<String>()
        var dpmExit: Int? = null
        var disableAborted = false
        var multiUserCount: Int? = null

        for (rawLine in rawOutput.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith(MARKER_RECOVERED_PREFIX) -> {
                    val pkg = line.removePrefix(MARKER_RECOVERED_PREFIX).trim()
                    if (pkg.isNotEmpty()) recovered.add(pkg)
                }
                line.startsWith(MARKER_DISABLED_PREFIX) -> {
                    val pkg = line.removePrefix(MARKER_DISABLED_PREFIX).trim()
                    if (pkg.isNotEmpty()) disabled.add(pkg)
                }
                line.startsWith(MARKER_DISABLE_SKIPPED_PREFIX) -> {
                    val pkg = line.removePrefix(MARKER_DISABLE_SKIPPED_PREFIX).trim()
                    if (pkg.isNotEmpty()) skippedDisable.add(pkg)
                }
                line.startsWith(MARKER_ENABLED_PREFIX) -> {
                    val pkg = line.removePrefix(MARKER_ENABLED_PREFIX).trim()
                    if (pkg.isNotEmpty()) enabled.add(pkg)
                }
                line.startsWith(MARKER_RESTORE_FAILED_PREFIX) -> {
                    val pkg = line.removePrefix(MARKER_RESTORE_FAILED_PREFIX).trim()
                    if (pkg.isNotEmpty()) failed.add(pkg)
                }
                line == MARKER_DISABLE_ABORTED -> {
                    disableAborted = true
                }
                line.startsWith(MARKER_MULTI_USER_ABORT) -> {
                    multiUserCount = line.removePrefix(MARKER_MULTI_USER_ABORT).trim().toIntOrNull()
                }
                line.startsWith(MARKER_DPM_EXIT_PREFIX) -> {
                    dpmExit = line.removePrefix(MARKER_DPM_EXIT_PREFIX).trim().toIntOrNull()
                }
                line.isNotEmpty() -> {
                    dpmLines.add(rawLine)
                }
            }
        }

        return ParsedOutput(
            dpmOutput = dpmLines.joinToString("\n").trim(),
            dpmExitCode = dpmExit,
            disabledPackages = disabled.distinct(),
            reenabledPackages = enabled.distinct(),
            failedToReenablePackages = failed.distinct(),
            recoveredFromPreviousRun = recovered.distinct(),
            disableAbortedBeforeDpm = disableAborted,
            multiUserCount = multiUserCount,
            skippedDisablePackages = skippedDisable.distinct()
        )
    }
}
