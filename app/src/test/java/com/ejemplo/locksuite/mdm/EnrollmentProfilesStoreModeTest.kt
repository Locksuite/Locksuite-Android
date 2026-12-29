package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Qué modo de la Tienda Play fija cada perfil automático (B.101).
 *
 * Son las reglas textuales del dueño:
 *  - el Estricto abre el modo kosher de la tienda;
 *  - el Nivel 2 (Trabajo) abre la tienda en modo trabajo;
 *  - el período de gracia abre toda la tienda por ese tiempo y, al terminar, la deja en
 *    modo kosher (porque cierra aplicando el Estricto);
 *  - "Solo llamadas" cierra la tienda;
 *  - "Lite" la abre completa (nivel 3).
 *
 * No toca JSON ni Android: solo los datos de `EnrollmentProfiles.ALL`.
 */
class EnrollmentProfilesStoreModeTest {

    private fun modeOf(id: String): String? = EnrollmentProfiles.byId(id)?.storeMode

    @Test
    fun estricto_abreModoKosher() {
        assertEquals(PlayStoreCatalog.MODE_KOSHER, modeOf(EnrollmentProfiles.LEVEL_STRICT))
    }

    @Test
    fun trabajo_abreModoTrabajo() {
        assertEquals(PlayStoreCatalog.MODE_WORK, modeOf(EnrollmentProfiles.LEVEL_WORK))
    }

    @Test
    fun gracia_abreTodaLaTiendaMientrasDura() {
        assertEquals(PlayStoreCatalog.MODE_LITE, modeOf(EnrollmentProfiles.LEVEL_GRACE))
        // "Toda la tienda" tiene que ser de verdad la más abierta que existe.
        val gracia = PlayStoreCatalog.maxTier(modeOf(EnrollmentProfiles.LEVEL_GRACE))
        assertTrue(PlayStoreCatalog.MODES.all { PlayStoreCatalog.maxTier(it) <= gracia })
    }

    @Test
    fun alTerminarLaGracia_laTiendaQuedaEnKosher() {
        // La gracia cierra aplicando el perfil destino, que por omisión es el Estricto
        // (GracePeriodManager.targetProfile / PolicyManager.applyMasterProfile).
        val destinoPorOmision = EnrollmentProfiles.LEVEL_STRICT
        assertEquals(PlayStoreCatalog.MODE_KOSHER, modeOf(destinoPorOmision))
    }

    @Test
    fun soloLlamadas_cierraLaTienda() {
        assertEquals(PlayStoreCatalog.MODE_CLOSED, modeOf(EnrollmentProfiles.LEVEL_CALLS_ONLY))
        assertTrue(!PlayStoreCatalog.isOpen(modeOf(EnrollmentProfiles.LEVEL_CALLS_ONLY)))
    }

    @Test
    fun lite_abreLaTiendaCompleta() {
        assertEquals(PlayStoreCatalog.MODE_LITE, modeOf(EnrollmentProfiles.LEVEL_LITE))
        assertEquals(PlayStoreCatalog.TIER_LITE, PlayStoreCatalog.maxTier(modeOf(EnrollmentProfiles.LEVEL_LITE)))
    }

    @Test
    fun baseMinima_noTocaLaTienda() {
        // Perfil de diagnóstico: "clave ausente = no se toca".
        assertNull(modeOf(EnrollmentProfiles.LEVEL_BASE))
    }

    @Test
    fun todoModoDeUnPerfilEsUnModoValido() {
        for (p in EnrollmentProfiles.ALL) {
            val mode = p.storeMode ?: continue
            // El importador usa modeFromProfile: un modo que no reconoce se IGNORA en
            // silencio, o sea que un perfil con un modo mal escrito no abriría ni cerraría
            // nada. Acá se afirma que ninguno está mal escrito.
            assertNotNull("El perfil ${p.id} trae un modo que el importador no reconoce: $mode",
                PlayStoreCatalog.modeFromProfile(mode))
        }
    }

    @Test
    fun losIdsSonUnicosYSeranLosQueConoceLaFuncionDeLaNube() {
        val ids = EnrollmentProfiles.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(
            setOf("kosher_estricto", "trabajo", "base_minima", "gracia", "solo_llamadas", "lite"),
            ids.toSet()
        )
    }

