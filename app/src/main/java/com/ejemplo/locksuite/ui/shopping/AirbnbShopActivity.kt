package com.ejemplo.locksuite.ui.shopping

import com.ejemplo.locksuite.mdm.SafeShoppingStore

class AirbnbShopActivity : SafeShoppingActivity() {
    override val store: SafeShoppingStore = SafeShoppingStore.AIRBNB
}
