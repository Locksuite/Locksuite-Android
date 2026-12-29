package com.ejemplo.locksuite.ui.shopping

import com.ejemplo.locksuite.mdm.SafeShoppingStore

class AmazonShopActivity : SafeShoppingActivity() {
    override val store: SafeShoppingStore = SafeShoppingStore.AMAZON
}
