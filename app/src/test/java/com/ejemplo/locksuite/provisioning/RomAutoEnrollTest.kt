package com.ejemplo.locksuite.provisioning

import android.os.Build
import android.os.UserManager
import com.ejemplo.locksuite.mdm.EnrollmentProfiles
import com.ejemplo.locksuite.mdm.PolicySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class RomAutoEnrollTest {

    @Test
    fun parsePinSeed_aceptaFormatoValidoConComentariosYEspacios() {
        val raw = """
            # Semilla de prueba
            
              sha256:MDEyMzQ1Njc4OWFiY2RlZg==:YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXowMTIzNDU=  
        """.trimIndent()
        val parsed = RomAutoEnroll.parsePinSeed(raw)
        assertNotNull(parsed)
        assertEquals("MDEyMzQ1Njc4OWFiY2RlZg==", parsed!!.first)
        assertEquals("YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXowMTIzNDU=", parsed.second)
    }

    @Test
    fun parsePinSeed_rechazaEntradasInvalidas() {
        assertNull(RomAutoEnroll.parsePinSeed(null))
        assertNull(RomAutoEnroll.parsePinSeed(""))
        assertNull(RomAutoEnroll.parsePinSeed("# solo comentario"))
        assertNull(RomAutoEnroll.parsePinSeed("md5:aaa:bbb"))
        assertNull(RomAutoEnroll.parsePinSeed("sha256:solo_dos_partes"))
        assertNull(RomAutoEnroll.parsePinSeed("sha256::bbb"))
        assertNull(RomAutoEnroll.parsePinSeed("sha256:aaa:"))
        assertNull(RomAutoEnroll.parsePinSeed("sha256:aaa:bbb:extra"))
    }

    @Test
    fun isOfflineModeValue_detectaModoOfflineM36() {
        assertTrue(RomAutoEnroll.isOfflineModeValue("m36_kosher_offline"))
        assertTrue(RomAutoEnroll.isOfflineModeValue("  M36_KOSHER_OFFLINE \n"))
        assertFalse(RomAutoEnroll.isOfflineModeValue("kosher_estricto"))
        assertFalse(RomAutoEnroll.isOfflineModeValue(""))
        assertFalse(RomAutoEnroll.isOfflineModeValue(null))
    }

    @Test
    fun parsePinSeed_esquemaSha256CoincideConPinManager() {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val samplePin = "9876"
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(salt)
            update(samplePin.toByteArray())
        }.digest()

        val saltB64 = Base64.getEncoder().encodeToString(salt)
        val hashB64 = Base64.getEncoder().encodeToString(digest)
        val parsed = RomAutoEnroll.parsePinSeed("sha256:$saltB64:$hashB64")

        assertNotNull(parsed)
        val decodedSalt = Base64.getDecoder().decode(parsed!!.first)
        val recomputedHash = MessageDigest.getInstance("SHA-256").apply {
            update(decodedSalt)
            update(samplePin.toByteArray())
        }.digest()

        assertArrayEquals(digest, recomputedHash)
        assertEquals(hashB64, Base64.getEncoder().encodeToString(recomputedHash))
    }

    @Test
    fun targetRomRestrictions_offlineApi33IncluyeSoloPerfilSinInstalacionMasWifiCompleto() {
        val result = RomAutoEnroll.targetRomRestrictions(
            offlineMode = true,
            sdkInt = Build.VERSION_CODES.TIRAMISU
        )
        assertEquals(UserManager.DISALLOW_FACTORY_RESET, result.first())
        assertEquals(
            listOf(
                UserManager.DISALLOW_FACTORY_RESET,
                UserManager.DISALLOW_SAFE_BOOT,
                UserManager.DISALLOW_DEBUGGING_FEATURES,
                UserManager.DISALLOW_USER_SWITCH,
                UserManager.DISALLOW_CONFIG_VPN,
                UserManager.DISALLOW_CONFIG_PRIVATE_DNS,
                UserManager.DISALLOW_CONTENT_CAPTURE,
                PolicySpec.RESTRICTION_ASSIST_CONTENT,
                PolicySpec.RESTRICTION_ADD_CLONE_PROFILE,
                PolicySpec.RESTRICTION_ADD_PRIVATE_SPACE,
                UserManager.DISALLOW_CONFIG_WIFI,
                "no_add_wifi_config",
                "no_change_wifi_state",
                "no_wifi_direct"
            ),
            result
        )
        val prohibidas = listOf(
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            "no_install_unknown_sources_globally",
            UserManager.DISALLOW_CONFIG_TETHERING,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_BLUETOOTH_SHARING,
            UserManager.DISALLOW_CONFIG_LOCATION,
            UserManager.DISALLOW_PRINTING,
            UserManager.DISALLOW_AUTOFILL,
            UserManager.DISALLOW_OUTGOING_BEAM,
            UserManager.DISALLOW_CONFIG_CREDENTIALS,
            UserManager.DISALLOW_NETWORK_RESET,
            "no_config_mobile_networks"
        )
        for (r in prohibidas) {
            assertFalse("No debe aplicar $r en Modo ROM", r in result)
        }
    }

    @Test
    fun targetRomRestrictions_offlineApi32IncluyeWifiSinExtrasAndroid13() {
        val result = RomAutoEnroll.targetRomRestrictions(
            offlineMode = true,
            sdkInt = Build.VERSION_CODES.S_V2
        )
        assertEquals(
            listOf(
                UserManager.DISALLOW_FACTORY_RESET,
                UserManager.DISALLOW_SAFE_BOOT,
                UserManager.DISALLOW_DEBUGGING_FEATURES,
                UserManager.DISALLOW_USER_SWITCH,
                UserManager.DISALLOW_CONFIG_VPN,
                UserManager.DISALLOW_CONFIG_PRIVATE_DNS,
                UserManager.DISALLOW_CONTENT_CAPTURE,
                PolicySpec.RESTRICTION_ASSIST_CONTENT,
                PolicySpec.RESTRICTION_ADD_CLONE_PROFILE,
                PolicySpec.RESTRICTION_ADD_PRIVATE_SPACE,
                UserManager.DISALLOW_CONFIG_WIFI
            ),
            result
        )
    }

    @Test
    fun targetRomRestrictions_onlineCoincideConKosherYTrabajoSinInstalacionNiWifi() {
        val esperadoStrict = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_STRICT)!!
            .restrictions.filterValues { it }.keys
            .filterNot { it in RomAutoEnroll.OMITTED_INSTALL_RESTRICTIONS }
            .toSet()
        val esperadoWork = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_WORK)!!
            .restrictions.filterValues { it }.keys
            .filterNot { it in RomAutoEnroll.OMITTED_INSTALL_RESTRICTIONS }
            .toSet()

        assertEquals(esperadoStrict, esperadoWork)

        for (sdk in listOf(Build.VERSION_CODES.S_V2, Build.VERSION_CODES.TIRAMISU)) {
            val result = RomAutoEnroll.targetRomRestrictions(offlineMode = false, sdkInt = sdk)
            assertEquals(UserManager.DISALLOW_FACTORY_RESET, result.first())
            assertEquals(esperadoStrict, result.toSet())
            assertFalse(UserManager.DISALLOW_CONFIG_WIFI in result)
            assertFalse("no_add_wifi_config" in result)
        }
    }
}
