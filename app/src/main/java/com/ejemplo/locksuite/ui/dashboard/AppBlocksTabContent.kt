package com.ejemplo.locksuite.ui.dashboard

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Hotel
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.LocalMall
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Message
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.ejemplo.locksuite.R
import com.ejemplo.locksuite.mdm.AppController
import com.ejemplo.locksuite.mdm.PerAppInternetBlockPolicy
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.mdm.WhatsAppMediaCleaner
import com.ejemplo.locksuite.shopping.SafeShoppingModelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale

private data class AppBlockToggle(
    val key: String,
    val label: String,
    val isChecked: Boolean,
    val requiresMaster: Boolean = false,
    val onCheckedChange: (Boolean) -> Unit
)

private data class AppBlockCardData(
    val id: String,
    val name: String,
    val pkg: String,
    val altPkgs: List<String> = emptyList(),
    val desc: String,
    val brandColor: Color,
    val fallbackIcon: ImageVector,
    val drawableRes: Int? = null,
    val isBlockedCategory: Boolean = false,
    val badge: String? = null,
    val badgeColor: Color = Color(0xFFEF4444),
    val toggles: List<AppBlockToggle> = emptyList(),
    val internetBlock: Boolean = false,
    val quickSuspend: Boolean = false,
    val quickHide: Boolean = false
)

private data class InstalledAppStatus(
    val targetPkg: String,
    val icon: Bitmap?,
    val isSuspended: Boolean,
    val isHidden: Boolean,
    val isInternetBlocked: Boolean
)

private enum class AppBlockFilter(val label: String) {
    ALL("Todas"),
    ACTIVE("Activas"),
    INSTALLED("Instaladas")
}

