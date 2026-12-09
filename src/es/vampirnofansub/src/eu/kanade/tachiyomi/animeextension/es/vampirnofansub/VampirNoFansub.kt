package eu.kanade.tachiyomi.animeextension.es.vampirnofansub

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class VampirNoFansub : AniSource() {

    override val supportsLatest = true

    // ============================== Popular ================================
    // El catálogo "popular" real de este fansub son las páginas estáticas
    // /animes-bd/ (series) y /animes-bd-2/ (películas), que listan TODO lo
    // publicado con portada. No hay paginación real: es una sola página larga.

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get("$baseUrl/animes-bd/", headers).useAsJsoup()
        return catalogPage(document)
    }

    // Todo viene en una sola página: no hay siguiente.
    private fun catalogPage(document: Document): AnimesPage {
        val animes = document.select(CATALOG_SELECTOR).mapNotNull(::catalogAnime)
        return AnimesPage(animes, false)
    }

    private fun catalogAnime(element: Element): SAnime? {
        val anchor = element.selectFirst("a") ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(anchor.attr("abs:href"))
            thumbnail_url = element.selectFirst("img")?.imageUrl()
            title = element.selectFirst("figcaption strong")?.text()?.trim() ?: ""
        }
    }

    // ============================== Latest ==================================
    // "Últimos" = portada del blog (entradas recientes con paginación /page/N/).

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = if (page == 1) baseUrl else "$baseUrl/page/$page/"
        return postsPage(client.get(url, headers).useAsJsoup())
    }

    private fun postsPage(document: Document): AnimesPage {
        val animes = document.select(POST_SELECTOR).mapNotNull(::postAnime)
        val hasNextPage = document.selectFirst(NEXT_PAGE_SELECTOR) != null
        return AnimesPage(animes, hasNextPage)
    }

    private fun postAnime(element: Element): SAnime? {
        val anchor = element.selectFirst("h2.entry-title a") ?: return null
        return SAnime.create().apply {
            setUrlWithoutDomain(anchor.attr("abs:href"))
            title = anchor.text().trim()
            thumbnail_url = element.selectFirst("a.entry-thumbnail img")?.imageUrl()
        }
    }

    private fun Element.imageUrl(): String? = attr("abs:src").takeIf { it.isNotBlank() }
        ?: attr("abs:data-orig-file").takeIf { it.isNotBlank() }

    // ============================== Search ==================================
    // Búsqueda nativa de WordPress (?s=), y si además hay texto y el filtro de
    // Tipo está activo, filtramos localmente el catálogo estático por título.

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val url = baseUrl.toHttpUrl().newBuilder().apply {
                addQueryParameter("s", query)
                if (page > 1) addPathSegment("page").addPathSegment(page.toString())
            }.build()
            val document = client.get(url, headers).useAsJsoup()
            // Si la respuesta es una de las páginas estáticas de catálogo, usamos ese parser.
            if (document.select(CATALOG_SELECTOR).isNotEmpty() && document.select(POST_SELECTOR).isEmpty()) {
                return catalogPage(document)
            }
            return postsPage(document)
        }

        val typeFilter = filters.firstInstanceOrNull<TypeFilter>()
        val path = if (typeFilter?.toUriPart() == "movies") "animes-bd-2" else "animes-bd"
        return catalogPage(client.get("$baseUrl/$path/", headers).useAsJsoup())
    }

    override fun getFilterList() = AnimeFilterList(
        TypeFilter(),
        InfoFilter("El filtro de Tipo solo aplica cuando la búsqueda está vacía."),
    )

    // ============================== Details =================================
    //
    // IMPORTANTE — cómo funciona esta extensión ahora mismo:
    // Este fansub protege sus enlaces de descarga (MediaFire) detrás de ouo.io,
    // por eso esta extensión NO intenta resolverlos automáticamente.
    // Funciona únicamente como catálogo: la sinopsis incluye el enlace a la
    // carpeta contenedora de MediaFire en 1080p o versión ligera (vía ouo.io)
    // como un link real, para que el usuario lo toque y lo resuelva manualmente
    // en su navegador (recomendado: uno con soporte de bypass de acortadores).
    // Luego, la URL de MediaFire resultante se usa en la extensión de MediaFire
    // de este mismo repositorio.

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    private suspend fun fetchDetails(anime: SAnime): SAnime {
        val document = client.get(getAnimeUrl(anime), headers).useAsJsoup()
        val content = document.selectFirst("div.entry-content")

        anime.title = document.selectFirst("h1.entry-title")?.text()
            ?.replace(Regex("""\s*\[.*?]\s*"""), " ")
            ?.replace(Regex("""\s*\(\d+/(\d+|\?+)\)\s*"""), " ")
            ?.trim()
            ?: ""

        anime.thumbnail_url = content?.selectFirst("img")?.imageUrl()

        // La sinopsis está entre el encabezado "SINOPSIS" y el siguiente <hr>.
        val paragraphs = content?.select("p") ?: emptyList()
        val sinopsisIndex = paragraphs.indexOfFirst { it.text().contains("SINOPSIS", ignoreCase = true) }
        val baseDescription = if (sinopsisIndex != -1 && sinopsisIndex + 1 < paragraphs.size) {
            paragraphs[sinopsisIndex + 1].text().trim()
        } else {
            // Alternativa: primer párrafo largo del post.
            paragraphs.map { it.text().trim() }.firstOrNull { it.length > 40 } ?: ""
        }

        val folderLinks = content?.let { findOuoFolderLinks(it) }.orEmpty()

        // El formato [texto](url) se muestra como hipervínculo en la descripción:
        // al tocarlo se abre la URL en el navegador del dispositivo.
        anime.description = buildString {
            if (folderLinks.isNotEmpty()) {
                append("⚠️ Este fansub protege sus descargas con ouo.io. ")
                append("Toca un enlace, resuélvelo en tu navegador y pega la URL de ")
                append("MediaFire resultante en tu extensión de MediaFire.\n\n")
                folderLinks.forEach { append("🔗 [${it.label}](${it.url})\n\n") }
                append("---\n\n")
            } else {
                append("⚠️ No se encontró un enlace de carpeta contenedora en esta publicación. ")
                append("Es posible que aún no se haya publicado, o que solo existan enlaces por episodio. ")
                append("Abre la publicación completa en WebView para revisar manualmente.\n\n")
                append("---\n\n")
            }
            append(baseDescription)
        }

        // Bloque INFORMACIÓN suele venir en un <pre> con líneas "CLAVE: valor".
        val infoBlock = content?.selectFirst("pre")?.text() ?: ""
        anime.genre = Regex("""GÉNERO:\s*(.+)""").find(infoBlock)?.groupValues?.get(1)?.trim()

        val chaptersLine = Regex("""C?APÍTULOS:\s*(\d+)\s*/\s*(\d+|\?+)""").find(infoBlock)
        anime.status = when {
            chaptersLine == null -> SAnime.UNKNOWN
            chaptersLine.groupValues[2].contains("?") -> SAnime.ONGOING
            chaptersLine.groupValues[1] == chaptersLine.groupValues[2] -> SAnime.COMPLETED
            else -> SAnime.ONGOING
        }

        return anime
    }

    private data class OuoLink(val label: String, val url: String)

    private val lightRegex = Regex("""liger[oa]|lite|light|720|480|hevc|x265""", RegexOption.IGNORE_CASE)

    /** Texto visible del enlace, más el alt/título de su imagen hija si la tiene. */
    private fun linkHint(a: Element): String {
        val imgText = a.selectFirst("img")?.let { img ->
            img.attr("alt") + " " + img.attr("data-image-title")
        } ?: ""
        return "${a.text()} $imgText"
    }

    /**
     * Busca, dentro del contenido del post, los enlaces de ouo.io de la carpeta
     * contenedora (no de episodios sueltos): la versión 1080p y la versión ligera.
     *
     * Estrategia:
     *  1. Localiza el elemento que contiene el texto "CARPETA CONTENEDORA" y
     *     toma los enlaces ouo.io de ahí en adelante.
     *  2. De esos enlaces, el que mencione "1080" es la carpeta 1080p, y otro
     *     distinto que mencione ligero/ligera/lite/720/480/HEVC/x265 es la versión ligera.
     *  3. Si no hay ninguno identificable, se devuelve el primero como
     *     "Carpeta contenedora" (mejor que nada).
     *  4. Sin el marcador (posts viejos), solo se toma el último enlace 1080p
     *     y el último enlace ligero del post.
     */
    private fun findOuoFolderLinks(content: Element): List<OuoLink> {
        val allElements = content.children()
        val markerIndex = allElements.indexOfFirst {
            it.text().contains("CARPETA CONTENEDORA", ignoreCase = true)
        }

        val hasMarker = markerIndex != -1

        val rawLinks: List<Element> = if (hasMarker) {
            allElements.subList(markerIndex, allElements.size)
                .flatMap { it.select("a[href*=ouo.io]") }
        } else {
            content.select("a[href*=ouo.io]")
        }
        val candidates = rawLinks.distinctBy { it.attr("abs:href") }

        fun is1080(a: Element) = linkHint(a).contains("1080", ignoreCase = true)
        fun isLight(a: Element) = !is1080(a) && lightRegex.containsMatchIn(linkHint(a))

        // Con marcador se toma el primero de cada tipo; sin marcador, el último.
        val link1080 = if (hasMarker) candidates.firstOrNull { is1080(it) } else candidates.lastOrNull { is1080(it) }
        val linkLight = if (hasMarker) candidates.firstOrNull { isLight(it) } else candidates.lastOrNull { isLight(it) }

        val result = buildList {
            link1080?.let { add(OuoLink("Carpeta 1080p", it.attr("abs:href"))) }
            linkLight?.let { add(OuoLink("Carpeta versión ligera", it.attr("abs:href"))) }
        }
        if (result.isEmpty() && hasMarker) {
            candidates.firstOrNull()?.let { return listOf(OuoLink("Carpeta contenedora", it.attr("abs:href"))) }
        }
        return result
    }

    // ============================== Episodes ================================
    // Solo catálogo (ver nota en Details): se deja un único episodio informativo
    // que, al intentar reproducirse, explica cómo proceder manualmente.

    private fun fetchEpisodes(anime: SAnime): List<SEpisode> = listOf(
        SEpisode.create().apply {
            url = "info::${getAnimeUrl(anime)}"
            name = "ℹ️ Ver sinopsis: enlace de descarga manual (ouo.io)"
            episode_number = 1f
        },
    )

    // ============================== Hosters =================================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = throw Exception(
        "Esta extensión no descarga videos automáticamente. " +
            "Revisa la sinopsis de la serie: ahí encontrarás el enlace de ouo.io " +
            "a la carpeta de MediaFire (1080p). Resuélvelo manualmente en tu navegador " +
            "y usa la URL resultante en tu extensión de MediaFire.",
    )

    private companion object {
        const val CATALOG_SELECTOR = "div.entry-content figure.wp-caption"
        const val POST_SELECTOR = "article.post"
        const val NEXT_PAGE_SELECTOR = "div.nav-previous a"
    }
}
