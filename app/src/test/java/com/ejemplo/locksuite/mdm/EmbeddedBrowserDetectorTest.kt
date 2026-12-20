package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.dns.DomainRuleTrie
import com.ejemplo.locksuite.dns.RuleType
import com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.Modo
import com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.Retrato
import com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.Veredicto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EmbeddedBrowserDetectorTest {

    @Before
    fun setUp() {
        EmbeddedBrowserDetector.resetAntiLoop()
        EmbeddedBrowserDetector.limpiarAuditoria()
    }

    @After
    fun tearDown() {
        EmbeddedBrowserDetector.resetAntiLoop()
        EmbeddedBrowserDetector.limpiarAuditoria()
    }

    @Test
    fun resolveEffectivePlan_respetaExcepcionPorAppSobreGlobal() {
        val allowPlan = EmbeddedBrowserDetector.resolveEffectivePlan(
            globalEnabled = true,
            globalSimulation = false,
            globalMode = EmbeddedBrowserDetector.MODE_STRICT,
            appMode = EmbeddedBrowserDetector.APP_MODE_ALLOW
        )
        assertEquals(Modo.OFF, allowPlan.modo)
        assertFalse(allowPlan.simulation)

        val overrideStrict = EmbeddedBrowserDetector.resolveEffectivePlan(
            globalEnabled = false,
            globalSimulation = true,
            globalMode = EmbeddedBrowserDetector.MODE_STANDARD,
            appMode = EmbeddedBrowserDetector.APP_MODE_STRICT
        )
        assertEquals(Modo.STRICT, overrideStrict.modo)
        assertFalse(overrideStrict.simulation)

        val overrideStandard = EmbeddedBrowserDetector.resolveEffectivePlan(
            globalEnabled = true,
            globalSimulation = true,
            globalMode = EmbeddedBrowserDetector.MODE_STRICT,
            appMode = EmbeddedBrowserDetector.APP_MODE_STANDARD
        )
        assertEquals(Modo.STANDARD, overrideStandard.modo)
        assertFalse(overrideStandard.simulation)
    }

    @Test
    fun resolveEffectivePlan_inheritUsaConfiguracionGlobal() {
        val off = EmbeddedBrowserDetector.resolveEffectivePlan(
            globalEnabled = false,
            globalSimulation = false,
            globalMode = EmbeddedBrowserDetector.MODE_STRICT,
            appMode = EmbeddedBrowserDetector.APP_MODE_INHERIT
        )
        assertEquals(Modo.OFF, off.modo)

        val inheritedStrict = EmbeddedBrowserDetector.resolveEffectivePlan(
            globalEnabled = true,
            globalSimulation = false,
            globalMode = EmbeddedBrowserDetector.MODE_STRICT,
            appMode = null
        )
        assertEquals(Modo.STRICT, inheritedStrict.modo)
        assertFalse(inheritedStrict.simulation)

        val inheritedDefault = EmbeddedBrowserDetector.resolveEffectivePlan(
            globalEnabled = true,
            globalSimulation = true,
            globalMode = null,
            appMode = EmbeddedBrowserDetector.APP_MODE_INHERIT
        )
        assertEquals(Modo.STANDARD, inheritedDefault.modo)
        assertTrue(inheritedDefault.simulation)
    }

    @Test
    fun exencionesDuras_nuncaBloqueanPortalCautivoLockSuitePlayStoreNiAuth() {
        val exentos = listOf(
            Retrato(packageName = "com.android.captiveportallogin", tieneWebView = true, fraccionWebView = 0.95f, esCustomTab = true),
            Retrato(packageName = "com.ejemplo.demo", esPortalCautivo = true, tieneWebView = true, fraccionWebView = 0.95f, idsDeVista = listOf("url_bar")),
            Retrato(packageName = "com.ejemplo.locksuite", tieneWebView = true, fraccionWebView = 0.95f, idsDeVista = listOf("url_bar")),
            Retrato(packageName = "com.ejemplo.locksuite.admin", tieneWebView = true, fraccionWebView = 0.95f, idsDeVista = listOf("url_bar")),
            Retrato(packageName = "com.android.vending", tieneWebView = true, fraccionWebView = 0.95f, esCustomTab = true),
            Retrato(packageName = "com.google.android.gms", activityClass = "com.google.android.gms.auth.uiflows.minutemaid.MinuteMaidActivity", tieneWebView = true, fraccionWebView = 0.95f, idsDeVista = listOf("url_bar"))
        )
        for (r in exentos) {
            assertEquals("Debía eximir ${r.packageName}/${r.activityClass}", Veredicto.NO_ES_NAVEGADOR, EmbeddedBrowserDetector.evaluar(r, Modo.STRICT))
        }
    }

    @Test
    fun webViewChicoMenorA45PorCiento_noSeTocaInclusoEnEstricto() {
        val banner = Retrato(
            packageName = "com.ejemplo.app",
            tieneWebView = true,
            fraccionWebView = 0.35f,
            idsDeVista = listOf("url_bar"),
            textosEditables = listOf("https://google.com")
        )
        assertEquals(Veredicto.NO_ES_NAVEGADOR, EmbeddedBrowserDetector.evaluar(banner, Modo.STANDARD))
        assertEquals(Veredicto.NO_ES_NAVEGADOR, EmbeddedBrowserDetector.evaluar(banner, Modo.STRICT))
    }

    @Test
    fun webViewInternoDeContenido_permitidoEnEstandar_bloqueadoEnEstricto() {
        val contenido = Retrato(
            packageName = "com.ejemplo.tienda",
            tieneWebView = true,
            fraccionWebView = 0.90f,
            idsDeVista = listOf("webview_container")
        )
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(contenido, Modo.STANDARD))
        assertEquals(Veredicto.WEBVIEW_BLOQUEADO_ESTRICTO, EmbeddedBrowserDetector.evaluar(contenido, Modo.STRICT))
    }

    @Test
    fun barraUrlEditableOControlesDeNavegacion_bloqueanEnEstandarYEstricto() {
        val conBarraUrl = Retrato(
            packageName = "com.ejemplo.rss",
            tieneWebView = true,
            fraccionWebView = 0.85f,
            idsDeVista = listOf("com.ejemplo.rss:id/url_bar"),
            urlsBarraDireccion = listOf("https://www.clarin.com")
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(conBarraUrl, Modo.STANDARD))
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(conBarraUrl, Modo.STRICT))

        val conEditable = Retrato(
            packageName = "com.ejemplo.rss",
            tieneWebView = true,
            fraccionWebView = 0.85f,
            textosEditables = listOf("google.com")
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(conEditable, Modo.STANDARD))

        val conDosControles = Retrato(
            packageName = "com.ejemplo.rss",
            tieneWebView = true,
            fraccionWebView = 0.85f,
            descripciones = listOf("volver a cargar", "abrir en el navegador")
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(conDosControles, Modo.STANDARD))
    }

    @Test
    fun customTabs_permitenOauthYPagosTecnicos_yBloqueanNavegacionLibre() {
        val googleLogin = Retrato(
            packageName = "com.ejemplo.nuevaapp",
            esCustomTab = true,
            urlsBarraDireccion = listOf("🔒 accounts.google.com/v3/signin/identifier?flowName=Glif")
        )
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(googleLogin, Modo.STANDARD))
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(googleLogin, Modo.STRICT))
        assertEquals("accounts.google.com/v3/signin/identifier", EmbeddedBrowserDetector.primeraUrlSaneada(googleLogin))

        val stripePay = Retrato(
            packageName = "com.ejemplo.nuevaapp",
            esCustomTab = true,
            urlsBarraDireccion = listOf("https://checkout.stripe.com/c/pay/cs_live_123")
        )
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(stripePay, Modo.STRICT))

        val googleSignup = Retrato(
            packageName = "com.ejemplo.nuevaapp",
            esCustomTab = true,
            urlsBarraDireccion = listOf("https://accounts.google.com/v3/signin/signup/createaccount")
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(googleSignup, Modo.STANDARD))

        val searchCustomTab = Retrato(
            packageName = "com.ejemplo.nuevaapp",
            esCustomTab = true,
            urlsBarraDireccion = listOf("https://www.google.com/search?q=noticias")
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(searchCustomTab, Modo.STANDARD))

        val emptyUrlCustomTab = Retrato(
            packageName = "com.ejemplo.nuevaapp",
            esCustomTab = true
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(emptyUrlCustomTab, Modo.STANDARD))
    }

    @Test
    fun reglasDnsYDominioPropio_seRespetanSinConfiarEnCdnsCompartidas() {
        val ownWebView = Retrato(
            packageName = "com.banconacion.app",
            tieneWebView = true,
            fraccionWebView = 0.90f,
            urlsVisiblesTop = listOf("https://hb.banconacion.com.ar/home")
        )
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(ownWebView, Modo.STRICT))

        val sharedCdn = Retrato(
            packageName = "com.ejemplo.app",
            tieneWebView = true,
            fraccionWebView = 0.90f,
            urlsVisiblesTop = listOf("https://d123.cloudfront.net/index.html")
        )
        assertEquals(Veredicto.WEBVIEW_BLOQUEADO_ESTRICTO, EmbeddedBrowserDetector.evaluar(sharedCdn, Modo.STRICT))

        val permitidoPorDns = Retrato(
            packageName = "com.ejemplo.app",
            esCustomTab = true,
            urlsBarraDireccion = listOf("https://portal.colegio.edu.ar/alumnos")
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(permitidoPorDns, Modo.STANDARD))
        assertEquals(
            Veredicto.WEBVIEW_DE_CONTENIDO,
            EmbeddedBrowserDetector.evaluar(permitidoPorDns, Modo.STANDARD, reglasPermitidas = setOf("colegio.edu.ar"))
        )

        val bloqueadoPorDns = Retrato(
            packageName = "com.ejemplo.colegio",
            tieneWebView = true,
            fraccionWebView = 0.90f,
            urlsVisiblesTop = listOf("https://colegio.com/foro")
        )
        assertEquals(
            Veredicto.NAVEGADOR_EMBEBIDO,
            EmbeddedBrowserDetector.evaluar(bloqueadoPorDns, Modo.STANDARD, reglasBloqueadas = setOf("colegio.com"))
        )
    }

    @Test
    fun politicasQuirurgicasYSistema_noSeRompenEnModoEstricto() {
        val mpHome = Retrato(
            packageName = "com.mercadopago.wallet",
            tieneWebView = true,
            fraccionWebView = 0.92f
        )
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(mpHome, Modo.STRICT))

        val santanderHome = Retrato(
            packageName = "ar.com.santander.rio.mbanking",
            tieneWebView = true,
            fraccionWebView = 0.92f
        )
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(santanderHome, Modo.STRICT))

        val santanderConBarra = santanderHome.copy(idsDeVista = listOf("url_bar"), urlsBarraDireccion = listOf("https://www.google.com"))
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(santanderConBarra, Modo.STRICT))

        val settingsScreen = Retrato(
            packageName = "com.android.settings",
            tieneWebView = true,
            fraccionWebView = 0.85f
        )
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(settingsScreen, Modo.STRICT))
    }

    @Test
    fun extractUrlInfo_descartaProsaComunYSaneaTokens() {
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("fuente: diario.com"))
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("3.14"))
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("about:blank"))
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("javascript:void(0)"))

        val info = EmbeddedBrowserDetector.extractUrlInfo("  🔒 https://pay.google.com/payments/u/0?secret=abc#top ")
        assertNotNull(info)
        assertEquals("pay.google.com", info?.host)
        assertEquals("/payments/u/0", info?.path)
        assertEquals("pay.google.com/payments/u/0", info?.sanitized)
    }

    @Test
    fun isCustomTabOrEmbeddedBrowserWindow_distingueChromeStandaloneDeCustomTab() {
        assertFalse(
            EmbeddedBrowserDetector.isCustomTabOrEmbeddedBrowserWindow(
                windowPkg = "com.android.chrome",
                activityClass = "org.chromium.chrome.browser.ChromeTabbedActivity",
                idsDeVista = listOf("com.android.chrome:id/url_bar", "com.android.chrome:id/tab_switcher_button")
            )
        )
        assertTrue(
            EmbeddedBrowserDetector.isCustomTabOrEmbeddedBrowserWindow(
                windowPkg = "com.android.chrome",
                activityClass = "org.chromium.chrome.browser.customtabs.CustomTabActivity",
                idsDeVista = listOf("com.android.chrome:id/url_bar", "com.android.chrome:id/close_button")
            )
        )
        assertTrue(
            EmbeddedBrowserDetector.isCustomTabOrEmbeddedBrowserWindow(
                windowPkg = "com.android.chrome",
                activityClass = "android.widget.FrameLayout",
                idsDeVista = listOf("com.android.chrome:id/url_bar", "com.android.chrome:id/close_button")
            )
        )
        assertTrue(
            EmbeddedBrowserDetector.isCustomTabOrEmbeddedBrowserWindow(
                windowPkg = "com.google.android.webview",
                activityClass = null
            )
        )
    }

    @Test
    fun antiLoop_entraEnEnfriamientoTrasRebotesRapidosYSaleAlVencer() {
        val pkg = "com.hibrida.app"
        val act = "MainActivity"

        val b1 = EmbeddedBrowserDetector.checkAndRecordAntiLoop(pkg, act, 1_000L)
        assertTrue(b1.shouldBlock)
        assertFalse(b1.inCooldown)

        val b2 = EmbeddedBrowserDetector.checkAndRecordAntiLoop(pkg, act, 3_000L)
        assertTrue(b2.shouldBlock)
        assertFalse(b2.inCooldown)

        val b3 = EmbeddedBrowserDetector.checkAndRecordAntiLoop(pkg, act, 5_000L)
        assertFalse(b3.shouldBlock)
        assertTrue(b3.inCooldown)
        assertTrue(b3.cooldownJustStarted)

        val duringCooldown = EmbeddedBrowserDetector.checkAndRecordAntiLoop(pkg, act, 10_000L)
        assertFalse(duringCooldown.shouldBlock)
        assertTrue(duringCooldown.inCooldown)
        assertFalse(duringCooldown.cooldownJustStarted)

        val afterCooldown = EmbeddedBrowserDetector.checkAndRecordAntiLoop(
            pkg,
            act,
            5_000L + EmbeddedBrowserDetector.ANTI_LOOP_COOLDOWN_MS + 1L
        )
        assertTrue(afterCooldown.shouldBlock)
        assertFalse(afterCooldown.inCooldown)
    }

    @Test
    fun markHomeFallbackStuck_detieneBucleDeInmediato() {
        val pkg = "com.hibrida.locked"
        val act = "WebRoot"
        EmbeddedBrowserDetector.markHomeFallbackStuck(pkg, act, 10_000L)

        val next = EmbeddedBrowserDetector.checkAndRecordAntiLoop(pkg, act, 12_000L)
        assertFalse(next.shouldBlock)
        assertTrue(next.inCooldown)

        val expired = EmbeddedBrowserDetector.checkAndRecordAntiLoop(
            pkg,
            act,
            10_000L + EmbeddedBrowserDetector.ANTI_LOOP_HOME_STUCK_COOLDOWN_MS + 1L
        )
        assertTrue(expired.shouldBlock)
    }

    @Test
    fun extractUrlInfo_rechazaEmailsArchivosYPaquetesPeroAceptaHttpConCredencialesYSitioReal() {
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("israel@gmail.com"))
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("user@yahoo.com"))
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("factura.pdf"))
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("com.whatsapp"))
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("ar.com.personalpay"))
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("Dr.Perez"))
        assertNull(EmbeddedBrowserDetector.extractUrlInfo("1.0.beta"))

        val authHttp = EmbeddedBrowserDetector.extractUrlInfo("https://user:pass@example.com/login")
        assertNotNull(authHttp)
        assertEquals("example.com", authHttp?.host)

        val arWiki = EmbeddedBrowserDetector.extractUrlInfo("ar.wikipedia.org")
        assertNotNull(arWiki)
        assertEquals("ar.wikipedia.org", arWiki?.host)
    }

    @Test
    fun formularioEmailEnWebView_noDisparaBloqueoPeroBarraEnfocadaSi() {
        val loginMp = Retrato(
            packageName = "com.mercadopago.wallet",
            tieneWebView = true,
            fraccionWebView = 0.90f,
            textosEditables = listOf("usuario@gmail.com")
        )
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(loginMp, Modo.STANDARD))
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(loginMp, Modo.STRICT))

        val focusedAddrBar = Retrato(
            packageName = "com.ejemplo.app",
            esCustomTab = true,
            idsDeVista = listOf("com.android.chrome:id/url_bar"),
            urlsBarraDireccion = listOf("https://accounts.google.com"),
            barraEditableEnfocada = true
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(focusedAddrBar, Modo.STANDARD))
    }

    @Test
    fun antiLoop_noAplicaANavegadorEmbebidoCustomTabNiUrlVisible_yEscalaAHome() {
        val customTabBlacklist = Retrato(
            packageName = "com.whatsapp",
            esCustomTab = true,
            urlsBarraDireccion = listOf("https://youtube.com")
        )
        assertFalse(EmbeddedBrowserDetector.isAntiLoopAllowed(Veredicto.NAVEGADOR_EMBEBIDO, customTabBlacklist))

        val strictWithUrl = Retrato(
            packageName = "com.ejemplo.app",
            tieneWebView = true,
            fraccionWebView = 0.85f,
            urlsVisiblesTop = listOf("https://ejemplo.com")
        )
        assertFalse(EmbeddedBrowserDetector.isAntiLoopAllowed(Veredicto.WEBVIEW_BLOQUEADO_ESTRICTO, strictWithUrl))

        val strictPure = Retrato(
            packageName = "com.hibrida.app",
            tieneWebView = true,
            fraccionWebView = 0.85f
        )
        assertTrue(EmbeddedBrowserDetector.isAntiLoopAllowed(Veredicto.WEBVIEW_BLOQUEADO_ESTRICTO, strictPure))

        // Escalada a HOME tras >= 2 bloques de navegador embebido dentro de 6 s
        assertFalse(EmbeddedBrowserDetector.shouldEscalateBrowserBlockToHome("com.whatsapp", 1_000L))
        assertTrue(EmbeddedBrowserDetector.shouldEscalateBrowserBlockToHome("com.whatsapp", 3_000L))
        assertFalse(
            EmbeddedBrowserDetector.shouldEscalateBrowserBlockToHome(
                "com.whatsapp",
                3_000L + EmbeddedBrowserDetector.BROWSER_ESCALATE_WINDOW_MS + 1L
            )
        )
    }

    @Test
    fun isCustomTabOrEmbeddedBrowserWindow_detectaFirefoxCustomTabSinConfundirConStandalone() {
        assertTrue(
            EmbeddedBrowserDetector.isCustomTabOrEmbeddedBrowserWindow(
                windowPkg = "org.mozilla.firefox",
                activityClass = "org.mozilla.fenix.customtabs.ExternalAppBrowserActivity",
                idsDeVista = listOf("org.mozilla.firefox:id/mozac_browser_toolbar_origin_view")
            )
        )
        assertFalse(
            EmbeddedBrowserDetector.isCustomTabOrEmbeddedBrowserWindow(
                windowPkg = "org.mozilla.firefox",
                activityClass = "org.mozilla.fenix.HomeActivity"
            )
        )
    }

    @Test
    fun technicalAllowedUrl_cierraPrefijoMercadoPagoNeversslYAceptaGds() {
        assertFalse(
            EmbeddedBrowserDetector.isTechnicalAllowedUrl(
                EmbeddedBrowserDetector.extractUrlInfo("https://auth.mercadopago.evil.com")!!
            )
        )
        assertTrue(
            EmbeddedBrowserDetector.isTechnicalAllowedUrl(
                EmbeddedBrowserDetector.extractUrlInfo("https://auth.mercadopago.com.ar/login")!!
            )
        )
        assertFalse(
            EmbeddedBrowserDetector.isTechnicalAllowedUrl(
                EmbeddedBrowserDetector.extractUrlInfo("http://neverssl.com")!!
            )
        )
        assertTrue(
            EmbeddedBrowserDetector.isTechnicalAllowedUrl(
                EmbeddedBrowserDetector.extractUrlInfo("https://gds.google.com/verify")!!
            )
        )
    }

    @Test
    fun domainRuleTrie_precedenciaForceAllowYReglaMasEspecifica() {
        val trie = DomainRuleTrie.build(
            mapOf(
                "empresa.zendesk.com" to RuleType.FORCE_ALLOW,
                "ejemplo.com" to RuleType.BLOCK,
                "login.ejemplo.com" to RuleType.ALLOW,
                "checkout.stripe.com" to RuleType.FORCE_BLOCK
            )
        )
        val resolver: (String) -> RuleType? = { trie.resolve(it) }

        val zendeskEmpresa = Retrato(
            packageName = "com.empresa.app",
            esCustomTab = true,
            urlsBarraDireccion = listOf("https://empresa.zendesk.com/hc")
        )
        assertEquals(
            Veredicto.WEBVIEW_DE_CONTENIDO,
            EmbeddedBrowserDetector.evaluar(zendeskEmpresa, Modo.STANDARD, resolveDnsRule = resolver)
        )

        val subdominioLogin = Retrato(
            packageName = "com.ejemplo.app",
            esCustomTab = true,
            urlsBarraDireccion = listOf("https://login.ejemplo.com/auth")
        )
        assertEquals(
            Veredicto.WEBVIEW_DE_CONTENIDO,
            EmbeddedBrowserDetector.evaluar(subdominioLogin, Modo.STANDARD, resolveDnsRule = resolver)
        )

        val stripeForceBlocked = Retrato(
            packageName = "com.ejemplo.app",
            esCustomTab = true,
            urlsBarraDireccion = listOf("https://checkout.stripe.com/pay")
        )
        assertEquals(
            Veredicto.NAVEGADOR_EMBEBIDO,
            EmbeddedBrowserDetector.evaluar(stripeForceBlocked, Modo.STANDARD, resolveDnsRule = resolver)
        )
    }

    @Test
    fun isAppOwnDomain_usaWhitelistCatalogYRechazaSubdominiosMaliciosos() {
        assertFalse(EmbeddedBrowserDetector.isAppOwnDomain("com.google.android.gm", "www.google.com.ar"))
        assertFalse(EmbeddedBrowserDetector.isAppOwnDomain("com.banco.app", "banco.evil.com"))
        assertTrue(EmbeddedBrowserDetector.isAppOwnDomain("com.beatmobile.ak", "kosher.org.ar"))
        assertTrue(EmbeddedBrowserDetector.isAppOwnDomain("com.thetransitapp.droid", "transitapp.com"))
    }

    @Test
    fun googleAccountWebPolicy_respetaModoNormalVsEstricto() {
        val myAcc = Retrato(
            packageName = "com.ejemplo.app",
            esCustomTab = true,
            urlsBarraDireccion = listOf("https://myaccount.google.com/security")
        )
        assertEquals(
            Veredicto.NAVEGADOR_EMBEBIDO,
            EmbeddedBrowserDetector.evaluar(myAcc, Modo.STANDARD, googleAccountStrict = true)
        )
        assertEquals(
            Veredicto.NAVEGADOR_EMBEBIDO,
            EmbeddedBrowserDetector.evaluar(myAcc, Modo.STANDARD, googleAccountStrict = false)
        )

        val myAccUrl = EmbeddedBrowserDetector.extractUrlInfo("https://myaccount.google.com")!!
        assertFalse(EmbeddedBrowserDetector.isBlacklistedUrl(myAccUrl, googleAccountStrict = false))
        assertTrue(EmbeddedBrowserDetector.isBlacklistedUrl(myAccUrl, googleAccountStrict = true))
    }

    @Test
    fun appsContenidoInternoConocido_noSeRompenEnStrictPeroBloqueanCustomTabLibre() {
        for (pkg in listOf(
            "com.google.android.gm",
            "com.microsoft.office.outlook",
            "com.google.android.apps.walletnfcrel",
            "com.beatmobile.ak"
        )) {
            val internal = Retrato(packageName = pkg, tieneWebView = true, fraccionWebView = 0.90f)
            assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(internal, Modo.STRICT))

            val customTabGoogle = Retrato(
                packageName = pkg,
                esCustomTab = true,
                urlsBarraDireccion = listOf("https://www.google.com/search?q=x")
            )
            assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(customTabGoogle, Modo.STRICT))
        }
    }

    @Test
    fun controlesDeNavegacion_noFalsosPositivosEnSwipeRefresh_yDetectaControlesEnHebreo() {
        val falsePositiveApp = Retrato(
            packageName = "com.siddur.app",
            tieneWebView = true,
            fraccionWebView = 0.92f,
            idsDeVista = listOf("com.siddur.app:id/swipe_refresh", "com.siddur.app:id/bookmark_btn"),
            descripciones = listOf("bookmark")
        )
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(falsePositiveApp, Modo.STANDARD))

        val hebrewIab = Retrato(
            packageName = "com.ejemplo.rss",
            tieneWebView = true,
            fraccionWebView = 0.88f,
            descripciones = listOf("קדימה", "פתח בדפדפן")
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(hebrewIab, Modo.STANDARD))
    }

    @Test
    fun escapeFrameless_bloqueaWebAbiertaSinBarra_yRespetaExencionDeCorreo() {
        val playWebEscape = Retrato(
            packageName = "com.banco.app",
            tieneWebView = true,
            fraccionWebView = 0.88f,
            webViewTextosCortos = listOf("Google Play", "Instalar", "Apps", "Juegos")
        )
        assertEquals(Veredicto.NAVEGADOR_EMBEBIDO, EmbeddedBrowserDetector.evaluar(playWebEscape, Modo.STANDARD))

        val gmailEmailCitingPlay = playWebEscape.copy(packageName = "com.google.android.gm")
        assertEquals(Veredicto.WEBVIEW_DE_CONTENIDO, EmbeddedBrowserDetector.evaluar(gmailEmailCitingPlay, Modo.STANDARD))
    }

    @Test
    fun h9Helpers_conservanAppsPermitidasYParseanEntradasDePresetSinPuntos() {
        val desired = setOf("com.waze", "com.didiglobal.passenger", "com.otro.noweb")
        val filtered = EmbeddedBrowserDetector.filterOutAllowedWebViewApps(
            desired,
            mapOf("com.waze" to "allow", "com.didiglobal.passenger" to "standard")
        )
        assertEquals(setOf("com.didiglobal.passenger", "com.otro.noweb"), filtered)

        val parsed = EmbeddedBrowserDetector.parseAppWebViewModeEntries(
            listOf("com.waze=allow", "com.ejemplo.app=strict", "sinigual", "com.x=inherit", "=strict")
        )
        assertEquals(mapOf("com.waze" to "allow", "com.ejemplo.app" to "strict"), parsed)
    }

    @Test
    fun cuentasGoogleBloqueadasYBrowserActivityNoSeOmite() {
        val blocked = listOf(
            "/signup", "/createaccount", "/manageaccount", "/myaccount", "/b/0/foo", "/logout"
        )
        for (path in blocked) {
            val info = EmbeddedBrowserDetector.UrlInfo("accounts.google.com", path, "https://accounts.google.com$path")
            assertFalse("$path no debe permitirse", EmbeddedBrowserDetector.isTechnicalAllowedUrl(info))
            assertTrue("$path debe figurar bloqueado", EmbeddedBrowserDetector.isBlacklistedUrl(info))
        }
        val boundaryOk = EmbeddedBrowserDetector.UrlInfo("accounts.google.com", "/bypass", "https://accounts.google.com/bypass")
        assertTrue(EmbeddedBrowserDetector.isTechnicalAllowedUrl(boundaryOk))
        assertFalse(EmbeddedBrowserDetector.isBlacklistedUrl(boundaryOk))

        assertTrue(
            EmbeddedBrowserDetector.isCustomTabOrEmbeddedBrowserWindow(
                windowPkg = "com.some.app",
                activityClass = "com.some.app.WebBrowserActivity",
                idsDeVista = listOf("com.some.app:id/url_bar", "com.some.app:id/close_button")
            )
        )
    }
}
