package com.ejemplo.locksuite.ui.shopping

import com.ejemplo.locksuite.mdm.SafeShoppingStore

class SheinShopActivity : SafeShoppingActivity() {
    override val store: SafeShoppingStore = SafeShoppingStore.SHEIN
}
