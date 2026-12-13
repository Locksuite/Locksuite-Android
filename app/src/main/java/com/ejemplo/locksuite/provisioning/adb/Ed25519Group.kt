package com.ejemplo.locksuite.provisioning.adb

import java.math.BigInteger

/**
 * Aritmética sobre el grupo Twisted Edwards Curve25519 (Ed25519) usada por SPAKE2 en ADB inalámbrico.
 *
 * Trabaja en coordenadas proyectivas extendidas `(X, Y, Z, T)` con `x = X/Z`, `y = Y/Z`, `x*y = T/Z`
 * sobre `-x^2 + y^2 = 1 + d*x^2*y^2 (mod p)`, siguiendo RFC 8032 §5.1 y `spake25519.c` de BoringSSL.
 * No requiere BouncyCastle, de modo que las pruebas unitarias corren directamente sobre JVM estándar.
 */
internal object Ed25519Group {

    /** Primo del cuerpo: 2^255 - 19. */
    val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

    /** Orden del subgrupo primo L = 2^252 + 27742317777372353535851937790883648493. */
    val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))

    /** Parámetro d = -121665 / 121666 (mod p). */
    val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P))
        .mod(P)

    private val TWO_D: BigInteger = D.shiftLeft(1).mod(P)

    /** sqrt(-1) mod p = 2^((p - 1) / 4) mod p. */
    private val SQRT_M1: BigInteger = BigInteger.valueOf(2)
        .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    private val P_MINUS_5_OVER_8: BigInteger = P.subtract(BigInteger.valueOf(5)).shiftRight(3)
    private val THREE = BigInteger.valueOf(3)
    private val SEVEN = BigInteger.valueOf(7)

    /** Punto neutro de Ed25519: (0, 1). */
    val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    /** Punto base canónico B de Ed25519 (y = 4/5 mod p, x par). */
    val B: Point by lazy {
        decode(hexToBytes("5866666666666666666666666666666666666666666666666666666666666666"))
    }

    /** Constante SPAKE2 M (BoringSSL `kSpake2M`). */
    val M: Point by lazy {
        decode(hexToBytes("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))
    }

    /** Constante SPAKE2 N (BoringSSL `kSpake2N`). */
    val N: Point by lazy {
        decode(hexToBytes("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))
    }

    data class Point(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger
    ) {
        fun negate(): Point = Point(
            x = if (x.signum() == 0) BigInteger.ZERO else P.subtract(x.mod(P)).mod(P),
            y = y,
            z = z,
            t = if (t.signum() == 0) BigInteger.ZERO else P.subtract(t.mod(P)).mod(P)
        )

        fun toAffine(): Pair<BigInteger, BigInteger> {
            val zInv = z.modInverse(P)
            return x.multiply(zInv).mod(P) to y.multiply(zInv).mod(P)
        }

        fun isIdentity(): Boolean {
            val (ax, ay) = toAffine()
            return ax.signum() == 0 && ay == BigInteger.ONE
        }

        fun isOnCurve(): Boolean {
            val (ax, ay) = toAffine()
            val x2 = ax.multiply(ax).mod(P)
            val y2 = ay.multiply(ay).mod(P)
            val lhs = y2.subtract(x2).mod(P)
            val rhs = BigInteger.ONE.add(D.multiply(x2).mod(P).multiply(y2)).mod(P)
            return lhs == rhs
        }
    }

    /** Suma completa en coordenadas extendidas (RFC 8032 §5.1.4). */
    fun add(p1: Point, p2: Point): Point {
        val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
        val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
        val c = p1.t.multiply(TWO_D).mod(P).multiply(p2.t).mod(P)
        val d = p1.z.shiftLeft(1).multiply(p2.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return Point(
            x = e.multiply(f).mod(P),
            y = g.multiply(h).mod(P),
            z = f.multiply(g).mod(P),
            t = e.multiply(h).mod(P)
        )
    }

    fun subtract(p1: Point, p2: Point): Point = add(p1, p2.negate())

    /** Duplicación dedicada en coordenadas extendidas (RFC 8032 §5.1.4). */
    fun doublePoint(p: Point): Point {
        val a = p.x.multiply(p.x).mod(P)
        val b = p.y.multiply(p.y).mod(P)
        val c = p.z.multiply(p.z).shiftLeft(1).mod(P)
        val d = P.subtract(a).mod(P) // a_curve * A con a_curve = -1
        val xPlusY = p.x.add(p.y).mod(P)
        val e = xPlusY.multiply(xPlusY).subtract(a).subtract(b).mod(P)
        val g = d.add(b).mod(P)
        val f = g.subtract(c).mod(P)
        val h = d.subtract(b).mod(P)
        return Point(
            x = e.multiply(f).mod(P),
            y = g.multiply(h).mod(P),
            z = f.multiply(g).mod(P),
            t = e.multiply(h).mod(P)
        )
    }

    /** Multiplica [point] por un escalar no negativo [scalar]. */
    fun scalarMultiply(point: Point, scalar: BigInteger): Point {
        require(scalar.signum() >= 0) { "Ed25519 scalar must be non-negative" }
        if (scalar.signum() == 0) return IDENTITY
        var res = IDENTITY
        var addend = point
        val bitLen = scalar.bitLength()
        for (bit in 0 until bitLen) {
            if (scalar.testBit(bit)) {
                res = add(res, addend)
            }
            if (bit + 1 < bitLen) {
                addend = doublePoint(addend)
            }
        }
        return res
    }

    /** Codifica un punto Ed25519 en su representación comprimida canónica de 32 bytes (little-endian). */
    fun encode(point: Point): ByteArray {
        val (ax, ay) = point.toAffine()
        val out = toLittleEndian32(ay)
        if (ax.testBit(0)) {
            out[31] = (out[31].toInt() or 0x80).toByte()
        }
        return out
    }

    /**
     * Decodifica un punto Ed25519 comprimido de 32 bytes validando:
     * longitud exacta, coordenada y canónica (< P), existencia de raíz cuadrada en F_p
     * y rechazo de "-0" no canónico para x.
     */
    fun decode(encoded: ByteArray): Point {
        require(encoded.size == 32) { "Expected 32-byte Ed25519 point, got ${encoded.size}" }
        val signBit = (encoded[31].toInt() ushr 7) and 1
        val yBytes = encoded.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = fromLittleEndian(yBytes)
        require(y < P) { "Non-canonical Ed25519 y coordinate" }

        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val v3 = v.modPow(THREE, P)
        val v7 = v.modPow(SEVEN, P)
        val beta = u.multiply(v3).mod(P)
            .multiply(u.multiply(v7).mod(P).modPow(P_MINUS_5_OVER_8, P))
            .mod(P)

        val vx2 = v.multiply(beta).mod(P).multiply(beta).mod(P)
        var x = when {
            vx2 == u -> beta
            vx2 == P.subtract(u).mod(P) -> beta.multiply(SQRT_M1).mod(P)
            else -> throw IllegalArgumentException("Point is not on Ed25519 curve")
        }

        if (x.signum() == 0 && signBit == 1) {
            throw IllegalArgumentException("Non-canonical negative zero x coordinate on Ed25519")
        }
        if (x.testBit(0) != (signBit == 1)) {
            x = P.subtract(x)
        }
        val t = x.multiply(y).mod(P)
        return Point(x, y, BigInteger.ONE, t)
    }

    /** Reduce un arreglo little-endian sin signo módulo el orden del subgrupo primo L. */
    fun reduceScalarModL(littleEndianBytes: ByteArray): BigInteger {
        return fromLittleEndian(littleEndianBytes).mod(L)
    }

    /**
     * Ajusta un escalar `w in [0, L-1]` sumando múltiplos de L (`L`, `2L`, `4L`) hasta que
     * `w % 8 == 0`, preservando `w mod L`. Replica `sc25519_compensate` de BoringSSL para
     * evitar componentes de torsión cuando `M`/`N` no pertenecen al subgrupo primo.
     */
    fun compensatePasswordScalar(scalarModL: BigInteger): BigInteger {
        var w = scalarModL.mod(L)
        if (w.testBit(0)) w = w.add(L)
        if (w.testBit(1)) w = w.add(L.shiftLeft(1))
        if (w.testBit(2)) w = w.add(L.shiftLeft(2))
        return w
    }

    fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size)
        for (i in bytes.indices) {
            be[i] = bytes[bytes.size - 1 - i]
        }
        return BigInteger(1, be)
    }

    fun toLittleEndian32(value: BigInteger): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(32)
        // Copiamos desde el final de `be` hacia el inicio de `out` (little-endian) ignorando posible byte de signo 0x00.
        val srcStart = if (be.size > 1 && be[0].toInt() == 0) 1 else 0
        val len = minOf(32, be.size - srcStart)
        for (i in 0 until len) {
            out[i] = be[be.size - 1 - i]
        }
        return out
    }

    internal fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
