package com.ejemplo.locksuite.ui.playstore

import com.ejemplo.locksuite.mdm.AppRequestManager
import com.ejemplo.locksuite.mdm.AuroraStoreCatalog
import com.ejemplo.locksuite.mdm.PlayStoreCatalog
import com.ejemplo.locksuite.mdm.UnifiedStoreLogic
import com.ejemplo.locksuite.mdm.UnifiedStoreLogic.RowAction
import java.util.Locale

/**
 * La parte de la pantalla de la Tienda Play que NO es Android (29/10/2026, B.101): qué
 * etiquetas lleva cada fila, qué letra y color tiene el recuadro de una app sin ícono, y
 * cómo se juntan los pedidos que lee la red con los que se mandaron desde esta pantalla.
 *
 * Está separada de [PlayStoreActivity] por la misma razón que `PlayStoreCatalog` está
 * separado de `PlayStoreManager`: ninguna sesión de IA de este proyecto puede compilar con
 * Gradle ni probar en un equipo, y lo único que agarra errores es dejar la decisión en una
 * función pura y correrle aserciones de verdad (ver `PlayStoreUiLogicTest`).
 */
object PlayStoreRows {

    /**
     * Cuánto tiempo se conserva en pantalla un pedido recién mandado aunque la lectura de
     * Firebase todavía no lo traiga. Sin esto, tocar "Pedir" e ir y volver a la pantalla
     * enseguida mostraría "Pedir" de nuevo (la lectura puede ganarle a la escritura).
     */
    const val LOCAL_GRACE_MS = 60_000L

    /** Aclaraciones que se muestran debajo del nombre de una app. */
    enum class Tag { NO_WEB, DOMAINS, ON_REQUEST, PAUSED }

    /**
     * @param access      acceso de la app en el catálogo ([PlayStoreCatalog.ACCESS_FULL] etc.).
     * @param status      estado en el catálogo ([PlayStoreCatalog.STATUS_ENABLED] o `_REQUEST`).
     * @param installed   ¿la app está instalada ahora?
     * @param requestable ¿la fila está en "Pedir" / "Pedida" (no se puede usar todavía)?
     */
    fun tagsFor(access: String, status: String, installed: Boolean, requestable: Boolean): List<Tag> {
        val out = ArrayList<Tag>(2)
        when (access) {
            PlayStoreCatalog.ACCESS_NO_WEB -> out.add(Tag.NO_WEB)
            PlayStoreCatalog.ACCESS_DOMAINS -> out.add(Tag.DOMAINS)
        }
        if (requestable && installed) {
            // Instalada por la tienda y pausada hasta que el administrador la apruebe: es
            // más claro que repetir "A pedido".
            out.add(Tag.PAUSED)
        } else if (status == PlayStoreCatalog.STATUS_REQUEST) {
            out.add(Tag.ON_REQUEST)
        }
        return out
    }

    fun tagText(tag: Tag, lang: String?): String = when (tag) {
        Tag.NO_WEB -> PlayStoreText.t(PlayStoreText.Key.TAG_NO_WEB, lang)
        Tag.DOMAINS -> PlayStoreText.t(PlayStoreText.Key.TAG_DOMAINS, lang)
        Tag.ON_REQUEST -> PlayStoreText.t(PlayStoreText.Key.TAG_ON_REQUEST, lang)
        Tag.PAUSED -> PlayStoreText.t(PlayStoreText.Key.TAG_PAUSED, lang)
    }

    /** "Sin web · A pedido". Vacío si no hay nada que aclarar. */
    fun subtitle(tags: List<Tag>, lang: String?): String =
        tags.joinToString(" · ") { tagText(it, lang) }

    /** Letra del recuadro de una app sin ícono. */
    fun initial(label: String): String {
        val c = label.firstOrNull { it.isLetterOrDigit() } ?: return "•"
        return c.uppercaseChar().toString()
    }

    private val PALETTE = intArrayOf(
        0xFF2563EB.toInt(), // azul
        0xFF7C3AED.toInt(), // violeta
        0xFF0891B2.toInt(), // cian
        0xFFEA580C.toInt(), // naranja
        0xFF16A34A.toInt(), // verde
        0xFFDB2777.toInt(), // rosa
        0xFF4F46E5.toInt(), // índigo
        0xFF0D9488.toInt()  // verde azulado
    )

    /** Color del recuadro de una app sin ícono. El mismo paquete siempre da el mismo color. */
    fun tileColor(packageName: String): Int {
        val h = packageName.hashCode()
        val idx = ((h % PALETTE.size) + PALETTE.size) % PALETTE.size
        return PALETTE[idx]
    }