    @Test
    fun losNivelesNuevosNoRenumeranLosViejos() {
        assertEquals("Nivel 1 — Kosher estricto", EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_STRICT)?.label)
        assertEquals("Nivel 2 — Trabajo", EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_WORK)?.label)
        assertEquals("Nivel 3 — Base mínima", EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_BASE)?.label)
        assertEquals("Nivel 4 — Período de gracia", EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_GRACE)?.label)
        assertEquals("Nivel 5 — Solo llamadas", EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_CALLS_ONLY)?.label)
        assertEquals("Nivel 6 — Lite", EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_LITE)?.label)
    }

    @Test
    fun soloLlamadas_yEstricto_tienenLasMismasProtecciones() {
        // Hoy la única diferencia declarada es la tienda. Si alguien las separa, que sea a
        // propósito y que este test se actualice con él.
        val a = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_CALLS_ONLY)!!
        val b = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_STRICT)!!
        assertEquals(b.restrictions, a.restrictions)
        assertEquals(b.switches, a.switches)
    }

    @Test
    fun perfilesOperativos_compartenMismasRestriccionesYSwitches_soloCambiaLaTienda() {
        val operativos = listOf(
            EnrollmentProfiles.LEVEL_CALLS_ONLY,
            EnrollmentProfiles.LEVEL_STRICT,
            EnrollmentProfiles.LEVEL_WORK,
            EnrollmentProfiles.LEVEL_LITE,
            EnrollmentProfiles.LEVEL_GRACE
        ).map { EnrollmentProfiles.byId(it)!! }

        val ref = operativos.first()
        for (p in operativos) {
            assertEquals("Restricciones distintas en ${p.id}", ref.restrictions, p.restrictions)
            assertEquals("Switches distintos en ${p.id}", ref.switches, p.switches)
        }

        // Reglas explícitas del dueño (18/11/2026)
        assertEquals(false, ref.switches["kosherLauncherEnabled"])
        assertEquals(true, ref.switches["playStoreAppBlocked"])
        assertEquals(true, ref.switches["playStoreAccessibilityBlocked"])
        assertEquals(false, ref.switches["playStoreOpenNoImages"])
        val base = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_BASE)!!
        assertEquals(false, base.switches["playStoreAppBlocked"])
        assertEquals(false, base.switches["playStoreAccessibilityBlocked"])
        assertEquals(false, base.switches["playStoreOpenNoImages"])
        assertEquals(true, ref.switches["accSuspendAll"])
        assertEquals(true, ref.switches["bootGateWaitAccessibility"])
        assertEquals(false, ref.switches["persistentNotificationsEnabled"])
        assertEquals(false, base.switches["persistentNotificationsEnabled"])
        assertEquals(false, ref.restrictions[android.os.UserManager.DISALLOW_CONFIG_TETHERING])
        assertEquals(false, ref.restrictions[android.os.UserManager.DISALLOW_SET_WALLPAPER])
        assertEquals(false, ref.restrictions[android.os.UserManager.DISALLOW_CONFIG_LOCALE])
        assertEquals(false, ref.restrictions[android.os.UserManager.DISALLOW_UNINSTALL_APPS])
        assertEquals(false, ref.restrictions[android.os.UserManager.DISALLOW_MODIFY_ACCOUNTS])
    }

    @Test
    fun ningunPerfilTieneFlashingBlocked_yPostAltaQuedaVacioSiEstanEnFalse() {
        for (p in EnrollmentProfiles.ALL) {
            assertTrue("flashingBlocked sigue presente en ${p.id}", !p.switches.containsKey("flashingBlocked"))
            assertTrue("imageBlockStrictScroll sigue presente en ${p.id}", !p.switches.containsKey("imageBlockStrictScroll"))
            assertEquals(
                "persistentNotificationsEnabled debe estar apagado en ${p.id}",
                false,
                p.switches["persistentNotificationsEnabled"]
            )
            assertEquals(
                "mapsImagesBlocked debe estar encendido por defecto en ${p.id}",
                true,
                p.switches["mapsImagesBlocked"]
            )
            assertEquals(
                "classicStoreEnabled debe estar apagado por defecto en ${p.id}",
                false,
                p.switches["classicStoreEnabled"]
            )
            assertEquals(false, p.restrictions[android.os.UserManager.DISALLOW_UNINSTALL_APPS])
        }
        for (id in listOf(
            EnrollmentProfiles.LEVEL_CALLS_ONLY,
            EnrollmentProfiles.LEVEL_STRICT,
            EnrollmentProfiles.LEVEL_WORK,
            EnrollmentProfiles.LEVEL_LITE,
            EnrollmentProfiles.LEVEL_GRACE
        )) {
            assertTrue("postAlta no debería exigir bloqueo para $id", EnrollmentProfiles.pendientesDeAlta(id).isEmpty())
        }
    }

    @Test
    fun perfilesAutomaticos_configuranBloqueoWebViewPorDefectoYModosEsperados() {
        val estricto = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_STRICT)!!
        val soloLlamadas = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_CALLS_ONLY)!!
        val trabajo = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_WORK)!!
        val lite = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_LITE)!!
        val gracia = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_GRACE)!!
        val base = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_BASE)!!

        // Operativos: IAB encendido y bloqueando de verdad por defecto (no solo simulación)
        for (p in listOf(estricto, soloLlamadas, trabajo, lite, gracia)) {
            assertEquals(true, p.switches["iabFinderEnabled"])
            assertEquals(false, p.switches["iabFinderSimulation"])
            assertNotNull("iabMode ausente en ${p.id}", p.iabMode)
            assertNotNull(
                "iabMode inválido en ${p.id}: ${p.iabMode}",
                EmbeddedBrowserDetector.normalizeGlobalModeOrNull(p.iabMode)
            )
        }

        // Solo llamadas -> modo ESTRICTO
        assertEquals(EmbeddedBrowserDetector.MODE_STRICT, soloLlamadas.iabMode)

        // H-5 Opción A: Kosher estricto, Trabajo, Lite y Gracia -> modo ESTÁNDAR endurecido
        assertEquals(EmbeddedBrowserDetector.MODE_STANDARD, estricto.iabMode)
        assertEquals(EmbeddedBrowserDetector.MODE_STANDARD, trabajo.iabMode)
        assertEquals(EmbeddedBrowserDetector.MODE_STANDARD, lite.iabMode)
        assertEquals(EmbeddedBrowserDetector.MODE_STANDARD, gracia.iabMode)

        // Base mínima -> diagnóstico, sin filtro IAB activo
        assertEquals(false, base.switches["iabFinderEnabled"])
        assertEquals(true, base.switches["iabFinderSimulation"])
        assertNull(base.iabMode)
    }

    @Test
    fun perfilesOperativos_activanNuevasPoliticasB161B163() {
        val operativos = listOf(
            EnrollmentProfiles.LEVEL_CALLS_ONLY,
            EnrollmentProfiles.LEVEL_STRICT,
            EnrollmentProfiles.LEVEL_WORK,
            EnrollmentProfiles.LEVEL_LITE,
            EnrollmentProfiles.LEVEL_GRACE
        ).map { EnrollmentProfiles.byId(it)!! }

        for (p in operativos) {
            assertEquals(true, p.switches["chromePolicyEnabled"])
            assertEquals(false, p.switches["chromeWhitelistOnly"])
            assertEquals(true, p.switches["hageziDohBypassBlocked"])
            assertEquals(true, p.switches["hageziNsfwBlocked"])
            assertEquals(true, p.switches["hageziGamblingFakeBlocked"])
            assertEquals(true, p.switches["assistantBlocked"])
            assertEquals(false, p.switches["whatsappMediaStrictBlocked"])
            assertEquals(false, p.switches["whatsappMediaBalancedBlocked"])
            assertEquals(true, p.switches["mercadoLibreClipsBlocked"])
            assertEquals(true, p.restrictions[android.os.UserManager.DISALLOW_CONTENT_CAPTURE])
            assertEquals(true, p.restrictions[PolicySpec.RESTRICTION_ASSIST_CONTENT])
        }

        val base = EnrollmentProfiles.byId(EnrollmentProfiles.LEVEL_BASE)!!
        assertEquals(false, base.switches["chromePolicyEnabled"])
        assertEquals(false, base.switches["hageziDohBypassBlocked"])
        assertEquals(false, base.switches["hageziNsfwBlocked"])
        assertEquals(false, base.switches["hageziGamblingFakeBlocked"])
        assertEquals(false, base.switches["assistantBlocked"])
        assertEquals(false, base.switches["mercadoLibreClipsBlocked"])
    }
}
