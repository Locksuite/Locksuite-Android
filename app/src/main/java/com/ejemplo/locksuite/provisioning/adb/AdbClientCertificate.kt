package com.ejemplo.locksuite.provisioning.adb

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.crypto.params.AsymmetricKeyParameter
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.operator.DefaultDigestAlgorithmIdentifierFinder
import org.bouncycastle.operator.DefaultSignatureAlgorithmIdentifierFinder
import org.bouncycastle.operator.bc.BcRSAContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.SecureRandom
import java.util.Date
import java.util.Locale

/**
 * Genera el certificado X.509 autofirmado (DER) y extrae la clave privada lightweight de
 * BouncyCastle para autenticar el par RSA-2048 de LockSuite durante las sesiones TLS 1.3 de
 * emparejamiento y conexión de Depuración inalámbrica (ADB).
 *
 * Usa exclusivamente la API lightweight de BouncyCastle (`bcprov`/`bcpkix`), evitando
 * `BouncyCastleProvider`, `KeyFactory`/JCA `Signature` y colisiones con el proveedor `"BC"`
 * recortado del sistema Android.
 *
 * El par RSA subyacente es el mismo `AdbAuthKey` persistente; al presentar el certificado en
 * TLS, `adbd` asocia esa misma identidad RSA al almacén `adb_keys` de confianza.
 */
internal object AdbClientCertificate {

    // Vigencia fija e inmune a relojes desfasados en equipos recién reseteados (1970-01-01 a 2048-01-01).
    private val CERT_NOT_BEFORE = Date(0L)
    private val CERT_NOT_AFTER = Date(2461449600_000L)

    fun extractPrivateKeyParam(keyPair: KeyPair): AsymmetricKeyParameter {
        return PrivateKeyFactory.createKey(keyPair.private.encoded)
    }

    fun createSelfSignedCertificateDer(keyPair: KeyPair): ByteArray {
        val privKeyParam = extractPrivateKeyParam(keyPair)
        return createSelfSignedCertificateDer(keyPair, privKeyParam)
    }

    internal fun createSelfSignedCertificateDer(
        keyPair: KeyPair,
        privKeyParam: AsymmetricKeyParameter
    ): ByteArray {
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)
        val subject = X500Name("CN=LockSuite ADB Provisioning")
        val spki = SubjectPublicKeyInfo.getInstance(keyPair.public.encoded)

        val sigAlgId = DefaultSignatureAlgorithmIdentifierFinder().find("SHA256withRSA")
        val digAlgId = DefaultDigestAlgorithmIdentifierFinder().find(sigAlgId)
        val signer = BcRSAContentSignerBuilder(sigAlgId, digAlgId).build(privKeyParam)

        val builder = X509v3CertificateBuilder(
            subject,
            serial,
            CERT_NOT_BEFORE,
            CERT_NOT_AFTER,
            Locale.ROOT,
            subject,
            spki
        )
        return builder.build(signer).encoded
    }
}