    /**
     * Junta los pedidos que trajo la lectura de Firebase con los que se mandaron desde esta
     * pantalla hace poco y la lectura todavía no trae (ver [LOCAL_GRACE_MS]). Lo que trae
     * Firebase manda siempre que el paquete esté: un pedido que el administrador ya
     * contestó no se pisa con la copia local.
     */
    fun mergeRequests(
        fetched: List<AppRequestManager.Solicitud>,
        sentHere: List<AppRequestManager.Solicitud>,
        ahoraMs: Long
    ): List<AppRequestManager.Solicitud> {
        val keep = sentHere.filter { local ->
            ahoraMs - local.pedidaEnMs in 0..LOCAL_GRACE_MS &&
                fetched.none { it.packageName == local.packageName }
        }
        return fetched + keep
    }

    /**
     * ¿Hay un pedido vivo de este paquete? (pendiente, o aprobado y todavía sin catálogo).
     * Se le pasan los pedidos ya filtrados con
     * [AppRequestManager.sinAprobacionesViejasDePlay].
     */
    fun isRequested(requests: Collection<AppRequestManager.Solicitud>, packageName: String): Boolean =
        requests.any {
            it.packageName == packageName &&
                (it.estado == AppRequestManager.PENDIENTE || it.estado == AppRequestManager.APROBADA)
        }

    fun formatVersionTransition(
        installedVn: String,
        installedVc: Long,
        availableVn: String,
        availableVc: Long
    ): String {
        val oldVn = installedVn.trim()
        val newVn = availableVn.trim()
        if (installedVc > 0L && availableVc > 0L) {
            return when {
                oldVn.isNotEmpty() && newVn.isNotEmpty() && oldVn == newVn && availableVc != installedVc ->
                    "v$oldVn (#$installedVc → #$availableVc)"
                oldVn.isNotEmpty() && newVn.isNotEmpty() && oldVn != newVn ->
                    "v$oldVn → v$newVn"
                newVn.isNotEmpty() -> "v$newVn"
                else -> "#$installedVc → #$availableVc"
            }
        }
        return if (newVn.isNotEmpty()) "v$newVn" else ""
    }

    fun formatDownloadProgressBytes(sizeBytes: Long, pct: Int?): String {
        if (sizeBytes <= 0L) return ""
        if (pct == null || pct !in 0..100) return AuroraStoreCatalog.formatSizeMb(sizeBytes)
        val downloaded = (sizeBytes * pct.toLong()) / 100L
        return if (sizeBytes < 1024L * 1024L) {
            val dlKb = (downloaded / 1024L).coerceAtLeast(0L)
            val totKb = (sizeBytes / 1024L).coerceAtLeast(1L)
            "$dlKb / $totKb KB"
        } else {
            String.format(
                Locale.US,
                "%.1f / %.1f MB",
                downloaded / (1024.0 * 1024.0),
                sizeBytes / (1024.0 * 1024.0)
            )
        }
    }

