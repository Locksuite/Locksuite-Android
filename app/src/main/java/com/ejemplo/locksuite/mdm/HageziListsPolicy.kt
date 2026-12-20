package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Política pura para las listas DNS HaGeZi autoactualizables desde Cloudflare R2 (B.162).
 *
 * Permite mantener actualizadas las listas de bloqueo (anuncios, DoH/VPN/proxy bypass,
 * NSFW y apuestas/estafas) sin recompilar el APK, usando `ota.locksuite.download/hagezi/`.
 */
object HageziListsPolicy {

    const val LIST_LIGHT = "light"
    const val LIST_DOH_BYPASS = "doh_bypass"
    const val LIST_NSFW = "nsfw"
    const val LIST_GAMBLING = "gambling"
    const val LIST_FAKE = "fake"

    val ALL_LIST_IDS: List<String> = listOf(
        LIST_LIGHT,
        LIST_DOH_BYPASS,
        LIST_NSFW,
        LIST_GAMBLING,
        LIST_FAKE
    )

    val MANIFEST_URLS: List<String> = listOf(
        "https://ota.locksuite.download/hagezi/manifest.json"
    )

    const val PREF_DOH_BYPASS = "hagezi_doh_bypass_blocked"
    const val FIELD_DOH_BYPASS = "hageziDohBypassBlocked"
    const val CMD_BLOCK_DOH_BYPASS = "BLOCK_HAGEZI_DOH_BYPASS"
    const val CMD_UNBLOCK_DOH_BYPASS = "UNBLOCK_HAGEZI_DOH_BYPASS"
    const val DEFAULT_DOH_BYPASS = true

    const val PREF_NSFW = "hagezi_nsfw_blocked"
    const val FIELD_NSFW = "hageziNsfwBlocked"
    const val CMD_BLOCK_NSFW = "BLOCK_HAGEZI_NSFW"
    const val CMD_UNBLOCK_NSFW = "UNBLOCK_HAGEZI_NSFW"
    const val DEFAULT_NSFW = false

    const val PREF_GAMBLING_FAKE = "hagezi_gambling_fake_blocked"
    const val FIELD_GAMBLING_FAKE = "hageziGamblingFakeBlocked"
    const val CMD_BLOCK_GAMBLING_FAKE = "BLOCK_HAGEZI_GAMBLING_FAKE"
    const val CMD_UNBLOCK_GAMBLING_FAKE = "UNBLOCK_HAGEZI_GAMBLING_FAKE"
    const val DEFAULT_GAMBLING_FAKE = false

    const val CMD_SYNC_LISTS = "SYNC_HAGEZI_LISTS"

    const val PREF_LAST_SYNC_AT = "hagezi_last_sync_at"
    const val PREF_LAST_ERROR = "hagezi_last_error"
    const val PREF_LAST_FAILED_AT = "hagezi_last_failed_at"
    const val PREF_SHA_PREFIX = "hagezi_sha_"

    const val SYNC_INTERVAL_MS = 24L * 60L * 60L * 1000L
    const val ERROR_COOLDOWN_MS = 60L * 60L * 1000L

    const val MAX_MANIFEST_BYTES = 64 * 1024
    const val MAX_GZ_BYTES = 5L * 1024L * 1024L
    const val MAX_TXT_BYTES = 12L * 1024L * 1024L
    const val MAX_TOTAL_DOMAINS = 320_000

    private val SHA256_RE = Regex("^[a-f0-9]{64}$")

    data class ListEntry(
        val id: String,
        val url: String,
        val sha256: String,
        val gzSha256: String,
        val domains: Int,
        val bytes: Long,
        val gzBytes: Long
    )

    data class Manifest(
        val version: Int,
        val updatedAt: String,
        val lists: Map<String, ListEntry>
    )

    fun activeListIds(
        adBlocking: Boolean,
        dohBypass: Boolean,
        nsfw: Boolean,
        gamblingFake: Boolean
    ): Set<String> {
        val out = LinkedHashSet<String>()
        if (adBlocking) out.add(LIST_LIGHT)
        if (dohBypass) out.add(LIST_DOH_BYPASS)
        if (nsfw) out.add(LIST_NSFW)
        if (gamblingFake) {
            out.add(LIST_GAMBLING)
            out.add(LIST_FAKE)
        }
        return out
    }

    fun isSyncDue(
        lastSyncAtMs: Long,
        nowMs: Long,
        intervalMs: Long = SYNC_INTERVAL_MS
    ): Boolean {
        if (lastSyncAtMs <= 0L) return true
        if (nowMs < lastSyncAtMs) return true
        return (nowMs - lastSyncAtMs) >= intervalMs
    }

