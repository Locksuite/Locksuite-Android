package com.ejemplo.locksuite.ui.shopping

import com.ejemplo.locksuite.mdm.SafeShoppingStore

class MercadoLibreShopActivity : SafeShoppingActivity() {
    override val store: SafeShoppingStore = SafeShoppingStore.MERCADO_LIBRE
}
