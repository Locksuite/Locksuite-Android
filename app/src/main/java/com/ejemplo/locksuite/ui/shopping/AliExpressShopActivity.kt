package com.ejemplo.locksuite.ui.shopping

import com.ejemplo.locksuite.mdm.SafeShoppingStore

class AliExpressShopActivity : SafeShoppingActivity() {
    override val store: SafeShoppingStore = SafeShoppingStore.ALIEXPRESS
}
