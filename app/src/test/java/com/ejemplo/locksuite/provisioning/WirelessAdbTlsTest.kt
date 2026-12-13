package com.ejemplo.locksuite.provisioning

import com.ejemplo.locksuite.provisioning.adb.AdbAuthKey
import com.ejemplo.locksuite.provisioning.adb.AdbClientCertificate
import com.ejemplo.locksuite.provisioning.adb.AdbFrameStream
import com.ejemplo.locksuite.provisioning.adb.AdbPairingCipher
import com.ejemplo.locksuite.provisioning.adb.AdbPairingClient
import com.ejemplo.locksuite.provisioning.adb.AdbPairingCodec
import com.ejemplo.locksuite.provisioning.adb.AdbProtocol
import com.ejemplo.locksuite.provisioning.adb.AdbTlsChannel
import com.ejemplo.locksuite.provisioning.adb.LocalAdbClient
import com.ejemplo.locksuite.provisioning.adb.Spake2Context
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateEntry
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DefaultTlsServer
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.SignatureScheme
import org.bouncycastle.tls.TlsCredentialedDecryptor
import org.bouncycastle.tls.TlsCredentialedSigner
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsServerProtocol
import org.bouncycastle.tls.TlsUtils
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.jcajce.JcaDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.jcajce.JcaTlsCertificate
import org.bouncycastle.tls.crypto.impl.jcajce.JcaTlsCryptoProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.util.Vector
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.AEADBadTagException

/**
 * Pruebas unitarias de integración para validar la pila TLS 1.3 con BouncyCastle
 * (`AdbClientCertificate`, `AdbTlsChannel`, SPAKE2/AES-GCM de `AdbPairingClient`
 * y actualización `A_STLS` sobre TCP loopback de `LocalAdbClient`).
 */
class WirelessAdbTlsTest {

    private fun createMockTlsServer(
        inputStream: InputStream,
        outputStream: OutputStream,
        serverKeyPair: KeyPair,
        ekmLabel: String? = null,
        onClientCertReceived: (Certificate?) -> Unit = {}
    ): Pair<TlsServerProtocol, ByteArray?> {
        val serverCert = AdbClientCertificate.createSelfSignedCertificate(serverKeyPair)
        val crypto = JcaTlsCryptoProvider()
            .setProvider(AdbClientCertificate.provider())
            .create(SecureRandom())
        val serverEkm = AtomicReference<ByteArray?>()

        val server = object : DefaultTlsServer(crypto) {
            override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv13.only()

            override fun getSupportedCipherSuites(): IntArray = intArrayOf(
                CipherSuite.TLS_AES_128_GCM_SHA256,
                CipherSuite.TLS_AES_256_GCM_SHA384
            )

            override fun getCertificateRequest(): CertificateRequest {
                val sigAlgs = Vector<SignatureAndHashAlgorithm>().apply {
                    add(SignatureAndHashAlgorithm.rsa_pss_rsae_sha256)
                    add(SignatureAndHashAlgorithm.rsa_pss_rsae_sha384)
                }
                return CertificateRequest(TlsUtils.EMPTY_BYTES, sigAlgs, null, null)
            }

            override fun notifyClientCertificate(clientCertificate: Certificate?) {
                onClientCertReceived(clientCertificate)
            }

            override fun getCredentials(): TlsCredentials = getRSASignerCredentials()

            override fun getRSAEncryptionCredentials(): TlsCredentialedDecryptor {
                throw UnsupportedOperationException("No utilizado en TLS 1.3")
            }

            override fun getRSASignerCredentials(): TlsCredentialedSigner {
                val tlsCert = JcaTlsCertificate(crypto, serverCert)
                val chain = Certificate(
                    TlsUtils.EMPTY_BYTES,
                    arrayOf(CertificateEntry(tlsCert, null))
                )
                return JcaDefaultTlsCredentialedSigner(
                    TlsCryptoParameters(context),
                    crypto,
                    serverKeyPair.private,
                    chain,
                    SignatureAndHashAlgorithm.getInstance(
                        SignatureScheme.getHashAlgorithm(SignatureScheme.rsa_pss_rsae_sha256),
                        SignatureScheme.getSignatureAlgorithm(SignatureScheme.rsa_pss_rsae_sha256)
                    )
                )
            }

            override fun notifyHandshakeComplete() {
                super.notifyHandshakeComplete()
                if (ekmLabel != null) {
                    serverEkm.set(context.exportKeyingMaterial(ekmLabel, ByteArray(0), 64))
                }
            }
        }

        val protocol = TlsServerProtocol(inputStream, outputStream)
        protocol.accept(server)
        return protocol to serverEkm.get()
    }

