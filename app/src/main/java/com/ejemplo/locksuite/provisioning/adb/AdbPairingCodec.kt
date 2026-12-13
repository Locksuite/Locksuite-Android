package com.ejemplo.locksuite.provisioning.adb

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Serialización de paquetes de emparejamiento ADB inalámbrico (`PairingPacketHeader` big-endian
 * de 6 bytes y estructura `PeerInfo` fija de 8192 bytes) sin dependencias externas.
 */
internal object AdbPairingCodec {

    const val PROTOCOL_VERSION: Byte = 1
    const val PACKET_TYPE_SPAKE2_MSG: Byte = 0
    const val PACKET_TYPE_PEER_INFO: Byte = 1
    const val PEER_INFO_TYPE_RSA_PUBLIC_KEY: Byte = 0
    const val PEER_INFO_SIZE = 8192
    const val HEADER_SIZE = 6
    const val MAX_PAYLOAD_SIZE = 16 * 1024

    data class Packet(
        val version: Byte,
        val type: Byte,
        val payload: ByteArray
    )

    @Throws(IOException::class)
    fun writePacket(out: OutputStream, packet: Packet) {
        require(packet.payload.size in 1..MAX_PAYLOAD_SIZE) {
            "Invalid pairing packet payload size: ${packet.payload.size}"
        }
        val header = ByteBuffer.allocate(HEADER_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put(packet.version)
            .put(packet.type)
            .putInt(packet.payload.size)
            .array()
        out.write(header)
        out.write(packet.payload)
        out.flush()
    }

    @Throws(IOException::class)
    fun readPacket(input: InputStream): Packet {
        val dataIn = DataInputStream(input)
        val header = ByteArray(HEADER_SIZE)
        dataIn.readFully(header)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get()
        val type = buf.get()
        val size = buf.getInt()
        if (size <= 0 || size > MAX_PAYLOAD_SIZE) {
            throw IOException("Tamaño de paquete de pairing inválido: $size")
        }
        val payload = ByteArray(size)
        dataIn.readFully(payload)
        return Packet(version, type, payload)
    }

    fun encodePeerInfo(publicKeyLine: String): ByteArray {
        val keyBytes = publicKeyLine.toByteArray(StandardCharsets.UTF_8)
        require(keyBytes.isNotEmpty() && keyBytes.size < PEER_INFO_SIZE) {
            "RSA public key line out of range (${keyBytes.size} bytes)"
        }
        val out = ByteArray(PEER_INFO_SIZE)
        out[0] = PEER_INFO_TYPE_RSA_PUBLIC_KEY
        System.arraycopy(keyBytes, 0, out, 1, keyBytes.size)
        return out
    }

    fun decodePeerInfoString(peerInfoBytes: ByteArray): String {
        require(peerInfoBytes.size == PEER_INFO_SIZE) {
            "PeerInfo must be $PEER_INFO_SIZE bytes"
        }
        var end = 1
        while (end < peerInfoBytes.size && peerInfoBytes[end] != 0.toByte()) {
            end++
        }
        return String(peerInfoBytes, 1, end - 1, StandardCharsets.UTF_8)
    }
}
