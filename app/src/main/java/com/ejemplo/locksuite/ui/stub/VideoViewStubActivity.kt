package com.ejemplo.locksuite.ui.stub

import android.app.Activity
import android.os.Bundle

/**
 * Stub invisible que reclama `ACTION_VIEW` para tipos MIME `video/*` y cierra de inmediato,
 * evitando abrir videos en apps externas (Galería, Archivos, reproductores).
 *
 * Deshabilitado por defecto en el Manifest; lo habilita `VideoViewStubInstaller` solo cuando
 * el switch `whatsappExternalVideoBlocked` está activo.
 */
class VideoViewStubActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
