package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas unitarias de [GoogleVerificationPolicy].
 * Valida que el microvisor permita únicamente pantallas de verificación legítimas
 * y bloquee herméticamente cualquier vía de escape a la web abierta o servicios no kosher.
 */
class GoogleVerificationPolicyTest {

    // ── 1. URLs DE VERIFICACIÓN PERMITIDAS ────────────────────────────────────

    @Test
    fun `permite el formato canonico del QR de verificacion IAP con token sintetico`() {
        // Token sintético de prueba (P1-06: sin secretos reales)
        val mockQrUrl = "https://accounts.google.com/devicephoneverification/begin?flow=browser&plt=MOCK_TEST_TOKEN_12345&dsh=S-MOCK:123456789&hl=es-419"
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed(mockQrUrl))
    }

    @Test
    fun `permite rutas canonicas de devicephoneverification con limites de segmento`() {
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverification/initiate"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverification/verify?token=abc"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverification/step2"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverification?flow=browser"))
    }

    @Test
    fun `permite desafios v3 y v2 de inicio de sesion de Google`() {
        // Desafío IAP v3
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/v3/signin/challenge/iap?TL=ADG-123"))
        // Desafío de contraseña
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/v3/signin/challenge/pwd?TL=ADG-456"))
        // Desafío TOTP / Google Authenticator
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/v3/signin/challenge/totp"))
        // Selección de método
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/v3/signin/challenge/selection"))
        // Desafío v2 clásico
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/signin/challenge/ipp"))
        // Recuperación de cuenta legítima
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/signin/recovery/challenge/phone"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/v3/signin/recovery/challenge/sms"))
    }

    @Test
    fun `permite validaciones de cookies y setup de Play Services`() {
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/CheckCookie?chtml=LoginDoneHtml"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/accounts/CheckCookie"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/embedded/setup/android"))
    }

    @Test
    fun `permite about blank interno pero bloquea otros esquemas about`() {
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("about:blank"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("about:config"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("about:flags"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("about:"))
    }

    @Test
    fun `valida estrictamente el puerto HTTPS`() {
        // Puerto implícito (-1) y estándar (443) permitidos
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverification/begin"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com:443/devicephoneverification/begin"))
        // Puertos no estándar rechazados
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com:8443/devicephoneverification/begin"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com:8080/devicephoneverification/begin"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com:80/devicephoneverification/begin"))
    }

    // ── 2. BLINDAJE CONTRA VECTORES DE EVASIÓN Y CONFUSIÓN DE AUTORIDAD (P1-01) ──

    @Test
    fun `bloquea confusion de autoridad y userinfo en URL`() {
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com:443@evil.example/devicephoneverification/begin?x=a b"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com@evil.example/devicephoneverification/begin"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://user:pass@accounts.google.com/devicephoneverification/begin"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://evil.com?user=accounts.google.com"))
    }

    @Test
    fun `bloquea path traversal y prefijos sin delimitador de segmento (P1-03)`() {
        // Traversal a signup
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverification/../signup"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverification/%2e%2e/signup"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverification/..%2fmanageaccount"))
        // Prefijos pegados sin barra ni signo de interrogación
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverificationotra"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/signin/challenge-admin"))
        // Barras invertidas
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/devicephoneverification\\test"))
    }

    @Test
    fun `bloquea otros dominios de Google que no sean accounts`() {
        // Buscador de Google
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://www.google.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://google.com/search?q=algo"))
        // Mi Actividad (YouTube history, searches)
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myactivity.google.com/"))
        // Gestión de cuenta (YouTube data, security settings)
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/"))
        // Cronología / Maps
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://timeline.google.com/"))
        // Soporte y ayuda (enlaces al pie con artículos abiertos)
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://support.google.com/accounts/answer/123"))
        // Políticas y privacidad (enlaces al pie)
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://policies.google.com/privacy"))
        // YouTube directo
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://www.youtube.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://m.youtube.com/watch?v=123"))
    }

    @Test
    fun `bloquea ataques de subdominio falso o prefijo atacante`() {
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com.evil.com/devicephoneverification/begin"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://evil-accounts.google.com/devicephoneverification/begin"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://fakeaccounts.google.com/v3/signin/challenge"))
    }

    @Test
    fun `bloquea rutas prohibidas dentro de accounts google com`() {
        // Creación de cuenta
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/signup"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/CreateAccount"))
        // Gestión general
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/ManageAccount"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/myaccount"))
        // Switcher general
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/b/0/ManageAccount"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/b"))
    }

    @Test
    fun `bloquea esquemas peligrosos y no cifrados`() {
        // http sin cifrar
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("http://accounts.google.com/devicephoneverification/begin"))
        // javascript
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("javascript:alert(document.cookie)"))
        // intent
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("intent://accounts.google.com/#Intent;scheme=https;package=com.android.chrome;end"))
        // file
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("file:///android_asset/something.html"))
        // data
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("data:text/html,<h1>Hacked</h1>"))
        // market
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("market://details?id=com.android.chrome"))
        // sms y tel bloqueados para no salir a apps externas (P1-05)
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("sms:+12025550199?body=verify"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("tel:+5491112345678"))
    }

    @Test
    fun `bloquea entradas nulas, vacias o mal formadas`() {
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed(null))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed(""))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("   "))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("not a url"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://"))
    }

    // ── 3. SUBRECURSOS (SCRIPTS, ESTILOS, FUENTES) ───────────────────────────

    @Test
    fun `permite subrecursos indispensables de Google`() {
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://www.gstatic.com/_/mss/boq-identity/_/js/k=boq-identity.DevicePhoneVerificationUi..."))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://ssl.gstatic.com/accounts/ui/avatar.png"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://fonts.gstatic.com/s/googlesans/v14/google-sans.woff2"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://apis.google.com/js/api.js"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/devicephoneverification/data"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("data:image/png;base64,iVBORw0KGgo="))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("data:image/jpeg;base64,/9j/4AAQSkZJRg=="))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("data:image/webp;base64,UklGRh4AAABXRUJQ"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7"))
    }

    @Test
    fun `bloquea subrecursos no kosher, wss o publicitarios (P2-01)`() {
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("wss://accounts.google.com/ws"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("data:text/html,<h1>Test</h1>"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("data:image/svg+xml;base64,PHN2Z3htbG5zPSJodHRwOi8vd3d3LnczLm9yZy8yMDAwL3N2ZyI+PC9zdmc+"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("data:image/svg+xml;utf8,<svg/>"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://www.youtube.com/embed/dQw4w9WgXcQ"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://googleads.g.doubleclick.net/pagead/ads"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://myactivity.google.com/page"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://unrelated-domain.com/tracker.js"))
    }

    // ── 4. DETECCIÓN DE ÉXITO DE VERIFICACIÓN (P1-02) ────────────────────────

    @Test
    fun `detecta URLs de finalizacion exitosa SOLO en URLs autorizadas`() {
        assertTrue(GoogleVerificationPolicy.isVerificationSuccess("https://accounts.google.com/devicephoneverification/success"))
        assertTrue(GoogleVerificationPolicy.isVerificationSuccess("https://accounts.google.com/v3/signin/challenge/iap/success"))
        assertTrue(GoogleVerificationPolicy.isVerificationSuccess("https://accounts.google.com/devicephoneverification/verify?flowComplete=true"))
        assertFalse(GoogleVerificationPolicy.isVerificationSuccess("https://accounts.google.com/devicephoneverification/begin"))

        // Falsos positivos en dominios externos estrictamente bloqueados (P1-02)
        assertFalse(GoogleVerificationPolicy.isVerificationSuccess("https://evil.example/devicephoneverification/success"))
        assertFalse(GoogleVerificationPolicy.isVerificationSuccess("https://evil.example/?status=success"))
        assertFalse(GoogleVerificationPolicy.isVerificationSuccess("https://accounts.google.com/signup?status=success"))
        assertFalse(GoogleVerificationPolicy.isVerificationSuccess(null))
    }

    // ── 5. REVISIÓN DEL 22/10/2026 ───────────────────────────────────────────

    @Test
    fun `acepta el QR real con su forma exacta (token sintetico del mismo largo)`() {
        // Forma medida del QR de la captura del dueño: /devicephoneverification/begin con
        // flow, plt (base64url), dsh (con ':') y hl. El token es inventado.
        val plt = "AKgnsb" + "x".repeat(200)
        val url = "https://accounts.google.com/devicephoneverification/begin?flow=browser&plt=$plt&dsh=S-1272000000:1792536000000000&hl=es-419"
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed(url))
        assertTrue(GoogleVerificationPolicy.isSmsHandoffContext(url))
    }

    @Test
    fun `permite el RPC de las apps de Google como subrecurso (v3 y la del QR)`() {
        // Sin esto el desafío v3 se dibujaba pero no podía responder (403 al batchexecute).
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/v3/signin/_/AccountsSignInUi/data/batchexecute?rpcids=abc"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/devicephoneverification/_/DevicePhoneVerificationUi/data/batchexecute?rpcids=x"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/_/signin/challenge?hl=es"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/_/mss/boq-identity/_/js/k=x"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/generate_204"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/devicephoneverification"))
    }

    @Test
    fun `no deja como subrecurso los redirectores ni lo que no es del microvisor`() {
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/CheckCookie?continue=https://www.youtube.com/"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/ServiceLogin?continue=https://www.google.com/"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/signup/v2/webcreateaccount"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/b/0/ManageAccount"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/devicephoneverificationotra/x"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com:8443/_/js/x"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("http://accounts.google.com/_/js/x"))
    }

    @Test
    fun `el SMS de Google se acepta y conserva numero y codigo exactos`() {
        val sms = GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567?body=G-123456%20verifica")
        assertNotNull(sms)
        assertEquals("+15551234567", sms!!.recipient)
        assertEquals("G-123456 verifica", sms.body)

        val smsto = GoogleVerificationPolicy.parseSmsHandoff("SMSTO:+442071234567?body=abc")
        assertEquals("+442071234567", smsto!!.recipient)
        assertEquals("abc", smsto.body)

        // Estilo iOS y con barras.
        assertEquals("ABC", GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567;?&body=ABC")!!.body)
        assertEquals("ABC", GoogleVerificationPolicy.parseSmsHandoff("sms://+15551234567?body=ABC")!!.body)
        // sms_body también.
        assertEquals("X1", GoogleVerificationPolicy.parseSmsHandoff("sms:24444?sms_body=X1")!!.body)
        // Número corto de servicio y separadores visuales.
        assertEquals("24444", GoogleVerificationPolicy.parseSmsHandoff("sms:24444?body=1")!!.recipient)
        assertEquals("+5491112345678", GoogleVerificationPolicy.parseSmsHandoff("sms:+54%209%2011-1234-5678?body=1")!!.recipient)
        // Sin texto: se acepta (borrador vacío) y no inventa nada.
        assertEquals("", GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567")!!.body)
    }

    @Test
    fun `acepta las otras formas conocidas de abrir un SMS (iOS e intent de Android)`() {
        // iOS 8+: '&body=' sin '?'.
        val ios = GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567&body=COD%2B1")
        assertEquals("+15551234567", ios!!.recipient)
        assertEquals("COD+1", ios.body)
        // intent: de SMS. Se toman SOLO número y texto: el paquete y los otros extras no importan.
        val intent = GoogleVerificationPolicy.parseSmsHandoff(
            "intent://+15551234567#Intent;scheme=smsto;package=com.evil.app;S.extra=x;S.sms_body=G-1%20ok;end"
        )
        assertEquals("+15551234567", intent!!.recipient)
        assertEquals("G-1 ok", intent.body)
        assertEquals("ABC", GoogleVerificationPolicy.parseSmsHandoff("intent:24444#Intent;scheme=sms;S.sms_body=ABC;end")!!.body)
        // Un intent que NO es de SMS sigue sin servir (y en el microvisor se bloquea como antes).
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("intent://www.youtube.com/#Intent;scheme=https;package=com.android.chrome;end"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("intent://+15551234567#Intent;scheme=tel;end"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("intent://+15551234567#Intent;scheme=smsto"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("intent://+15551234567,+15557654321#Intent;scheme=smsto;S.sms_body=x;end"))
    }

    @Test
    fun `el codigo del SMS no pierde el signo mas (URLDecoder lo convertiria en espacio)`() {
        val sms = GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567?body=a+b%2Bc")
        assertEquals("a+b+c", sms!!.body)
        // UTF-8 de verdad, también en hebreo.
        assertEquals("קוד 12", GoogleVerificationPolicy.parseSmsHandoff("sms:+97221234567?body=%D7%A7%D7%95%D7%93%2012")!!.body)
    }

    @Test
    fun `rechaza SMS armados para otra cosa`() {
        // Varios destinatarios.
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567,+15557654321?body=x"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567%2C+15557654321?body=x"))
        // Letras o largo imposible.
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:GOOGLE?body=x"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:12?body=x"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:+1234567890123456?body=x"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:?body=x"))
        // Texto demasiado largo o con caracteres de control.
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567?body=" + "a".repeat(321)))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567?body=a%0Ab"))
        // Escapes rotos o UTF-8 inválido.
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567?body=%ZZ"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567?body=%E2%28"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:+15551234567?body=%4"))
        // Dígitos que no son ASCII.
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("sms:+١٥٥٥١٢٣٤٥٦٧?body=x"))
        // Otros esquemas.
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("tel:+15551234567"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("mms:+15551234567?body=x"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("intent://x#Intent;scheme=sms;end"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff("https://accounts.google.com/devicephoneverification/begin"))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff(null))
        assertNull(GoogleVerificationPolicy.parseSmsHandoff(""))
    }

    @Test
    fun `el SMS solo se acepta desde la verificacion por QR`() {
        assertTrue(GoogleVerificationPolicy.isSmsHandoffContext("https://accounts.google.com/devicephoneverification/consent?x=1"))
        assertTrue(GoogleVerificationPolicy.isSmsHandoffContext("https://accounts.google.com/devicephoneverification/verify"))
        assertTrue(GoogleVerificationPolicy.isSmsHandoffContext("https://accounts.google.com/devicephoneverification"))
        // Otras pantallas del propio microvisor, no.
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext("https://accounts.google.com/v3/signin/challenge/ipp"))
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext("https://accounts.google.com/CheckCookie"))
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext("about:blank"))
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext("https://accounts.google.com/devicephoneverificationotra"))
        // Afuera, nunca.
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext("https://evil.example/devicephoneverification/consent"))
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext("https://accounts.google.com.evil.com/devicephoneverification/consent"))
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext(null))
        // Y sms: sigue sin ser una navegación del WebView.
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("sms:+15551234567?body=x"))
    }

    @Test
    fun `el registro nunca guarda la query ni el contenido del SMS`() {
        val log = GoogleVerificationPolicy.describeForLog("https://accounts.google.com/devicephoneverification/begin?flow=browser&plt=SECRETO")
        assertEquals("https://accounts.google.com/devicephoneverification/begin", log)
        assertFalse(GoogleVerificationPolicy.describeForLog("https://www.youtube.com/watch?v=SECRETO#t=1").contains("SECRETO"))
        assertEquals("sms:(oculto)", GoogleVerificationPolicy.describeForLog("sms:+15551234567?body=SECRETO"))
        assertEquals("data:(oculto)", GoogleVerificationPolicy.describeForLog("data:text/html,SECRETO"))
        assertTrue(GoogleVerificationPolicy.describeForLog("https://accounts.google.com/" + "a".repeat(500)).length <= 120)
        // La forma de un SMS rechazado sirve para diagnosticar sin anotar el código.
        val shape = GoogleVerificationPolicy.describeSmsShapeForLog("sms:+16505550123?body=G-123%20OK")
        assertEquals("sms:+99999999999?xxxx=x-999%99xx", shape)
        assertFalse(shape.contains("650"))
        assertFalse(shape.contains("G-123"))
    }

    @Test
    fun `el User-Agent es de Chrome con la version real del WebView y sin marcas de WebView`() {
        val webViewUa = "Mozilla/5.0 (Linux; Android 13; SM-A065M Build/TP1A.220624.014; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/141.0.7390.122 Mobile Safari/537.36"
        val ua = GoogleVerificationPolicy.chromeLikeUserAgent(webViewUa)
        assertTrue(ua.contains("Chrome/141.0.0.0"))
        assertFalse(ua.contains("; wv"))
        assertFalse(ua.contains("Version/4.0"))
        assertFalse(ua.contains("LockSuite"))
        assertTrue(ua.endsWith("Mobile Safari/537.36"))
        // Sin dato o con basura: una versión fija razonable, nunca vacío.
        assertTrue(GoogleVerificationPolicy.chromeLikeUserAgent(null).contains("Chrome/"))
        assertTrue(GoogleVerificationPolicy.chromeLikeUserAgent("algo raro").contains("Chrome/"))
        assertEquals(141, GoogleVerificationPolicy.extractChromeMajorVersion(webViewUa))
    }

    // ── 6. VERIFICACIÓN POR VIDEO SELFIE (selfie.app.google / video-verification) ──

    @Test
    fun `permite shortlink oficial de selfie y rechaza variantes fuera de forma`() {
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://selfie.app.google/8p6kt"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://selfie.app.google/AbC_12-xy"))

        // Raíz, subrutas, esquema inseguro, puerto raro o subdominio falso: rechazados.
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://selfie.app.google/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://selfie.app.google"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://selfie.app.google/a/b"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://selfie.app.google.evil.com/8p6kt"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("http://selfie.app.google/8p6kt"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://selfie.app.google:8443/8p6kt"))
    }

    @Test
    fun `permite solo video-verification en myaccount google com y bloquea el resto`() {
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/video-verification"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/video-verification/c/20?attempt_token=MOCK123"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/video-verification/submit"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/u/0/video-verification/c/20"))

        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/security"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/personal-info"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/u/0/security"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/video-verificationotra"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/video-verification/../security"))
    }

    @Test
    fun `permite rutas minimas de login sin abrir creacion ni gestion ni exponer redirectores como subrecurso`() {
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/ServiceLogin?osid=1&continue=https%3A%2F%2Fmyaccount.google.com%2Fvideo-verification"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/v3/signin?continue=https%3A%2F%2Fmyaccount.google.com%2Fvideo-verification"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/v3/signin/identifier?flowName=GlifWebSignIn"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/v3/signin/continue?TL=MOCK"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/InteractiveLogin"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/AccountChooser"))
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/accounts/SetOSID?osid=1"))

        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/signup"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/createaccount"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/manageaccount"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/myaccount"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/b/0/ManageAccount"))

        // Redirectores siguen bloqueados como subrecurso
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/ServiceLogin?continue=https://myaccount.google.com/video-verification"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://accounts.google.com/CheckCookie?continue=https://myaccount.google.com/video-verification"))
    }

    @Test
    fun `permite subrecursos y workers blob necesarios para video selfie y bloquea el resto`() {
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://myaccount.google.com/_/AccountSettingsUi/data/batchexecute?rpcids=abc"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://myaccount.google.com/u/0/_/AccountSettingsUi/cspreport"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://myaccount.google.com/video-verification/c/20"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://selfie.app.google/_/DurableDeepLinkUi/cspreport"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("blob:https://myaccount.google.com/550e8400-e29b-41d4-a716-446655440000"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("blob:https://accounts.google.com/abc"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://www.google.com/recaptcha/api2/anchor"))

        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://myaccount.google.com/"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://myaccount.google.com/security"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("blob:https://evil.com/abc"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("blob:https://myaccount.google.com/"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("blob:null/abc"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://www.google.com/search?q=x"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://myactivity.google.com/page"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("blob:https://myaccount.google.com/abc"))
    }

    @Test
    fun `camara en WebView permitida solo en myaccount video-verification y SMS sigue confinado a QR SMS`() {
        assertTrue(GoogleVerificationPolicy.isVideoCaptureAllowed(
            "https://myaccount.google.com",
            "https://myaccount.google.com/video-verification/c/20?attempt_token=MOCK"
        ))
        assertTrue(GoogleVerificationPolicy.isVideoCaptureAllowed(
            "https://myaccount.google.com/",
            "https://myaccount.google.com/video-verification/c/20?attempt_token=MOCK"
        ))
        assertTrue(GoogleVerificationPolicy.isVideoCaptureAllowed(
            "https://myaccount.google.com:443",
            "https://myaccount.google.com/u/0/video-verification/submit"
        ))

        assertFalse(GoogleVerificationPolicy.isVideoCaptureAllowed(
            "https://myaccount.google.com/extra",
            "https://myaccount.google.com/video-verification/c/20"
        ))
        assertFalse(GoogleVerificationPolicy.isVideoCaptureAllowed(
            "https://accounts.google.com",
            "https://myaccount.google.com/video-verification/c/20"
        ))
        assertFalse(GoogleVerificationPolicy.isVideoCaptureAllowed(
            "https://selfie.app.google",
            "https://selfie.app.google/8p6kt"
        ))
        assertFalse(GoogleVerificationPolicy.isVideoCaptureAllowed(
            "https://myaccount.google.com",
            "https://myaccount.google.com/security"
        ))
        assertFalse(GoogleVerificationPolicy.isVideoCaptureAllowed(
            "http://myaccount.google.com",
            "https://myaccount.google.com/video-verification/c/20"
        ))
        assertFalse(GoogleVerificationPolicy.isVideoCaptureAllowed(
            "https://myaccount.google.com.evil.com",
            "https://myaccount.google.com/video-verification/c/20"
        ))
        assertFalse(GoogleVerificationPolicy.isVideoCaptureAllowed(null, "https://myaccount.google.com/video-verification"))

        // SMS handoff sigue prohibido fuera de /devicephoneverification
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext("https://selfie.app.google/8p6kt"))
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext("https://myaccount.google.com/video-verification/c/20"))
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext("https://accounts.google.com/ServiceLogin"))
    }

    @Test
    fun `normaliza entrada manual de selfie y video-verification sin esquema`() {
        assertEquals(
            "https://selfie.app.google/8p6kt",
            GoogleVerificationPolicy.normalizeManualInputUrl("  selfie.app.google/8p6kt  ")
        )
        assertEquals(
            "https://myaccount.google.com/video-verification/submit",
            GoogleVerificationPolicy.normalizeManualInputUrl("myaccount.google.com/video-verification/submit")
        )
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("http://selfie.app.google/8p6kt"))
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("evil.com/x"))
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("myaccount.google.com/security"))
        // Los saltos de login/SSO nunca son válidos como ingreso manual
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("accounts.google.com/ServiceLogin"))
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("myaccount.google.com/accounts/SetOSID?authuser=0"))
    }

    @Test
    fun `permite saltos SSO SetOSID y SetSID internacional solo en navegacion interna nunca como entrada ni subrecurso`() {
        // SetOSID en myaccount.google.com (exigido por osid=1 en video-verification)
        val setOsid = "https://myaccount.google.com/accounts/SetOSID?authuser=0&continue=https%3A%2F%2Fmyaccount.google.com%2Fvideo-verification%2Fc%2F20&osidt=MOCK"
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed(setOsid))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed(setOsid))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed(setOsid))
        assertFalse(GoogleVerificationPolicy.isVideoVerificationUrl(setOsid))
        assertFalse(GoogleVerificationPolicy.isVideoCaptureAllowed("https://myaccount.google.com", setOsid))
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext(setOsid))
        // Otras rutas bajo /accounts/ en myaccount siguen bloqueadas
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/accounts/Other"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/accounts/SetOSID/extra"))

        // SetSID internacional en ccTLDs oficiales de Google y accounts.youtube.com
        val setSidAr = "https://accounts.google.com.ar/accounts/SetSID?ssdc=1&sidt=MOCK&continue=https%3A%2F%2Fmyaccount.google.com%2Fvideo-verification"
        val setSidIl = "https://accounts.google.co.il/accounts/SetSID?ssdc=1&sidt=MOCK"
        val setSidUk = "https://accounts.google.co.uk/accounts/SetSID?ssdc=1&sidt=MOCK"
        val setSidCat = "https://accounts.google.cat/accounts/SetSID?ssdc=1&sidt=MOCK"
        val setSidYt = "https://accounts.youtube.com/accounts/SetSID?ssdc=1&sidt=MOCK"

        for (hop in listOf(setSidAr, setSidIl, setSidUk, setSidCat, setSidYt)) {
            assertTrue("Debe permitir salto SSO $hop", GoogleVerificationPolicy.isNavigationAllowed(hop))
            assertFalse("No debe aceptar salto SSO como entrada $hop", GoogleVerificationPolicy.isEntryUrlAllowed(hop))
            assertFalse("No debe aceptar salto SSO como subrecurso $hop", GoogleVerificationPolicy.isResourceAllowed(hop))
            assertFalse("No debe permitir cámara en salto SSO $hop", GoogleVerificationPolicy.isVideoCaptureAllowed("https://myaccount.google.com", hop))
        }

        // Bloqueo estricto de ccTLDs no oficiales, dominios atacantes y cualquier otra ruta de YouTube
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.tk/accounts/SetSID"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com.evil.com/accounts/SetSID"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com.ar/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com.ar/ServiceLogin"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.youtube.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.youtube.com/watch?v=123"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.youtube.com/accounts/CheckConnection"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.youtube.com/accounts/SetSID/extra"))
    }

    @Test
    fun `isEntryUrlAllowed acepta solo puntos de entrada genuinos de verificacion y bloquea login libre`() {
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://selfie.app.google/8p6kt"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://myaccount.google.com/video-verification/c/20?attempt_token=MOCK"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://myaccount.google.com/u/0/video-verification/submit"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/devicephoneverification/begin?flow=browser"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/v3/signin/challenge/pwd"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/signin/challenge/ipp"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/signin/v2/challenge/pwd"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/signin/recovery/challenge/phone"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/v3/signin/recovery/challenge/sms"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/embedded/setup/android"))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/speedbump/gapverify"))

        // Pasos intermedios de login y about:blank NO pueden iniciar el microvisor
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("about:blank"))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/ServiceLogin"))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/v3/signin"))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/v3/signin/identifier"))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/v3/signin/continue"))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/AccountChooser"))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.google.com/CheckCookie"))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("https://myaccount.google.com/accounts/SetOSID"))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("https://accounts.youtube.com/accounts/SetSID"))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed("https://myaccount.google.com/security"))
    }

    @Test
    fun `submarcos permiten reCAPTCHA sin abrir enlaces externos y play google com queda limitado a log`() {
        // reCAPTCHA permitido en submarcos (iframe), pero nunca como página principal
        assertTrue(GoogleVerificationPolicy.isSubframeNavigationAllowed("https://www.google.com/recaptcha/api2/anchor?k=1"))
        assertTrue(GoogleVerificationPolicy.isSubframeNavigationAllowed("https://www.google.com/recaptcha/enterprise/bframe?k=1"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://www.google.com/recaptcha/api2/anchor?k=1"))

        // Enlaces dentro de reCAPTCHA o Google Search siguen bloqueados también en submarcos
        assertFalse(GoogleVerificationPolicy.isSubframeNavigationAllowed("https://policies.google.com/privacy"))
        assertFalse(GoogleVerificationPolicy.isSubframeNavigationAllowed("https://www.google.com/search?q=x"))
        assertFalse(GoogleVerificationPolicy.isSubframeNavigationAllowed("http://www.google.com/recaptcha/api2/anchor"))
        assertFalse(GoogleVerificationPolicy.isSubframeNavigationAllowed("https://www.google.com:8443/recaptcha/api2/anchor"))

        // play.google.com acotado únicamente a /log como subrecurso
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://play.google.com/log?format=json&hasfast=true"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://play.google.com/log/batch"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://play.google.com/store/apps"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://play.google.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://play.google.com/log"))
    }

    @Test
    fun `saltos post-2SV (gds google com, www SetOSID, interstitials, speedbump) funcionan sin abrir entrada libre ni camara`() {
        val post2svHops = listOf(
            "https://gds.google.com/web/chip?continue=https%3A%2F%2Fmyaccount.google.com%2Fvideo-verification",
            "https://gds.google.com/web/passkey",
            "https://gds.google.com/web/recoveryoptions",
            "https://www.google.com/accounts/SetOSID?authuser=0&continue=https%3A%2F%2Fmyaccount.google.com%2Fvideo-verification",
            "https://myaccount.google.com/interstitials/twosvrequired",
            "https://myaccount.google.com/u/0/interstitials/agegraceperiod",
            "https://accounts.google.com/speedbump/idvreenable",
            "https://accounts.google.com/v3/signin/speedbump/passkey",
            "https://accounts.google.com/v3/signin/interstitial/recovery",
            "https://accounts.google.com/v3/signin/rejected",
            "https://accounts.google.com/signin/v2/continue?flowName=GlifWebSignIn",
            "https://accounts.google.com/ServiceLoginAuth"
        )
        for (hop in post2svHops) {
            assertTrue("Debe permitir salto post-2SV $hop", GoogleVerificationPolicy.isNavigationAllowed(hop))
            assertFalse("No debe aceptar salto post-2SV como entrada $hop", GoogleVerificationPolicy.isEntryUrlAllowed(hop))
            assertFalse("No debe habilitar cámara en salto post-2SV $hop", GoogleVerificationPolicy.isVideoCaptureAllowed("https://myaccount.google.com", hop))
            assertFalse("No debe habilitar SMS en salto post-2SV $hop", GoogleVerificationPolicy.isSmsHandoffContext(hop))
        }

        // Subrecursos de gds.google.com y myaccount.google.com/interstitials permitidos solo en rutas confinadas
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://gds.google.com/_/GoogleDigitalGuideUi/data/batchexecute"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://gds.google.com/web/chip"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("blob:https://gds.google.com/11111111-2222-3333-4444-555555555555"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://myaccount.google.com/interstitials/twosvrequired"))
        assertTrue(GoogleVerificationPolicy.isResourceAllowed("https://myaccount.google.com/_/AccountHealthInterstitialsUi/data/batchexecute"))

        // Raíz u otras rutas de gds.google.com y www.google.com siguen estrictamente bloqueadas
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://gds.google.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://gds.google.com/other"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://gds.google.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://www.google.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://www.google.com/search?q=videos"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://www.google.com/accounts/SetOSID/extra"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://www.google.com/search?q=videos"))
    }

    @Test
    fun `verificacion de inicio de sesion en otro equipo (g co verifyaccount, webapproval, google com device) confinada sin escapes`() {
        val allowedCrossDeviceEntries = listOf(
            GoogleVerificationPolicy.WEB_APPROVAL_URL,
            "https://myaccount.google.com/u/0/webapproval",
            "https://g.co/verifyaccount",
            "https://g.co/verify",
            "https://www.google.com/device",
            "https://google.com/device",
            GoogleVerificationPolicy.DEVICE_CODE_URL,
            "https://accounts.google.com/o/oauth2/device/usercode"
        )
        for (entry in allowedCrossDeviceEntries) {
            assertTrue("Debe permitir navegación $entry", GoogleVerificationPolicy.isNavigationAllowed(entry))
            assertTrue("Debe permitir entrada $entry", GoogleVerificationPolicy.isEntryUrlAllowed(entry))
            assertFalse("No debe habilitar cámara en $entry", GoogleVerificationPolicy.isVideoCaptureAllowed("https://myaccount.google.com", entry))
            assertFalse("No debe habilitar SMS en $entry", GoogleVerificationPolicy.isSmsHandoffContext(entry))
        }

        // Normalización manual acepta enlaces cortos oficiales y rechaza dominios arbitrarios
        assertEquals("https://g.co/verifyaccount", GoogleVerificationPolicy.normalizeManualInputUrl("g.co/verifyaccount"))
        assertEquals("https://www.google.com/device", GoogleVerificationPolicy.normalizeManualInputUrl("google.com/device"))
        assertEquals("https://www.google.com/device", GoogleVerificationPolicy.normalizeManualInputUrl("www.google.com/device"))
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("g.co/youtube"))
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("g.co/search"))
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("google.com/search?q=hola"))
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("www.google.com/"))
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("myaccount.google.com/security"))
        assertNull(GoogleVerificationPolicy.normalizeManualInputUrl("https://gds.google.com/web/chip"))

        // Otros acortadores de g.co y subrutas falsas de /device siguen bloqueados
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://g.co/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://g.co/youtube"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://g.co/verifyaccount/extra"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://www.google.com/device/evil"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://google.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/security"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://myaccount.google.com/data-and-privacy"))
    }

    @Test
    fun `hasGoogleAuthSessionCookie detecta sesion real e ignora cookies anonimas`() {
        assertFalse(GoogleVerificationPolicy.hasGoogleAuthSessionCookie(null))
        assertFalse(GoogleVerificationPolicy.hasGoogleAuthSessionCookie(""))
        assertFalse(GoogleVerificationPolicy.hasGoogleAuthSessionCookie("NID=abc123; __Host-GAPS=1:xyz"))
        assertFalse(GoogleVerificationPolicy.hasGoogleAuthSessionCookie("SID=; OSID="))

        assertTrue(GoogleVerificationPolicy.hasGoogleAuthSessionCookie("NID=abc; SID=g.a000fake; HSID=xyz"))
        assertTrue(GoogleVerificationPolicy.hasGoogleAuthSessionCookie("__Secure-1PSID=fake_token"))
        assertTrue(GoogleVerificationPolicy.hasGoogleAuthSessionCookie("__Secure-3PSID=fake_token"))
        assertTrue(GoogleVerificationPolicy.hasGoogleAuthSessionCookie("OSID=fake_osid"))
    }

    @Test
    fun `acepta shorturl de QR real y g co verify con codigo pero rechaza variantes invalidas`() {
        val shortUrl = "https://accounts.google.com/shorturl?ns=1&sc=MOCK3fdbQqqNJkZRRqir9&src=1"
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed(shortUrl))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed(shortUrl))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed(shortUrl))
        assertFalse(GoogleVerificationPolicy.isVideoCaptureAllowed("https://myaccount.google.com", shortUrl))
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext(shortUrl))

        val gCoVerifyCode = "https://g.co/verify/MOCK3a56APfy"
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed(gCoVerifyCode))
        assertTrue(GoogleVerificationPolicy.isEntryUrlAllowed(gCoVerifyCode))
        assertEquals(gCoVerifyCode, GoogleVerificationPolicy.normalizeManualInputUrl("g.co/verify/MOCK3a56APfy"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed(gCoVerifyCode))

        val shortUrlError = "https://accounts.google.com/shorturl/error"
        assertTrue(GoogleVerificationPolicy.isNavigationAllowed(shortUrlError))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed(shortUrlError))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed(shortUrlError))

        // Rechaza shorturl sin sc válido, con rutas extra o traversal
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/shorturl"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/shorturl?ns=1"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/shorturl?sc=a"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/shorturl?sc=abc&ns=mal!"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://accounts.google.com/shorturl/extra?sc=MOCK123"))

        // Rechaza g.co/verify con subrutas o enlaces no de verificación
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://g.co/verify/a/b"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://g.co/verify/ab"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://g.co/2step"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://g.co/passkeys"))
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed("https://g.co/auth"))
    }

    @Test
    fun `permite todos los tipos de verificacion Google y saltos internos sin abrir secciones generales`() {
        val entries = listOf(
            "https://g.co/signin-selfie",
            "https://g.co/sc",
            "https://g.co/recover",
            "https://g.co/verifyage",
            "https://myaccount.google.com/age-verification",
            "https://myaccount.google.com/u/0/age-verification/selfie",
            "https://myaccount.google.com/signinoptions/two-step-verification/security-code",
            "https://accounts.google.com/signin/recovery?source=esir"
        )
        for (entry in entries) {
            assertTrue("Debe permitir navegación $entry", GoogleVerificationPolicy.isNavigationAllowed(entry))
            assertTrue("Debe permitir entrada $entry", GoogleVerificationPolicy.isEntryUrlAllowed(entry))
            assertFalse("No debe habilitar cámara en $entry", GoogleVerificationPolicy.isVideoCaptureAllowed("https://myaccount.google.com", entry))
            assertFalse("No debe habilitar SMS en $entry", GoogleVerificationPolicy.isSmsHandoffContext(entry))
        }
        assertEquals("https://g.co/sc", GoogleVerificationPolicy.normalizeManualInputUrl("g.co/sc"))
        assertEquals(
            "https://www.google.com/device?user_code=ABCD-EFGH",
            GoogleVerificationPolicy.normalizeManualInputUrl("google.com/device?user_code=ABCD-EFGH")
        )

        // Saltos internos de reauth / multi-cuenta permitidos solo en navegación, nunca como entrada
        val internalHops = listOf(
            "https://accounts.google.com/AddSession?continue=https%3A%2F%2Fmyaccount.google.com%2Fvideo-verification",
            "https://accounts.google.com/accounts/AddSession",
            "https://accounts.google.com/v3/signin/reauth",
            "https://accounts.google.com/signin/v2/reauth",
            "https://accounts.google.com/v3/signin/signinchooser",
            "https://accounts.google.com/signin/v2/signinchooser",
            "https://accounts.google.com/v3/signin/sl/pwd",
            "https://accounts.google.com/v3/signin/recovery",
            "https://accounts.google.com/signin/v2/recovery",
            "https://accounts.google.com/signin/oauth/v2/consentsummary"
        )
        for (hop in internalHops) {
            assertTrue("Debe permitir salto interno $hop", GoogleVerificationPolicy.isNavigationAllowed(hop))
            assertFalse("No debe permitir salto interno como entrada $hop", GoogleVerificationPolicy.isEntryUrlAllowed(hop))
        }
    }

    @Test
    fun `blindaje kosher bloquea redirectores como subrecurso, barra Google y rutas de escape`() {
        // Redirectores 302 nunca deben permitirse como subrecursos / iframes
        val redirectors = listOf(
            "https://accounts.google.com/shorturl?ns=1&sc=MOCK123",
            "https://g.co/verify/MOCK3a56",
            "https://g.co/verifyaccount",
            "https://selfie.app.google/8p6kt",
            "https://www.google.com/device",
            "https://google.com/device"
        )
        for (url in redirectors) {
            assertFalse("Redirector no debe pasar isResourceAllowed: $url", GoogleVerificationPolicy.isResourceAllowed(url))
        }

        // Rutas de escape, barra de apps Google y servicios no kosher bloqueados en todas las compuertas
        val forbiddenEverywhere = listOf(
            "https://ogs.google.com/u/0/widget/app",
            "https://support.google.com/accounts/answer/7682439",
            "https://policies.google.com/terms",
            "https://photos.google.com/",
            "https://mail.google.com/",
            "https://drive.google.com/",
            "https://maps.google.com/",
            "https://news.google.com/",
            "https://timeline.google.com/",
            "https://takeout.google.com/",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://accounts.google.com/TOS",
            "https://accounts.google.com/Logout",
            "https://accounts.google.com/lifecycle/steps/signup/name",
            "https://accounts.google.com/v3/signin/signup",
            "https://accounts.google.com/signin/v2/signup",
            "https://myaccount.google.com/signinoptions",
            "https://myaccount.google.com/signinoptions/two-step-verification",
            "https://myaccount.google.com/notifications",
            "https://myaccount.google.com/connections"
        )
        for (url in forbiddenEverywhere) {
            assertFalse("No debe entrar $url", GoogleVerificationPolicy.isEntryUrlAllowed(url))
            assertFalse("No debe navegar $url", GoogleVerificationPolicy.isNavigationAllowed(url))
            assertFalse("No debe abrir submarco $url", GoogleVerificationPolicy.isSubframeNavigationAllowed(url))
            assertFalse("No debe bajar subrecurso $url", GoogleVerificationPolicy.isResourceAllowed(url))
        }
    }

    @Test
    fun `parseFidoHybridUri acepta QR FIDO caBLE v2 y bloquea variantes maliciosas y WebView`() {
        val sampleDigits = "130864001234567890123456789012345678901234567890"
        val upperFido = "FIDO:/$sampleDigits"
        val expectedLower = "fido:/$sampleDigits"

        assertEquals(expectedLower, GoogleVerificationPolicy.parseFidoHybridUri(upperFido))
        assertEquals(expectedLower, GoogleVerificationPolicy.parseFidoHybridUri("  fido:/$sampleDigits  "))

        // Jamás filtra los dígitos del secreto efímero en logs
        assertEquals("fido:(oculto)", GoogleVerificationPolicy.describeForLog(upperFido))
        assertFalse(GoogleVerificationPolicy.describeForLog(upperFido).contains("13086400"))

        // Jamás abre WebView ni entra como navegación / recurso / SMS
        assertFalse(GoogleVerificationPolicy.isNavigationAllowed(upperFido))
        assertFalse(GoogleVerificationPolicy.isEntryUrlAllowed(upperFido))
        assertFalse(GoogleVerificationPolicy.isSubframeNavigationAllowed(upperFido))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed(upperFido))
        assertFalse(GoogleVerificationPolicy.normalizeManualInputUrl(upperFido) != null)
        assertFalse(GoogleVerificationPolicy.isSmsHandoffContext(upperFido))

        // Formas maliciosas o inválidas rechazadas
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri(null))
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri(""))
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri("FIDO:/12345")) // demasiado corto
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri("FIDO://$sampleDigits")) // con doble barra / host
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri("FIDO:/${sampleDigits}abc")) // letras
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri("FIDO:/$sampleDigits?url=https://evil.com"))
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri("FIDO:/$sampleDigits/extra"))
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri("FIDO:/$sampleDigits\\x"))
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri("intent://fido/#Intent;end"))
        assertNull(GoogleVerificationPolicy.parseFidoHybridUri("https://accounts.google.com/shorturl?ns=1&sc=MOCK123"))
    }

    @Test
    fun `bloquea caches y storage de google como subrecursos en el microvisor`() {
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://webcache.googleusercontent.com/search?q=cache:test"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://translate.googleusercontent.com/translate_p"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://storage.googleapis.com/bucket/file.html"))
        assertFalse(GoogleVerificationPolicy.isResourceAllowed("https://firebasestorage.googleapis.com/v0/b/x/o/y"))
    }
}
