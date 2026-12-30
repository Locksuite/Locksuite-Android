package com.ejemplo.locksuite.provisioning

import com.ejemplo.locksuite.provisioning.adb.AccountAuthenticatorGateScript
import com.ejemplo.locksuite.provisioning.adb.AdbAuthKey
import com.ejemplo.locksuite.provisioning.adb.AdbFrameStream
import com.ejemplo.locksuite.provisioning.adb.AdbPairingCipher
import com.ejemplo.locksuite.provisioning.adb.AdbPairingCodec
import com.ejemplo.locksuite.provisioning.adb.AdbProtocol
import com.ejemplo.locksuite.provisioning.adb.Ed25519Group
import com.ejemplo.locksuite.provisioning.adb.Spake2Context
import com.ejemplo.locksuite.provisioning.adb.WirelessDebugLocator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import javax.crypto.AEADBadTagException

class MultimediaProvisioningTest {

    @Test
    fun buildActivation_includesSnapshotDisableDpmAndRestore() {
        val script = AccountAuthenticatorGateScript.buildActivation(
            "com.ejemplo.locksuite",
            "com.ejemplo.locksuite/com.ejemplo.locksuite.receiver.DeviceAdminReceiver"
        )
        assertTrue(script.contains("SNAPSHOT='/data/local/tmp/.locksuite_authgate'"))
        assertTrue(script.contains("cmd package query-services -a android.accounts.AccountAuthenticator"))
        assertTrue(script.contains("pm disable-user --user 0"))
        assertTrue(script.contains("dpm set-device-owner \"\$ADMIN\""))
        assertTrue(script.contains("restore_snapshot active"))
        assertTrue(script.contains("ACCESS_RESTRICTED_SETTINGS"))
        assertTrue(script.contains("enabled_accessibility_services"))
        assertTrue(script.contains("accessibility_enabled 1"))
        assertTrue(script.contains("WatchdogForegroundService"))
    }

