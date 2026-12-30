package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 30/12/2026 (B.173): en la lista de respaldos se mostraban los códigos internos. */
class WhitelistBackupReasonTest {

    @Test
    fun ningunMotivoConocidoSeMuestraComoCodigo() {
        for (codigo in listOf("manual", "manual_edit", "", "reset_default", "remote_sync", "import_txt_docx",
            "import_global_allow", "import_global_block", "add_global_allow", "audit_global_allow",
            "add_global_block", "audit_global_block", "remove_global_allow", "remove_global_block",
            "toggle_com.waze", "edit_app_com.waze", "delete_app_com.waze", "audit_add_com.waze", "restore_123")) {
            val texto = WhitelistBackupStore.describeReason(codigo) { if (it == "com.waze") "Waze" else null }
            assertFalse("$codigo → $texto", texto.contains('_'))
        }
    }

    @Test
    fun nombraLaAppYSiNoLaConoceMuestraElPaquete() {
        assertEquals("Antes de editar Waze", WhitelistBackupStore.describeReason("edit_app_com.waze") { "Waze" })
        assertEquals("Antes de editar com.waze", WhitelistBackupStore.describeReason("edit_app_com.waze"))
        assertEquals("Antes de editar com.waze", WhitelistBackupStore.describeReason("edit_app_com.waze") { "" })
    }
}