    private fun runPairingHandshakeTest(
        clientCode: String,
        serverCode: String
    ): AdbPairingClient.PairingResult {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val clientAuth = AdbAuthKey.fromKeyPair(kpg.generateKeyPair())
        val serverKeyPair = kpg.generateKeyPair()
        val serverResult = AtomicReference<Throwable?>()
        val receivedPeerKey = AtomicReference<String?>()
        val latch = CountDownLatch(1)

        // Usamos streams acoplados en memoria para evitar interferencia de filtros TCP loopback en Windows.
        val clientToServerIn = PipedInputStream(64 * 1024)
        val clientToServerOut = PipedOutputStream(clientToServerIn)
        val serverToClientIn = PipedInputStream(64 * 1024)
        val serverToClientOut = PipedOutputStream(serverToClientIn)

        val serverThread = Thread {
            try {
                val (tlsProto, ekm) = createMockTlsServer(
                    inputStream = clientToServerIn,
                    outputStream = serverToClientOut,
                    serverKeyPair = serverKeyPair,
                    ekmLabel = AdbTlsChannel.PAIRING_EKM_LABEL
                )
                try {
                    val password = serverCode.toByteArray(StandardCharsets.UTF_8) + checkNotNull(ekm)
                    val bob = Spake2Context(
                        role = Spake2Context.Role.BOB,
                        myName = "adb pair server\u0000".toByteArray(StandardCharsets.UTF_8),
                        theirName = "adb pair client\u0000".toByteArray(StandardCharsets.UTF_8)
                    )
                    val clientSpake = AdbPairingCodec.readPacket(tlsProto.inputStream)
                    val mySpake = bob.generateMsg(password)
                    AdbPairingCodec.writePacket(
                        tlsProto.outputStream,
                        AdbPairingCodec.Packet(
                            AdbPairingCodec.PROTOCOL_VERSION,
                            AdbPairingCodec.PACKET_TYPE_SPAKE2_MSG,
                            mySpake
                        )
                    )
                    val sharedSecret = bob.processMsg(clientSpake.payload)
                    val cipher = AdbPairingCipher(sharedSecret)

                    val clientPeerEnc = AdbPairingCodec.readPacket(tlsProto.inputStream)
                    val clientPeerDec = cipher.decrypt(clientPeerEnc.payload)
                    receivedPeerKey.set(AdbPairingCodec.decodePeerInfoString(clientPeerDec))

                    val serverPeer = AdbPairingCodec.encodePeerInfo("SERVER_RSA_KEY server@android")
                    AdbPairingCodec.writePacket(
                        tlsProto.outputStream,
                        AdbPairingCodec.Packet(
                            AdbPairingCodec.PROTOCOL_VERSION,
                            AdbPairingCodec.PACKET_TYPE_PEER_INFO,
                            cipher.encrypt(serverPeer)
                        )
                    )
                } catch (_: AEADBadTagException) {
                    // Simula adbd cerrando TLS al rechazar un código incorrecto.
                } finally {
                    try {
                        tlsProto.close()
                    } catch (_: Exception) {
                    }
                    try {
                        serverToClientOut.close()
                    } catch (_: Exception) {
                    }
                }
            } catch (t: Throwable) {
                serverResult.set(t)
            } finally {
                latch.countDown()
            }
        }
        serverThread.start()

        val result = AdbTlsChannel.handshake(
            inputStream = serverToClientIn,
            outputStream = clientToServerOut,
            authKey = clientAuth,
            exportKeyingMaterialLabel = AdbTlsChannel.PAIRING_EKM_LABEL,
            exportKeyingMaterialLength = AdbTlsChannel.PAIRING_EKM_LENGTH
        ).use { tls ->
            AdbPairingClient.performPairingOverTls(
                inputStream = tls.inputStream,
                outputStream = tls.outputStream,
                exportedKeyingMaterial = checkNotNull(tls.exportedKeyingMaterial),
                pairingCode = clientCode,
                publicKeyLine = "CLIENT_RSA_KEY locksuite@device"
            )
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS))
        serverResult.get()?.let { throw AssertionError("Server error: ${it.message}", it) }
        if (clientCode == serverCode) {
            assertEquals("CLIENT_RSA_KEY locksuite@device", receivedPeerKey.get())
        }
        return result
    }

    @Test
    fun tls13_exportsMatchingKeyingMaterialAndPresentsClientCert() {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val clientAuth = AdbAuthKey.fromKeyPair(kpg.generateKeyPair())
        val serverKeyPair = kpg.generateKeyPair()
        val serverEkmRef = AtomicReference<ByteArray?>()
        val clientCertLen = AtomicReference<Int>()
        val serverError = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)

        val serverSocket = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        Thread {
            try {
                serverSocket.use { listener ->
                    listener.accept().use { sock ->
                        val (proto, ekm) = createMockTlsServer(
                            inputStream = sock.getInputStream(),
                            outputStream = sock.getOutputStream(),
                            serverKeyPair = serverKeyPair,
                            ekmLabel = AdbTlsChannel.PAIRING_EKM_LABEL
                        ) { cert ->
                            clientCertLen.set(cert?.length ?: 0)
                        }
                        serverEkmRef.set(ekm)
                        try {
                            proto.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (t: Throwable) {
                serverError.set(t)
            } finally {
                latch.countDown()
            }
        }.start()

        Socket(InetAddress.getLoopbackAddress(), serverSocket.localPort).use { sock ->
            sock.soTimeout = 10_000
            AdbTlsChannel.handshake(
                socket = sock,
                authKey = clientAuth,
                exportKeyingMaterialLabel = AdbTlsChannel.PAIRING_EKM_LABEL,
                exportKeyingMaterialLength = 64
            ).use { tls ->
                assertTrue(latch.await(10, TimeUnit.SECONDS))
                serverError.get()?.let { throw AssertionError("Error del servidor TLS mock", it) }
                assertEquals(1, clientCertLen.get())
                assertNotNull(tls.exportedKeyingMaterial)
                assertNotNull(serverEkmRef.get())
                assertArrayEquals(serverEkmRef.get(), tls.exportedKeyingMaterial)
            }
        }
    }

    @Test
    fun pairingOverTls_succeedsOnMatchingCodeAndRejectsWrongCode() {
        val okResult = runPairingHandshakeTest(clientCode = "123 456", serverCode = "123456")
        assertTrue("Se esperaba Success con código válido: $okResult", okResult is AdbPairingClient.PairingResult.Success)

        val badResult = runPairingHandshakeTest(clientCode = "123456", serverCode = "654321")
        assertTrue(
            "Se esperaba InvalidCodeOrRejected con código distinto: $badResult",
            badResult is AdbPairingClient.PairingResult.InvalidCodeOrRejected
        )
    }

    @Test
    fun localAdbClient_upgradesPlainSocketViaStlsAndExecutesShellCommandOverTls() {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val clientAuth = AdbAuthKey.fromKeyPair(kpg.generateKeyPair())
        val serverKeyPair = kpg.generateKeyPair()
        val serverError = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)

        val serverSocket = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        Thread {
            try {
                serverSocket.use { listener ->
                    listener.accept().use { conn ->
                        val plain = AdbFrameStream(conn.getInputStream(), conn.getOutputStream())
                        val cnxn = plain.readFrame()
                        assertEquals(AdbProtocol.A_CNXN, cnxn.command)

                        // Verificar literal de AOSP adb.h (#define A_STLS 0x534C5453 -> "STLS" LE)
                        val aospStls = 0x534c5453
                        plain.writeFrame(aospStls, AdbProtocol.STLS_VERSION, 0)
                        val clientStls = plain.readFrame()
                        assertEquals(aospStls, clientStls.command)

                        val (tlsProto, _) = createMockTlsServer(
                            inputStream = conn.getInputStream(),
                            outputStream = conn.getOutputStream(),
                            serverKeyPair = serverKeyPair
                        )
                        try {
                            val tlsFrames = AdbFrameStream(tlsProto.inputStream, tlsProto.outputStream)
                            tlsFrames.writeFrame(
                                AdbProtocol.A_CNXN,
                                AdbProtocol.VERSION,
                                AdbProtocol.MAX_DATA,
                                "device::mock\u0000".toByteArray(StandardCharsets.UTF_8)
                            )
                            val openFrame = tlsFrames.readFrame()
                            assertEquals(AdbProtocol.A_OPEN, openFrame.command)
                            val cmdStr = String(openFrame.payload, StandardCharsets.UTF_8)
                            assertTrue(cmdStr.startsWith("shell:pm grant"))

                            tlsFrames.writeFrame(AdbProtocol.A_OKAY, 99, openFrame.arg0)
                            tlsFrames.writeFrame(
                                AdbProtocol.A_WRTE,
                                99,
                                openFrame.arg0,
                                "__LS_PRIV_GRANT_DONE__\n".toByteArray(StandardCharsets.UTF_8)
                            )
                            val ack = tlsFrames.readFrame()
                            assertEquals(AdbProtocol.A_OKAY, ack.command)
                            tlsFrames.writeFrame(AdbProtocol.A_CLSE, 99, openFrame.arg0)
                        } finally {
                            try {
                                tlsProto.close()
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                serverError.set(t)
            } finally {
                latch.countDown()
            }
        }.start()

        val client = LocalAdbClient(host = "127.0.0.1", port = serverSocket.localPort)
        val out = client.executeShellWithKey(
            authKey = clientAuth,
            command = "pm grant com.ejemplo.locksuite android.permission.WRITE_SECURE_SETTINGS",
            requireTls = true
        )
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        serverError.get()?.let { throw AssertionError("Error del servidor A_STLS mock", it) }
        assertTrue(out.contains("__LS_PRIV_GRANT_DONE__"))
    }
}
