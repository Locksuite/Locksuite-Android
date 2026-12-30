package com.ejemplo.locksuite.provisioning.adb

import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateEntry
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.CertificateStatusRequest
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DefaultTlsClient
import org.bouncycastle.tls.NamedGroup
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.SignatureScheme
import org.bouncycastle.tls.TlsAuthentication
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsServerCertificate
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCertificate
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.SecureRandom
import java.util.Vector
import java.util.concurrent.atomic.AtomicReference

/**
 * Establece sesiones TLS 1.3 con autenticación mutua por certificado RSA de cliente para
 * emparejamiento y shell ADB inalámbrico.
 *
 * Se usa `bctls-jdk18on` con la API lightweight (`BcTlsCrypto`, cero JCA) en lugar de
 * `android.net.ssl.SSLSockets` o `JcaTlsCryptoProvider`:
 * - `exportKeyingMaterial` recién existe en SDK pública desde Android 13 (API 33), mientras que
 *   Depuración inalámbrica existe desde Android 11 (API 30).
 * - Evita clases multi-release Java 11 (`BC11XDHPublicKey` / `XECPublicKey`) inexistentes en
 *   Android 11/12, evita reflexión SPI de `BouncyCastleProvider` bajo R8 y no choca con el
 *   proveedor `"BC"` recortado del sistema Android.
 */
internal object AdbTlsChannel {

    const val PAIRING_EKM_LABEL = "adb-label\u0000"
    const val PAIRING_EKM_LENGTH = 64

    class TlsSession internal constructor(
        private val protocol: TlsClientProtocol,
        val inputStream: InputStream,
        val outputStream: OutputStream,
        val exportedKeyingMaterial: ByteArray?,
        private val alertRef: AtomicReference<String?>
    ) : Closeable {
        fun lastAlertDetail(): String? = alertRef.get()

        override fun close() {
            try {
                protocol.close()
            } catch (_: Exception) {
            }
        }
    }

    @Throws(IOException::class)
    fun handshake(
        socket: Socket,
        authKey: AdbAuthKey,
        exportKeyingMaterialLabel: String? = null,
        exportKeyingMaterialLength: Int = PAIRING_EKM_LENGTH
    ): TlsSession {
        return handshake(
            inputStream = socket.getInputStream(),
            outputStream = socket.getOutputStream(),
            authKey = authKey,
            exportKeyingMaterialLabel = exportKeyingMaterialLabel,
            exportKeyingMaterialLength = exportKeyingMaterialLength
        )
    }

