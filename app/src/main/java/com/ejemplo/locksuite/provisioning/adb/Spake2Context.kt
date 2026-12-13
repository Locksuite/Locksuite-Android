package com.ejemplo.locksuite.provisioning.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Implementación de SPAKE2 sobre Ed25519 compatible con BoringSSL (`spake25519.c`) y AOSP `adbd`.
 *
 * Flujo:
 * 1. `generateMsg(password)` produce el punto público efímero `X* = x*B + w*M` (Alice) o
 *    `Y* = y*B + w*N` (Bob).
 * 2. `processMsg(theirMsg)` verifica y sustrae el cegado del par y deriva el secreto de sesión de
 *    64 bytes vía SHA-512 sobre la transcripción completa ordenada y prefijada con longitudes LE64.
 */
internal class Spake2Context(
    private val role: Role,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    private val random: SecureRandom = SecureRandom()
) {
    enum class Role {
        ALICE,
        BOB
    }

    private var privateScalar: BigInteger? = null
    private var passwordScalar: BigInteger? = null
    private var passwordHash: ByteArray? = null
    private var myMsg: ByteArray? = null
    private var finished = false

    fun generateMsg(password: ByteArray): ByteArray {
        check(myMsg == null) { "generateMsg already called on this Spake2Context" }

        val random64 = ByteArray(64)
        var x: BigInteger
        do {
            random.nextBytes(random64)
            // Multiplicar por el cofactor 8 (<< 3) limpia componentes de pequeño orden del par.
            x = Ed25519Group.reduceScalarModL(random64).shiftLeft(3)
        } while (x.signum() == 0)

        val wHash = MessageDigest.getInstance("SHA-512").digest(password)
        val w = Ed25519Group.compensatePasswordScalar(Ed25519Group.reduceScalarModL(wHash))

        val blind = when (role) {
            Role.ALICE -> Ed25519Group.M
            Role.BOB -> Ed25519Group.N
        }

        val pub = Ed25519Group.add(
            Ed25519Group.scalarMultiply(Ed25519Group.B, x),
            Ed25519Group.scalarMultiply(blind, w)
        )
        val encoded = Ed25519Group.encode(pub)

        privateScalar = x
        passwordScalar = w
        passwordHash = wHash
        myMsg = encoded
        return encoded.copyOf()
    }

    fun processMsg(theirMsg: ByteArray): ByteArray {
        check(!finished) { "processMsg already completed" }
        val localMsg = myMsg ?: error("generateMsg must be called before processMsg")
        val x = privateScalar ?: error("missing private scalar")
        val w = passwordScalar ?: error("missing password scalar")
        val wHash = passwordHash ?: error("missing password hash")

        require(theirMsg.size == 32) { "SPAKE2 peer message must be 32 bytes, got ${theirMsg.size}" }
        val theirPoint = Ed25519Group.decode(theirMsg)

        val theirBlind = when (role) {
            Role.ALICE -> Ed25519Group.N
            Role.BOB -> Ed25519Group.M
        }

        val unblinded = Ed25519Group.subtract(theirPoint, Ed25519Group.scalarMultiply(theirBlind, w))
        val sharedPoint = Ed25519Group.scalarMultiply(unblinded, x)
        require(!sharedPoint.isIdentity()) { "Degenerate SPAKE2 shared point" }
        val sharedBytes = Ed25519Group.encode(sharedPoint)

        val digest = MessageDigest.getInstance("SHA-512")
        if (role == Role.ALICE) {
            updateWithLength(digest, myName)
            updateWithLength(digest, theirName)
            updateWithLength(digest, localMsg)
            updateWithLength(digest, theirMsg)
        } else {
            updateWithLength(digest, theirName)
            updateWithLength(digest, myName)
            updateWithLength(digest, theirMsg)
            updateWithLength(digest, localMsg)
        }
        updateWithLength(digest, sharedBytes)
        updateWithLength(digest, wHash)

        finished = true
        return digest.digest()
    }

    private fun updateWithLength(digest: MessageDigest, data: ByteArray) {
        val lenLe = ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(data.size.toLong())
            .array()
        digest.update(lenLe)
        digest.update(data)
    }
}
