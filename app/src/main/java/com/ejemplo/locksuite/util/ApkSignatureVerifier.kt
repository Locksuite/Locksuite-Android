package com.ejemplo.locksuite.util

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * ApkSignatureVerifier — verificación de integridad antes de instalar un APK (2/9/2026).
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * QUÉ CIERRA (B.6) Y DE DÓNDE SALE
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Es la parte de `SecureUpdateHelper` de A Bloq que sirve, **con la verificación
 * encendida**. Conviene decirlo explícito porque es una trampa: en A Bloq esa función
 * existe entera pero está COMENTADA, y el cuerpo real es
 *
 *     return true // TEMPORARILY ALWAYS RETURN TRUE TO BYPASS SIGNATURE VERIFICATION
 *
 * o sea que allá no verifica nada. Se copió la forma, no el estado.
 *
 * El problema que resuelve (B.6, abierto desde el 14/8): `SelfUpdater` descarga un APK y
 * lo instala **sin comparar nada**. Para la autoactualización de LockSuite eso está
 * medio cubierto de arriba: Android se niega a actualizar un paquete instalado con otra
 * firma, así que un APK falso no puede reemplazar a LockSuite. Pero hay dos huecos que
 * esa protección gratis NO cubre:
 *
 *  1. **La Tienda administrada** (`downloadAndInstallApk`) instala paquetes que todavía
 *     no están en el equipo: no hay firma previa contra la cual comparar, así que Android
 *     acepta cualquier cosa. Ahí es donde de verdad hace falta el `sha256` en
 *     `storeApps` (sigue pendiente, ver más abajo).
 *  2. Aunque Android rechace el APK ajeno, hoy LockSuite **igual lo descarga entero,
 *     abre una sesión de PackageInstaller y lanza la instalación**, y el fallo aparece
 *     recién al final y sin explicación clara. Verificar antes convierte un fallo opaco
 *     en un mensaje concreto.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * LO QUE ESTO **NO** ES
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Esto **no reemplaza al checksum de B.6**, y no hay que darlo por cerrado con esto.
 * Comparar firmas responde "¿este APK lo firmó el mismo que firmó lo que ya está
 * instalado?", que es una pregunta que solo se puede hacer si el paquete YA está
 * instalado. Para la primera instalación de una app de la Tienda administrada sigue
 * haciendo falta publicar el `sha256` en `version.json` / `storeApps` y compararlo contra
 * el archivo descargado. Eso queda pendiente y necesita un cambio del lado del panel.
 */
object ApkSignatureVerifier {

    sealed class Result {
        /** El APK está firmado igual que el paquete ya instalado. */
        object Match : Result()

        /** El paquete no está instalado: no hay con qué comparar (primera instalación). */
        object NotInstalled : Result()

        /** El APK está firmado por otro: NO instalar. */
        data class Mismatch(val expected: String, val actual: String) : Result()

        /** No se pudo leer una de las dos firmas. Ante la duda, no se afirma que coincidan. */
        data class Unknown(val reason: String) : Result()
    }

