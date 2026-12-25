package eu.kanade.tachiyomi.animeextension.es.dantaliansubs

import android.app.Application
import androidx.preference.PreferenceScreen
import aniyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import aniyomi.lib.filenameutils.FilenameUtils
import aniyomi.lib.googledriveextractor.GoogleDriveExtractor
import aniyomi.lib.googledrivescraper.GoogleDriveScraper
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Source
abstract class DantalianSubs :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    // El challenge de Cloudflare aparece en todo el sitio, no solo en un CDN de video
    // puntual (los videos viven en Google Drive), así que el interceptor va en el client
    // principal. CloudflareInterceptor toca clases de android.webkit, que no existen en
    // el Inspector (corre en JVM pura); configureClient solo se ejecuta al crear el client
    // en la primera petición real, no al construir la fuente.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(CloudflareInterceptor(network.client))

    private val preferences by getPreferencesLazy()

    private val showFilename: Boolean
        get() = DantalianSubsPreferences.showFilename(preferences)

    private val animeListUrl = "$baseUrl/anime/"

    private val gdScraper by lazy { GoogleDriveScraper(client, headers) }
    private val gdExtractor by lazy { GoogleDriveExtractor(client, headers) }

    // El "anime" es siempre la página de la serie. El sitio es WordPress con el plugin
    // Ultimate Post: /anime/ trae dos grids fijos en la misma página ("Anime en progreso"
    // y "Anime finalizado"), sin paginación real. Se usa "en progreso" como Recientes y
    // "finalizado" como Populares, ya que el sitio no expone un orden por fecha.

    // ============================ Caché de portadas ============================
    // Portadas guardadas en SharedPreferences para que sobrevivan al cierre de la app.
    // Se actualizan al abrir la serie (detalles) y se usan primero al construir
    // el listado en Populares/Recientes.
    private val thumbnailPrefs by lazy {
        Injekt.get<Application>().getSharedPreferences("source_${id}_thumbnails", 0x0000)
    }

    private fun getCachedThumbnail(url: String): String? = thumbnailPrefs.getString(url, null)?.ifBlank { null }

    private fun cacheThumbnail(url: String, thumbnailUrl: String) {
        thumbnailPrefs.edit().putString(url, thumbnailUrl).apply()
    }

    // ============================ Caché de sesión ============================
    // Todo lo demás se cachea solo en memoria y se pierde al cerrar la app, evitando
    // repetir peticiones dentro de la misma sesión sin arrastrar datos viejos entre sesiones.
    private var popularCache: List<SAnime>? = null
    private var latestCache: List<SAnime>? = null
    private val episodesCache = mutableMapOf<String, List<SEpisode>>()
    private val animePageCache = mutableMapOf<String, Document>()

    // Evita descargar la página de la serie dos veces: detalles y episodios se piden
    // por separado, pero ambos usan el mismo Document.
    private suspend fun fetchAnimePageDocument(anime: SAnime): Document = animePageCache.getOrPut(anime.url) {
        client.get(getAnimeUrl(anime), headers).useAsJsoup()
    }

    private suspend fun fetchAnimeListDocument(): Document = client.get(animeListUrl, headers).useAsJsoup()

    // ============================== Popular =================================
    // Sección "Anime finalizado".

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val all = popularCache ?: parseFinishedSection(fetchAnimeListDocument()).also { popularCache = it }
        return AnimesPage(all, false)
    }

    private fun parseFinishedSection(document: Document): List<SAnime> {
        val heading = document.select("h2:matchesOwn((?i)anime finalizado)").firstOrNull()
        val container = heading?.nextElementSiblings()?.firstOrNull { it.selectFirst(".ultp-block-item") != null }
            ?: return emptyList()
        return container.select(".ultp-block-item").mapNotNull { animeFromGridItem(it) }
    }

    // =============================== Latest =================================
    // Sección "Anime en progreso".

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val all = latestCache ?: parseInProgressSection(fetchAnimeListDocument()).also { latestCache = it }
        return AnimesPage(all, false)
    }

    private fun parseInProgressSection(document: Document): List<SAnime> {
        val heading = document.select("h2:matchesOwn((?i)anime en progreso)").firstOrNull()
        val container = heading?.nextElementSiblings()?.firstOrNull { it.selectFirst(".ultp-block-item") != null }
            ?: return emptyList()
        return container.select(".ultp-block-item").mapNotNull { animeFromGridItem(it) }
    }

    // Cada item de grid (Ultimate Post) trae link, título y miniatura de catálogo.
    // La miniatura cacheada, si existe, prevalece sobre la del catálogo: en las páginas
    // de serie la imagen suele ser de mejor calidad.
    private fun animeFromGridItem(element: Element): SAnime? {
        val link = element.selectFirst(".ultp-block-title a") ?: return null
        val url = link.attr("href").removePrefix(baseUrl)
        if (url.isBlank()) return null

        return SAnime.create().apply {
            this.url = url
            title = link.text().trim()
            thumbnail_url = getCachedThumbnail(url)
                ?: element.selectFirst(".ultp-block-image-content, .ultp-block-image img")?.attr("data-src")
                    ?.ifBlank { null }
        }
    }

    // =============================== Search ==================================
    // El sitio no tiene buscador propio útil para scraping; se filtra en memoria sobre
    // el catálogo combinado (finalizado + en progreso).

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val document = fetchAnimeListDocument()
        val all = (parseFinishedSection(document) + parseInProgressSection(document)).distinctBy { it.url }
        val filtered = if (query.isBlank()) all else all.filter { it.title.contains(query, ignoreCase = true) }
        return AnimesPage(filtered, false)
    }

    // ======================= Anime Details / Episodes =========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = fetchAnimePageDocument(anime)
        return SAnimeUpdate(
            anime = if (fetchDetails) applyDetails(anime, document) else anime,
            episodes = if (fetchEpisodes) fetchEpisodeList(anime, document) else episodes,
        )
    }

    // Además de llenar los datos, cachea la portada de forma persistente
    // usando la url del anime.
    private fun applyDetails(anime: SAnime, document: Document): SAnime = anime.apply {
        title = document.selectFirst("h1.page-title")?.text()?.trim() ?: ""
        thumbnail_url = document.selectFirst("figure.wp-block-image img")?.attr("data-src")?.ifBlank { null }

        // El primer <p> del contenido trae la ficha técnica (Fuente/Estado/Episodios/
        // Codec/Resolución). Jsoup .text() normaliza los <br> como espacios, así que las
        // regex cortan en la siguiente etiqueta conocida en vez de en salto de línea.
        val plainInfo = document.selectFirst(".entry-content p")?.text().orEmpty()
        val estadoValue = REGEX_ESTADO.find(plainInfo)?.groupValues?.get(1)?.trim()
        val episodios = REGEX_EPISODIOS.find(plainInfo)?.groupValues?.get(1)?.trim()
        val codec = REGEX_CODEC.find(plainInfo)?.groupValues?.get(1)?.trim()
        val resolucion = REGEX_RESOLUCION.find(plainInfo)?.groupValues?.get(1)?.trim()

        status = when {
            estadoValue?.contains("finalizado", ignoreCase = true) == true -> SAnime.COMPLETED
            estadoValue?.contains("progreso", ignoreCase = true) == true ||
                estadoValue?.contains("emisión", ignoreCase = true) == true ||
                estadoValue?.contains("emision", ignoreCase = true) == true -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }

        description = buildString {
            if (!episodios.isNullOrBlank()) appendLine("Episodios: $episodios")
            if (!codec.isNullOrBlank()) appendLine("Codec: $codec")
            if (!resolucion.isNullOrBlank()) appendLine("Resolución: $resolucion")
        }.trim().ifBlank { null }

        thumbnail_url?.let { cacheThumbnail(this.url, it) }
    }

    // ============================ Episode List ================================
    // El sitio publica de dos formas según el estado de la serie: series finalizadas
    // (o con todos los episodios subidos) tienen un link único a una carpeta de Drive;
    // series en emisión tienen un link suelto por episodio. Se intenta primero la
    // carpeta y, si no aparece, se cae al parseo de links sueltos.
    private fun fetchEpisodeList(anime: SAnime, document: Document): List<SEpisode> {
        episodesCache[anime.url]?.let { return it }

        val episodes = findDriveFolderLink(document)?.let { folderUrl ->
            val scraped = gdScraper.scrapeEpisodes(folderUrl)
            val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(scraped, { it.name }, showFilename)

            // En películas y OVA, el campo "Episodios" de la ficha indica el tipo en lugar de un número.
            val label = if (showFilename || sorted.count { it.display.isUnknown } != 1) {
                null
            } else {
                val info = document.selectFirst(".entry-content p")?.text().orEmpty()
                REGEX_EPISODIOS.find(info)?.groupValues?.get(1)?.trim()?.takeIf { REGEX_TIPO.matches(it) }
            }

            sorted
                .map { seasoned ->
                    SEpisode.create().apply {
                        name = label?.takeIf { seasoned.display.isUnknown } ?: seasoned.display.name
                        url = seasoned.item.url
                        episode_number = seasoned.display.episodeNumber
                        date_upload = seasoned.item.dateUploadMillis
                    }
                }
        } ?: parseLooseEpisodeLinks(document)

        if (episodes.isEmpty()) {
            throw Exception("No se encontraron episodios (ni carpeta ni links sueltos de Google Drive) para esta serie.")
        }

        // sortBySeasonAndEpisodeDescending ya devuelve el camino de carpeta
        // ordenado; se reordena aquí solo para que el camino de links
        // sueltos (que no pasa por esa función) también quede correcto.
        val sorted = episodes.sortedByDescending { it.episode_number }
        episodesCache[anime.url] = sorted
        return sorted
    }

    // Busca un link a carpeta de Drive dentro del contenido, descartando el de subtítulos.
    private fun findDriveFolderLink(document: Document): String? = document.select(".entry-content a[href*=\"drive.google.com/drive/folders/\"]")
        .firstOrNull { link -> !SUBS_KEYWORD_REGEX.containsMatchIn(link.text()) }
        ?.attr("href")

    // Series en emisión: cada línea del párrafo trae "Episodio N: " seguido de un <a> a
    // Drive (archivo suelto) y opcionalmente un <a> a Torrent, que se ignora. Se recorren
    // los nodos del párrafo en orden para asociar cada número con el link que le sigue.
    private fun parseLooseEpisodeLinks(document: Document): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()

        document.select(".entry-content p").forEach { paragraph ->
            var pendingEpisodeNumber: Float? = null

            paragraph.childNodes().forEach { node ->
                when (node) {
                    is TextNode -> {
                        EPISODIO_LABEL_REGEX.find(node.text())?.let {
                            pendingEpisodeNumber = it.groupValues[1].toFloatOrNull()
                        }
                    }
                    is Element -> {
                        if (node.tagName() == "a" && node.attr("href").contains("drive.google.com/file/d/")) {
                            val epNumber = pendingEpisodeNumber
                            if (epNumber != null) {
                                val display = FilenameUtils.buildEpisodeDisplay("Episodio $epNumber", showFilename)
                                episodes.add(
                                    SEpisode.create().apply {
                                        name = display.name
                                        url = node.attr("href")
                                        episode_number = epNumber
                                    },
                                )
                                pendingEpisodeNumber = null
                            }
                        }
                    }
                }
            }
        }

        return episodes
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val fileId = extractDriveFileId(episode.url)
            ?: throw Exception("No se pudo interpretar el link de Google Drive para este episodio.")
        return gdExtractor.videosFromUrl(fileId).toHosterList()
    }

    // El id de Drive puede venir como "...uc?id=XXXX" (link de carpeta, ya normalizado
    // por GoogleDriveScraper) o como "...file/d/XXXX/view?..." (link suelto).
    private fun extractDriveFileId(url: String): String? = url.substringAfter("id=", "").ifBlank { null }
        ?: FILE_D_REGEX.find(url)?.groupValues?.get(1)?.ifBlank { null }

    // ============================ Preferencias ===============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addSwitchPreference(
            key = DantalianSubsPreferences.PREF_SHOW_FILENAME,
            default = false,
            title = "Mostrar nombre del archivo",
            summary = "Activado: muestra el nombre real del archivo.\nDesactivado: muestra \"Episodio 1\", \"Episodio 2\"…",
        )
    }

    companion object {
        // Jsoup .text() colapsa los <br> a espacios, así que el párrafo llega como una
        // sola línea. Cada regex corta en la siguiente etiqueta conocida o fin de texto.
        private const val NEXT_LABEL = """(?=\s*(?:Fuente de video|Estado|Episodios|Codec|Resoluci[oó]n):|$)"""
        private val REGEX_ESTADO = Regex("""Estado:\s*(.+?)$NEXT_LABEL""", RegexOption.IGNORE_CASE)
        private val REGEX_TIPO = Regex("""(?i)(ova|ona|pel[ií]cula|especial|movie|special)s?""")
        private val REGEX_EPISODIOS = Regex("""Episodios:\s*(.+?)$NEXT_LABEL""", RegexOption.IGNORE_CASE)
        private val REGEX_CODEC = Regex("""Codec:\s*(.+?)$NEXT_LABEL""", RegexOption.IGNORE_CASE)
        private val REGEX_RESOLUCION = Regex("""Resoluci[oó]n:\s*(.+?)$NEXT_LABEL""", RegexOption.IGNORE_CASE)
        private val SUBS_KEYWORD_REGEX = Regex("""subs?\b""", RegexOption.IGNORE_CASE)

        // "Episodio 1: ", "Episodio 12:", admite decimales tipo "Episodio 1.5:" por si acaso.
        private val EPISODIO_LABEL_REGEX = Regex("""Episodio\s+(\d+(?:\.\d+)?)\s*:""", RegexOption.IGNORE_CASE)

        // Extrae el id de un link "https://drive.google.com/file/d/XXXX/view?..."
        private val FILE_D_REGEX = Regex("""/file/d/([^/]+)""")
    }
}
