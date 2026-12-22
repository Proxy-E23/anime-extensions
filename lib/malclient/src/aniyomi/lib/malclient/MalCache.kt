package aniyomi.lib.malclient

import keiyoushi.utils.applicationContext
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Caché en disco (texto con gzip) de los datos de MAL: detalles de cada anime y resultados de la
 * búsqueda automática. Vive en el `cacheDir` de la app, así que todas las extensiones que usan
 * esta lib la comparten: si una ya resolvió un anime, las demás lo encuentran sin pedirlo otra vez.
 *
 * Si algo falla al leer o escribir se actúa como si no hubiera caché. Se conservan como máximo
 * [MAX_FILES] archivos y, al pasarse, se borran los menos usados recientemente.
 */
class MalCache(private val dir: File) {
    class Stored(val savedAt: Long, val payload: String)

    init {
        dir.mkdirs()
    }

    // Solo nombres simples: evita rutas raras si algún día llega una clave inesperada.
    private fun fileFor(kind: String, key: String): File? = if (nameRegex.matches(kind) && nameRegex.matches(key)) File(dir, "$kind.$key.gz") else null

    fun read(kind: String, key: String): Stored? = try {
        fileFor(kind, key)?.takeIf { it.exists() }?.let { file ->
            file.setLastModified(System.currentTimeMillis()) // los más usados se conservan (LRU)
            val text = GZIPInputStream(file.inputStream()).bufferedReader().use { it.readText() }
            val savedAt = text.substringBefore(SEPARATOR).toLongOrNull()
            if (savedAt == null || !text.contains(SEPARATOR)) null else Stored(savedAt, text.substringAfter(SEPARATOR))
        }
    } catch (e: Exception) {
        null
    }

    /** Escribe en un archivo temporal y lo renombra, porque varias extensiones pueden escribir a la vez. */
    fun write(kind: String, key: String, payload: String, now: Long = System.currentTimeMillis()) {
        try {
            val file = fileFor(kind, key) ?: return
            val temp = File(dir, "${file.name}.${Thread.currentThread().id}.tmp")
            GZIPOutputStream(temp.outputStream()).bufferedWriter().use { it.write("$now$SEPARATOR$payload") }
            if (!temp.renameTo(file)) temp.delete()
            prune()
        } catch (e: Exception) {
            // sin caché, el dato se vuelve a pedir
        }
    }

    @Synchronized
    private fun prune() {
        val files = dir.listFiles { file -> file.name.endsWith(".gz") } ?: return
        if (files.size <= MAX_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
    }

    companion object {
        private const val SEPARATOR = "\u001F"
        private const val MAX_FILES = 600
        private const val DIR_NAME = "malclient_v1"
        private val nameRegex = Regex("""[A-Za-z0-9_-]+""")

        val shared: MalCache by lazy { MalCache(File(applicationContext.cacheDir, DIR_NAME)) }
    }
}
