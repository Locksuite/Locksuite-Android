package com.ejemplo.locksuite.util

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Leer y escribir los archivos que se eligen con el selector del sistema (respaldos, catálogos).
 *
 * 30/12/2026 (B.173): cada pantalla lo hacía por su cuenta y con tres descuidos:
 *  - leían el archivo entero sin mirar el tamaño. El selector deja elegir cualquier cosa: con un
 *    video de 2 GB la memoria se agota y Android cierra LockSuite, con el filtrado adentro (la
 *    VPN corre en este mismo proceso);
 *  - si el sistema no podía abrir el destino, avisaban «exportado con éxito» sin escribir nada;
 *  - el texto a exportar se guardaba en el estado de la pantalla, que Android pasa entre procesos
 *    con un tope de 1 MB: con un catálogo grande la app se cerraba al abrir el selector.
 */
object SafFiles {

    const val MAX_TEXT_BYTES = 5 * 1024 * 1024

    private const val PENDING_EXPORT = "pending_export.tmp"

    /** Lee hasta [maxBytes]; si hay más, lanza una excepción con un mensaje para mostrar. */
    @Throws(IOException::class)
    fun readBounded(input: InputStream, maxBytes: Int = MAX_TEXT_BYTES): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("El archivo es demasiado grande (máximo ${maxBytes / (1024 * 1024)} MB). ¿Es el archivo correcto?")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Throws(IOException::class)
    fun readBytes(context: Context, uri: Uri, maxBytes: Int = MAX_TEXT_BYTES): ByteArray {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("No se pudo abrir el archivo elegido.")
        return input.use { readBounded(it, maxBytes) }
    }

    /** Reemplaza el contenido del archivo elegido. Si no se pudo escribir, lanza: nunca "éxito" en falso. */
    @Throws(IOException::class)
    fun writeText(context: Context, uri: Uri, text: String) {
        // "wt" vacía el archivo antes de escribir: si se elige uno que ya existía y era más largo,
        // no quedan pedazos del viejo al final. Hay proveedores que no lo aceptan: ahí va el común.
        val output = try {
            context.contentResolver.openOutputStream(uri, "wt")
        } catch (_: Exception) {
            null
        } ?: context.contentResolver.openOutputStream(uri)
            ?: throw IOException("No se pudo abrir el archivo de destino.")
        output.use { it.write(text.toByteArray(Charsets.UTF_8)) }
    }

    /**
     * Guarda lo que se va a exportar mientras la persona elige dónde. Va a un archivo privado y no
     * al estado de la pantalla: aguanta cualquier tamaño y también que Android cierre la app en el
     * medio.
     */
    @Throws(IOException::class)
    fun stashPendingExport(context: Context, text: String) {
        File(context.cacheDir, PENDING_EXPORT).writeText(text, Charsets.UTF_8)
    }

    /** Lo guardado con [stashPendingExport], una sola vez. `null` si no quedó nada. */
    fun takePendingExport(context: Context): String? {
        val file = File(context.cacheDir, PENDING_EXPORT)
        return try {
            if (!file.isFile) null else file.readText(Charsets.UTF_8).takeIf { it.isNotEmpty() }
        } catch (_: IOException) {
            null
        } finally {
            file.delete()
        }
    }
}