    /**
     * Compara la firma del APK del archivo contra la del paquete instalado con ese mismo
     * nombre.
     *
     * @param apkPath ruta al APK ya descargado en disco.
     * @param packageName paquete que declara ese APK.
     */
    fun verify(context: Context, apkPath: String, packageName: String): Result {
        val pm = context.packageManager

        val archivo = try {
            File(apkPath)
        } catch (e: Exception) {
            return Result.Unknown("ruta inválida: ${e.message}")
        }
        if (!archivo.exists() || archivo.length() == 0L) {
            return Result.Unknown("el archivo descargado no existe o está vacío")
        }

        val apkInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNATURES)
            } ?: return Result.Unknown("no se pudo leer el APK descargado")
        } catch (e: Exception) {
            return Result.Unknown("no se pudo leer la firma del APK: ${e.message}")
        }
        val apkSet = certSetOf(apkInfo)
        val firmaApk = huellaDe(apkInfo) ?: apkSet.firstOrNull()
            ?: return Result.Unknown("el APK descargado no tiene firma")

        val instInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
        } catch (e: PackageManager.NameNotFoundException) {
            // No es un error: es una primera instalación. Quien llama decide si la permite.
            return Result.NotInstalled
        } catch (e: Exception) {
            return Result.Unknown("no se pudo leer la firma instalada: ${e.message}")
        }
        val instSet = certSetOf(instInfo)
        val firmaInstalada = huellaDe(instInfo) ?: instSet.firstOrNull()
            ?: return Result.Unknown("el paquete instalado no tiene firma legible")

        return if (signersCompatible(apkSet, instSet) || firmaApk == firmaInstalada) {
            Result.Match
        } else {
            Result.Mismatch(expected = firmaInstalada, actual = firmaApk)
        }
    }

    /** Compatibilidad entre conjuntos de huellas SHA-256 (soporta rotación de llaves APK v3/v3.1). */
    fun signersCompatible(apkSigners: Set<String>, installedSigners: Set<String>): Boolean =
        apkSigners.isNotEmpty() && installedSigners.isNotEmpty() && apkSigners.any { it in installedSigners }

    /**
     * Conjunto de huellas SHA-256 (64 hex minúsculas) de todos los certificados válidos del paquete
     * instalado (incluye historial de rotación `signingCertificateHistory` en Android 9+).
     */
    fun installedSignerSha256s(context: Context, packageName: String): Set<String> = try {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }
        certSetOf(info)
    } catch (_: Exception) {
        emptySet()
    }

    /** Huella SHA-256 (64 hex minúsculas) del certificado firmante del paquete instalado, o null si no está / no se pudo leer. */
    fun installedSignerSha256(context: Context, packageName: String): String? =
        installedSignerSha256s(context, packageName).firstOrNull() ?: try {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
            huellaDe(info)
        } catch (_: Exception) {
            null
        }

    /**
     * Huella SHA-256 del primer certificado de firma, en hexadecimal.
     *
     * Se usa el conjunto de `apkContentsSigners` en API 28+ (el esquema v2/v3 puede tener
     * más de un firmante) y `signatures` por debajo. Se compara la huella y no el
     * `Signature` crudo porque así el valor se puede loguear y mostrar en un mensaje sin
     * volcar el certificado entero.
     */
    /**
     * La MISMA huella del certificado, pero en **base64 URL-safe sin relleno**, que es
     * el formato exacto que pide el QR de aprovisionamiento de Android en
     * `android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM` (B.61).
     *
     * ⚠️ Es el hash del **certificado de firma**, no del archivo APK. La diferencia
     * decide si el QR sobrevive a una actualización:
     *
     *  · `..._SIGNATURE_CHECKSUM` (esto) identifica a QUIÉN firmó. LockSuite publica
     *    una versión nueva casi todas las semanas, y este QR las acepta todas.
     *  · `..._PACKAGE_CHECKSUM` identifica a un APK exacto. Con ese, **cada versión
     *    nueva invalida los QR impresos** — que es justo lo que no queremos en un
     *    proyecto que va por la 0.6.48.
     *
     * Requiere Android 6.0+ para SHA-256; desde Android 10 es obligatorio SHA-256.
     * El minSdk del proyecto es 24 (Android 7), así que siempre alcanza.
     */
    fun checksumDeFirmaParaQr(context: android.content.Context): String? = try {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            android.content.pm.PackageManager.GET_SIGNATURES
        }
        val info = context.packageManager.getPackageInfo(context.packageName, flags)
        val digest = firmaDigestDe(info)
        if (digest == null) {
            null
        } else {
            // URL_SAFE | NO_PADDING | NO_WRAP: los tres hacen falta. El `tr '+/' '-_'`
            // y el `tr -d '='` de la receta oficial son exactamente URL_SAFE y
            // NO_PADDING; NO_WRAP evita el salto de línea que Base64 mete cada 76
            // caracteres y que rompería el JSON del QR.
            android.util.Base64.encodeToString(
                digest,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
            )
        }
    } catch (e: Exception) {
        android.util.Log.w("ApkSignatureVerifier", "No se pudo calcular el checksum de firma: ${e.message}")
        null
    }

    internal fun signerSetDigest(signerCerts: Collection<ByteArray>): ByteArray? {
        if (signerCerts.isEmpty()) return null
        val sha256 = MessageDigest.getInstance("SHA-256")
        val perSignerHex = signerCerts
            .map { cert ->
                sha256.reset()
                sha256.digest(cert).joinToString("") { "%02x".format(it) }
            }
            .distinct()
            .sorted()
        if (perSignerHex.isEmpty()) return null
        if (perSignerHex.size == 1) {
            sha256.reset()
            return sha256.digest(signerCerts.first())
        }
        sha256.reset()
        return sha256.digest(perSignerHex.joinToString(":").toByteArray(Charsets.UTF_8))
    }

    private fun certSetOf(info: PackageInfo): Set<String> {
        val out = LinkedHashSet<String>()
        val md = MessageDigest.getInstance("SHA-256")
        fun addSigs(sigs: Array<out Signature>?) {
            if (sigs.isNullOrEmpty()) return
            for (sig in sigs) {
                md.reset()
                val hex = md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
                out.add(hex)
            }
            if (sigs.size > 1) {
                signerSetDigest(sigs.map { it.toByteArray() })?.let { agg ->
                    out.add(agg.joinToString("") { "%02x".format(it) })
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.let { si ->
                addSigs(si.apkContentsSigners)
                addSigs(si.signingCertificateHistory)
            }
        }
        @Suppress("DEPRECATION")
        addSigs(info.signatures)
        return out
    }

    private fun firmaDigestDe(info: PackageInfo): ByteArray? {
        val firmas: Array<out Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
                ?: info.signingInfo?.signingCertificateHistory
                ?: @Suppress("DEPRECATION") info.signatures
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        if (firmas.isNullOrEmpty()) return null
        return signerSetDigest(firmas.map { it.toByteArray() })
    }

    private fun huellaDe(info: PackageInfo): String? {
        val digest = firmaDigestDe(info) ?: return null
        return digest.joinToString("") { "%02x".format(it) }
    }
}
