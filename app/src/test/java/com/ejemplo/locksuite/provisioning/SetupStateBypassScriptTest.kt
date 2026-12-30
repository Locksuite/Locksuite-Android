package com.ejemplo.locksuite.provisioning

import com.ejemplo.locksuite.provisioning.adb.AdbProtocol
import com.ejemplo.locksuite.provisioning.adb.SetupStateBypassScript
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class SetupStateBypassScriptTest {

    private fun locateSetupHelperDex(): File {
        val candidates = listOf(
            File("app/src/main/assets/setup-helper.dex"),
            File("src/main/assets/setup-helper.dex"),
            File("../app/src/main/assets/setup-helper.dex")
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("No se encontró setup-helper.dex en: ${candidates.map { it.path }}")
    }

    @Test
    fun encodeBase64Pure_matchesJdkBase64ForEmptyShortAndRealDex() {
        assertEquals("", SetupStateBypassScript.encodeBase64Pure(ByteArray(0)))
        for (len in listOf(1, 2, 3, 4, 5, 17, 255)) {
            val data = ByteArray(len) { i -> (i * 31 + 7).toByte() }
            assertEquals(
                Base64.getEncoder().encodeToString(data),
                SetupStateBypassScript.encodeBase64Pure(data)
            )
        }
        val dexBytes = locateSetupHelperDex().readBytes()
        assertTrue("setup-helper.dex debe pesar > 1000 B", dexBytes.size > 1000)
        val encoded = SetupStateBypassScript.encodeBase64Pure(dexBytes)
        assertArrayEquals(dexBytes, Base64.getDecoder().decode(encoded))
    }

    @Test
    fun buildDexUploadCommands_chunksUnderAdbMaxDataAndReconstructsDex() {
        val dexBytes = locateSetupHelperDex().readBytes()
        val cmds = SetupStateBypassScript.buildDexUploadCommands(dexBytes)
        assertTrue("Se esperan al menos 2 comandos de subida (chunks + verify)", cmds.size >= 2)
        for (cmd in cmds) {
            val openPayloadSize = "shell:$cmd\u0000".toByteArray(Charsets.UTF_8).size
            assertTrue(
                "Chunk A_OPEN ($openPayloadSize B) debe entrar en MAX_DATA (${AdbProtocol.MAX_DATA} B)",
                openPayloadSize < AdbProtocol.MAX_DATA
            )
            assertShSyntaxValid("upload", cmd)
        }
        // Reconstruir desde los comandos emitidos y verificar igualdad byte a byte
        val extractedB64 = StringBuilder()
        val chunkRe = Regex("printf '%s' '([A-Za-z0-9+/=]+)'")
        for (cmd in cmds) {
            val m = chunkRe.find(cmd)
            if (m != null) {
                extractedB64.append(m.groupValues[1])
            }
        }
        assertArrayEquals(dexBytes, Base64.getDecoder().decode(extractedB64.toString()))
    }

    @Test
    fun buildAtomicSetupBypassAndEmergencyRestore_passShSyntaxAndHaveNoMkshSemicolonBugs() {
        val bypass = SetupStateBypassScript.buildAtomicSetupBypassCommand(
            "com.ejemplo.locksuite",
            "com.ejemplo.locksuite/com.ejemplo.locksuite.receiver.DeviceAdminReceiver"
        )
        val restore = SetupStateBypassScript.buildEmergencySetupRestoreCommand(origValue = "1")

        assertShSyntaxValid("bypass", bypass)
        assertShSyntaxValid("restore", restore)
        assertTrue(bypass.contains("SetupHelper"))
        assertTrue(bypass.contains("user_setup_complete"))
        assertTrue(bypass.contains("dpm set-device-owner"))
        assertTrue(bypass.contains("cmd device_policy set-device-owner"))
        assertTrue(restore.contains("user_setup_complete"))
    }

    @Test
    fun buildAtomicSetupBypass_executesCleanlyInSimulatedPosixSh() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "ls_setup_sim_${System.nanoTime()}")
        tmpDir.mkdirs()
        try {
            val binDir = File(tmpDir, "bin").apply { mkdirs() }
            val stateFile = File(tmpDir, "user_setup_complete").apply { writeText("1\n") }
            val logFile = File(tmpDir, "calls.log")

            fun stub(name: String, body: String) {
                val f = File(binDir, name)
                f.writeText("#!/bin/sh\n$body\n")
                f.setExecutable(true)
            }

            stub(
                "settings",
                """
                echo "settings $*" >> "${logFile.absolutePath}"
                if [ "$3" = "get" ]; then cat "${stateFile.absolutePath}"; exit 0; fi
                if [ "$3" = "put" ]; then echo "$6" > "${stateFile.absolutePath}"; exit 0; fi
                exit 0
                """.trimIndent()
            )
            stub(
                "app_process",
                """
                echo "app_process $*" >> "${logFile.absolutePath}"
                echo "LOCKSUITE_SETUP_OK:$3"
                exit 0
                """.trimIndent()
            )
            stub(
                "dpm",
                """
                echo "dpm $*" >> "${logFile.absolutePath}"
                echo "Success: Device owner set to package com.ejemplo.locksuite"
                exit 0
                """.trimIndent()
            )
            stub("cmd", "exit 0")
            stub("pm", "exit 0")
            stub("appops", "exit 0")
            stub("am", "exit 0")
            stub("whoami", "echo shell")

            val script = SetupStateBypassScript.buildAtomicSetupBypassCommand(
                "com.ejemplo.locksuite",
                "com.ejemplo.locksuite/.Admin"
            )
            val pb = ProcessBuilder("sh", "-c", script).redirectErrorStream(true)
            pb.environment()["PATH"] = "${binDir.absolutePath}:${System.getenv("PATH")}"
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            val rc = proc.waitFor()
            assertEquals("Simulated sh falló ($rc): $out", 0, rc)

            val parsed = SetupStateBypassScript.parseAtomicSetupBypassOutput(out)
            assertTrue("Se esperaba ok=true, out=$out", parsed.ok)
            assertEquals(SetupStateBypassScript.Stage.DPM_ATTEMPTED, parsed.stage)
            assertEquals(0, parsed.dpmRc)
            assertEquals(SetupStateBypassScript.DpmErrorKind.SUCCESS, parsed.dpmKind)
            assertTrue(parsed.f1Ok)
            assertTrue(parsed.f2Ok)
            assertTrue(parsed.restoredOk)
            assertEquals("1", stateFile.readText().trim())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun parseAtomicSetupBypassOutput_handlesAllStagesAndErrors() {
        val put0Fail = SetupStateBypassScript.parseAtomicSetupBypassOutput(
            """
            LS_ORIG=1
            LS_PUT0_RC=255
            LS_PUT0=SecurityException: denied
            LS_STAGE=PUT0_FAIL
            """.trimIndent()
        )
        assertFalse(put0Fail.ok)
        assertEquals(SetupStateBypassScript.Stage.PUT0_FAIL, put0Fail.stage)
        assertTrue(put0Fail.isXiaomiSecurityBlock)

        val helperFail = SetupStateBypassScript.parseAtomicSetupBypassOutput(
            """
            LS_ORIG=1
            LS_PUT0_RC=0
            LS_PUT0=
            LS_F1_RC=1
            LS_F1_OK=0
            LS_F1=ERR:NoSuchMethodException
            LS_STAGE=HELPER_FAIL
            LS_RESTORE_PUT_RC=0
            LS_RESTORE_PUT=
            LS_F2_RC=0
            LS_F2_OK=1
            LS_F2=LOCKSUITE_SETUP_OK:0
            """.trimIndent()
        )
        assertFalse(helperFail.ok)
        assertEquals(SetupStateBypassScript.Stage.HELPER_FAIL, helperFail.stage)
        assertFalse(helperFail.f1Ok)
        assertTrue(helperFail.restoredOk)

        val security = SetupStateBypassScript.parseAtomicSetupBypassOutput(
            """
            LS_ORIG=1
            LS_PUT0_RC=0
            LS_PUT0=
            LS_F1_RC=0
            LS_F1_OK=1
            LS_F1=LOCKSUITE_SETUP_OK:0
            LS_STAGE=DPM_ATTEMPTED
            LS_RESTORE_PUT_RC=0
            LS_RESTORE_PUT=
            LS_F2_RC=0
            LS_F2_OK=1
            LS_F2=LOCKSUITE_SETUP_OK:0
            LS_DPM_RC=255
            LS_DPM_BEGIN
            java.lang.SecurityException: MIUI restricted setDeviceOwner
            LS_DPM_END
            """.trimIndent()
        )
        assertFalse(security.ok)
        assertEquals(SetupStateBypassScript.Stage.DPM_ATTEMPTED, security.stage)
        assertEquals(SetupStateBypassScript.DpmErrorKind.SECURITY_RESTRICTION, security.dpmKind)

        val unsupported = SetupStateBypassScript.parseAtomicSetupBypassOutput(
            """
            LS_ORIG=1
            LS_PUT0_RC=0
            LS_PUT0=
            LS_F1_RC=0
            LS_F1_OK=1
            LS_F1=LOCKSUITE_SETUP_OK:0
            LS_STAGE=DPM_ATTEMPTED
            LS_RESTORE_PUT_RC=0
            LS_RESTORE_PUT=
            LS_F2_RC=0
            LS_F2_OK=1
            LS_F2=LOCKSUITE_SETUP_OK:0
            LS_DPM_RC=255
            LS_DPM_BEGIN
            Feature android.software.device_admin is not available
            LS_DPM_END
            """.trimIndent()
        )
        assertEquals(SetupStateBypassScript.DpmErrorKind.UNSUPPORTED_DEVICE, unsupported.dpmKind)

        val unknown = SetupStateBypassScript.parseAtomicSetupBypassOutput("sin marcadores")
        assertFalse(unknown.ok)
        assertEquals(SetupStateBypassScript.Stage.UNKNOWN, unknown.stage)
    }

    @Test
    fun isCve202548633Patched_classifiesSdkAndPatchDates() {
        assertFalse(SetupStateBypassScript.isCve202548633Patched(30, "2025-12-05"))
        assertFalse(SetupStateBypassScript.isCve202548633Patched(33, "2025-11-05"))
        assertTrue(SetupStateBypassScript.isCve202548633Patched(33, "2025-12-01"))
        assertTrue(SetupStateBypassScript.isCve202548633Patched(34, "2026-01-05"))
        assertTrue(SetupStateBypassScript.isCve202548633Patched(36, "2025-09-01"))
        assertTrue(SetupStateBypassScript.isCve202548633Patched(37, ""))
    }

    private fun assertShSyntaxValid(label: String, script: String) {
        assertFalse("$label no debe contener 'then;'", script.contains("then;"))
        assertFalse("$label no debe contener 'else;'", script.contains("else;"))
        assertFalse("$label no debe contener 'do;'", script.contains("do;"))
        val proc = ProcessBuilder("sh", "-n").redirectErrorStream(true).start()
        proc.outputStream.use { it.write(script.toByteArray(Charsets.UTF_8)) }
        val stderr = proc.inputStream.bufferedReader().readText()
        val rc = proc.waitFor()
        assertEquals("sh -n falló en $label: $stderr", 0, rc)
    }
}
