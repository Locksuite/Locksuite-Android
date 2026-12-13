package com.ejemplo.locksuite.provisioning.adb

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Genera el certificado X.509 autofirmado para autenticar el par RSA-2048 de LockSuite durante
 * las sesiones TLS 1.3 de emparejamiento y conexión de Depuración inalámbrica (ADB).
 *
 * El par RSA subyacente es el mismo `AdbAuthKey` persistente; al presentar el certificado en
 * TLS, `adbd` asocia esa misma identidad RSA al almacén `adb_keys` de confianza.
 */
internal object AdbClientCertificate {

    private val bcProvider: BouncyCastleProvider by lazy { BouncyCastleProvider() }

    fun createSelfSignedCertificate(keyPair: KeyPair): X509Certificate {
        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 24L * 60L * 60L * 1000L)
        val notAfter = Date(nowMs + 10L * 365L * 24L * 60L * 60L * 1000L)
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)
        val subject = X500Name("CN=LockSuite ADB Provisioning")

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            keyPair.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(bcProvider)
            .build(keyPair.private)
        val holder = builder.build(signer)
        return JcaX509CertificateConverter()
            .setProvider(bcProvider)
            .getCertificate(holder)
    }

    internal fun provider(): BouncyCastleProvider = bcProvider
}
