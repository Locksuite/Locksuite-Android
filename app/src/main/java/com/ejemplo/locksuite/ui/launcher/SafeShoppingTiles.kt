package com.ejemplo.locksuite.ui.launcher

import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocalMall
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.ui.graphics.Color
import com.ejemplo.locksuite.mdm.SafeShoppingStateStore
import com.ejemplo.locksuite.mdm.SafeShoppingStore
import com.ejemplo.locksuite.ui.shopping.AliExpressShopActivity
import com.ejemplo.locksuite.ui.shopping.MercadoLibreShopActivity
import com.ejemplo.locksuite.ui.shopping.SheinShopActivity

/**
 * Tiles independientes para las 3 Tiendas Seguras con IA en el lanzador kosher.
 * Solo aparecen las tiendas que estén habilitadas por el administrador.
 */
object SafeShoppingTiles {

    fun enabledItems(context: Context): List<AppItem> {
        val snap = SafeShoppingStateStore.readSnapshot(context)
        if (!snap.enabled || snap.purged || snap.suspended) return emptyList()
        val out = ArrayList<AppItem>(3)
        if (snap.isStoreAllowed(SafeShoppingStore.MERCADO_LIBRE)) {
            out.add(
                AppItem(
                    packageName = "com.ejemplo.locksuite.shop.mercadolibre",
                    label = "Mercado Libre",
                    launchIntent = Intent(context, MercadoLibreShopActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    },
                    kosherIcon = KosherAppIcon(
                        label = "Mercado Libre",
                        icon = Icons.Filled.Storefront,
                        gradientStart = Color(0xFFFFE600),
                        gradientEnd = Color(0xFFF59E0B)
                    ),
                    resolveInfo = null
                )
            )
        }
        if (snap.isStoreAllowed(SafeShoppingStore.SHEIN)) {
            out.add(
                AppItem(
                    packageName = "com.ejemplo.locksuite.shop.shein",
                    label = "SHEIN",
                    launchIntent = Intent(context, SheinShopActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    },
                    kosherIcon = KosherAppIcon(
                        label = "SHEIN",
                        icon = Icons.Filled.LocalMall,
                        gradientStart = Color(0xFF374151),
                        gradientEnd = Color(0xFF111827)
                    ),
                    resolveInfo = null
                )
            )
        }
        if (snap.isStoreAllowed(SafeShoppingStore.ALIEXPRESS)) {
            out.add(
                AppItem(
                    packageName = "com.ejemplo.locksuite.shop.aliexpress",
                    label = "AliExpress",
                    launchIntent = Intent(context, AliExpressShopActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    },
                    kosherIcon = KosherAppIcon(
                        label = "AliExpress",
                        icon = Icons.Filled.ShoppingBag,
                        gradientStart = Color(0xFFFF6B4A),
                        gradientEnd = Color(0xFFE62E04)
                    ),
                    resolveInfo = null
                )
            )
        }
        return out
    }
}