private fun normBlockText(raw: String): String {
    val nfd = Normalizer.normalize(raw, Normalizer.Form.NFD)
    return nfd.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").lowercase(Locale.ROOT)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppBlocksTabContent(context: Context) {
    val policyManager = remember { PolicyManager(context) }
    val appController = remember { AppController(context) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(AppBlockFilter.ALL) }

    val masterSafeShop = remember(refreshKey) { policyManager.isSafeShoppingEnabled() }
    val modelsReady = remember(refreshKey) {
        try {
            SafeShoppingModelManager.areModelsReady(context)
        } catch (_: Throwable) {
            false
        }
    }

    val cards = remember(refreshKey) {
        listOf(
            AppBlockCardData(
                id = "whatsapp",
                name = "WhatsApp",
                pkg = "com.whatsapp",
                altPkgs = listOf("com.whatsapp.w4b"),
                desc = "Estados, Canales, multimedia, enlaces a grupos y apertura externa de videos.",
                brandColor = Color(0xFF25D366),
                fallbackIcon = Icons.Filled.Chat,
                toggles = listOf(
                    AppBlockToggle("whatsappBlockStatus", "Bloquear Estados", policyManager.isWhatsAppBlockStatusEnabled()) {
                        policyManager.setWhatsAppBlockStatus(it); refreshKey++
                    },
                    AppBlockToggle("whatsappBlockChannels", "Bloquear Canales", policyManager.isWhatsAppBlockChannelsEnabled()) {
                        policyManager.setWhatsAppBlockChannels(it); refreshKey++
                    },
                    AppBlockToggle("whatsappMediaStrictBlocked", "Media estricto (DNS: sin fotos ni videos)", policyManager.isWhatsAppMediaStrictBlocked()) {
                        policyManager.setWhatsAppMediaStrictBlocked(it); refreshKey++
                    },
                    AppBlockToggle("whatsappMediaBalancedBlocked", "Media equilibrado (sin videos ni GIFs)", policyManager.isWhatsAppMediaBalancedBlocked()) {
                        policyManager.setWhatsAppMediaBalancedBlocked(it)
                        if (it && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                            !WhatsAppMediaCleaner.hasAllFilesAccess(context)
                        ) {
                            try {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                )
                            } catch (_: Exception) {
                                try {
                                    context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                } catch (_: Exception) {}
                            }
                        }
                        refreshKey++
                    },
                    AppBlockToggle("whatsappGroupLinksBlocked", "Bloquear enlaces a grupos", policyManager.isWhatsAppGroupLinksBlocked()) {
                        policyManager.setWhatsAppGroupLinksBlocked(it); refreshKey++
                    },
                    AppBlockToggle("whatsappExternalVideoBlocked", "Bloquear apertura externa de videos", policyManager.isWhatsAppExternalVideoBlocked()) {
                        policyManager.setWhatsAppExternalVideoBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "maps",
                name = "Google Maps",
                pkg = "com.google.android.apps.maps",
                desc = "Corta fotos de lugares, reseñas y panorámicas 360° de Street View; conserva mapas, rutas y horarios.",
                brandColor = Color(0xFFEA4335),
                fallbackIcon = Icons.Filled.Map,
                toggles = listOf(
                    AppBlockToggle("mapsImagesBlocked", "Bloquear imágenes y Street View (DNS)", policyManager.isMapsImagesBlocked()) {
                        policyManager.setMapsImagesBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "spotify",
                name = "Spotify",
                pkg = "com.spotify.music",
                desc = "Corta portadas, videos y Canvas manteniendo la música funcionando.",
                brandColor = Color(0xFF1DB954),
                fallbackIcon = Icons.Filled.MusicNote,
                toggles = listOf(
                    AppBlockToggle("spotifyImagesBlocked", "Bloquear imágenes, videos y Canvas (DNS)", policyManager.isSpotifyImagesBlocked()) {
                        policyManager.setSpotifyImagesBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "mercadolibre",
                name = "Mercado Libre",
                pkg = "com.mercadolibre",
                desc = "Bloqueo DNS de Clips/Mercado Play en la app nativa y versión segura con IA en WebView.",
                brandColor = Color(0xFFFFE600),
                fallbackIcon = Icons.Filled.Storefront,
                drawableRes = R.drawable.ic_shop_mercadolibre,
                toggles = listOf(
                    AppBlockToggle("mercadoLibreClipsBlocked", "Bloquear Clips y Mercado Play", policyManager.isMercadoLibreClipsBlocked()) {
                        policyManager.setMercadoLibreClipsBlocked(it); refreshKey++
                    },
                    AppBlockToggle("safeShoppingMercadoLibre", "App segura con IA (WebView)", policyManager.isSafeShoppingMercadoLibreEnabled(), requiresMaster = true) {
                        policyManager.setSafeShoppingMercadoLibreEnabled(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "mercadopago",
                name = "Mercado Pago",
                pkg = "com.mercadopago.wallet",
                desc = "Bloquea ofertas y acceso al catálogo de Mercado Libre dentro de la billetera.",
                brandColor = Color(0xFF009EE3),
                fallbackIcon = Icons.Filled.Payments,
                toggles = listOf(
                    AppBlockToggle("mercadoPagoBlockOffersAccessibility", "Bloquear Ofertas (Accesibilidad)", policyManager.isMercadoPagoBlockOffersAccessibilityEnabled()) {
                        policyManager.setMercadoPagoBlockOffersAccessibility(it); refreshKey++
                    },
                    AppBlockToggle("mercadoPagoBlockOffersVpn", "Bloquear Ofertas (VPN / DNS)", policyManager.isMercadoPagoBlockOffersVpnEnabled()) {
                        policyManager.setMercadoPagoBlockOffersVpn(it); refreshKey++
                    },
                    AppBlockToggle("blockMlInMp", "Bloquear Mercado Libre dentro de MP", policyManager.isMercadoLibreInMpBlocked()) {
                        policyManager.setMercadoLibreInMpBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "santander",
                name = "Santander",
                pkg = "ar.com.santander.rio.mbanking",
                desc = "Frena escapes a navegadores/tiendas externas desde la app bancaria.",
                brandColor = Color(0xFFEC0000),
                fallbackIcon = Icons.Filled.AccountBalance,
                toggles = listOf(
                    AppBlockToggle("santanderBlocked", "Bloqueo quirúrgico de navegación externa", policyManager.isSantanderBlocked()) {
                        policyManager.setSantanderBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "shein",
                name = "SHEIN",
                pkg = "com.zzkko",
                desc = "Bloqueo DNS de fotos/videos en la app nativa o versión segura con IA en WebView.",
                brandColor = Color(0xFF1F2937),
                fallbackIcon = Icons.Filled.LocalMall,
                drawableRes = R.drawable.ic_shop_shein,
                toggles = listOf(
                    AppBlockToggle("sheinImagesBlocked", "Bloquear imágenes y videos en app nativa (DNS)", policyManager.isSheinImagesBlocked()) {
                        policyManager.setSheinImagesBlocked(it); refreshKey++
                    },
                    AppBlockToggle("safeShoppingShein", "App segura con IA (WebView)", policyManager.isSafeShoppingSheinEnabled(), requiresMaster = true) {
                        policyManager.setSafeShoppingSheinEnabled(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "aliexpress",
                name = "AliExpress",
                pkg = "com.alibaba.aliexpresshd",
                desc = "Bloqueo DNS de fotos/videos en la app nativa o versión segura con IA en WebView.",
                brandColor = Color(0xFFE62E04),
                fallbackIcon = Icons.Filled.ShoppingBag,
                drawableRes = R.drawable.ic_shop_aliexpress,
                toggles = listOf(
                    AppBlockToggle("aliExpressImagesBlocked", "Bloquear imágenes y videos en app nativa (DNS)", policyManager.isAliExpressImagesBlocked()) {
                        policyManager.setAliExpressImagesBlocked(it); refreshKey++
                    },
                    AppBlockToggle("safeShoppingAliExpress", "App segura con IA (WebView)", policyManager.isSafeShoppingAliExpressEnabled(), requiresMaster = true) {
                        policyManager.setSafeShoppingAliExpressEnabled(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "amazon",
                name = "Amazon",
                pkg = "com.amazon.mShop.android.shopping",
                desc = "CDN mixto (no separable por DNS). Usar la versión segura con IA y suspender la app nativa.",
                brandColor = Color(0xFF232F3E),
                fallbackIcon = Icons.Filled.ShoppingCart,
                drawableRes = R.drawable.ic_shop_amazon,
                toggles = listOf(
                    AppBlockToggle("safeShoppingAmazon", "App segura con IA (WebView)", policyManager.isSafeShoppingAmazonEnabled(), requiresMaster = true) {
                        policyManager.setSafeShoppingAmazonEnabled(it); refreshKey++
                    }
                ),
                quickSuspend = true
            ),
            AppBlockCardData(
                id = "airbnb",
                name = "Airbnb",
                pkg = "com.airbnb.android",
                desc = "CDN mixto (no separable por DNS). Usar la versión segura con IA (censura personas y deja ambientes).",
                brandColor = Color(0xFFFF385C),
                fallbackIcon = Icons.Filled.Home,
                drawableRes = R.drawable.ic_shop_airbnb,
                toggles = listOf(
                    AppBlockToggle("safeShoppingAirbnb", "App segura con IA (WebView)", policyManager.isSafeShoppingAirbnbEnabled(), requiresMaster = true) {
                        policyManager.setSafeShoppingAirbnbEnabled(it); refreshKey++
                    }
                ),
                quickSuspend = true
            ),
            AppBlockCardData(
                id = "booking",
                name = "Booking",
                pkg = "com.booking",
                desc = "Fotos y JS/CSS comparten cf.bstatic.com. Versión segura con IA en WebView (validar AWS WAF en equipo real).",
                brandColor = Color(0xFF003580),
                fallbackIcon = Icons.Filled.Hotel,
                drawableRes = R.drawable.ic_shop_booking,
                toggles = listOf(
                    AppBlockToggle("safeShoppingBooking", "App segura con IA (WebView)", policyManager.isSafeShoppingBookingEnabled(), requiresMaster = true) {
                        policyManager.setSafeShoppingBookingEnabled(it); refreshKey++
                    }
                ),
                quickSuspend = true
            ),
            AppBlockCardData(
                id = "cookidoo",
                name = "Cookidoo (Thermomix)",
                pkg = "com.vorwerk.cookidoo",
                desc = "100 % separable por DNS: corta fotos y videos de assets.tmecosys.com; deja recetas, ingredientes y pasos intactos.",
                brandColor = Color(0xFF00A651),
                fallbackIcon = Icons.Filled.Restaurant,
                toggles = listOf(
                    AppBlockToggle("cookidooImagesBlocked", "Bloquear fotos y videos (DNS)", policyManager.isCookidooImagesBlocked()) {
                        policyManager.setCookidooImagesBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "zonaprop",
                name = "ZonaProp",
                pkg = "com.zonaprop.android",
                desc = "Corta fotos (imgar.zonapropcdn.com), banners (img10.naventcdn.com) y tours 360° externos.",
                brandColor = Color(0xFFFF5500),
                fallbackIcon = Icons.Filled.Home,
                toggles = listOf(
                    AppBlockToggle("zonapropImagesBlocked", "Bloquear fotos y tours 360° (DNS)", policyManager.isZonapropImagesBlocked()) {
                        policyManager.setZonapropImagesBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "myheritage",
                name = "MyHeritage",
                pkg = "air.com.myheritage.mobile",
                desc = "Corta fotos de árboles, registros y galería LiveMemory. Preserva cf.mhcache.com para no romper JS/CSS web.",
                brandColor = Color(0xFFFF7B00),
                fallbackIcon = Icons.Filled.AccountTree,
                toggles = listOf(
                    AppBlockToggle("myheritageImagesBlocked", "Bloquear fotos y galería IA (DNS)", policyManager.isMyHeritageImagesBlocked()) {
                        policyManager.setMyHeritageImagesBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "inshot",
                name = "InShot",
                pkg = PerAppInternetBlockPolicy.INSHOT,
                desc = "Edita video/foto 100 % offline. Al cortar internet bloquea tienda de stickers, GIFs, IA en la nube y anuncios.",
                brandColor = Color(0xFFE1306C),
                fallbackIcon = Icons.Filled.Movie,
                internetBlock = true
            ),
            AppBlockCardData(
                id = "pulsar",
                name = "Pulsar Music Player",
                pkg = PerAppInternetBlockPolicy.PULSAR_FREE,
                altPkgs = listOf(PerAppInternetBlockPolicy.PULSAR_PRO),
                desc = "Reproductor local sin descarga de carátulas, fotos de artistas ni Last.fm.",
                brandColor = Color(0xFF00ACC1),
                fallbackIcon = Icons.Filled.MusicNote,
                internetBlock = true
            ),
            AppBlockCardData(
                id = "subway",
                name = "Subway Surfers",
                pkg = PerAppInternetBlockPolicy.SUBWAY_SURFERS,
                desc = "Juego offline sin eventos en vivo ni redes de anuncios.",
                brandColor = Color(0xFFF59E0B),
                fallbackIcon = Icons.Filled.SportsEsports,
                internetBlock = true
            ),
            AppBlockCardData(
                id = "themestore",
                name = "Samsung Galaxy Themes",
                pkg = "com.samsung.android.themestore",
                desc = "Tienda online de fondos y temas. Suspendida por defecto en LockSuite (no toca themecenter).",
                brandColor = Color(0xFF7C3AED),
                fallbackIcon = Icons.Filled.Wallpaper,
                isBlockedCategory = true,
                badge = "Bloqueada de fábrica",
                quickSuspend = true,
                quickHide = true
            ),
            AppBlockCardData(
                id = "canva",
                name = "Canva",
                pkg = "com.canva.editor",
                desc = "Incluye generador IA sin filtro y apps de terceros embebidas. Incluida en el catálogo de no kosher.",
                brandColor = Color(0xFF00C4CC),
                fallbackIcon = Icons.Filled.Palette,
                isBlockedCategory = true,
                badge = "No kosher",
                quickSuspend = true,
                quickHide = true
            ),
            AppBlockCardData(
                id = "chrome",
                name = "Google Chrome",
                pkg = "com.android.chrome",
                desc = "Políticas administradas por Device Owner (SafeSearch, sin incógnito, sin DoH) y modo lista blanca.",
                brandColor = Color(0xFF4285F4),
                fallbackIcon = Icons.Filled.Public,
                toggles = listOf(
                    AppBlockToggle("chromePolicyEnabled", "Políticas seguras en Chrome (DO)", policyManager.isChromePolicyEnabled()) {
                        policyManager.setChromePolicyEnabled(it); refreshKey++
                    },
                    AppBlockToggle("chromeWhitelistOnly", "Chrome solo Lista Blanca (URLBlocklist *)", policyManager.isChromeWhitelistOnlyEnabled()) {
                        policyManager.setChromeWhitelistOnlyEnabled(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "messages",
                name = "Google Mensajes",
                pkg = "com.google.android.apps.messaging",
                desc = "Bloquea el bot Gemini dentro de Mensajes conservando SMS/RCS con personas.",
                brandColor = Color(0xFF1A73E8),
                fallbackIcon = Icons.Filled.Message,
                toggles = listOf(
                    AppBlockToggle("geminiMessagesBlocked", "Bloquear Gemini en Mensajes", policyManager.isGeminiMessagesBlocked()) {
                        policyManager.setGeminiMessagesBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "contacts",
                name = "Google Contactos",
                pkg = "com.google.android.contacts",
                desc = "Bloquea el selector de fotos e ilustraciones en contactos.",
                brandColor = Color(0xFF1A73E8),
                fallbackIcon = Icons.Filled.Contacts,
                toggles = listOf(
                    AppBlockToggle("contactPhotoPickerBlocked", "Bloquear selector de fotos/ilustraciones", policyManager.isContactPhotoPickerBlocked()) {
                        policyManager.setContactPhotoPickerBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "playstore",
                name = "Google Play Store",
                pkg = "com.android.vending",
                desc = "Modo confinado sin imágenes, suspensión, bloqueo por Accesibilidad y visibilidad de Tienda clásica.",
                brandColor = Color(0xFF34A853),
                fallbackIcon = Icons.Filled.Storefront,
                drawableRes = R.drawable.ic_play_store_app,
                toggles = listOf(
                    AppBlockToggle("playStoreOpenNoImages", "Play confinada sin imágenes", policyManager.isPlayStoreOpenNoImagesEnabled()) {
                        policyManager.setPlayStoreOpenNoImages(it); refreshKey++
                    },
                    AppBlockToggle("playStoreAppBlocked", "Bloquear app Play Store", policyManager.isPlayStoreAppBlocked()) {
                        policyManager.setPlayStoreAppBlocked(it); refreshKey++
                    },
                    AppBlockToggle("playStoreAccessibilityBlocked", "Bloquear Play Store (Accesibilidad)", policyManager.isPlayStoreAccessibilityBlocked()) {
                        policyManager.setPlayStoreAccessibilityBlocked(it); refreshKey++
                    },
                    AppBlockToggle("classicStoreEnabled", "Mostrar Tienda clásica (APKs directos)", policyManager.isClassicStoreEnabled()) {
                        policyManager.setClassicStoreEnabled(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "gboard",
                name = "Gboard (GIFs / Tenor)",
                pkg = "com.google.android.inputmethod.latin",
                desc = "Corta búsquedas de GIFs y stickers de Tenor/GIPHY en teclados y chats.",
                brandColor = Color(0xFF475569),
                fallbackIcon = Icons.Filled.Keyboard,
                toggles = listOf(
                    AppBlockToggle("gifsBlocked", "Bloquear GIFs y Stickers (Tenor)", policyManager.isGifsBlocked()) {
                        policyManager.setGifsBlocked(it); refreshKey++
                    }
                )
            ),
            AppBlockCardData(
                id = "google",
                name = "Asistente y Cuenta Google",
                pkg = "com.google.android.googlequicksearchbox",
                desc = "Bloquea Asistente, Gemini, Circle to Search y ajustes web de la cuenta Google (historial YouTube).",
                brandColor = Color(0xFF4285F4),
                fallbackIcon = Icons.Filled.Shield,
                toggles = listOf(
                    AppBlockToggle("assistantBlocked", "Bloquear Asistente / Gemini / Circle to Search", policyManager.isAssistantBlocked()) {
                        policyManager.setAssistantBlocked(it); refreshKey++
                    },
                    AppBlockToggle("googleAccountWebBlocked", "Bloquear ajustes web de Cuenta Google", policyManager.isGoogleAccountWebBlocked()) {
                        policyManager.setGoogleAccountWebBlocked(it); refreshKey++
                    },
                    AppBlockToggle("googleAccountBlockStrict", "Modo estricto (ninguna pantalla de Cuenta)", policyManager.isGoogleAccountBlockStrict()) {
                        policyManager.setGoogleAccountBlockStrict(it); refreshKey++
                    }
                )
            )
        )
    }

    var statusById by remember { mutableStateOf<Map<String, InstalledAppStatus>>(emptyMap()) }
    LaunchedEffect(refreshKey) {
        val loaded = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val map = HashMap<String, InstalledAppStatus>(cards.size)
            for (card in cards) {
                val candidates = listOf(card.pkg) + card.altPkgs
                var found: InstalledAppStatus? = null
                for (p in candidates) {
                    val info = try {
                        pm.getApplicationInfo(p, 0)
                    } catch (_: Exception) {
                        null
                    }
                    if (info != null) {
                        val bmp = try {
                            pm.getApplicationIcon(info).toBitmap(96, 96)
                        } catch (_: Throwable) {
                            null
                        }
                        found = InstalledAppStatus(
                            targetPkg = p,
                            icon = bmp,
                            isSuspended = try { appController.isAppSuspended(p) } catch (_: Throwable) { false },
                            isHidden = try { appController.isAppHidden(p) } catch (_: Throwable) { false },
                            isInternetBlocked = policyManager.isPerAppInternetBlocked(p)
                        )
                        break
                    }
                }
                if (found != null) {
                    map[card.id] = found
                }
            }
            map
        }
        statusById = loaded
    }

    val normalizedQ = remember(searchQuery) { normBlockText(searchQuery.trim()) }
    val filteredCards = remember(cards, statusById, filter, normalizedQ) {
        cards.filter { card ->
            val st = statusById[card.id]
            val isActive = card.toggles.any { it.isChecked } ||
                (card.internetBlock && (st?.isInternetBlocked == true || policyManager.isPerAppInternetBlocked(card.pkg))) ||
                (card.isBlockedCategory && (st?.isSuspended == true || st?.isHidden == true))
            val matchFilter = when (filter) {
                AppBlockFilter.ALL -> true
                AppBlockFilter.ACTIVE -> isActive
                AppBlockFilter.INSTALLED -> st != null
            }
            if (!matchFilter) return@filter false
            if (normalizedQ.isEmpty()) return@filter true
            com.ejemplo.locksuite.util.AppSearchMatcher.matches(searchQuery, card.name, card.pkg) ||
                normBlockText(card.name).contains(normalizedQ) ||
                normBlockText(card.pkg).contains(normalizedQ) ||
                normBlockText(card.desc).contains(normalizedQ) ||
                card.altPkgs.any { normBlockText(it).contains(normalizedQ) } ||
                card.toggles.any { normBlockText(it.label).contains(normalizedQ) || normBlockText(it.key).contains(normalizedQ) }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Buscador + chips de filtro
        item(key = "ba_search") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Buscar app, paquete o filtro…", color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().muted) },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = com.ejemplo.locksuite.ui.theme.lockSuiteColors().acc) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = "Limpiar", tint = com.ejemplo.locksuite.ui.theme.lockSuiteColors().muted)
                            }
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().acc,
                        unfocusedBorderColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().line,
                        focusedTextColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink,
                        unfocusedTextColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink
                    )
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AppBlockFilter.entries.forEach { f ->
                        FilterChip(
                            selected = filter == f,
                            onClick = { filter = f },
                            label = { Text(f.label, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().acc,
                                selectedLabelColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().onAcc,
                                containerColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().surface,
                                labelColor = Color.White
                            )
                        )
                    }
                }
            }
        }

        // Tarjeta maestra: Tiendas y Viajes Seguros con IA
        item(key = "ba_master") {
            Card(
                colors = CardDefaults.cardColors(containerColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().surface),
                border = BorderStroke(1.dp, com.ejemplo.locksuite.ui.theme.lockSuiteColors().acc.copy(alpha = if (masterSafeShop) 0.55f else 0.2f)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Shield,
                        contentDescription = null,
                        tint = com.ejemplo.locksuite.ui.theme.lockSuiteColors().acc,
                        modifier = Modifier.size(28.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Tiendas y Viajes Seguros con IA",
                            color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        Text(
                            text = if (modelsReady) {
                                "Maestro para ML, SHEIN, AliExpress, Amazon, Airbnb y Booking. Modelos IA listos."
                            } else {
                                "Maestro para ML, SHEIN, AliExpress, Amazon, Airbnb y Booking (~7 MB bajo demanda)."
                            },
                            color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().muted,
                            fontSize = 11.5.sp
                        )
                    }
                    Switch(
                        checked = masterSafeShop,
                        onCheckedChange = {
                            policyManager.setSafeShoppingEnabled(it)
                            refreshKey++
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink,
                            checkedTrackColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().acc
                        )
                    )
                }
            }
        }

        if (filteredCards.isEmpty()) {
            item(key = "ba_empty") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().surface),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = "Ninguna app coincide con el filtro.",
                        color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().muted,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }

        items(filteredCards, key = { it.id }) { card ->
            val st = statusById[card.id]
            val targetPkg = st?.targetPkg ?: card.pkg
            val isActive = card.toggles.any { it.isChecked } ||
                (card.internetBlock && st?.isInternetBlocked == true)
            val borderColor = when {
                card.isBlockedCategory -> Color(0xFFEF4444).copy(alpha = 0.5f)
                isActive -> com.ejemplo.locksuite.ui.theme.lockSuiteColors().acc.copy(alpha = 0.45f)
                else -> Color.White.copy(alpha = 0.08f)
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().surface),
                border = BorderStroke(1.dp, borderColor),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Ícono de 3 niveles: app instalada -> drawable propio -> badge marca
                        when {
                            st?.icon != null -> {
                                Image(
                                    bitmap = st.icon.asImageBitmap(),
                                    contentDescription = card.name,
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                )
                            }
                            card.drawableRes != null -> {
                                Image(
                                    painter = painterResource(card.drawableRes),
                                    contentDescription = card.name,
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                )
                            }
                            else -> {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(card.brandColor),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = card.fallbackIcon,
                                        contentDescription = card.name,
                                        tint = Color.White,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.width(12.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = card.name,
                                color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = targetPkg,
                                color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().muted.copy(alpha = 0.78f),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (card.badge != null) {
                                    StatusBadge(card.badge, card.badgeColor)
                                }
                                StatusBadge(
                                    if (st != null) "Instalada" else "No instalada",
                                    if (st != null) Color(0xFF10B981) else Color(0xFF64748B)
                                )
                                if (st?.isSuspended == true) StatusBadge("Suspendida", Color(0xFFEF4444))
                                if (st?.isHidden == true) StatusBadge("Oculta", Color(0xFFEF4444))
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = card.desc,
                        color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().muted,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )

                    if (card.toggles.isNotEmpty() || card.internetBlock || ((card.quickSuspend || card.quickHide) && st != null)) {
                        Spacer(modifier = Modifier.height(10.dp))
                        HorizontalDivider(color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().line)
                        Spacer(modifier = Modifier.height(6.dp))
                    }

                    card.toggles.forEach { t ->
                        key(t.key) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(text = t.label, color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink, fontSize = 13.sp)
                                    if (t.requiresMaster && !masterSafeShop) {
                                        Text(
                                            text = "Requiere activar el maestro IA arriba",
                                            color = Color(0xFFFCD34D),
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                                Switch(
                                    checked = t.isChecked,
                                    onCheckedChange = t.onCheckedChange,
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink,
                                        checkedTrackColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().acc
                                    )
                                )
                            }
                        }
                    }

                    if (card.internetBlock) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    text = "Modo offline (dominios + datos móviles)",
                                    color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink,
                                    fontSize = 13.sp
                                )
                                Text(
                                    text = if (st != null) "Corta internet para $targetPkg." else "Se activa al instalar la app.",
                                    color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().muted,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = st?.isInternetBlocked ?: policyManager.isPerAppInternetBlocked(targetPkg),
                                onCheckedChange = { blocked ->
                                    policyManager.setPerAppInternetBlocked(targetPkg, blocked)
                                    refreshKey++
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink,
                                    checkedTrackColor = com.ejemplo.locksuite.ui.theme.lockSuiteColors().acc
                                )
                            )
                        }
                    }

                    if ((card.quickSuspend || card.quickHide) && st != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (card.quickSuspend) {
                                Button(
                                    onClick = {
                                        appController.suspendApp(targetPkg, !st.isSuspended)
                                        refreshKey++
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (st.isSuspended) Color(0xFF10B981) else Color(0xFFEF4444)
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        if (st.isSuspended) "Reactivar nativa" else "Suspender nativa",
                                        color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                            if (card.quickHide) {
                                OutlinedButton(
                                    onClick = {
                                        appController.hideApp(targetPkg, !st.isHidden)
                                        refreshKey++
                                    },
                                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        if (st.isHidden) "Mostrar nativa" else "Ocultar nativa",
                                        color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().ink,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(label: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.2f))
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            color = color.copy(alpha = 1f),
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}
