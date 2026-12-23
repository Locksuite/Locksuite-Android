package com.ejemplo.locksuite.store.fdfe

import android.content.Context
import android.os.Build
import android.util.Log
import com.ejemplo.locksuite.util.FirebaseDeviceSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * Cliente Android directo hacia los endpoints FDFE de `android.clients.google.com` (Camino A).
 *
 * Obtiene sesiones temporales desde el Dispenser del servidor (`FirebaseDeviceSync.dispenseFdfeToken`),
 * nunca almacena credenciales permanentes (`aasToken`) en el teléfono, y rota automáticamente
 * de cuenta en el pool ante errores 401/403/429.
 */
object FdfeClient {

    private const val TAG = "FdfeClient"
    private const val BASE_FDFE_URL = "https://android.clients.google.com/fdfe"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val BULK_BATCH_SIZE = 50

    sealed class Outcome<out T> {
        data class Ok<T>(val value: T, val session: FdfeSession) : Outcome<T>()
        data class Err(val error: FdfeError) : Outcome<Nothing>()
    }

    fun deviceProfile(context: Context): FdfeDeviceProfile {
        val dm = try {
            context.resources.displayMetrics
        } catch (_: Exception) {
            null
        }
        val localeTag = try {
            val l = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                context.resources.configuration.locales[0]
            } else {
                @Suppress("DEPRECATION")
                context.resources.configuration.locale
            }
            (l ?: Locale.getDefault()).toLanguageTag()
        } catch (_: Exception) {
            "es-AR"
        }
        return FdfeDeviceProfile(
            sdkInt = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS?.toList().orEmpty().ifEmpty { listOf("arm64-v8a", "armeabi-v7a") },
            densityDpi = dm?.densityDpi ?: 420,
            screenWidth = dm?.widthPixels ?: 1080,
            screenHeight = dm?.heightPixels ?: 2220,
            locale = localeTag
        )
    }

    private fun obtainSession(
        context: Context,
        profile: FdfeDeviceProfile,
        forceRefresh: Boolean = false,
        excludeSlot: String? = null
    ): Outcome<FdfeSession> {
        if (!forceRefresh && excludeSlot.isNullOrBlank()) {
            FdfeSessionCache.loadSession(context, profile)?.let {
                return Outcome.Ok(it, it)
            }
        }
        val resp = FirebaseDeviceSync.dispenseFdfeToken(context, profile, excludeSlot, forceRefresh)
        val s = resp.session
        if (s != null) {
            FdfeSessionCache.saveSession(context, profile, s)
            return Outcome.Ok(s, s)
        }
        return when (resp.httpStatus) {
            429 -> Outcome.Err(FdfeError.RateLimited(resp.retryAfterSec, resp.errorMessage ?: "Límite horario alcanzado."))
            503 -> Outcome.Err(FdfeError.PoolUnavailable(resp.errorMessage ?: "Cuentas Google Play no disponibles."))
            else -> Outcome.Err(FdfeError.Network(resp.errorMessage ?: "No se pudo obtener sesión Google Play."))
        }
    }

    private data class HttpReply(val code: Int, val bytes: ByteArray)

    private fun executeHttp(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: ByteArray? = null
    ): HttpReply {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val rawStream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = if (rawStream != null) {
                val enc = conn.getHeaderField("Content-Encoding")?.lowercase(Locale.ROOT).orEmpty()
                val stream = if (enc.contains("gzip")) GZIPInputStream(rawStream) else rawStream
                stream.use { readBounded(it, ProtoWire.MAX_RESPONSE_BYTES) }
            } else {
                ByteArray(0)
            }
            return HttpReply(code, bytes)
        } finally {
            conn.disconnect()
        }
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("Respuesta FDFE supera el límite permitido ($maxBytes bytes).")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun executeFdfeWithRetry(
        context: Context,
        profile: FdfeDeviceProfile,
        endpoint: String,
        method: String = "GET",
        query: String = "",
        body: ByteArray? = null,
        contentType: String? = null
    ): Outcome<ByteArray> {
        val fullUrl = if (query.isBlank()) "$BASE_FDFE_URL/$endpoint" else "$BASE_FDFE_URL/$endpoint?$query"
        var forceRefresh = false
        var excludeSlot: String? = null
        var authRetried = false
        var rotatedOnce = false

        while (true) {
            val sessionOut = obtainSession(context, profile, forceRefresh, excludeSlot)
            val session = when (sessionOut) {
                is Outcome.Ok -> sessionOut.value
                is Outcome.Err -> return sessionOut
            }
            val headers = FdfeHeaders.buildFdfeHeaders(session, contentType)
            val reply = try {
                executeHttp(fullUrl, method, headers, body)
            } catch (e: Exception) {
                return Outcome.Err(FdfeError.Network(e.message ?: "Error de red con Google Play."))
            }

            when (reply.code) {
                in 200..299 -> return Outcome.Ok(reply.bytes, session)
                401 -> {
                    FdfeSessionCache.clearSession(context)
                    if (!authRetried) {
                        authRetried = true
                        forceRefresh = true
                        continue
                    }
                    FirebaseDeviceSync.reportDispenserFailure(context, session.accountSlot, 401, "FDFE 401 en $endpoint")
                    return Outcome.Err(FdfeError.AuthExpired())
                }
                403, 429 -> {
                    FirebaseDeviceSync.reportDispenserFailure(context, session.accountSlot, reply.code, "FDFE ${reply.code} en $endpoint")
                    FdfeSessionCache.clearSession(context)
                    if (!rotatedOnce) {
                        rotatedOnce = true
                        excludeSlot = session.accountSlot
                        forceRefresh = true
                        continue
                    }
                    return if (reply.code == 429) {
                        Outcome.Err(FdfeError.RateLimited(60))
                    } else {
                        Outcome.Err(FdfeError.Forbidden("Google Play rechazó la solicitud (HTTP 403)."))
                    }
                }
                404 -> return Outcome.Err(FdfeError.NotFound(endpoint))
                else -> return Outcome.Err(FdfeError.Protocol("Google Play /$endpoint respondió HTTP ${reply.code}."))
            }
        }
    }

    suspend fun getDetails(context: Context, packageName: String): Outcome<FdfeAppDetails> = withContext(Dispatchers.IO) {
        val profile = deviceProfile(context)
        val q = "doc=${URLEncoder.encode(packageName, "UTF-8")}"
        when (val res = executeFdfeWithRetry(context, profile, "details", method = "GET", query = q)) {
            is Outcome.Err -> res
            is Outcome.Ok -> {
                val (det, srvErr) = try {
                    FdfeDeliveryParser.parseDetailsResponse(res.value)
                } catch (e: Exception) {
                    return@withContext Outcome.Err(FdfeError.Protocol("Error parseando details: ${e.message}"))
                }
                if (!srvErr.isNullOrBlank()) {
                    return@withContext Outcome.Err(FdfeError.Protocol(srvErr))
                }
                if (det == null || det.versionCode <= 0L) {
                    return@withContext Outcome.Err(FdfeError.NotFound(packageName))
                }
                Outcome.Ok(det, res.session)
            }
        }
    }

    suspend fun getBulkDetails(
        context: Context,
        packages: List<String>,
        forceRefresh: Boolean = false
    ): Outcome<Map<String, FdfeAppDetails>> = withContext(Dispatchers.IO) {
        val clean = packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) {
            return@withContext Outcome.Err(FdfeError.Protocol("Sin paquetes para consultar."))
        }
        if (!forceRefresh && FdfeSessionCache.bulkCacheFresh(context)) {
            val cached = FdfeSessionCache.loadBulkDetails(context)
            if (cached.isNotEmpty()) {
                val profile = deviceProfile(context)
                val sess = FdfeSessionCache.loadSession(context, profile)
                if (sess != null) return@withContext Outcome.Ok(cached, sess)
            }
        }

        val profile = deviceProfile(context)
        val merged = LinkedHashMap<String, FdfeAppDetails>()
        var lastSession: FdfeSession? = null
        var lastErr: FdfeError? = null

        for (chunk in clean.chunked(BULK_BATCH_SIZE)) {
            val body = ProtoWire.encodeBulkDetailsRequest(chunk)
            val res = executeFdfeWithRetry(
                context = context,
                profile = profile,
                endpoint = "bulkDetails",
                method = "POST",
                body = body,
                contentType = "application/x-protobuf"
            )
            when (res) {
                is Outcome.Err -> {
                    lastErr = res.error
                    Log.w(TAG, "bulkDetails fallo lote (${chunk.size}): ${res.error.message}")
                    if (res.error is FdfeError.PoolUnavailable || res.error is FdfeError.RateLimited) break
                }
                is Outcome.Ok -> {
                    lastSession = res.session
                    try {
                        val (parsed, srvErr) = FdfeDeliveryParser.parseBulkDetailsResponse(res.value)
                        if (!srvErr.isNullOrBlank()) {
                            lastErr = FdfeError.Protocol(srvErr)
                        } else {
                            merged.putAll(parsed)
                        }
                    } catch (e: Exception) {
                        lastErr = FdfeError.Protocol("Error parseando bulkDetails: ${e.message}")
                    }
                }
            }
        }

        if (merged.isNotEmpty()) {
            FdfeSessionCache.saveBulkDetails(context, merged)
            val sess = lastSession ?: FdfeSessionCache.loadSession(context, profile)
            if (sess != null) return@withContext Outcome.Ok(merged, sess)
        }
        Outcome.Err(lastErr ?: FdfeError.Network("No se obtuvieron detalles desde Google Play."))
    }

    /**
     * Flujo probado idéntico a `aurora_gplay.js`:
     *   1. `POST /fdfe/purchase?ot=<ot>&doc=<pkg>&vc=<vc>`
     *   2. Si `buyResponse` ya trae `appDeliveryData` -> retornar directo.
     *   3. Si no, `GET /fdfe/delivery?ot=<ot>&doc=<pkg>&vc=<vc>[&dtok=<token>]`.
     */
    suspend fun getDelivery(
        context: Context,
        packageName: String,
        versionCode: Long,
        offerType: Int = 1
    ): Outcome<FdfeDeliveryResult> = withContext(Dispatchers.IO) {
        val profile = deviceProfile(context)
        val encPkg = URLEncoder.encode(packageName, "UTF-8")
        val baseQuery = "ot=$offerType&doc=$encPkg&vc=$versionCode"

        var deliveryToken = ""
        var activeSession: FdfeSession? = null

        val buyRes = executeFdfeWithRetry(
            context = context,
            profile = profile,
            endpoint = "purchase",
            method = "POST",
            query = baseQuery,
            body = ByteArray(0),
            contentType = "application/x-www-form-urlencoded"
        )
        if (buyRes is Outcome.Ok) {
            activeSession = buyRes.session
            val buy = try {
                FdfeDeliveryParser.parseBuyResponse(buyRes.value)
            } catch (e: Exception) {
                Log.w(TAG, "parseBuyResponse($packageName): ${e.message}")
                FdfeBuyResult()
            }
            if (!buy.serverError.isNullOrBlank()) {
                return@withContext Outcome.Err(FdfeError.Protocol(buy.serverError))
            }
            val inline = buy.inlineDelivery
            if (inline?.basePart != null && inline.basePart.effectiveUrl().isNotBlank()) {
                return@withContext Outcome.Ok(inline, buyRes.session)
            }
            deliveryToken = buy.encodedDeliveryToken
        } else if (buyRes is Outcome.Err && buyRes.error !is FdfeError.Protocol) {
            return@withContext buyRes
        }

        val delQuery = if (deliveryToken.isNotBlank()) {
            "$baseQuery&dtok=${URLEncoder.encode(deliveryToken, "UTF-8")}"
        } else {
            baseQuery
        }
        when (val delRes = executeFdfeWithRetry(context, profile, "delivery", method = "GET", query = delQuery)) {
            is Outcome.Err -> delRes
            is Outcome.Ok -> {
                val parsed = try {
                    FdfeDeliveryParser.parseDeliveryResponse(delRes.value)
                } catch (e: Exception) {
                    return@withContext Outcome.Err(FdfeError.Protocol("Error parseando delivery: ${e.message}"))
                }
                if (!parsed.serverError.isNullOrBlank()) {
                    return@withContext Outcome.Err(FdfeError.Protocol(parsed.serverError))
                }
                if (parsed.basePart == null || parsed.basePart.effectiveUrl().isBlank()) {
                    return@withContext Outcome.Err(
                        FdfeError.DeviceIncompatible("Google Play no entregó descarga para este equipo ($packageName).")
                    )
                }
                Outcome.Ok(parsed, activeSession ?: delRes.session)
            }
        }
    }
}
