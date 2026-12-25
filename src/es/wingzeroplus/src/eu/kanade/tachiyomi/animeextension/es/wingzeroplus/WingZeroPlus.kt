package eu.kanade.tachiyomi.animeextension.es.wingzeroplus

import androidx.preference.PreferenceScreen
import aniyomi.lib.mp4fixproxy.Mp4FixProxy
import aniyomi.lib.mp4fixproxy.addMp4FixPreference
import aniyomi.lib.mp4fixproxy.isMp4FixEnabled
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class WingZeroPlus :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val nsfwMode: String
        get() = WingZeroPlusPreferences.nsfwMode(preferences)

    // ============================== Listados ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchCatalog(page, "", AnimeFilterList(OrderFilter(DEFAULT_POPULAR_ORDER)))

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = fetchCatalog(page, query, filters)

    private suspend fun fetchCatalog(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val mode = nsfwMode
        val url = "$baseUrl/series/".toHttpUrl().newBuilder().apply {
            addQueryParameter("categoria", filters.firstInstanceOrNull<CategoryFilter>()?.value() ?: "todo")
            // Oculta las series que solo tienen torrent
            addQueryParameter("modo", "online")
            addQueryParameter("orden", filters.firstInstanceOrNull<OrderFilter>()?.value() ?: "titulo")
            filters.firstInstanceOrNull<TypeFilter>()?.value()?.let { addQueryParameter("tipo", it) }
            filters.firstInstanceOrNull<StatusFilter>()?.value()?.let { addQueryParameter("estado", it) }

            val genre = if (mode == WingZeroPlusPreferences.NSFW_ONLY) {
                NSFW_GENRE
            } else {
                filters.firstInstanceOrNull<GenreFilter>()?.value()
            }
            genre?.let { addQueryParameter("genero", it) }

            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            addQueryParameter("page", page.toString())
        }.build()

        val document = client.get(url, headers).useAsJsoup()
        var animes = parseCards(document)
        if (mode == WingZeroPlusPreferences.NSFW_HIDE) animes = hideNsfw(animes)

        // Contador con formato "Mostrando <b>1–24</b> de <b>1.128</b>"
        val counter = document.select("div.ct-res b").map { it.text() }
        val shown = counter.getOrNull(0)?.substringAfter("–")?.toNumber() ?: 0
        val total = counter.getOrNull(1)?.toNumber() ?: 0

        return AnimesPage(animes, shown < total)
    }

    private fun String.toNumber(): Int? = filter(Char::isDigit).toIntOrNull()

    private fun parseCards(document: Document): List<SAnime> = document.select("a.serie-card").map { card ->
        SAnime.create().apply {
            url = card.attr("abs:href").toRelative()
            title = card.selectFirst("h3")!!.text()
            thumbnail_url = card.selectFirst("img")?.attr("abs:src")
        }
    }

    private fun String.toRelative(): String = removePrefix(baseUrl).substringBefore("?")

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/recientes.php?p=$page", headers).useAsJsoup()
        var animes = document.select("div.rc-item").mapNotNull(::latestFromElement).distinctBy { it.url }

        when (nsfwMode) {
            WingZeroPlusPreferences.NSFW_HIDE -> animes = hideNsfw(animes)
            WingZeroPlusPreferences.NSFW_ONLY -> {
                val nsfw = nsfwUrls()
                animes = animes.filter { it.url in nsfw }
            }
        }

        return AnimesPage(animes, document.selectFirst("a.sig[href*=\"p=${page + 1}\"]") != null)
    }

    private fun latestFromElement(element: Element): SAnime? {
        val link = element.selectFirst("a.rc-tit") ?: return null
        return SAnime.create().apply {
            url = link.attr("abs:href").toRelative()
            title = link.text()
            thumbnail_url = element.selectFirst("a.rc-poster img")?.attr("abs:src")
        }
    }

    // ============================== NSFW ==============================

    // Las tarjetas no indican si una serie es +18: hay que pedir la lista del género aparte
    private var nsfwCache: Set<String>? = null

    private suspend fun nsfwUrls(): Set<String> = nsfwCache ?: run {
        val urls = mutableSetOf<String>()
        var page = 1
        do {
            val url = "$baseUrl/series/?categoria=todo&genero=$NSFW_GENRE&page=$page"
            val found = parseCards(client.get(url, headers).useAsJsoup()).map { it.url }
            val added = urls.addAll(found)
            page++
        } while (added && found.size >= PAGE_SIZE)
        urls.also { nsfwCache = it }
    }

    private suspend fun hideNsfw(animes: List<SAnime>): List<SAnime> {
        val nsfw = nsfwUrls()
        return animes.filterNot { it.url in nsfw }
    }

    // ============================== Detalles y episodios ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val document = client.get(baseUrl + anime.url, headers).useAsJsoup()

        return SAnimeUpdate(
            anime = if (fetchDetails) parseDetails(document, anime) else anime,
            episodes = if (fetchEpisodes) parseEpisodes(document, anime.url) else episodes,
        )
    }

    private fun parseDetails(document: Document, anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = document.selectFirst("h1")?.text() ?: anime.title
        thumbnail_url = anime.thumbnail_url ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        genre = document.select("div.genre-tags span.genre-tag").joinToString { it.text() }

        // Las etiquetas sin clase "acc" son: año, estudio y fansub
        val pills = document.select("span.sz-pill:not(.acc)").map { it.text() }
        author = pills.firstOrNull { it.toIntOrNull() == null && !it.startsWith("Sub ·") }

        artist = pills.firstOrNull { it.startsWith("Sub ·") }?.substringAfter("· ")

        status = document.selectFirst("span.status-badge").let {
            when {
                it == null -> SAnime.UNKNOWN
                it.hasClass("status-en_emision") -> SAnime.ONGOING
                it.hasClass("status-finalizada") -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
        }

        description = listOfNotNull(
            document.selectFirst("p.serie-sinopsis")?.text(),
            document.selectFirst("div.alt-title")?.text()?.let { "Título original: $it" },
        ).joinToString("\n\n")
    }

    private fun episodesFrom(document: Document): List<EpisodeDto> {
        val script = document.selectFirst("script:containsData(const episodios =)")?.data() ?: return emptyList()
        return script.substringAfter("const episodios = ")
            .substringBefore("\n")
            .trim()
            .removeSuffix(";")
            .parseAs<List<EpisodeDto>>()
    }

    private fun parseEpisodes(document: Document, animeUrl: String): List<SEpisode> {
        val isMovie = document.selectFirst("span.sz-pill.acc")?.text() == "Película"
        val list = episodesFrom(document).filter { it.playable().isNotEmpty() }

        return list.map { dto ->
            val number = dto.num.formatNumber()
            val base = when {
                isMovie && list.size == 1 -> "Película"
                dto.etq != null -> dto.etq
                dto.numFin != null -> "Episodio $number-${dto.numFin.formatNumber()}"
                else -> "Episodio $number"
            }
            val extra = dto.titulo?.trim()?.takeUnless { it.isEmpty() || GENERIC_TITLE_REGEX.matches(it) || it == base }

            SEpisode.create().apply {
                url = "$animeUrl?ep=$number&id=${dto.id}"
                name = if (extra != null) "$base - $extra" else base
                episode_number = dto.num
                date_upload = dto.playable().maxOf { dateFormat.tryParse(it.subido) }
                scanlator = dto.playable().mapNotNull { it.grupo }.joinToString()
            }
        }.reversed()
    }

    private fun Float.formatNumber(): String = toString().removeSuffix(".0")

    // ============================== Videos ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val id = episode.url.substringAfter("&id=").toInt()
        val document = client.get(baseUrl + episode.url.substringBefore("?"), headers).useAsJsoup()
        val dto = episodesFrom(document).firstOrNull { it.id == id } ?: return emptyList()

        // Un video por fansub; v.php entrega el MP4 directo y admite rangos
        return withContext(Dispatchers.IO) {
            dto.playable().map {
                val url = "$baseUrl/wzc/v.php?archivo_id=${it.archivoId}"
                // MP4 mal intercalado: se sirve reordenado desde el servidor local
                val local = if (preferences.isMp4FixEnabled) Mp4FixProxy.register(client, url, headers) else null
                val title = it.grupo ?: "Wing Zero Network"
                Video(
                    videoUrl = local ?: url,
                    videoTitle = if (local == null) title else "Reordenado - $title",
                    headers = headers,
                )
            }.toHosterList()
        }
    }

    // ============================== Filtros ==============================

    override fun getFilterList() = AnimeFilterList(
        CategoryFilter(),
        TypeFilter(),
        GenreFilter(),
        StatusFilter(),
        OrderFilter(),
    )

    private open class SelectFilter(
        name: String,
        private val options: List<Pair<String, String?>>,
        state: Int = 0,
    ) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray(), state) {
        fun value(): String? = options[state].second
    }

    private class CategoryFilter :
        SelectFilter(
            "Categoría",
            listOf("Todo" to "todo", "Anime" to "anime", "Dorama" to "dorama"),
        )

    private class TypeFilter :
        SelectFilter(
            "Tipo",
            listOf("Todos" to null, "Serie" to "serie", "Película" to "pelicula", "OVA" to "ova", "Especial" to "especial"),
        )

    private class GenreFilter :
        SelectFilter(
            "Género",
            listOf<Pair<String, String?>>("Todos" to null) + GENRES.map { it to it },
        )

    private class StatusFilter :
        SelectFilter(
            "Estado",
            listOf("Todos" to null, "En emisión" to "en_emision", "Finalizada" to "finalizada"),
        )

    private class OrderFilter(state: Int = 0) :
        SelectFilter(
            "Orden",
            listOf(
                "A → Z" to "titulo",
                "Lo más recomendado" to "recomendado",
                "Mejor puntuación" to "puntuacion",
                "Más recientes (año)" to "anio",
                "Últimas agregadas" to "reciente",
            ),
            state,
        )

    // ============================== Preferencias ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = WingZeroPlusPreferences.PREF_NSFW_MODE,
            title = "Contenido +18",
            summary = "%s",
            entries = listOf("Mostrar todo", "Solo SFW", "Solo NSFW"),
            entryValues = listOf(
                WingZeroPlusPreferences.NSFW_ALL,
                WingZeroPlusPreferences.NSFW_HIDE,
                WingZeroPlusPreferences.NSFW_ONLY,
            ),
            default = WingZeroPlusPreferences.NSFW_HIDE,
        )

        screen.addMp4FixPreference()
    }

    // ============================== Modelos ==============================

    @Serializable
    private data class EpisodeDto(
        val id: Int,
        val num: Float,
        val numFin: Float? = null,
        val titulo: String? = null,
        val etq: String? = null,
        val versiones: List<VersionDto> = emptyList(),
    ) {
        fun playable() = versiones.filter { it.archivoId != null }
    }

    @Serializable
    private data class VersionDto(
        val archivoId: Int? = null,
        val grupo: String? = null,
        val subido: String? = null,
    )

    private val dateFormat by lazy {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    }

    companion object {
        private const val PAGE_SIZE = 24
        private const val NSFW_GENRE = "Hentai"
        private const val DEFAULT_POPULAR_ORDER = 1
        private val GENERIC_TITLE_REGEX = Regex("""(episodio|cap[ií]tulo)\s*\d+""", RegexOption.IGNORE_CASE)

        private val GENRES = listOf(
            "Acción", "Actuación", "Animación", "Antropomórfico", "Artes marciales", "Aventura",
            "Ciencia ficción", "Cine De Samuráis", "Comedia", "Comedia Dramática", "Comedia Fantástica",
            "Comedia Romántica", "Cosplay", "Crianza", "Crimen", "Cyberpunk", "Demonios", "Deportes",
            "Drama", "Ecchi", "Economía", "Entretenimiento", "Escolar", "Espacial", "Espionaje", "Fantasía",
            "Fantasía Aventura", "Fantasía Oscura", "Fútbol De Sala", "Gore", "Gourmet", "Harem", "Hentai",
            "Histórico", "Isekai", "Josei", "Juegos", "Laboral", "Magia", "Magical Girl", "Mayordomos",
            "Mecha", "Militar", "Misterio", "Mitología", "Monstruos", "Música", "Ninjas", "Parodia",
            "Política", "Post-Apocalíptico", "Psicológico", "Recuentos de la vida", "Reencarnación",
            "Romance", "Samurái", "Seinen", "Shōjo", "Shōnen", "Sobrenatural", "Superpoderes", "Survival",
            "Suspenso", "Terror", "Vampiros", "Vanguardia", "Viajes en el tiempo", "Zombies",
        )
    }
}