    fun formatRowSubtitle(
        row: UnifiedStoreLogic.StoreRowModel,
        lang: String?,
        livePct: Int? = row.progressPct,
        installingPhase: Boolean = row.installingPhase
    ): String {
        val parts = ArrayList<String>(4)
        when (row.action) {
            RowAction.UPDATE_SILENT, RowAction.UPDATE_PLAY -> {
                val ver = formatVersionTransition(
                    row.installedVersionName,
                    row.installedVersionCode,
                    row.availableVersionName,
                    row.availableVersionCode
                )
                if (ver.isNotEmpty()) parts.add(ver)
                val sizeTxt = AuroraStoreCatalog.formatSizeMb(row.sizeBytes)
                if (sizeTxt.isNotEmpty()) parts.add(sizeTxt)
                if (row.action == RowAction.UPDATE_PLAY) {
                    parts.add(PlayStoreText.t(PlayStoreText.Key.VIA_GOOGLE_PLAY, lang))
                } else {
                    val src = if (row.source == "play_direct") {
                        PlayStoreText.t(PlayStoreText.Key.TAG_PLAY_DIRECT, lang)
                    } else {
                        UnifiedStoreLogic.sourceDisplayName(row.source)
                    }
                    if (src.isNotEmpty()) parts.add(src)
                }
            }
            RowAction.OPEN_UP_TO_DATE -> {
                if (row.installedVersionName.isNotBlank()) {
                    parts.add("v${row.installedVersionName.trim()}")
                }
                parts.add(PlayStoreText.t(PlayStoreText.Key.UP_TO_DATE, lang))
                if (row.userForcedPlay) {
                    parts.add(PlayStoreText.t(PlayStoreText.Key.TAG_SOURCE_PLAY, lang))
                } else if (row.userForcedServers) {
                    parts.add(PlayStoreText.t(PlayStoreText.Key.TAG_SOURCE_SERVERS, lang))
                }
            }
            RowAction.INSTALL_SILENT, RowAction.INSTALL_PLAY -> {
                if (row.availableVersionName.isNotBlank()) {
                    parts.add("v${row.availableVersionName.trim()}")
                }
                val sizeTxt = AuroraStoreCatalog.formatSizeMb(row.sizeBytes)
                if (sizeTxt.isNotEmpty()) parts.add(sizeTxt)
                if (row.action == RowAction.INSTALL_PLAY) {
                    parts.add(
                        if (row.requiresPlayLicense) PlayStoreText.t(PlayStoreText.Key.TAG_REQUIRES_PLAY, lang)
                        else PlayStoreText.t(PlayStoreText.Key.VIA_GOOGLE_PLAY, lang)
                    )
                } else {
                    val src = if (row.source == "play_direct") {
                        PlayStoreText.t(PlayStoreText.Key.TAG_PLAY_DIRECT, lang)
                    } else {
                        UnifiedStoreLogic.sourceDisplayName(row.source)
                    }
                    if (src.isNotEmpty()) parts.add(src)
                }
            }
            RowAction.INSTALLING -> {
                val ver = if (row.installed) {
                    formatVersionTransition(
                        row.installedVersionName,
                        row.installedVersionCode,
                        row.availableVersionName,
                        row.availableVersionCode
                    )
                } else if (row.availableVersionName.isNotBlank()) {
                    "v${row.availableVersionName.trim()}"
                } else {
                    ""
                }
                if (ver.isNotEmpty()) parts.add(ver)
                if (row.delivery == UnifiedStoreLogic.Delivery.GOOGLE_PLAY) {
                    parts.add(PlayStoreText.t(PlayStoreText.Key.VIA_GOOGLE_PLAY, lang))
                    if (livePct != null && livePct in 0..100) {
                        parts.add(String.format(Locale.US, PlayStoreText.t(PlayStoreText.Key.DOWNLOADING_FMT, lang), livePct))
                    }
                } else if (installingPhase) {
                    val sizeTxt = AuroraStoreCatalog.formatSizeMb(row.sizeBytes)
                    if (sizeTxt.isNotEmpty()) parts.add(sizeTxt)
                    parts.add(PlayStoreText.t(PlayStoreText.Key.INSTALLING_SYSTEM, lang))
                } else {
                    val sizeProg = formatDownloadProgressBytes(row.sizeBytes, livePct)
                    if (sizeProg.isNotEmpty()) parts.add(sizeProg)
                    val pct = (livePct ?: 0).coerceIn(0, 100)
                    parts.add(String.format(Locale.US, PlayStoreText.t(PlayStoreText.Key.DOWNLOADING_FMT, lang), pct))
                }
            }
            RowAction.QUEUED -> {
                val ver = if (row.installed) {
                    formatVersionTransition(
                        row.installedVersionName,
                        row.installedVersionCode,
                        row.availableVersionName,
                        row.availableVersionCode
                    )
                } else if (row.availableVersionName.isNotBlank()) {
                    "v${row.availableVersionName.trim()}"
                } else {
                    ""
                }
                if (ver.isNotEmpty()) parts.add(ver)
                val sizeTxt = AuroraStoreCatalog.formatSizeMb(row.sizeBytes)
                if (sizeTxt.isNotEmpty()) parts.add(sizeTxt)
                val pos = (row.queuePosition ?: 1).coerceAtLeast(1)
                parts.add(String.format(Locale.US, PlayStoreText.t(PlayStoreText.Key.QUEUED_FMT, lang), pos))
            }
            RowAction.REQUEST, RowAction.REQUESTED -> Unit
        }

        val accessTags = tagsFor(
            row.access,
            row.catalogStatus,
            row.installed,
            row.action == RowAction.REQUEST || row.action == RowAction.REQUESTED
        )
        val tagSub = subtitle(accessTags, lang)
        if (tagSub.isNotEmpty()) parts.add(tagSub)

        return parts.joinToString(" · ")
    }
}
