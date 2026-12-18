package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

/**
 * Decoder mínimo de bencoding: solo lo necesario para leer la lista de archivos de un .torrent.
 *
 * Tipos devueltos: enteros como Long, cadenas como ByteArray, listas como List y diccionarios como
 * Map con las claves ya convertidas a String (en un .torrent siempre son ASCII).
 */
internal class BencodeDecoder(private val data: ByteArray) {
    private var pos = 0

    fun decode(): Any = when (data[pos].toInt().toChar()) {
        'i' -> decodeInt()
        'l' -> decodeList()
        'd' -> decodeDict()
        else -> decodeString()
    }

    private fun decodeInt(): Long {
        pos++ // skip 'i'
        val end = indexOf('e'.code.toByte())
        val value = String(data, pos, end - pos, Charsets.US_ASCII).toLong()
        pos = end + 1
        return value
    }

    private fun decodeString(): ByteArray {
        val colon = indexOf(':'.code.toByte())
        val length = String(data, pos, colon - pos, Charsets.US_ASCII).toInt()
        val start = colon + 1
        val result = data.copyOfRange(start, start + length)
        pos = start + length
        return result
    }

    private fun decodeList(): List<Any> {
        pos++ // skip 'l'
        val result = mutableListOf<Any>()
        while (data[pos].toInt().toChar() != 'e') {
            result.add(decode())
        }
        pos++ // skip 'e'
        return result
    }

    private fun decodeDict(): Map<String, Any> {
        pos++ // skip 'd'
        val result = LinkedHashMap<String, Any>()
        while (data[pos].toInt().toChar() != 'e') {
            val key = decodeString().toString(Charsets.UTF_8)
            val value = decode()
            // Si una clave se repite (torrent corrupto) se conserva la primera.
            result.putIfAbsent(key, value)
        }
        pos++ // skip 'e'
        return result
    }

    private fun indexOf(target: Byte): Int {
        var i = pos
        while (data[i] != target) i++
        return i
    }
}

/**
 * Nombres de archivo de un .torrent en el orden real de info.files (Nyaa los muestra en orden
 * alfabético en su HTML). Un torrent de un solo archivo devuelve solo su nombre.
 * Devuelve null si el contenido no tiene la estructura de un .torrent; si está corrupto, el
 * decoder lanza una excepción que debe capturar quien lo llama.
 */
@Suppress("UNCHECKED_CAST")
internal fun torrentFileNames(torrentBytes: ByteArray): List<String>? {
    val decoded = BencodeDecoder(torrentBytes).decode() as? Map<String, Any> ?: return null
    val info = decoded["info"] as? Map<String, Any> ?: return null

    if (info.containsKey("files")) {
        val files = info["files"] as? List<Any> ?: return null
        return files.mapNotNull { fileEntry ->
            val fileDict = fileEntry as? Map<String, Any> ?: return@mapNotNull null
            val pathList = fileDict["path"] as? List<Any> ?: return@mapNotNull null
            pathList.mapNotNull { (it as? ByteArray)?.toString(Charsets.UTF_8) }.lastOrNull()
        }
    }

    val name = (info["name"] as? ByteArray)?.toString(Charsets.UTF_8) ?: return null
    return listOf(name)
}
