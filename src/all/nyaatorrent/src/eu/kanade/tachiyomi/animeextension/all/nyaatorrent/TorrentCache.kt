package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Caché en disco (texto comprimido con gzip) de lo que no cambia nunca: la página de un torrent,
 * el orden real de sus archivos y los datos de MyAnimeList. Si algo falla al leer o escribir, se
 * actúa como si no hubiera caché y el dato simplemente se vuelve a pedir.
 *
 * Se conservan como máximo [MAX_FILES] archivos; al pasarse se borran los menos usados recientemente.
 */
internal class TorrentCache(private val dir: File) {
    init {
        dir.mkdirs()
    }

    // Solo IDs numéricos: evita nombres de archivo raros si la URL no tiene el formato esperado.
    private fun fileFor(id: String, kind: String): File? = if (id.isNotEmpty() && id.all { it.isDigit() }) {
        File(dir, "$id.$kind.gz")
    } else {
        null
    }

    fun read(id: String, kind: String): String? = try {
        fileFor(id, kind)?.takeIf { it.exists() }?.let { file ->
            file.setLastModified(System.currentTimeMillis()) // los más usados se conservan (LRU)
            GZIPInputStream(file.inputStream()).bufferedReader().use { it.readText() }
        }
    } catch (e: Exception) {
        null
    }

    fun write(id: String, kind: String, content: String) {
        try {
            val file = fileFor(id, kind) ?: return
            GZIPOutputStream(file.outputStream()).bufferedWriter().use { it.write(content) }
            prune()
        } catch (e: Exception) {
            // sin caché, el dato se vuelve a pedir
        }
    }

    private fun prune() {
        val files = dir.listFiles() ?: return
        if (files.size <= MAX_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
    }

    fun readRealOrder(torrentId: String): List<String>? = read(torrentId, "order")
        ?.split(SEPARATOR)
        ?.takeIf { it.isNotEmpty() && it.first().isNotEmpty() }

    fun writeRealOrder(torrentId: String, order: List<String>) {
        if (order.isNotEmpty()) write(torrentId, "order", order.joinToString(SEPARATOR))
    }

    companion object {
        // Separa valores dentro de un mismo archivo (nombres de archivo, fecha + JSON de MAL...).
        const val SEPARATOR = "\u001F"

        private const val MAX_FILES = 400
    }
}