    @Throws(IOException::class)
    fun handshake(
        inputStream: InputStream,
        outputStream: OutputStream,
        authKey: AdbAuthKey,
        exportKeyingMaterialLabel: String? = null,
        exportKeyingMaterialLength: Int = PAIRING_EKM_LENGTH
    ): TlsSession {
        val keyPair = authKey.rawKeyPair()
        val privKeyParam = AdbClientCertificate.extractPrivateKeyParam(keyPair)
        val certDer = AdbClientCertificate.createSelfSignedCertificateDer(keyPair, privKeyParam)
        val crypto = BcTlsCrypto(SecureRandom())

        var exportedMaterial: ByteArray? = null
        val alertRef = AtomicReference<String?>(null)

        val client = object : DefaultTlsClient(crypto) {
            override fun getSupportedVersions(): Array<ProtocolVersion> =
                ProtocolVersion.TLSv13.only()

            override fun getProtocolVersions(): Array<ProtocolVersion> =
                ProtocolVersion.TLSv13.only()

            override fun getSupportedCipherSuites(): IntArray = intArrayOf(
                CipherSuite.TLS_AES_128_GCM_SHA256,
                CipherSuite.TLS_AES_256_GCM_SHA384,
                CipherSuite.TLS_CHACHA20_POLY1305_SHA256
            )

            override fun getSupportedGroups(namedGroupRoles: Vector<*>?): Vector<*> {
                return Vector<Int>().apply {
                    add(NamedGroup.x25519)
                    add(NamedGroup.secp256r1)
                    add(NamedGroup.secp384r1)
                }
            }

            override fun getCertificateStatusRequest(): CertificateStatusRequest? = null

            override fun getAuthentication(): TlsAuthentication = object : TlsAuthentication {
                override fun notifyServerCertificate(serverCertificate: TlsServerCertificate?) {
                    // En pairing se autentica con SPAKE2 sobre EKM; en connect se exige loopback + adbd.
                }

                override fun getClientCredentials(certificateRequest: CertificateRequest): TlsCredentials {
                    val chosenAlg = selectClientSignatureAlgorithm(
                        certificateRequest.supportedSignatureAlgorithms
                    )
                    val reqContext = certificateRequest.certificateRequestContext ?: ByteArray(0)
                    val tlsCert = BcTlsCertificate(crypto, certDer)
                    val chain = Certificate(reqContext, arrayOf(CertificateEntry(tlsCert, null)))
                    return BcDefaultTlsCredentialedSigner(
                        TlsCryptoParameters(context),
                        crypto,
                        privKeyParam,
                        chain,
                        chosenAlg
                    )
                }
            }

            override fun notifyHandshakeComplete() {
                super.notifyHandshakeComplete()
                if (exportKeyingMaterialLabel != null) {
                    exportedMaterial = context.exportKeyingMaterial(
                        exportKeyingMaterialLabel,
                        ByteArray(0),
                        exportKeyingMaterialLength
                    )
                }
            }

            override fun notifyAlertRaised(
                alertLevel: Short,
                alertDescription: Short,
                message: String?,
                cause: Throwable?
            ) {
                super.notifyAlertRaised(alertLevel, alertDescription, message, cause)
                val desc = AlertDescription.getText(alertDescription)
                val extra = message ?: cause?.message.orEmpty()
                val text = if (extra.isNotBlank()) "tx-alert($desc): $extra" else "tx-alert($desc)"
                alertRef.updateAndGet { prev ->
                    if (prev != null && prev.startsWith("rx-alert(")) prev else text
                }
            }

            override fun notifyAlertReceived(alertLevel: Short, alertDescription: Short) {
                super.notifyAlertReceived(alertLevel, alertDescription)
                val desc = AlertDescription.getText(alertDescription)
                alertRef.set("rx-alert($alertLevel/$desc)")
            }
        }

        val protocol = TlsClientProtocol(inputStream, outputStream)
        try {
            protocol.connect(client)
        } catch (e: IOException) {
            try {
                protocol.close()
            } catch (_: Exception) {
            }
            val alert = alertRef.get()
            if (alert != null && (e.message.isNullOrBlank() || !e.message!!.contains(alert))) {
                throw IOException("Fallo en handshake TLS 1.3 ADB ($alert): ${e.message ?: e.javaClass.simpleName}", e)
            }
            throw e
        } catch (e: Exception) {
            try {
                protocol.close()
            } catch (_: Exception) {
            }
            val detail = alertRef.get() ?: e.message ?: e.javaClass.simpleName
            throw IOException("Fallo en handshake TLS 1.3 ADB: $detail", e)
        }

        if (exportKeyingMaterialLabel != null) {
            val ekm = exportedMaterial
            if (ekm == null || ekm.size != exportKeyingMaterialLength) {
                try {
                    protocol.close()
                } catch (_: Exception) {
                }
                throw IOException("No se pudo exportar el keying material TLS para pairing ADB.")
            }
        }

        return TlsSession(
            protocol = protocol,
            inputStream = protocol.inputStream,
            outputStream = protocol.outputStream,
            exportedKeyingMaterial = exportedMaterial,
            alertRef = alertRef
        )
    }

    internal fun selectClientSignatureAlgorithm(supported: Vector<*>?): SignatureAndHashAlgorithm {
        val preferredSchemes = intArrayOf(
            SignatureScheme.rsa_pss_rsae_sha256,
            SignatureScheme.rsa_pss_rsae_sha384,
            SignatureScheme.rsa_pss_rsae_sha512,
            SignatureScheme.rsa_pss_pss_sha256,
            SignatureScheme.rsa_pss_pss_sha384,
            SignatureScheme.rsa_pss_pss_sha512
        )
        if (supported != null) {
            val available = supported.filterIsInstance<SignatureAndHashAlgorithm>()
            for (scheme in preferredSchemes) {
                val target = SignatureAndHashAlgorithm.getInstance(
                    SignatureScheme.getHashAlgorithm(scheme),
                    SignatureScheme.getSignatureAlgorithm(scheme)
                )
                val exact = available.firstOrNull { it == target }
                if (exact != null) return exact
            }
            val anyRsaPss = available.firstOrNull { alg ->
                SignatureScheme.isRSAPSS(SignatureScheme.from(alg))
            }
            if (anyRsaPss != null) return anyRsaPss
        }
        return SignatureAndHashAlgorithm.rsa_pss_rsae_sha256
    }
}
