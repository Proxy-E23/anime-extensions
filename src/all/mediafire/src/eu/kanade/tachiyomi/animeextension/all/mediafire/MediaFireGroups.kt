package eu.kanade.tachiyomi.animeextension.all.mediafire

import aniyomi.lib.filenameutils.FansubUtils
import aniyomi.lib.mediafireextractor.MediaFireExtractor
import aniyomi.lib.mediafireextractor.MediaFireFolderEntry
import aniyomi.lib.mediafireextractor.MediaFireLink
import java.util.concurrent.ConcurrentHashMap

/** Lee de MediaFire los archivos de un grupo. Es bloqueante: se llama desde Dispatchers.IO. */
class MediaFireGroups(
    private val extractor: MediaFireExtractor,
    val store: GroupStore,
    private val isVideo: (String) -> Boolean,
    private val fileName: (MediaFireLink.File) -> String,
) {

    class GroupFile(val file: MediaFireFolderEntry, val fansub: String?, val source: String)

    private val sources = ConcurrentHashMap<String, String>()

    /** Enlace del que salió un archivo en la última lectura. */
    fun sourceOf(quickkey: String): String? = sources[quickkey]

    /** Videos de todos los enlaces, sin repetir archivos; el fansub se detecta por enlace. */
    fun files(id: String): List<GroupFile> = store.links(id)
        .flatMap { url ->
            val files = filesOf(url)
            val fansub = FansubUtils.detect(files.map { it.filename })
            files.map { GroupFile(it, fansub, url) }
        }
        .distinctBy { it.file.quickkey }
        .onEach { sources[it.file.quickkey] = it.source }

    private fun filesOf(url: String): List<MediaFireFolderEntry> = when (val link = extractor.parseLink(url)) {
        is MediaFireLink.File -> listOf(MediaFireFolderEntry(link.quickkey, fileName(link), ""))
        is MediaFireLink.Folder -> if (extractor.isFolderMissing(link.key)) emptyList() else walk(link.key, 0)
        null -> emptyList()
    }

    fun walk(key: String, depth: Int): List<MediaFireFolderEntry> {
        if (depth > 10) return emptyList()
        return extractor.listFiles(key).filter { isVideo(it.filename) } +
            extractor.listSubFolders(key).flatMap { walk(it.key, depth + 1) }
    }
}
