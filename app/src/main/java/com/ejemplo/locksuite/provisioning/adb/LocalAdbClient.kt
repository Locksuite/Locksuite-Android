package com.ejemplo.locksuite.provisioning.adb

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

class LocalAdbClient(
    private val context: Context? = null,
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT
) {

    fun interface Listener {
        fun onAuthorizationPromptShown()
    }

    suspend fun executeShell(
        command: String,
        connectTimeoutMs: Int = 3_000,
        authTimeoutMs: Int = 60_000,
        commandTimeoutMs: Int = 30_000,
        listener: Listener? = null
    ): String = executeShellInternal(
        command = command,
        requireTls = false,
        connectTimeoutMs = connectTimeoutMs,
        authTimeoutMs = authTimeoutMs,
        commandTimeoutMs = commandTimeoutMs,
        listener = listener
    )

    /**
     * Ejecuta [command] exigiendo la actualización `A_STLS` a TLS 1.3 propia de Depuración inalámbrica.
     */
    suspend fun executeShellOverTls(
        command: String,
        connectTimeoutMs: Int = 4_000,
        authTimeoutMs: Int = 20_000,
        commandTimeoutMs: Int = 30_000
    ): String = executeShellInternal(
        command = command,
        requireTls = true,
        connectTimeoutMs = connectTimeoutMs,
        authTimeoutMs = authTimeoutMs,
        commandTimeoutMs = commandTimeoutMs,
        listener = null
    )

    private suspend fun executeShellInternal(
        command: String,
        requireTls: Boolean,
        connectTimeoutMs: Int,
        authTimeoutMs: Int,
        commandTimeoutMs: Int,
        listener: Listener?
    ): String = withContext(Dispatchers.IO) {
        val ctx = checkNotNull(context) { "LocalAdbClient requiere Context para cargar AdbAuthKey" }
        val authKey = AdbAuthKey.loadOrCreate(ctx)
        executeShellWithKey(
            authKey = authKey,
            command = command,
            requireTls = requireTls,
            connectTimeoutMs = connectTimeoutMs,
            authTimeoutMs = authTimeoutMs,
            commandTimeoutMs = commandTimeoutMs,
            listener = listener
        )
    }

    @Throws(IOException::class)
    internal fun executeShellWithKey(
        authKey: AdbAuthKey,
        command: String,
        requireTls: Boolean = false,
        connectTimeoutMs: Int = 3_000,
        authTimeoutMs: Int = 60_000,
        commandTimeoutMs: Int = 30_000,
        listener: Listener? = null
    ): String {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = authTimeoutMs

            var tlsSession: Closeable? = null
            val plainStream = AdbFrameStream(socket.getInputStream(), socket.getOutputStream())
            try {
                val (activeStream, openedTls) = handshake(
                    initialStream = plainStream,
                    socket = socket,
                    authKey = authKey,
                    authTimeoutMs = authTimeoutMs,
                    requireTls = requireTls,
                    listener = listener
                )
                tlsSession = openedTls
                socket.soTimeout = commandTimeoutMs
                return runShellStream(activeStream, command)
            } finally {
                try {
                    tlsSession?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun handshake(
        initialStream: AdbFrameStream,
        socket: Socket,
        authKey: AdbAuthKey,
        authTimeoutMs: Int,
        requireTls: Boolean,
        listener: Listener?
    ): Pair<AdbFrameStream, Closeable?> {
        var stream = initialStream
        var tlsSession: AdbTlsChannel.TlsSession? = null

        stream.writeFrame(
            AdbProtocol.A_CNXN,
            AdbProtocol.VERSION,
            AdbProtocol.MAX_DATA,
            AdbProtocol.CONNECT_PAYLOAD
        )

        var sentSignature = false
        var sentPublicKey = false

        while (true) {
            val frame = stream.readFrame()
            when (frame.command) {
                AdbProtocol.A_CNXN -> {
                    if (requireTls && tlsSession == null) {
                        throw IOException("El demonio ADB aceptó conexión sin negociar TLS.")
                    }
                    return stream to tlsSession
                }
                AdbProtocol.A_STLS -> {
                    if (tlsSession != null) {
                        throw IOException("Trama A_STLS duplicada durante el handshake ADB.")
                    }
                    stream.writeFrame(
                        AdbProtocol.A_STLS,
                        AdbProtocol.STLS_VERSION,
                        0
                    )
                    val openedTls = AdbTlsChannel.handshake(
                        socket = socket,
                        authKey = authKey,
                        exportKeyingMaterialLabel = null
                    )
                    tlsSession = openedTls
                    stream = AdbFrameStream(openedTls.inputStream, openedTls.outputStream)
                }
                AdbProtocol.A_AUTH -> {
                    if (requireTls) {
                        throw IOException("El puerto ADB solicitó AUTH clásico en lugar de TLS.")
                    }
                    if (frame.arg0 != AdbProtocol.AUTH_TOKEN) {
                        throw IOException("Tipo de desafío ADB AUTH inesperado: ${frame.arg0}")
                    }
                    when {
                        !sentSignature -> {
                            sentSignature = true
                            val sig = authKey.sign(frame.payload)
                            stream.writeFrame(
                                AdbProtocol.A_AUTH,
                                AdbProtocol.AUTH_SIGNATURE,
                                0,
                                sig
                            )
                        }
                        !sentPublicKey -> {
                            sentPublicKey = true
                            listener?.onAuthorizationPromptShown()
                            socket.soTimeout = authTimeoutMs
                            stream.writeFrame(
                                AdbProtocol.A_AUTH,
                                AdbProtocol.AUTH_RSAPUBLICKEY,
                                0,
                                authKey.encodePublicKey()
                            )
                        }
                        else -> {
                            throw IOException(
                                "El demonio ADB rechazó la clave pública RSA tras enviarla."
                            )
                        }
                    }
                }
                else -> {
                    throw IOException(
                        "Trama inesperada durante el handshake ADB: ${AdbProtocol.commandName(frame.command)}"
                    )
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun runShellStream(stream: AdbFrameStream, command: String): String {
        val localId = 1
        val openPayload = "shell:$command\u0000".toByteArray(StandardCharsets.UTF_8)
        stream.writeFrame(AdbProtocol.A_OPEN, localId, 0, openPayload)

        var remoteId = 0
        val out = ByteArrayOutputStream()

        while (true) {
            val frame = stream.readFrame()
            when (frame.command) {
                AdbProtocol.A_OKAY -> {
                    if (remoteId == 0) {
                        remoteId = frame.arg0
                    }
                }
                AdbProtocol.A_WRTE -> {
                    if (remoteId == 0) {
                        remoteId = frame.arg0
                    }
                    out.write(frame.payload)
                    stream.writeFrame(AdbProtocol.A_OKAY, localId, remoteId)
                }
                AdbProtocol.A_CLSE -> {
                    if (remoteId != 0) {
                        try {
                            stream.writeFrame(AdbProtocol.A_CLSE, localId, remoteId)
                        } catch (_: Exception) {
                        }
                    }
                    return out.toString(StandardCharsets.UTF_8.name())
                }
                else -> {
                    // Ignorar otras tramas mientras corre el comando
                }
            }
        }
    }

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 5555
    }
}
