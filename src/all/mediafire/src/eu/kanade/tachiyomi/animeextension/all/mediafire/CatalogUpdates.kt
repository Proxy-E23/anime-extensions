package eu.kanade.tachiyomi.animeextension.all.mediafire

import aniyomi.lib.mediafireextractor.MediaFireExtractor

/**
 * Compara una carpeta con lo que hay guardado en caché sin leer el contenido de las
 * carpetas ya conocidas. Es bloqueante: no se llama desde el hilo principal.
 */
internal class CatalogUpdates(private val extractor: MediaFireExtractor, private val isVideo: (String) -> Boolean) {

    /** true si apareció o desapareció una subcarpeta, o un video suelto entre subcarpetas. */
    fun changed(key: String, items: List<MediaFirePreferences.CachedAnime>): Boolean {
        val known = items.map { it.url.split("::")[1] }.toSet()
        val found = mutableSetOf<String>()
        collect(key, known, found, 0)
        return found != known
    }

    private fun collect(key: String, known: Set<String>, found: MutableSet<String>, depth: Int) {
        if (depth > 10) return
        val subFolders = extractor.listSubFolders(key)
        if (subFolders.isEmpty()) {
            // Solo se leen los archivos de una carpeta que no se conocía.
            if (key in known || extractor.listFiles(key).any { isVideo(it.filename) }) found += key
            return
        }
        found += extractor.listFiles(key).filter { isVideo(it.filename) }.map { it.quickkey }
        subFolders.forEach { collect(it.key, known, found, depth + 1) }
    }
}
