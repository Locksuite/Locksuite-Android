package com.ejemplo.locksuite.util

/**
 * Convierte un nombre cualquiera (un paquete, un dominio) en una clave válida de la base.
 *
 * 30/12/2026 (B.173): solo se cambiaba el punto. Los dominios de la auditoría salen de consultas
 * DNS y ahí puede venir cualquier byte; con UNA clave inválida la base rechaza la escritura ENTERA
 * y el celular dejaba de publicar su estado al panel, sin que se notara en ningún lado.
 *
 * Los nombres normales dan lo mismo que antes, y el nombre verdadero siempre viaja aparte, en el
 * contenido (`domain`, `packageName`).
 */
internal fun firebaseKey(name: String): String {
    if (name.isEmpty()) return "_"
    return buildString(name.length) {
        for (c in name) append(if (c in ".#$[]/" || c.code < 32 || c.code == 127) '_' else c)
    }
}
