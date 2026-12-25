package eu.kanade.tachiyomi.animeextension.es.beatzanime

import androidx.preference.PreferenceScreen
import aniyomi.lib.filenameutils.FilenameUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class BeatZAnime :
    AniSource(),
    ConfigurableAnimeSource {

    private val indexHost = "bz.beatz-anime.net"
    private val indexHttpUrl = "https://$indexHost".toHttpUrl()

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val showFilename: Boolean
        get() = BeatZAnimePreferences.showFilename(preferences)

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = getCatalogPage(catalogUrl(page), page)

    private fun catalogUrl(page: Int) = "$baseUrl/lista-animes/".toHttpUrl().newBuilder()
        .addQueryParameter("pagina", page.toString())

    private suspend fun getCatalogPage(url: HttpUrl.Builder, page: Int): AnimesPage {
        val document = client.get(url.build(), headers).useAsJsoup()
        val animes = document.select(CATALOG_SELECTOR).mapNotNull(::catalogAnime)
        val hasNextPage = document.selectFirst("a[href*=pagina=${page + 1}]") != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun catalogAnime(element: Element): SAnime? {
        val link = element.selectFirst("a.anime-card-link") ?: return null
        return SAnime.create().apply {
            thumbnail_url = element.selectFirst("img.anime-poster")?.imgAttr()
            setUrlWithoutDomain(link.attr("abs:href"))
            title = element.selectFirst("h2.anime-card-title")?.text().orEmpty()
        }
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = if (page > 1) {
            "$baseUrl/index.php?pagina=$page"
        } else {
            "$baseUrl/"
        }

        val document = client.get(url, headers).useAsJsoup()
        val animes = document.select(".row > div:has(a.titulo-largo)").mapNotNull { element ->
            val link = element.selectFirst("a.titulo-largo") ?: return@mapNotNull null
            SAnime.create().apply {
                thumbnail_url = element.selectFirst("img")?.imgAttr()
                setUrlWithoutDomain(link.attr("abs:href"))
                title = link.text()
            }
        }
        val hasNextPage = document.selectFirst("ul.pagination > li.active + li:not(.disabled)") != null
        return AnimesPage(animes, hasNextPage)
    }

    // =============================== Search ===============================
    // El sitio filtra y pagina en el servidor con los parámetros de su formulario.

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = catalogUrl(page)
        val params = listOf(
            "buscar" to query.trim(),
            "fuente" to filters.firstInstanceOrNull<SourceFilter>()?.getValue().orEmpty(),
            "estado" to filters.firstInstanceOrNull<StatusFilter>()?.getValue().orEmpty(),
            "tipo-anime" to filters.firstInstanceOrNull<TypeFilter>()?.getValue().orEmpty(),
        )
        params.forEach { (name, value) ->
            if (value.isNotEmpty()) url.addQueryParameter(name, value)
        }
        return getCatalogPage(url, page)
    }

    private fun String.normalizeForCompare(): String = this
        .lowercase()
        .let { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFD) }
        .replace(Regex("\\p{Mn}+"), "")
        .trim()

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SourceFilter(),
        StatusFilter(),
        TypeFilter(),
    )

    // ======================= Anime Details / Episodes =====================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = client.get(getAnimeUrl(anime), headers).useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) applyDetails(anime, document) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document) else episodes,
        )
    }

    private fun applyDetails(anime: SAnime, document: Document): SAnime = anime.apply {
        title = document.selectFirst("h1")!!.text()
        thumbnail_url = document.selectFirst(".row > div > img")?.imgAttr()
        genre = document.selectFirst("p.post-text span:has(b:contains(Generos))")?.ownText()
        status = document.selectFirst("div:has(>h5:contains(Estado)) a").parseStatus()
        description = buildString {
            document.selectFirst("p.post-text")?.textNodes()?.let {
                append(it.joinToString("\n\n") { it.text() })
            }
            append("\n\n")
            document.selectFirst("p.post-text span:has(b:contains(Sinónimos))")?.let {
                append("Sinónimos: ")
                append(it.ownText())
            }
        }.trim()
    }

    private fun Element?.parseStatus(): Int = when (this?.text()?.lowercase()) {
        "finalizado" -> SAnime.COMPLETED
        "en emisión", "en emsión" -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    }

    private suspend fun parseEpisodes(document: Document): List<SEpisode> {
        // Se recolectan primero todos los archivos crudos durante la
        // recursión (sin construir SEpisode todavía), porque
        // sortBySeasonAndEpisodeDescending necesita la lista completa de una
        // sola vez para poder aplicar el offset correcto a los UNKNOWN y
        // detectar temporadas múltiples -- no puede aplicarse de forma
        // incremental dentro de la recursión.
        val rawFiles = mutableListOf<RawFileEntry>()

        // Enlace a la carpeta del índice; los que llevan /d/ son descargas directas.
        val folderUrl = document.select("a[href*=$indexHost]")
            .map { it.attr("href") }
            .firstOrNull { "/d/" !in it }
            ?: throw Exception("No se encontró el enlace a la carpeta de $indexHost")

        val basePath = "/" + folderUrl.toHttpUrl().pathSegments.joinToString("/")

        traverseFolder(basePath, "", 0, rawFiles)

        val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(rawFiles, { it.name }, showFilename)

        // Solo si hay un único archivo sin clasificar, se usa el tipo de la ficha (salvo que sea serie).
        val label = if (showFilename || sorted.count { it.display.isUnknown } != 1) {
            null
        } else {
            document.selectFirst("a.poster-type")?.text()
                ?.takeUnless { it.isBlank() || it.normalizeForCompare() in setOf("serie", "anime", "tv") }
        }

        return sorted
            .map { seasoned ->
                SEpisode.create().apply {
                    name = label?.takeIf { seasoned.display.isUnknown } ?: seasoned.display.name
                    url = seasoned.item.url
                    episode_number = seasoned.display.episodeNumber
                    scanlator = buildList {
                        if (seasoned.item.relativePath != "") add(seasoned.item.relativePath)
                        add(seasoned.item.sizeLabel)
                    }.joinToString(" • ")
                }
            }
    }

    private suspend fun traverseFolder(
        path: String,
        relativePath: String,
        recursionDepth: Int,
        rawFiles: MutableList<RawFileEntry>,
    ) {
        if (recursionDepth == 2) return

        val apiHeaders = headersBuilder().apply {
            add("Accept", "application/json, text/plain, */*")
            add("Host", indexHost)
            add(
                "Referer",
                indexHttpUrl.newBuilder()
                    .addPathSegments(path.removePrefix("/"))
                    .build()
                    .toString(),
            )
        }.build()

        val apiUrl = indexHttpUrl.newBuilder().apply {
            addPathSegment("api")
            addPathSegment("fs")
            addPathSegment("list")
        }.build()

        val jsonBody = """{"path":"${path.replace("\"", "\\\"")}","password":"","page":1,"per_page":0,"refresh":false}"""
            .toRequestBody("application/json".toMediaType())

        val data = client.post(apiUrl, apiHeaders, jsonBody).parseAs<IndexResponseDto>()

        data.data.content.orEmpty().forEach { item ->
            if (item.is_dir) {
                traverseFolder("$path/${item.name}", item.name, recursionDepth + 1, rawFiles)
            } else {
                val fileExt = item.name.substringAfterLast(".")
                if (!SUPPORTED_FORMATS.any { it.equals(fileExt, true) }) return@forEach

                rawFiles.add(
                    RawFileEntry(
                        name = item.name,
                        url = "$path/${item.name}",
                        relativePath = relativePath,
                        sizeLabel = item.size.formatBytes(),
                    ),
                )
            }
        }
    }

    // Item crudo recolectado durante traverseFolder, antes de resolver su
    // nombre/número de episodio -- se necesita la lista completa para poder
    // usar sortBySeasonAndEpisodeDescending.
    private data class RawFileEntry(
        val name: String,
        val url: String,
        val relativePath: String,
        val sizeLabel: String,
    )

    @Serializable
    class IndexResponseDto(
        val data: DataDto,
    ) {
        @Serializable
        class DataDto(
            val content: List<ItemDto>? = null,
        ) {
            @Serializable
            class ItemDto(
                val name: String,
                val size: Long,
                val is_dir: Boolean,
            )
        }
    }

    private fun Long.formatBytes(): String = when {
        this >= 1_000_000_000 -> "%.2f GB".format(this / 1_000_000_000.0)
        this >= 1_000_000 -> "%.2f MB".format(this / 1_000_000.0)
        this >= 1_000 -> "%.2f KB".format(this / 1_000.0)
        this > 1 -> "$this bytes"
        this == 1L -> "$this byte"
        else -> ""
    }

    // ============================ Preferences ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addSwitchPreference(
            key = BeatZAnimePreferences.PREF_SHOW_FILENAME,
            default = false,
            title = "Mostrar nombre del archivo",
            summary = "Activado: muestra el nombre real del archivo.\nDesactivado: muestra \"Episodio 1\", \"Episodio 2\"…",
        )
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val encodedPath = episode.url.split("/").joinToString("/") { segment ->
            java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

        val url = indexHttpUrl.newBuilder().apply {
            addPathSegment("d")
        }.build().toString().removeSuffix("/") + encodedPath

        val refererPath = episode.url.substringBeforeLast("/") + "/"

        val videoHeaders = headersBuilder().apply {
            add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            add("Referer", indexHttpUrl.newBuilder().addPathSegments(refererPath.removePrefix("/")).build().toString())
        }.build()

        return listOf(Video(videoUrl = url, videoTitle = "Video", headers = videoHeaders)).toHosterList()
    }

    // ============================= Utilities ==============================

    private fun Element.imgAttr(): String = when {
        hasAttr("data-lazy-src") -> attr("abs:data-lazy-src")
        hasAttr("data-src") -> attr("abs:data-src")
        else -> attr("abs:src")
    }

    companion object {
        private val SUPPORTED_FORMATS = listOf("mp4", "mkv")
        private const val CATALOG_SELECTOR = "div.anime-card"
    }
}
