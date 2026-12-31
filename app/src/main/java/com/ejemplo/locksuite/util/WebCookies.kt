package com.ejemplo.locksuite.util

import android.webkit.CookieManager

/** Las cookies de los WebView propios (tiendas y Verificación Google). */
object WebCookies {
    /**
     * Las guarda en el disco sin frenar la pantalla: `CookieManager.flush()` no vuelve hasta que terminó de
     * escribir, y en un celular lento eso alcanzaba para el cartel «LockSuite no responde».
     */
    fun save() {
        Thread({
            try {
                CookieManager.getInstance().flush()
            } catch (_: Throwable) {   // sin WebView instalado o actualizándose
            }
        }, "LockSuiteCookies").start()
    }
}
