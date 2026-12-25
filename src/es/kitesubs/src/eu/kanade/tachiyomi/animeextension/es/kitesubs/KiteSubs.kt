package eu.kanade.tachiyomi.animeextension.es.kitesubs

import android.util.Log
import androidx.preference.PreferenceScreen
import aniyomi.lib.filenameutils.FilenameUtils
import aniyomi.lib.mediafireextractor.MediaFireExtractor
import aniyomi.lib.mediafireextractor.MediaFireLink
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.megaextractor.MegaLink
import aniyomi.lib.megaextractor.MegaNode
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class KiteSubs :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val projectsUrl = "$baseUrl/proyectos"
    private val rssUrl = "$baseUrl/rss.xml"

    private val preferences by getPreferencesLazy()

    private val showFilename: Boolean
        get() = KiteSubsPreferences.showFilename(preferences)

    private val mediaFire by lazy {
        MediaFireExtractor(client, headers, "https://www.mediafire.com")
    }

    // Maneja tanto MEGA como transfer.it; aquí solo se usa para transfer.it.
    private val mega by lazy { MegaExtractor(client) }

    private val mediaFireHeaders: Headers by lazy {
        headers.newBuilder().set("Referer", "https://www.mediafire.com/").build()
    }

    private val transferHeaders: Headers = Headers.headersOf("Referer", "https://transfer.it/")

    // ============================== Utilidades ==============================
    private fun absoluteUrl(raw: String): String = when {
        raw.startsWith("http") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> "$baseUrl$raw"
        else -> "$baseUrl/$raw"
    }

    // "/series/slug": sin dominio, sin barra final, sin query ni fragmento. Así la misma serie
    // tiene la misma url venga del catálogo (relativa) o del RSS (absoluta, con barra final).
    private fun seriesPath(href: String): String = href.trim()
        .removePrefix(baseUrl)
        .substringBefore('#')
        .substringBefore('?')
        .removeSuffix("/")

    private fun parseDate(pattern: String, raw: String?, utc: Boolean = false): Long {
        if (raw.isNullOrBlank()) return 0L
        // SimpleDateFormat no es seguro entre hilos y los enlaces se resuelven en paralelo.
        val format = SimpleDateFormat(pattern, Locale.US)
        if (utc) format.timeZone = TimeZone.getTimeZone("UTC")
        return format.tryParse(raw.trim())
    }

    private fun isVideoFile(filename: String): Boolean = filename.substringAfterLast('.', "").lowercase(Locale.ROOT) in VIDEO_EXTENSIONS

    private fun paginate(items: List<SAnime>, page: Int): AnimesPage {
        val fromIndex = (page - 1) * PAGE_SIZE
        if (fromIndex >= items.size) return AnimesPage(emptyList(), false)
        val toIndex = minOf(fromIndex + PAGE_SIZE, items.size)
        return AnimesPage(items.subList(fromIndex, toIndex), toIndex < items.size)
    }

    // ============================== Catálogo ==============================
    private data class CatalogEntry(
        val anime: SAnime,
        val projectStatus: String,
        val workType: String,
        val subtitleType: String,
        val searchText: String,
    )

    private fun statusOf(projectStatus: String): Int = when (projectStatus) {
        "activo" -> SAnime.ONGOING
        "concluido" -> SAnime.COMPLETED
        "pausado" -> SAnime.ON_HIATUS
        "cancelado" -> SAnime.CANCELLED
        else -> SAnime.UNKNOWN
    }

    // /proyectos no está paginado: trae el catálogo completo agrupado por estado. Los
    // pausados y cancelados salen sin enlace ("No Disponible"), así que se descartan.
    private fun parseCatalog(document: Document): List<CatalogEntry> = document.select("div[data-project-status]").mapNotNull { card ->
        val link = card.selectFirst("h3 a[href^=/series/]") ?: return@mapNotNull null
        val animeUrl = seriesPath(link.attr("href"))
        val animeTitle = link.text().trim()
        if (animeUrl.isBlank() || animeTitle.isBlank()) return@mapNotNull null

        val projectStatus = card.attr("data-project-status")
        val anime = SAnime.create().apply {
            url = animeUrl
            title = animeTitle
            thumbnail_url = card.selectFirst("img")?.attr("src")?.takeIf { it.isNotBlank() }?.let(::absoluteUrl)
            status = statusOf(projectStatus)
        }

        CatalogEntry(
            anime = anime,
            projectStatus = projectStatus,
            workType = card.attr("data-work-type"),
            subtitleType = card.attr("data-subtitle-type"),
            searchText = card.attr("data-search").ifBlank { animeTitle }.lowercase(Locale.ROOT),
        )
    }

    // Caché de sesión: se pide una sola vez. Si falla se propaga el error (no se cachea vacío).
    private var catalogCache: List<CatalogEntry>? = null

    private suspend fun getCatalog(): List<CatalogEntry> = catalogCache ?: run {
        val document = client.get(projectsUrl, headers).useAsJsoup()
        parseCatalog(document).also { if (it.isNotEmpty()) catalogCache = it }
    }

    // ================================ Popular ================================
    // Populares muestra el catálogo completo, en el orden del sitio (Activos -> Concluidos).
    private val popularPageCache = mutableMapOf<Int, AnimesPage>()

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        popularPageCache[page]?.let { return it }
        return paginate(getCatalog().map { it.anime }, page).also { popularPageCache[page] = it }
    }

    // ================================ Latest ================================
    // Recientes sale del feed RSS: cada item es un lanzamiento, así que una misma serie puede
    // aparecer varias veces. Se deja solo el más reciente de cada una (el feed ya viene
    // ordenado de más nuevo a más viejo). No se cachea: el feed es pequeño y cambia seguido.
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val xml = client.get(rssUrl, headers).use { it.body.string() }

        // Las portadas del feed están en hosts externos (imgur, MyAnimeList) que a veces
        // rechazan la descarga desde la app. Si la serie está en el catálogo se usa la portada
        // alojada en el propio sitio; si no, se deja la del feed.
        val siteCovers = runCatching { getCatalog() }.getOrNull()
            ?.associate { it.anime.url to it.anime.thumbnail_url }
            .orEmpty()
        val animes = parseFeed(xml).onEach { item -> siteCovers[item.url]?.let { item.thumbnail_url = it } }

        return paginate(animes, page)
    }

    private fun parseFeed(xml: String): List<SAnime> {
        val document = Jsoup.parse(xml, rssUrl, Parser.xmlParser())
        val seen = mutableSetOf<String>()

        return document.select("item").mapNotNull { item ->
            val animeUrl = item.selectFirst("link")?.text()?.let(::seriesPath)?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            if (!seen.add(animeUrl)) return@mapNotNull null

            // <category> trae solo el nombre de la serie; <title> le agrega "— Ep. X [calidad]".
            val animeTitle = item.selectFirst("category")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: item.selectFirst("title")?.text()?.substringBefore(" — Ep.")?.trim().orEmpty()
            if (animeTitle.isBlank()) return@mapNotNull null

            SAnime.create().apply {
                url = animeUrl
                title = animeTitle
                thumbnail_url = item.selectFirst("enclosure")?.attr("url")?.takeIf { it.isNotBlank() }
            }
        }
    }

    // =============================== Search ==================================
    // El sitio no tiene buscador propio: se filtra en memoria sobre el catálogo completo.
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val status = filters.firstInstanceOrNull<StatusFilter>()?.selected
        val workType = filters.firstInstanceOrNull<WorkTypeFilter>()?.selected
        val subtitleType = filters.firstInstanceOrNull<SubtitleTypeFilter>()?.selected
        val text = query.trim().lowercase(Locale.ROOT)

        val filtered = getCatalog()
            .filter { entry ->
                (text.isEmpty() || entry.searchText.contains(text)) &&
                    (status == null || entry.projectStatus == status) &&
                    (workType == null || entry.workType == workType) &&
                    (subtitleType == null || entry.subtitleType == subtitleType)
            }
            .map { it.anime }

        return paginate(filtered, page)
    }

    // ============================== Detalles ==============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    // El estado del proyecto no aparece en la ficha, solo en /proyectos: se toma del catálogo.
    private suspend fun fetchDetails(anime: SAnime): SAnime {
        val document = client.get(getAnimeUrl(anime), headers).useAsJsoup()
        applyDetails(anime, document)
        val entry = runCatching { getCatalog() }.getOrNull()?.firstOrNull { it.anime.url == anime.url }
        anime.status = entry?.let { statusOf(it.projectStatus) } ?: SAnime.UNKNOWN
        // Misma portada que en las listas (alojada en el sitio), para que sea consistente.
        entry?.anime?.thumbnail_url?.let { anime.thumbnail_url = it }
        return anime
    }

    private fun applyDetails(anime: SAnime, document: Document): SAnime = anime.apply {
        title = document.selectFirst("h1.series-title")?.text()?.trim().orEmpty()

        // Se prefiere el póster alojado en el sitio; og:image puede apuntar a imgur o MyAnimeList,
        // que a veces rechazan la descarga desde la app, y queda solo como respaldo.
        thumbnail_url = document.selectFirst("img.series-poster-image")?.attr("src")?.takeIf { it.isNotBlank() }?.let(::absoluteUrl)
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }

        val synopsis = document.select("section")
            .firstOrNull { it.selectFirst("h2")?.text()?.trim() == "Sinopsis" }
            ?.selectFirst("p")?.text()?.trim().orEmpty()

        // Ficha técnica (fansub, formato, resolución, vídeo, audio). Se omiten los "N/A".
        val technical = document.select(".version-tech-item").mapNotNull { item ->
            val label = item.selectFirst("span")?.text()?.trim().orEmpty()
            val value = item.selectFirst("strong")?.text()?.trim().orEmpty()
            if (label.isBlank() || value.isBlank() || value.equals("N/A", ignoreCase = true)) null else "$label: $value"
        }

        // Servicios donde está subido el proyecto, según los enlaces de la matriz de episodios;
        // así se ven sin tener que abrir el webview.
        val uploadedTo = document.select("table.episode-matrix td.cell-actions a[href]")
            .mapNotNull { hostLabel(it.attr("href").trim()) }
            .distinct()
            .joinToString(", ")
        val technicalWithHosts = if (uploadedTo.isBlank()) technical else technical + "Subido a: $uploadedTo"

        // El fansub que indica la ficha se muestra también como artista.
        artist = document.select(".version-tech-item")
            .filter { it.selectFirst("span")?.text()?.contains("fansub", ignoreCase = true) == true }
            .mapNotNull { it.selectFirst("strong")?.text()?.trim() }
            .filter { it.isNotBlank() && !it.equals("N/A", ignoreCase = true) }
            .distinct()
            .joinToString(", ")
            .ifBlank { null }

        description = listOf(synopsis, technicalWithHosts.joinToString("\n")).filter { it.isNotBlank() }.joinToString("\n\n")

        // Etiquetas de la cabecera: origen (TV/Blu-Ray/Web), tipo y enfoque del subtítulo.
        genre = document.select(".series-hero-content > div.flex.flex-wrap span")
            .map { it.text().trim() }
            .filter { it.isNotBlank() && !it.startsWith("Español") }
            .distinct()
            .joinToString(", ")
            .ifBlank { null }

        status = SAnime.UNKNOWN
    }

    // Nombre legible del servicio de un enlace (MediaFire, transfer.it, MEGA...); si no es
    // uno conocido se muestra su dominio. Los enlaces que no son web (p. ej. magnet) se omiten.
    private fun hostLabel(href: String): String? {
        val host = href.toHttpUrlOrNull()?.host?.removePrefix("www.")?.lowercase(Locale.ROOT) ?: return null
        return when {
            host.endsWith("mediafire.com") -> "MediaFire"
            host == "transfer.it" || host.endsWith(".transfer.it") -> "transfer.it"
            host.endsWith("mega.nz") || host.endsWith("mega.io") -> "MEGA"
            host.endsWith("drive.google.com") || host.endsWith("docs.google.com") -> "Google Drive"
            else -> host
        }
    }

    // ============================== Episode list ==============================
    // Los episodios están en la "Matriz de Episodios" de la ficha. Cada fila trae uno o más
    // enlaces a MediaFire (archivo o carpeta) o a transfer.it (carpeta). Se resuelven hasta
    // llegar a los archivos de video y el nombre/orden sale del nombre real del archivo,
    // porque la columna "Ep" de la fila puede ser un rango (p. ej. "01-12").
    private enum class Host(val tag: String, val label: String) {
        MEDIAFIRE("mf", "MediaFire"),
        TRANSFER("tr", "transfer.it"),
    }

    // id: quickkey de MediaFire o id de la transferencia; nodeId: nodo dentro de la
    // transferencia (vacío en MediaFire).
    private data class RemoteFile(
        val host: Host,
        val id: String,
        val nodeId: String,
        val filename: String,
        val uploadedAt: Long,
    )

    // Bloqueante: se llama desde Dispatchers.IO.
    private fun resolveLink(href: String): List<RemoteFile> {
        mediaFire.parseLink(href)?.let { return resolveMediaFire(it) }

        val transfer = mega.parseLink(href) as? MegaLink.Folder
        if (transfer != null && transfer.isTransfer) return resolveTransfer(transfer)

        Log.w(name, "Enlace no soportado: $href")
        return emptyList()
    }

    private fun resolveMediaFire(link: MediaFireLink): List<RemoteFile> = when (link) {
        is MediaFireLink.Folder -> runCatching { mediaFire.listFiles(link.key) }
            .onFailure { Log.e(name, "No se pudo listar la carpeta de MediaFire ${link.key}", it) }
            .getOrElse { emptyList() }
            .filter { isVideoFile(it.filename) }
            .map {
                // MediaFire entrega la fecha como "yyyy-MM-dd HH:mm:ss" en UTC.
                RemoteFile(Host.MEDIAFIRE, it.quickkey, "", it.filename, parseDate("yyyy-MM-dd HH:mm:ss", it.created, utc = true))
            }

        is MediaFireLink.File -> {
            val filename = link.filename ?: runCatching { mediaFire.resolveFileName(link.quickkey, hint = null) }.getOrNull()
            if (filename.isNullOrBlank()) emptyList() else listOf(RemoteFile(Host.MEDIAFIRE, link.quickkey, "", filename, 0L))
        }
    }

    private fun resolveTransfer(link: MegaLink.Folder): List<RemoteFile> = runCatching { mega.listFolder(link) }
        .onFailure { Log.e(name, "No se pudo listar la transferencia ${link.handle}", it) }
        .getOrElse { emptyList() }
        // La transferencia viene aplanada (r=1): basta con descartar las carpetas.
        .filter { !it.isFolder && (link.subFileHandle == null || it.handle == link.subFileHandle) }
        .map { RemoteFile(Host.TRANSFER, link.handle, it.handle, it.name, it.timestamp) }

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val document = client.get(getAnimeUrl(anime), headers).useAsJsoup()

        // Cada fila: fecha de publicación (dd/MM/yy) y sus enlaces de descarga.
        val rows = document.select("table.episode-matrix tbody tr").map { row ->
            val date = parseDate("dd/MM/yy", row.selectFirst("td.cell-date")?.text())
            val links = row.select("td.cell-actions a[href]").map { it.attr("href").trim() }.filter { it.isNotBlank() }
            date to links
        }
        if (rows.all { it.second.isEmpty() }) return emptyList()

        val files = coroutineScope {
            rows.flatMap { (date, links) ->
                links.map { href -> async(Dispatchers.IO) { resolveLink(href).map { it to date } } }
            }.awaitAll().flatten()
        }
            // Si el mismo archivo aparece en varias filas o espejos, se deja el primero.
            .distinctBy { (file, _) -> file.filename.lowercase(Locale.ROOT) }

        // Si ningún enlace se pudo resolver (fallo de red, ver Logcat) no se devuelve nada y
        // se puede reintentar en la próxima consulta.
        if (files.isEmpty()) return emptyList()

        val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(files, { it.first.filename }, showFilename)

        // Solo si hay un único archivo sin clasificar, se usa el tipo que declara el catálogo (salvo que sea serie).
        val label = if (showFilename || sorted.count { it.display.isUnknown } != 1) {
            null
        } else {
            runCatching { getCatalog() }.getOrNull()?.firstOrNull { it.anime.url == anime.url }?.workType
                ?.takeUnless { it.isBlank() || it == "Serie" || it == "TVShort" }
        }

        return sorted
            .map { seasoned ->
                val (file, rowDate) = seasoned.item
                SEpisode.create().apply {
                    url = listOf(file.host.tag, file.id, file.nodeId, file.filename).joinToString(SEP)
                    name = label?.takeIf { seasoned.display.isUnknown } ?: seasoned.display.name
                    episode_number = seasoned.display.episodeNumber
                    // Se prefiere la fecha de la fila (la de publicación); si no hay, la del archivo.
                    date_upload = if (rowDate > 0L) rowDate else file.uploadedAt
                }
            }
    }

    // ============================== Hosters / Video list ==============================
    // Cada episodio es un archivo, así que hay un único hoster. La URL directa caduca, por
    // eso se resuelve recién al abrir el hoster y no al listar los episodios.
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split(SEP, limit = 4)
        if (parts.size < 4) return emptyList()
        val (tag, id, nodeId, filename) = parts
        val host = Host.values().firstOrNull { it.tag == tag } ?: return emptyList()

        return listOf(
            Hoster(
                hosterUrl = if (nodeId.isEmpty()) id else "$id$SEP$nodeId",
                hosterName = host.label,
                internalData = filename,
            ),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val filename = hoster.internalData
        if (hoster.hosterUrl.isBlank() || filename.isBlank()) return emptyList()
        val title = filename.substringBeforeLast('.')

        return withContext(Dispatchers.IO) {
            when (hoster.hosterName) {
                Host.MEDIAFIRE.label -> listOf(
                    Video(
                        videoUrl = mediaFire.resolveDirectVideoUrl(hoster.hosterUrl, filename),
                        videoTitle = title,
                        headers = mediaFireHeaders,
                    ),
                )

                Host.TRANSFER.label -> transferVideos(hoster.hosterUrl, filename, title)

                else -> emptyList()
            }
        }
    }

    // La librería de MEGA solo necesita el id de la transferencia, el nodo y el nombre para
    // pedir la URL final (temporal, ya descifrada y con soporte de Range).
    private fun transferVideos(hosterUrl: String, filename: String, title: String): List<Video> {
        val parts = hosterUrl.split(SEP, limit = 2)
        if (parts.size < 2) return emptyList()

        val node = MegaNode(
            handle = parts[1],
            parentHandle = null,
            isFolder = false,
            name = filename,
            size = 0L,
            timestamp = 0L,
            fileKey = null,
            folderKey = null,
            transferHandle = parts[0],
        )

        return mega.videoFromNode(node).map { video ->
            Video(videoUrl = video.videoUrl, videoTitle = title, headers = transferHeaders)
        }
    }

    // ============================== Filtros ==============================
    override fun getFilterList() = AnimeFilterList(
        StatusFilter(),
        WorkTypeFilter(),
        SubtitleTypeFilter(),
    )

    // ============================== Preferencias ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addSwitchPreference(
            key = KiteSubsPreferences.PREF_SHOW_FILENAME,
            title = "Mostrar nombre real del archivo",
            summary = "Muestra el nombre real del archivo en lugar de \"Episodio X\".",
            default = false,
        )
    }

    companion object {
        private const val PAGE_SIZE = 30
        private const val SEP = "::"
        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "flv", "wmv", "ts", "m2ts")
    }
}