    fun isInErrorCooldown(
        lastFailedAtMs: Long,
        nowMs: Long,
        cooldownMs: Long = ERROR_COOLDOWN_MS
    ): Boolean {
        if (lastFailedAtMs <= 0L) return false
        if (nowMs < lastFailedAtMs) return false
        return (nowMs - lastFailedAtMs) < cooldownMs
    }

    fun isValidSha256(raw: String?): Boolean =
        raw != null && SHA256_RE.matches(raw.trim().lowercase(Locale.ROOT))

    fun parseManifest(rawJson: String?): Manifest? {
        if (rawJson.isNullOrBlank()) return null
        return try {
            val root = MiniJson.parseObject(rawJson) ?: return null
            val version = (root["version"] as? Number)?.toInt() ?: return null
            if (version < 1) return null
            val updatedAt = (root["updatedAt"] as? String).orEmpty()
            @Suppress("UNCHECKED_CAST")
            val listsObj = root["lists"] as? Map<String, Any?> ?: return null
            val parsed = LinkedHashMap<String, ListEntry>()

            for (id in ALL_LIST_IDS) {
                @Suppress("UNCHECKED_CAST")
                val obj = listsObj[id] as? Map<String, Any?> ?: continue
                val url = (obj["url"] as? String)?.trim().orEmpty()
                val sha = (obj["sha256"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                val gzSha = (obj["gzSha256"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                val domains = (obj["domains"] as? Number)?.toInt() ?: 0
                val bytes = (obj["bytes"] as? Number)?.toLong() ?: 0L
                val gzBytes = (obj["gzBytes"] as? Number)?.toLong() ?: 0L

                if (!OtaUrlResolver.isSafeHttpsUrl(url)) continue
                if (!url.startsWith("https://ota.locksuite.download/hagezi/")) continue
                if (!isValidSha256(sha) || !isValidSha256(gzSha)) continue
                if (domains <= 0 || domains > MAX_TOTAL_DOMAINS) continue
                if (bytes <= 0L || bytes > MAX_TXT_BYTES) continue
                if (gzBytes <= 0L || gzBytes > MAX_GZ_BYTES) continue

                parsed[id] = ListEntry(
                    id = id,
                    url = url,
                    sha256 = sha,
                    gzSha256 = gzSha,
                    domains = domains,
                    bytes = bytes,
                    gzBytes = gzBytes
                )
            }
            if (parsed.isEmpty()) null else Manifest(version, updatedAt, parsed)
        } catch (_: Exception) {
            null
        }
    }

    /** Parser JSON mínimo puro en Kotlin (sin depender de `org.json`, que viene stubbeado en tests JVM). */
    private class MiniJson(private val src: String) {
        private var pos = 0

        companion object {
            fun parseObject(raw: String): Map<String, Any?>? {
                val p = MiniJson(raw)
                p.skipWs()
                if (p.pos >= p.src.length || p.src[p.pos] != '{') return null
                return p.readObject()
            }
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun readObject(): Map<String, Any?>? {
            if (pos >= src.length || src[pos] != '{') return null
            pos++
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (pos < src.length) {
                skipWs()
                val key = readString() ?: return null
                skipWs()
                if (pos >= src.length || src[pos] != ':') return null
                pos++
                skipWs()
                val value = readValue()
                map[key] = value
                skipWs()
                if (pos >= src.length) return null
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun readValue(): Any? {
            if (pos >= src.length) return null
            return when (src[pos]) {
                '{' -> readObject()
                '"' -> readString()
                '[' -> skipArray()
                't' -> if (src.startsWith("true", pos)) { pos += 4; true } else null
                'f' -> if (src.startsWith("false", pos)) { pos += 5; false } else null
                'n' -> if (src.startsWith("null", pos)) { pos += 4; null } else null
                '-', in '0'..'9' -> readNumber()
                else -> null
            }
        }

        private fun skipArray(): List<Any?>? {
            pos++
            val out = ArrayList<Any?>()
            skipWs()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return out
            }
            while (pos < src.length) {
                skipWs()
                out.add(readValue())
                skipWs()
                if (pos >= src.length) return null
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return out
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun readString(): String? {
            if (pos >= src.length || src[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) return null
                        when (val esc = src[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) return null
                                val code = src.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            return null
        }

        private fun readNumber(): Number? {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDoubleOrNull() else token.toLongOrNull()
        }
    }
}
