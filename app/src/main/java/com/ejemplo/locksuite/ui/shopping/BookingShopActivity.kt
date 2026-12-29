package com.ejemplo.locksuite.ui.shopping

import com.ejemplo.locksuite.mdm.SafeShoppingStore

class BookingShopActivity : SafeShoppingActivity() {
    override val store: SafeShoppingStore = SafeShoppingStore.BOOKING
}
