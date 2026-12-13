package com.ejemplo.locksuite.provisioning.adb

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import javax.crypto.AEADBadTagException

/**
 * Cliente de emparejamiento ADB inalámbrico (Android 11+, `_adb-tls-pairing._tcp`).
 *
 * Protocolo exacto compatible con `adbd` (`pairing_connection.cpp` de AOSP):
 * 1. TLS 1.3 con certificado X.509 del par RSA-2048 persistente de LockSuite.
 * 2. Exportación de 64 bytes keying material (`adb-label\0`).
 * 3. SPAKE2 (Ed25519) con `password = pairingCode || ekm` como cliente (`adb pair client\0`).
 * 4. Intercambio `PeerInfo` (8192 bytes) cifrado con AES-128-GCM (HKDF-SHA256).
 */
object AdbPairingClient {

    private val ROLE_CLIENT = "adb pair client\u0000".toByteArray(StandardCharsets.UTF_8)
    private val ROLE_SERVER = "adb pair server\u0000".toByteArray(StandardCharsets.UTF_8)

    sealed class PairingResult {
        data class Success(val pairedPublicKeyLine: String) : PairingResult()
        data class InvalidCodeOrRejected(val message: String) : PairingResult()
        data class TransportError(val message: String) : PairingResult()
    }

    suspend fun pair(
        context: Context,
        host: String,
        port: Int,
        pairingCode: String,
        connectTimeoutMs: Int = 5_000,
        ioTimeoutMs: Int = 20_000
    ): PairingResult = withContext(Dispatchers.IO) {
        val cleanCode = normalizePairingCode(pairingCode)
        if (cleanCode.isEmpty()) {
            return@withContext PairingResult.InvalidCodeOrRejected(
                "Ingresá el código de emparejamiento de 6 dígitos."
            )
        }
        val authKey = AdbAuthKey.loadOrCreate(context)
        try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                socket.soTimeout = ioTimeoutMs

                AdbTlsChannel.handshake(
                    socket = socket,
                    authKey = authKey,
                    exportKeyingMaterialLabel = AdbTlsChannel.PAIRING_EKM_LABEL,
                    exportKeyingMaterialLength = AdbTlsChannel.PAIRING_EKM_LENGTH
                ).use { tls ->
                    val ekm = tls.exportedKeyingMaterial
                        ?: return@withContext PairingResult.TransportError("Falta keying material TLS.")
                    performPairingOverTls(
                        inputStream = tls.inputStream,
                        outputStream = tls.outputStream,
                        exportedKeyingMaterial = ekm,
                        pairingCode = cleanCode,
                        publicKeyLine = authKey.publicKeyLine()
                    )
                }
            }
        } catch (e: Exception) {
            PairingResult.TransportError("Error de emparejamiento ADB ($host:$port): ${e.message}")
        }
    }

    internal fun normalizePairingCode(rawCode: String): String =
        rawCode.filter { !it.isWhitespace() }

    internal fun performPairingOverTls(
        inputStream: InputStream,
        outputStream: OutputStream,
        exportedKeyingMaterial: ByteArray,
        pairingCode: String,
        publicKeyLine: String
    ): PairingResult {
        val cleanCode = normalizePairingCode(pairingCode)
        val password = cleanCode.toByteArray(StandardCharsets.UTF_8) + exportedKeyingMaterial
        val spake2 = Spake2Context(
            role = Spake2Context.Role.ALICE,
            myName = ROLE_CLIENT,
            theirName = ROLE_SERVER
        )
        val myMsg = spake2.generateMsg(password)
        AdbPairingCodec.writePacket(
            outputStream,
            AdbPairingCodec.Packet(
                AdbPairingCodec.PROTOCOL_VERSION,
                AdbPairingCodec.PACKET_TYPE_SPAKE2_MSG,
                myMsg
            )
        )

        val serverSpake = AdbPairingCodec.readPacket(inputStream)
        if (serverSpake.version != AdbPairingCodec.PROTOCOL_VERSION ||
            serverSpake.type != AdbPairingCodec.PACKET_TYPE_SPAKE2_MSG
        ) {
            return PairingResult.TransportError(
                "Paquete SPAKE2 inesperado (v=${serverSpake.version}, tipo=${serverSpake.type})."
            )
        }

        val sharedSecret = spake2.processMsg(serverSpake.payload)
        val cipher = AdbPairingCipher(sharedSecret)

        val myPeerInfo = AdbPairingCodec.encodePeerInfo(publicKeyLine)
        val encryptedPeerInfo = cipher.encrypt(myPeerInfo)
        AdbPairingCodec.writePacket(
            outputStream,
            AdbPairingCodec.Packet(
                AdbPairingCodec.PROTOCOL_VERSION,
                AdbPairingCodec.PACKET_TYPE_PEER_INFO,
                encryptedPeerInfo
            )
        )

        val serverPeerPacket = try {
            AdbPairingCodec.readPacket(inputStream)
        } catch (_: EOFException) {
            return PairingResult.InvalidCodeOrRejected(
                "Código de emparejamiento incorrecto o sesión cancelada por el sistema."
            )
        } catch (e: java.io.IOException) {
            // Al fallar la validación PeerInfo por código erróneo, adbd cierra la sesión TLS (close_notify / RST) antes de responder.
            return PairingResult.InvalidCodeOrRejected(
                "Código de emparejamiento incorrecto o conexión rechazada (${e.message ?: "cierre TLS"})."
            )
        }
        if (serverPeerPacket.version != AdbPairingCodec.PROTOCOL_VERSION ||
            serverPeerPacket.type != AdbPairingCodec.PACKET_TYPE_PEER_INFO
        ) {
            return PairingResult.InvalidCodeOrRejected(
                "El dispositivo rechazó el intercambio PeerInfo (código incorrecto)."
            )
        }

        val decryptedPeer = try {
            cipher.decrypt(serverPeerPacket.payload)
        } catch (_: AEADBadTagException) {
            return PairingResult.InvalidCodeOrRejected(
                "Código de emparejamiento incorrecto (falló la verificación criptográfica)."
            )
        } catch (e: Exception) {
            return PairingResult.InvalidCodeOrRejected(
                "Código inválido o respuesta corrupta: ${e.message}"
            )
        }

        if (decryptedPeer.size != AdbPairingCodec.PEER_INFO_SIZE) {
            return PairingResult.TransportError(
                "Tamaño inesperado de PeerInfo del dispositivo: ${decryptedPeer.size}"
            )
        }

        return PairingResult.Success(publicKeyLine)
    }
}
