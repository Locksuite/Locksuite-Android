package com.ejemplo.locksuite.store.fdfe

import java.util.Locale

/**
 * Parser puro de respuestas Protobuf de Google Play FDFE (`details`, `bulkDetails`,
 * `purchase` y `delivery`). Sin `android.*` ni `java.util.Base64` (compatible desde API 24).
 */
object FdfeDeliveryParser {

    private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val B64_DECODE = IntArray(128) { -1 }.apply {
        for (i in B64_ALPHABET.indices) {
            this[B64_ALPHABET[i].code] = i
        }
        this['-'.code] = 62
        this['_'.code] = 63
    }

    /** Decodifica Base64 estándar o Base64URL (con o sin padding `=`). */
    fun decodeBase64Any(input: String): ByteArray? {
        val clean = input.trim().replace("=", "")
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArray((clean.length * 3) / 4 + 2)
        var outPos = 0
        var buffer = 0
        var bitsLeft = 0
        for (c in clean) {
            val code = c.code
            if (code >= 128) return null
            val v = B64_DECODE[code]
            if (v < 0) return null
            buffer = (buffer shl 6) or v
            bitsLeft += 6
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out[outPos++] = ((buffer shr bitsLeft) and 0xFF).toByte()
            }
        }
        return out.copyOf(outPos)
    }

    fun decodeHashToHex(raw: String?, expectedHexLen: Int): String {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return ""
        if (s.length == expectedHexLen && s.all { (it in '0'..'9') || (it in 'a'..'f') || (it in 'A'..'F') }) {
            return s.lowercase(Locale.ROOT)
        }
        val bytes = decodeBase64Any(s) ?: return ""
        if (bytes.size * 2 != expectedHexLen) return ""
        val sb = StringBuilder(expectedHexLen)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    private fun parseServerCommandsError(bytes: ByteArray): String? {
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            if (fn == 2 && wt == ProtoWire.WIRE_LENGTH_DELIMITED) {
                return r.readString().takeIf { it.isNotBlank() }
            } else {
                r.skip(wt)
            }
        }
        return null
    }

    private data class ParsedOffer(
        val micros: Long = 0L,
        val checkoutFlowRequired: Boolean = false,
        val offerType: Int = 1
    )

    private fun parseOffer(bytes: ByteArray): ParsedOffer {
        var micros = 0L
        var checkoutRequired = false
        var offerType = 1
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 1 && wt == ProtoWire.WIRE_VARINT -> micros = r.readInt64()
                fn == 5 && wt == ProtoWire.WIRE_VARINT -> checkoutRequired = r.readBool()
                fn == 8 && wt == ProtoWire.WIRE_VARINT -> offerType = r.readInt32()
                else -> r.skip(wt)
            }
        }
        return ParsedOffer(micros, checkoutRequired, offerType)
    }

    private fun parseAppDetails(bytes: ByteArray): FdfeAppDetails {
        var pkg = ""
        var title = ""
        var vc = 0L
        var vn = ""
        var size = 0L
        var updatedOn = ""
        val certs = ArrayList<String>()

        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 3 && wt == ProtoWire.WIRE_VARINT -> vc = r.readInt64()
                fn == 4 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> vn = r.readString()
                fn == 5 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> title = r.readString()
                fn == 9 && wt == ProtoWire.WIRE_VARINT -> size = r.readInt64()
                fn == 14 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> pkg = r.readString()
                fn == 16 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> updatedOn = r.readString()
                fn == 19 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> certs.add(r.readString())
                else -> r.skip(wt)
            }
        }
        return FdfeAppDetails(
            packageName = pkg,
            title = title,
            versionCode = vc,
            versionName = vn,
            downloadSizeBytes = size.coerceAtLeast(0L),
            certificateHashes = certs,
            updatedOn = updatedOn
        )
    }

    private fun parseDocumentDetails(bytes: ByteArray): FdfeAppDetails? {
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            if (fn == 1 && wt == ProtoWire.WIRE_LENGTH_DELIMITED) {
                return parseAppDetails(r.readBytes())
            } else {
                r.skip(wt)
            }
        }
        return null
    }

    private fun parseItem(bytes: ByteArray): FdfeAppDetails? {
        var id = ""
        var title = ""
        var appDetails: FdfeAppDetails? = null
        val offers = ArrayList<ParsedOffer>()

        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 1 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> id = r.readString()
                fn == 5 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> title = r.readString()
                fn == 8 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> offers.add(parseOffer(r.readBytes()))
                fn == 13 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> appDetails = parseDocumentDetails(r.readBytes())
                else -> r.skip(wt)
            }
        }
        val base = appDetails ?: return null
        val resolvedPkg = base.packageName.ifBlank { id }
        if (resolvedPkg.isBlank()) return null

        val isFree: Boolean
        val chosenOfferType: Int
        if (offers.isEmpty()) {
            isFree = true
            chosenOfferType = 1
        } else {
            val freeOffer = offers.firstOrNull { it.micros == 0L && !it.checkoutFlowRequired }
            if (freeOffer != null) {
                isFree = true
                chosenOfferType = freeOffer.offerType
            } else {
                val zeroMicros = offers.firstOrNull { it.micros == 0L }
                if (zeroMicros != null) {
                    isFree = true
                    chosenOfferType = zeroMicros.offerType
                } else {
                    isFree = false
                    chosenOfferType = offers.first().offerType
                }
            }
        }

        return base.copy(
            packageName = resolvedPkg,
            title = title.ifBlank { base.title }.ifBlank { resolvedPkg },
            isFree = isFree,
            offerType = chosenOfferType
        )
    }

    private fun parseDetailsResponseMessage(bytes: ByteArray): FdfeAppDetails? {
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            if (fn == 4 && wt == ProtoWire.WIRE_LENGTH_DELIMITED) {
                return parseItem(r.readBytes())
            } else {
                r.skip(wt)
            }
        }
        return null
    }

    private fun parseBulkDetailsEntry(bytes: ByteArray): FdfeAppDetails? {
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            if (fn == 1 && wt == ProtoWire.WIRE_LENGTH_DELIMITED) {
                return parseItem(r.readBytes())
            } else {
                r.skip(wt)
            }
        }
        return null
    }

    private fun parseBulkDetailsResponseMessage(bytes: ByteArray): Map<String, FdfeAppDetails> {
        val out = LinkedHashMap<String, FdfeAppDetails>()
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            if (fn == 1 && wt == ProtoWire.WIRE_LENGTH_DELIMITED) {
                val item = parseBulkDetailsEntry(r.readBytes())
                if (item != null && item.packageName.isNotBlank()) {
                    out[item.packageName] = item
                }
            } else {
                r.skip(wt)
            }
        }
        return out
    }

    private fun parseHttpCookie(bytes: ByteArray): FdfeCookie? {
        var name = ""
        var value = ""
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 1 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> name = r.readString()
                fn == 2 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> value = r.readString()
                else -> r.skip(wt)
            }
        }
        return if (name.isNotBlank()) FdfeCookie(name, value) else null
    }

    private fun parseSplitDeliveryData(bytes: ByteArray): FdfeApkPart? {
        var name = ""
        var dlSize = 0L
        var compSize = 0L
        var sha1Raw = ""
        var sha256Raw = ""
        var dlUrl = ""
        var compUrl = ""

        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 1 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> name = r.readString()
                fn == 2 && wt == ProtoWire.WIRE_VARINT -> dlSize = r.readInt64()
                fn == 3 && wt == ProtoWire.WIRE_VARINT -> compSize = r.readInt64()
                fn == 4 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> sha1Raw = r.readString()
                fn == 5 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> dlUrl = r.readString()
                fn == 6 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> compUrl = r.readString()
                fn == 9 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> sha256Raw = r.readString()
                else -> r.skip(wt)
            }
        }
        if (dlUrl.isBlank() && compUrl.isBlank()) return null
        val safeName = name.ifBlank { "split" }.let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
        return FdfeApkPart(
            name = safeName,
            downloadUrl = dlUrl,
            compressedDownloadUrl = compUrl,
            sizeBytes = dlSize.coerceAtLeast(0L),
            compressedSizeBytes = compSize.coerceAtLeast(0L),
            sha256Hex = decodeHashToHex(sha256Raw, 64),
            sha1Hex = decodeHashToHex(sha1Raw, 40)
        )
    }

    private fun parseAppDeliveryData(bytes: ByteArray): FdfeDeliveryResult {
        var dlSize = 0L
        var compSize = 0L
        var sha1Raw = ""
        var sha256Raw = ""
        var dlUrl = ""
        var compUrl = ""
        var hasObb = false
        val cookies = ArrayList<FdfeCookie>()
        val splits = ArrayList<FdfeApkPart>()

        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 1 && wt == ProtoWire.WIRE_VARINT -> dlSize = r.readInt64()
                fn == 2 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> sha1Raw = r.readString()
                fn == 3 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> dlUrl = r.readString()
                fn == 4 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> {
                    hasObb = true
                    r.skip(wt)
                }
                fn == 5 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> parseHttpCookie(r.readBytes())?.let(cookies::add)
                fn == 13 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> compUrl = r.readString()
                fn == 14 && wt == ProtoWire.WIRE_VARINT -> compSize = r.readInt64()
                fn == 15 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> parseSplitDeliveryData(r.readBytes())?.let(splits::add)
                fn == 19 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> sha256Raw = r.readString()
                else -> r.skip(wt)
            }
        }
        val base = if (dlUrl.isNotBlank() || compUrl.isNotBlank()) {
            FdfeApkPart(
                name = "base.apk",
                downloadUrl = dlUrl,
                compressedDownloadUrl = compUrl,
                sizeBytes = dlSize.coerceAtLeast(0L),
                compressedSizeBytes = compSize.coerceAtLeast(0L),
                sha256Hex = decodeHashToHex(sha256Raw, 64),
                sha1Hex = decodeHashToHex(sha1Raw, 40)
            )
        } else {
            null
        }
        return FdfeDeliveryResult(
            status = 1,
            basePart = base,
            splits = splits,
            cookies = cookies,
            hasObb = hasObb
        )
    }

    private fun parsePurchaseStatusResponse(bytes: ByteArray): Pair<Int, FdfeDeliveryResult?> {
        var status = 0
        var delivery: FdfeDeliveryResult? = null
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 1 && wt == ProtoWire.WIRE_VARINT -> status = r.readInt32()
                fn == 8 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> delivery = parseAppDeliveryData(r.readBytes()).copy(status = status)
                else -> r.skip(wt)
            }
        }
        return status to delivery
    }

    private fun parseBuyResponseMessage(bytes: ByteArray): FdfeBuyResult {
        var status = 0
        var inline: FdfeDeliveryResult? = null
        var encodedDeliveryToken = ""
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 39 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> {
                    val ps = parsePurchaseStatusResponse(r.readBytes())
                    status = ps.first
                    inline = ps.second
                }
                fn == 55 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> encodedDeliveryToken = r.readString()
                else -> r.skip(wt)
            }
        }
        return FdfeBuyResult(
            encodedDeliveryToken = encodedDeliveryToken,
            inlineDelivery = inline,
            status = status
        )
    }

    private fun parseDeliveryResponseMessage(bytes: ByteArray): FdfeDeliveryResult {
        var status = 0
        var data: FdfeDeliveryResult? = null
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 1 && wt == ProtoWire.WIRE_VARINT -> status = r.readInt32()
                fn == 2 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> data = parseAppDeliveryData(r.readBytes())
                else -> r.skip(wt)
            }
        }
        return (data ?: FdfeDeliveryResult(status = status, basePart = null)).copy(status = status)
    }

    private data class UnwrappedPayload(
        val payloadBytes: ByteArray?,
        val serverError: String?
    )

    private fun unwrapResponseWrapper(bytes: ByteArray): UnwrappedPayload {
        var payload: ByteArray? = null
        var serverError: String? = null
        val r = ProtoWire.Reader(bytes)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 1 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> payload = r.readBytes()
                fn == 2 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> serverError = parseServerCommandsError(r.readBytes())
                else -> r.skip(wt)
            }
        }
        return UnwrappedPayload(payload, serverError)
    }

    fun parseDetailsResponse(bytes: ByteArray): Pair<FdfeAppDetails?, String?> {
        val unwrapped = unwrapResponseWrapper(bytes)
        if (!unwrapped.serverError.isNullOrBlank()) return null to unwrapped.serverError
        val payload = unwrapped.payloadBytes ?: return null to null
        val r = ProtoWire.Reader(payload)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            if (fn == 2 && wt == ProtoWire.WIRE_LENGTH_DELIMITED) {
                return parseDetailsResponseMessage(r.readBytes()) to null
            } else {
                r.skip(wt)
            }
        }
        return null to null
    }

    fun parseBulkDetailsResponse(bytes: ByteArray): Pair<Map<String, FdfeAppDetails>, String?> {
        val unwrapped = unwrapResponseWrapper(bytes)
        if (!unwrapped.serverError.isNullOrBlank()) return emptyMap<String, FdfeAppDetails>() to unwrapped.serverError
        val payload = unwrapped.payloadBytes ?: return emptyMap<String, FdfeAppDetails>() to null
        val r = ProtoWire.Reader(payload)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            if (fn == 19 && wt == ProtoWire.WIRE_LENGTH_DELIMITED) {
                return parseBulkDetailsResponseMessage(r.readBytes()) to null
            } else {
                r.skip(wt)
            }
        }
        return emptyMap<String, FdfeAppDetails>() to null
    }

    fun parseBuyResponse(bytes: ByteArray): FdfeBuyResult {
        val unwrapped = unwrapResponseWrapper(bytes)
        if (!unwrapped.serverError.isNullOrBlank()) return FdfeBuyResult(serverError = unwrapped.serverError)
        val payload = unwrapped.payloadBytes ?: return FdfeBuyResult()
        val r = ProtoWire.Reader(payload)
        var fallbackInline: FdfeDeliveryResult? = null
        var fallbackStatus = 0
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            when {
                fn == 4 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> return parseBuyResponseMessage(r.readBytes())
                fn == 8 && wt == ProtoWire.WIRE_LENGTH_DELIMITED -> {
                    val ps = parsePurchaseStatusResponse(r.readBytes())
                    fallbackStatus = ps.first
                    fallbackInline = ps.second
                }
                else -> r.skip(wt)
            }
        }
        return FdfeBuyResult(inlineDelivery = fallbackInline, status = fallbackStatus)
    }

    fun parseDeliveryResponse(bytes: ByteArray): FdfeDeliveryResult {
        val unwrapped = unwrapResponseWrapper(bytes)
        if (!unwrapped.serverError.isNullOrBlank()) {
            return FdfeDeliveryResult(status = 0, basePart = null, serverError = unwrapped.serverError)
        }
        val payload = unwrapped.payloadBytes ?: return FdfeDeliveryResult(status = 0, basePart = null)
        val r = ProtoWire.Reader(payload)
        while (r.hasRemaining()) {
            val tag = r.readTag()
            if (tag == 0) break
            val fn = ProtoWire.fieldNumber(tag)
            val wt = ProtoWire.wireType(tag)
            if (fn == 21 && wt == ProtoWire.WIRE_LENGTH_DELIMITED) {
                return parseDeliveryResponseMessage(r.readBytes())
            } else {
                r.skip(wt)
            }
        }
        return FdfeDeliveryResult(status = 0, basePart = null)
    }
}