    @Test
    fun buildActivation_and_buildRestoration_allowShellVariableExpansion() {
        val act = AccountAuthenticatorGateScript.buildActivation(
            "com.ejemplo.locksuite",
            "com.ejemplo.locksuite/com.ejemplo.locksuite.receiver.DeviceAdminReceiver"
        )
        val rest = AccountAuthenticatorGateScript.buildRestoration(listOf("com.google.android.gms"))

        // Ninguna variable shell ($p, $USERS, $DPM_RC) debe quedar envuelta en comillas simples POSIX
        assertFalse(act.contains("'$"))
        assertFalse(act.contains(":\$p'"))
        assertFalse(act.contains(":\$USERS'"))
        assertFalse(act.contains(":\$DPM_RC'"))
        assertFalse(rest.contains("'$"))
        assertFalse(rest.contains(":\$p'"))

        assertTrue(act.contains("\"${AccountAuthenticatorGateScript.MARKER_DISABLED_PREFIX}\$p\""))
        assertTrue(act.contains("\"${AccountAuthenticatorGateScript.MARKER_DPM_EXIT_PREFIX}\$DPM_RC\""))
        assertTrue(act.contains("\"${AccountAuthenticatorGateScript.MARKER_MULTI_USER_ABORT}\$USERS\""))
        assertTrue(rest.contains("\"${AccountAuthenticatorGateScript.MARKER_ENABLED_PREFIX}\$p\""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildActivation_rejectsShellInjectionInPackage() {
        AccountAuthenticatorGateScript.buildActivation(
            "com.ejemplo.locksuite; rm -rf /",
            "com.ejemplo.locksuite/.Admin"
        )
    }

    @Test
    fun parse_extractsDisabledEnabledAndDpmExitCode() {
        val raw = """
            __LS_DISABLED__:com.google.android.gms
            __LS_DISABLED__:com.whatsapp
            Success: Device owner set to package com.ejemplo.locksuite
            __LS_DPM_EXIT__:0
            __LS_ENABLED__:com.google.android.gms
            __LS_ENABLED__:com.whatsapp
        """.trimIndent()

        val parsed = AccountAuthenticatorGateScript.parse(raw)
        assertEquals(0, parsed.dpmExitCode)
        assertEquals(listOf("com.google.android.gms", "com.whatsapp"), parsed.disabledPackages)
        assertEquals(listOf("com.google.android.gms", "com.whatsapp"), parsed.reenabledPackages)
        assertTrue(parsed.failedToReenablePackages.isEmpty())
        assertTrue(parsed.restorationClean)
        assertTrue(parsed.dpmOutput.contains("Success: Device owner set"))
    }

    @Test
    fun parse_detectsFailedRestorationAndMultiUserAbort() {
        val raw = """
            __LS_DISABLED__:com.google.android.gms
            __LS_DPM_EXIT__:255
            __LS_RESTORE_FAILED__:com.google.android.gms
        """.trimIndent()
        val parsed = AccountAuthenticatorGateScript.parse(raw)
        assertFalse(parsed.restorationClean)
        assertEquals(listOf("com.google.android.gms"), parsed.failedToReenablePackages)

        val multiRaw = "__LS_MULTI_USER_ABORT__:2"
        val multiParsed = AccountAuthenticatorGateScript.parse(multiRaw)
        assertEquals(2, multiParsed.multiUserCount)
    }

    @Test
    fun adbFrameStream_roundTripPreservesCommandArgsAndPayload() {
        val out = ByteArrayOutputStream()
        val payload = "shell:id\u0000".toByteArray(Charsets.UTF_8)
        val writer = AdbFrameStream(ByteArrayInputStream(ByteArray(0)), out)
        writer.writeFrame(AdbProtocol.A_OPEN, 7, 0, payload)

        val reader = AdbFrameStream(ByteArrayInputStream(out.toByteArray()), ByteArrayOutputStream())
        val frame = reader.readFrame()
        assertEquals(AdbProtocol.A_OPEN, frame.command)
        assertEquals(7, frame.arg0)
        assertEquals(0, frame.arg1)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun encodeAndroidRsaPublicKey_produces524ByteLittleEndianStruct() {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val pub = kpg.generateKeyPair().public as RSAPublicKey

        val bytes = AdbAuthKey.encodeAndroidRsaPublicKey(pub.modulus, pub.publicExponent)
        assertEquals(524, bytes.size)

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val words = buf.int
        assertEquals(64, words)

        val exponentAtEnd = ByteBuffer.wrap(bytes, 520, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(pub.publicExponent.toInt(), exponentAtEnd)
        assertTrue(pub.modulus > BigInteger.ZERO)
    }

    @Test
    fun ed25519Group_generatorsAndArithmeticLawsHold() {
        assertTrue(Ed25519Group.B.isOnCurve())
        assertTrue(Ed25519Group.M.isOnCurve())
        assertTrue(Ed25519Group.N.isOnCurve())

        // Validar round-trip de encode/decode para B, M, N y L*B == identidad
        assertArrayEquals(Ed25519Group.encode(Ed25519Group.B), Ed25519Group.encode(Ed25519Group.decode(Ed25519Group.encode(Ed25519Group.B))))
        assertArrayEquals(Ed25519Group.encode(Ed25519Group.M), Ed25519Group.encode(Ed25519Group.decode(Ed25519Group.encode(Ed25519Group.M))))
        assertArrayEquals(Ed25519Group.encode(Ed25519Group.N), Ed25519Group.encode(Ed25519Group.decode(Ed25519Group.encode(Ed25519Group.N))))

        val sevenB = Ed25519Group.scalarMultiply(Ed25519Group.B, BigInteger.valueOf(7))
        val doubledViaAdd = Ed25519Group.add(sevenB, sevenB)
        val doubledDirect = Ed25519Group.doublePoint(sevenB)
        assertArrayEquals(Ed25519Group.encode(doubledViaAdd), Ed25519Group.encode(doubledDirect))
        assertTrue(Ed25519Group.subtract(doubledDirect, doubledViaAdd).isIdentity())

        val orderCheck = Ed25519Group.scalarMultiply(Ed25519Group.B, Ed25519Group.L)
        assertTrue("L * B debe resultar en el punto neutro", orderCheck.isIdentity())
    }

    @Test(expected = IllegalArgumentException::class)
    fun ed25519Group_rejectsNonCanonicalNegativeZero() {
        // Identidad (x=0, y=1) con bit de signo negativo en el último bit -> "-0" no canónico.
        val bad = ByteArray(32)
        bad[0] = 1
        bad[31] = 0x80.toByte()
        Ed25519Group.decode(bad)
    }

    @Test
    fun ed25519Group_compensatePasswordScalarClearsLowestThreeBitsModL() {
        for (low in 0..15) {
            val w0 = BigInteger.valueOf(low.toLong()).add(BigInteger.TEN.multiply(BigInteger.valueOf(17)))
            val compensated = Ed25519Group.compensatePasswordScalar(w0)
            assertEquals(0, compensated.mod(BigInteger.valueOf(8)).toInt())
            assertEquals(w0.mod(Ed25519Group.L), compensated.mod(Ed25519Group.L))
        }
    }

    @Test
    fun spake2_aliceAndBobAgreeOnSharedSecretAndRejectMismatchedCode() {
        val aliceName = "adb pair client\u0000".toByteArray(Charsets.UTF_8)
        val bobName = "adb pair server\u0000".toByteArray(Charsets.UTF_8)
        val ekm = ByteArray(64) { i -> (i * 7 + 3).toByte() }
        val pwOk = "482910".toByteArray(Charsets.UTF_8) + ekm
        val pwWrong = "482911".toByteArray(Charsets.UTF_8) + ekm

        val alice = Spake2Context(Spake2Context.Role.ALICE, aliceName, bobName)
        val bob = Spake2Context(Spake2Context.Role.BOB, bobName, aliceName)
        val msgA = alice.generateMsg(pwOk)
        val msgB = bob.generateMsg(pwOk)
        assertEquals(32, msgA.size)
        assertEquals(32, msgB.size)

        val secretA = alice.processMsg(msgB)
        val secretB = bob.processMsg(msgA)
        assertEquals(64, secretA.size)
        assertArrayEquals(secretA, secretB)

        val aliceWrong = Spake2Context(Spake2Context.Role.ALICE, aliceName, bobName)
        val bobWrong = Spake2Context(Spake2Context.Role.BOB, bobName, aliceName)
        val msgAW = aliceWrong.generateMsg(pwOk)
        val msgBW = bobWrong.generateMsg(pwWrong)
        val sAW = aliceWrong.processMsg(msgBW)
        val sBW = bobWrong.processMsg(msgAW)
        assertFalse(sAW.contentEquals(sBW))
    }

    @Test
    fun adbPairingCipher_matchesRfc5869HkdfTestVectorAndProtectsPeerInfo() {
        // RFC 5869 Appendix A.1 test case 1 (SHA-256)
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { i -> i.toByte() }
        val info = ByteArray(10) { i -> (0xf0 + i).toByte() }
        val okm = AdbPairingCipher.hkdfSha256(salt, ikm, info, 42)
        val expectedHex = "3cb25f25faacd57a90434f64d0362f2a" +
            "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
            "34007208d5b887185865"
        assertArrayEquals(Ed25519Group.hexToBytes(expectedHex), okm)

        val shared = ByteArray(64) { i -> (i xor 0x5a).toByte() }
        val tx = AdbPairingCipher(shared)
        val rx = AdbPairingCipher(shared)

        val peerPayload = AdbPairingCodec.encodePeerInfo("AAAAB3Nza... locksuite@device")
        assertEquals(8192, peerPayload.size)
        val cipherBytes = tx.encrypt(peerPayload)
        val decrypted = rx.decrypt(cipherBytes)
        assertArrayEquals(peerPayload, decrypted)
        assertEquals("AAAAB3Nza... locksuite@device", AdbPairingCodec.decodePeerInfoString(decrypted))

        // Bit-flip en el tag GCM debe fallar con AEADBadTagException
        val tampered = cipherBytes.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        var rejected = false
        try {
            AdbPairingCipher(shared).decrypt(tampered)
        } catch (_: AEADBadTagException) {
            rejected = true
        }
        assertTrue("Se esperaba rechazo AEAD ante ciphertext manipulado", rejected)
    }

    @Test
    fun adbPairingCodec_roundTripsBigEndianHeaderAndPayload() {
        val baos = ByteArrayOutputStream()
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        AdbPairingCodec.writePacket(
            baos,
            AdbPairingCodec.Packet(
                version = AdbPairingCodec.PROTOCOL_VERSION,
                type = AdbPairingCodec.PACKET_TYPE_SPAKE2_MSG,
                payload = payload
            )
        )
        val raw = baos.toByteArray()
        assertEquals(1.toByte(), raw[0])
        assertEquals(0.toByte(), raw[1])
        assertEquals(5, ByteBuffer.wrap(raw, 2, 4).order(ByteOrder.BIG_ENDIAN).int)

        val decoded = AdbPairingCodec.readPacket(ByteArrayInputStream(raw))
        assertEquals(AdbPairingCodec.PROTOCOL_VERSION, decoded.version)
        assertEquals(AdbPairingCodec.PACKET_TYPE_SPAKE2_MSG, decoded.type)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun wirelessDebugLocator_matchesLocalIpsAndRejectsOtherDevicesOnLan() {
        val local = setOf("127.0.0.1", "192.168.1.42", "fe80::1234:abcd")
        assertTrue(WirelessDebugLocator.matchesLocalAddress(listOf("192.168.1.42"), local))
        assertTrue(WirelessDebugLocator.matchesLocalAddress(listOf("[FE80::1234:ABCD%wlan0]"), local))
        assertTrue(WirelessDebugLocator.matchesLocalAddress(listOf("127.0.0.1"), local))
        assertFalse(WirelessDebugLocator.matchesLocalAddress(listOf("192.168.1.99"), local))
        assertFalse(WirelessDebugLocator.matchesLocalAddress(listOf("fe80::9999%wlan0"), local))
    }

    @Test
    fun privilegedGrantOnlyScript_grantsPrivilegesWithoutCallingDpmOrDisablingAccounts() {
        val script = AccountAuthenticatorGateScript.buildPrivilegedGrantOnly("com.ejemplo.locksuite")
        assertTrue(script.contains("pm grant \"\$SELF\" android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(script.contains("appops set \"\$SELF\" ACTIVATE_VPN allow"))
        assertTrue(script.contains(AccountAuthenticatorGateScript.MARKER_PRIV_GRANT_DONE))
        assertFalse(script.contains("dpm set-device-owner"))
        assertFalse(script.contains("pm disable-user"))
    }

    @Test
    fun adbProtocol_wireConstantsMatchExactLittleEndianAsciiCommands() {
        fun wireAscii(cmd: Int): String {
            val bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(cmd).array()
            return String(bytes, Charsets.US_ASCII)
        }
        assertEquals("SYNC", wireAscii(AdbProtocol.A_SYNC))
        assertEquals("CNXN", wireAscii(AdbProtocol.A_CNXN))
        assertEquals("OPEN", wireAscii(AdbProtocol.A_OPEN))
        assertEquals("OKAY", wireAscii(AdbProtocol.A_OKAY))
        assertEquals("CLSE", wireAscii(AdbProtocol.A_CLSE))
        assertEquals("WRTE", wireAscii(AdbProtocol.A_WRTE))
        assertEquals("AUTH", wireAscii(AdbProtocol.A_AUTH))
        assertEquals("STLS", wireAscii(AdbProtocol.A_STLS))
        assertEquals(0x534c5453, AdbProtocol.A_STLS)
    }

    @Test
    fun buildActivation_fitsWithinAdbMaxDataAndParsesSkippedProtectedAuthenticators() {
        val script = AccountAuthenticatorGateScript.buildActivation(
            "com.ejemplo.locksuite",
            "com.ejemplo.locksuite/com.ejemplo.locksuite.receiver.DeviceAdminReceiver"
        )
        val openPayloadSize = "shell:$script\u0000".toByteArray(Charsets.UTF_8).size
        assertTrue(
            "El payload A_OPEN ($openPayloadSize B) debe entrar en MAX_DATA (${AdbProtocol.MAX_DATA} B)",
            openPayloadSize < AdbProtocol.MAX_DATA
        )
        assertTrue(script.contains(AccountAuthenticatorGateScript.MARKER_DISABLE_SKIPPED_PREFIX))
        assertFalse(script.contains("exit 71"))

        val raw = """
            __LS_DISABLED__:com.google.android.gms
            __LS_DISABLE_SKIPPED__:com.osp.app.signin
            Success: Device owner set to package com.ejemplo.locksuite
            __LS_DPM_EXIT__:0
            __LS_ENABLED__:com.google.android.gms
        """.trimIndent()
        val parsed = AccountAuthenticatorGateScript.parse(raw)
        assertEquals(0, parsed.dpmExitCode)
        assertEquals(listOf("com.google.android.gms"), parsed.disabledPackages)
        assertEquals(listOf("com.osp.app.signin"), parsed.skippedDisablePackages)
        assertTrue(parsed.restorationClean)
    }

    @Test
    fun policyManager_adbTempUnlockWindowMatchesFiveMinutePairingTimeout() {
        assertEquals(300_000L, com.ejemplo.locksuite.mdm.PolicyManager.ADB_TEMP_UNLOCK_WINDOW_MS)
    }

    @Test
    fun buildDirectDpmAttempt_checksUsersAndFallsBackToCmdDevicePolicy() {
        val script = AccountAuthenticatorGateScript.buildDirectDpmAttempt(
            "com.ejemplo.locksuite",
            "com.ejemplo.locksuite/com.ejemplo.locksuite.receiver.DeviceAdminReceiver"
        )
        assertTrue(script.contains("pre-created"))
        assertTrue(script.contains("for_testing"))
        assertTrue(script.contains("dpm set-device-owner \"\$ADMIN\""))
        assertTrue(script.contains("cmd device_policy set-device-owner \"\$ADMIN\""))
        assertTrue(script.contains(AccountAuthenticatorGateScript.MARKER_DPM_EXIT_PREFIX))
        assertFalse(script.contains("pm disable-user"))
        val openPayloadSize = "shell:$script\u0000".toByteArray(Charsets.UTF_8).size
        assertTrue("Direct DPM payload ($openPayloadSize B) < MAX_DATA", openPayloadSize < AdbProtocol.MAX_DATA)
    }

    @Test
    fun buildActivation_protectsKeyboardsSystemUiSettingsAndXiaomiPackages() {
        val script = AccountAuthenticatorGateScript.buildActivation(
            "com.ejemplo.locksuite",
            "com.ejemplo.locksuite/com.ejemplo.locksuite.receiver.DeviceAdminReceiver"
        )
        for (pattern in listOf(
            "*inputmethod*",
            "*gboard*",
            "*honeyboard*",
            "*swiftkey*",
            "com.android.systemui",
            "com.android.settings",
            "com.xiaomi.account",
            "com.xiaomi.finddevice",
            "pre-created",
            "for_testing"
        )) {
            assertTrue("Falta protección para $pattern en buildActivation", script.contains(pattern))
        }
    }

    @Test
    fun generatedShellScripts_passPosixShSyntaxCheck() {
        val scripts = listOf(
            "direct" to AccountAuthenticatorGateScript.buildDirectDpmAttempt(
                "com.ejemplo.locksuite",
                "com.ejemplo.locksuite/.Admin"
            ),
            "activation" to AccountAuthenticatorGateScript.buildActivation(
                "com.ejemplo.locksuite",
                "com.ejemplo.locksuite/.Admin"
            ),
            "grantOnly" to AccountAuthenticatorGateScript.buildPrivilegedGrantOnly("com.ejemplo.locksuite"),
            "restore" to AccountAuthenticatorGateScript.buildRestoration(listOf("com.google.android.gms"))
        )
        for ((name, script) in scripts) {
            assertFalse("$name no debe contener 'then;'", script.contains("then;"))
            assertFalse("$name no debe contener 'else;'", script.contains("else;"))
            assertFalse("$name no debe contener 'do;'", script.contains("do;"))
            val proc = ProcessBuilder("sh", "-n").redirectErrorStream(true).start()
            proc.outputStream.use { it.write(script.toByteArray(Charsets.UTF_8)) }
            val stderr = proc.inputStream.bufferedReader().readText()
            val rc = proc.waitFor()
            assertEquals("sh -n falló en $name: $stderr", 0, rc)
        }
    }

    @Test
    fun wirelessDebugLocator_isLocalPortListeningDetectsOpenAndClosedPorts() {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        val port = server.localPort
        try {
            assertTrue("Puerto abierto debe detectarse como ocupado", WirelessDebugLocator.isLocalPortListening("127.0.0.1", port))
        } finally {
            server.close()
        }
        assertFalse("Puerto cerrado no debe figurar escuchando", WirelessDebugLocator.isLocalPortListening("127.0.0.1", port))
    }
}
