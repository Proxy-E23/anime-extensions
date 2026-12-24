package eu.kanade.tachiyomi.animeextension.es.animeav1

import android.content.SharedPreferences
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.hlsdash.HlsDashServer
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.megaextractor.MegaLink
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class AnimeAv1 :
    AnimeHttpSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences: SharedPreferences by getPreferencesLazy()

    companion object {
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_MEGA_SOFTWARE_DECODING_KEY = "mega_software_decoding"

        private const val PREF_LANG_KEY = "preferred_language"
        private const val PREF_LANG_DEFAULT = "SUB"
        private val PREF_LANG_ENTRIES = arrayOf("Solo SUB", "Todos", "Solo DUB")
        private val PREF_LANG_VALUES = arrayOf("SUB", "", "DUB")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "HLS"

        // El orden de la lista es el orden en que se prueban, despues del servidor preferido.
        private val SERVER_LIST = arrayOf("HLS", "Transfer.it", "MP4Upload", "Mega", "Voe", "UPNShare")

        private val MEGA_HOSTS = listOf("mega.nz", "mega.co.nz", "transfer.it")

        // Fechas de episodios: se guardan para que no cambien entre actualizaciones.
        private const val PREF_EPISODE_DATES_PREFIX = "episode_dates_"
        private const val MAX_DATE_REQUESTS = 5
        private const val WEEK_MILLIS = 7 * 24 * 60 * 60 * 1000L
        private val PUBLISHED_AT_REGEX = Regex("""publishedAt\s*:\s*"(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})""")
        private val CREATED_AT_REGEX = Regex("""createdAt\s*:\s*"(\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2})""")

        private val QUALITY_REGEX = Regex("""(\d+)p""")
        private val SERVER_REGEX = Regex("""\{\s*server\s*:\s*"([^"]*)"\s*,\s*url\s*:\s*"([^"]*)"\s*\}""")
        private val SUB_REGEX = Regex("""SUB\s*:\s*\[([^]]*)]""")
        private val DUB_REGEX = Regex("""DUB\s*:\s*\[([^]]*)]""")
        private val EPISODE_LIST_REGEX = Regex("""episodes\s*:\s*\[([^]]*)]""")
        private val EPISODE_REGEX = Regex("""\{\s*id\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*,\s*number\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*\}""")
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = response.useAsJsoup()
        val animeDetails = SAnime.create().apply {
            doc.selectFirst("h1.line-clamp-2")?.text()?.let { title = it }
            description = doc.selectFirst(".entry > p")?.text()
            genre = doc.select("header > .items-center > a").joinToString { it.text() }
            thumbnail_url = doc.selectFirst("img.object-cover")?.attr("abs:src")
        }
        doc.select("header > .items-center.text-sm span").eachText().forEach {
            when {
                it.contains("Finalizado") -> animeDetails.status = SAnime.COMPLETED
                it.contains("En emisión") -> animeDetails.status = SAnime.ONGOING
            }
        }
        return animeDetails
    }

    override fun popularAnimeRequest(page: Int) = GET("$baseUrl/catalogo?order=popular&page=$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val elements = document.select("article[class*=\"group/item\"]")
        val nextPage = document.select(".pointer-events-none:not([class*=\"max-sm:hidden\"]) ~ a").any()
        val animeList = elements.map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.selectFirst("a")?.attr("abs:href").orEmpty())
                title = element.select("header h3").text()
                thumbnail_url = element.selectFirst(".bg-current img")?.attr("abs:src")
            }
        }
        return AnimesPage(animeList, nextPage)
    }

    override fun latestUpdatesRequest(page: Int) = GET("$baseUrl/catalogo?order=latest_released&page=$page", headers)

    override fun latestUpdatesParse(response: Response) = popularAnimeParse(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = AnimeAv1Filters.getSearchParameters(filters)
        return when {
            query.isNotBlank() -> GET("$baseUrl/catalogo?search=$query&page=$page", headers)
            params.filter.isNotBlank() -> GET("$baseUrl/catalogo${params.getQuery().run { if (isNotBlank()) "$this&page=$page" else this }}", headers)
            else -> popularAnimeRequest(page)
        }
    }

    override fun searchAnimeParse(response: Response) = popularAnimeParse(response)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = response.useAsJsoup()
        val script = doc.selectFirst("script:containsData(node_ids)")?.data().orEmpty()
        val animeUrl = doc.location().substringBefore("?").substringBefore("#")
        val episodes = EPISODE_LIST_REGEX.find(script)?.let {
            EPISODE_REGEX.findAll(it.groupValues[1]).map { match ->
                val number = match.groupValues[2]
                SEpisode.create().apply {
                    name = "Episodio $number"
                    episode_number = number.toFloatOrNull() ?: 0F
                    setUrlWithoutDomain("$animeUrl/$number")
                }
            }.toList()
        }.orEmpty()

        setEpisodeDates(animeUrl, episodes)

        return episodes.reversed()
    }

    // Recibe los episodios en orden ascendente. Solo consulta la fecha real de los nuevos
    // (la primera vez, solo la del ultimo); el resto se calcula restando semanas.
    private fun setEpisodeDates(animeUrl: String, episodes: List<SEpisode>) {
        if (episodes.isEmpty()) return

        val key = PREF_EPISODE_DATES_PREFIX + animeUrl.toHttpUrl().encodedPath
        val stored = preferences.getString(key, null)
            ?.let { runCatching { it.parseAs<Map<String, Long>>() }.getOrNull() }
            .orEmpty()
        val lastStored = stored.keys.maxOfOrNull { it.toFloatOrNull() ?: 0F }

        val toFetch = if (lastStored == null) {
            listOf(episodes.last())
        } else {
            episodes.filter {
                it.episode_number.toString() !in stored &&
                    (it.episode_number > lastStored || it === episodes.last())
            }.takeLast(MAX_DATE_REQUESTS)
        }
        // Si una consulta falla, falla toda la actualizacion y se reintenta despues.
        val fetched = toFetch.associate { it.episode_number.toString() to fetchEpisodeDate("$animeUrl/${it.numberText()}") }

        val known = stored + fetched
        val dates = mutableMapOf<String, Long>()
        var newerDate = 0L
        episodes.asReversed().forEach { episode ->
            val number = episode.episode_number.toString()
            val date = known[number] ?: (newerDate - WEEK_MILLIS)
            episode.date_upload = date
            dates[number] = date
            newerDate = date
        }

        preferences.edit().putString(key, (stored + dates).toJsonString()).apply()
    }

    private fun SEpisode.numberText() = url.substringAfterLast("/")

    private fun fetchEpisodeDate(url: String): Long {
        val script = client.newCall(GET(url, headers)).execute().use { response ->
            check(response.isSuccessful) { "Fecha del episodio: HTTP ${response.code}" }
            response.useAsJsoup().selectFirst("script:containsData(node_ids)")?.data().orEmpty()
        }
        // Se limita al bloque del episodio: el anime tiene su propio createdAt.
        val episode = script.substringAfter("episode:{", "").substringBefore("embeds:")
        val match = PUBLISHED_AT_REGEX.find(episode) ?: CREATED_AT_REGEX.find(episode)
        val text = checkNotNull(match) { "No se encontro la fecha del episodio" }.groupValues[1]
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return checkNotNull(format.parse(text.replace(' ', 'T'))).time
    }

    override fun seasonListParse(response: Response): List<SAnime> = throw UnsupportedOperationException()

    override fun getFilterList(): AnimeFilterList = AnimeAv1Filters.FILTER_LIST

    override fun hosterListParse(response: Response): List<Hoster> {
        val doc = response.useAsJsoup()
        val script = doc.selectFirst("script:containsData(node_ids)")?.data() ?: return emptyList()

        val embeds = script.substringAfter("embeds:", "").substringBefore("downloads:")
        val downloads = script.substringAfter("downloads:", "")

        fun processMatches(block: String, regex: Regex, type: String): List<Triple<String, String, String>> = regex.findAll(block)
            .flatMap { SERVER_REGEX.findAll(it.groupValues[1]) }
            .map {
                val url = it.groupValues[2]
                Triple(
                    if (url.toHttpUrlOrNull()?.host in MEGA_HOSTS) url else url.substringBefore("?embed"),
                    it.groupValues[1],
                    type,
                )
            }
            .distinctBy { it.first }.toList()

        fun servers(type: String, regex: Regex) = processMatches(embeds, regex, type) +
            processMatches(downloads, regex, type).filter { (url, _, _) ->
                url.toHttpUrlOrNull()?.host in MEGA_HOSTS
            }

        val dubServers = servers("DUB", DUB_REGEX)
        val subServers = servers("SUB", SUB_REGEX)

        return (dubServers + subServers).distinctBy { it.first to it.third }.mapNotNull { (url, server, type) ->
            val matched = findServer(url.toHttpUrlOrNull()?.host.orEmpty().lowercase(Locale.ROOT))
                ?: findServer(server.lowercase(Locale.ROOT))
                ?: return@mapNotNull null
            val name = when (matched) {
                "uns" -> "UPNShare"
                "transfer" -> "Transfer.it"
                "player.zilla" -> "HLS"
                else -> SERVER_LIST.firstOrNull { it.equals(matched, true) } ?: server
            }
            Hoster(
                hosterUrl = url,
                hosterName = "$type $name",
                internalData = HosterData(server, type).toJsonString(),
            )
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        return serverVideoResolver(hoster.hosterUrl, data.language, data.server).sortVideos()
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!
        val language = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        // Con SUB o DUB elegido solo se muestra ese idioma; si el episodio no lo tiene, se muestran todos.
        val visible = if (language.isEmpty()) {
            this
        } else {
            filter { it.hosterName.startsWith(language, true) }.ifEmpty { this }
        }
        return visible.sortedWith(
            compareByDescending<Hoster> { it.hosterName.contains(language, true) }
                .thenByDescending { it.hosterName.endsWith(" $server", true) }
                .thenBy { hoster -> SERVER_LIST.indexOfFirst { hoster.hosterName.endsWith(" $it", true) } },
        )
    }

    @Serializable
    private class HosterData(val server: String, val language: String)

    /*--------------------------------Video extractors------------------------------------*/
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }

    private val megaExtractor by lazy { MegaExtractor(client) }
    private val unsExtractor by lazy { UnsExtractor(client, headers, baseUrl.toHttpUrl().host) }

    private suspend fun serverVideoResolver(url: String, prefix: String, serverName: String): List<Video> {
        val host = url.toHttpUrlOrNull()?.host.orEmpty().lowercase(Locale.ROOT)
        val matched = findServer(host) ?: findServer(serverName.lowercase(Locale.ROOT))
        return when (matched) {
            "mega", "transfer" -> megaVideos(url, "$prefix ").map { video ->
                if (preferences.getBoolean(PREF_MEGA_SOFTWARE_DECODING_KEY, true)) {
                    video.copy(mpvArgs = video.mpvArgs.filterNot { it.first == "hwdec" } + ("hwdec" to "no"))
                } else {
                    video
                }
            }
            "uns" -> unsExtractor.videosFromUrl(url, "$prefix ")
            "voe" -> voeExtractor.videosFromUrl(url, "$prefix ")
            "mp4upload" -> mp4uploadExtractor.videosFromUrl(url, headers, prefix = "$prefix ")
            "player.zilla" -> hlsVideos(url, prefix)
            else -> emptyList()
        }
    }

    // Adaptador para la API de la lib local de Mega (a diferencia de la de yuzono no
    // trae videosFromUrl). Cubre archivo, carpeta y transfer.it. Las llamadas son
    // bloqueantes, por eso se ejecutan en Dispatchers.IO.
    private suspend fun megaVideos(url: String, prefix: String): List<Video> = withContext(Dispatchers.IO) {
        val link = megaExtractor.parseLink(url)
            ?: throw Exception("No se pudo interpretar el enlace de Mega.")

        when (link) {
            is MegaLink.File -> {
                val meta = megaExtractor.resolveSingleFile(link)
                megaExtractor.videoFromSingleFile(meta).map { it.copy(videoTitle = "${prefix}Mega") }
            }

            is MegaLink.Folder -> {
                val files = megaExtractor.listFolder(link).filterNot { it.isFolder }
                // Si el enlace apunta a un archivo concreto, se usa solo ese.
                val nodes = link.subFileHandle
                    ?.let { handle -> files.filter { it.handle == handle } }
                    .orEmpty()
                    .ifEmpty { files }
                val label = if (link.isTransfer) "Transfer.it" else "Mega"

                nodes.flatMap { node ->
                    megaExtractor.videoFromNode(node, folderHandle = link.handle).map {
                        val title = if (nodes.size > 1) "${prefix}$label - ${node.name}" else "${prefix}$label"
                        it.copy(videoTitle = title)
                    }
                }
            }
        }
    }

    // HLS (player.zilla): el Cloudflare del reproductor responde 403 a los segmentos si la peticion no
    // parece venir de un navegador dentro del propio reproductor (exige los headers Sec-Fetch-*).
    // Se envian los mismos headers para la playlist y los segmentos, y se comprueba el primer segmento
    // para que un bloqueo se vea como error con su codigo HTTP en vez de quedarse cargando.
    private suspend fun hlsVideos(url: String, prefix: String): List<Video> = withContext(Dispatchers.IO) {
        val m3u = url.replace("play/", "m3u8/")
        val hlsHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .set("Referer", url)
            .set("Sec-Fetch-Site", "same-origin")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Dest", "empty")
            .build()

        val playlistResponse = client.newCall(GET(m3u, hlsHeaders)).execute()
        val playlistCode = playlistResponse.code
        val playlist = playlistResponse.bodyString()
        check(playlistCode in 200..299) { "HLS: la playlist respondio HTTP $playlistCode ($m3u)" }
        check(playlist.trimStart().startsWith("#EXTM3U")) { "HLS: la respuesta no es una playlist ($m3u)" }

        val firstSegment = playlist.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?.let { m3u.toHttpUrl().resolve(it)?.toString() ?: it }
        if (firstSegment != null) {
            val segmentHeaders = hlsHeaders.newBuilder().set("Range", "bytes=0-1023").build()
            val segmentCode = client.newCall(GET(firstSegment, segmentHeaders)).execute().use { it.code }
            check(segmentCode in 200..299) { "HLS: el primer segmento respondio HTTP $segmentCode ($firstSegment)" }
        }

        // Los segmentos son fMP4: se sirven como DASH para poder saltar a cualquier punto.
        val dashUrl = HlsDashServer.register(client, hlsHeaders, m3u, null)
        listOf(Video(videoUrl = dashUrl, videoTitle = "$prefix HLS"))
    }

    private fun findServer(source: String): String? = if (source == "transfer" || source == "transfer.it") {
        "transfer"
    } else if (source == "mega" || source in MEGA_HOSTS) {
        "mega"
    } else if (source == "hls") {
        "player.zilla"
    } else {
        conventions.firstOrNull { (_, names) ->
            names.any { it.lowercase(Locale.ROOT) in source }
        }?.first
    }

    private val conventions = listOf(
        "uns" to listOf("uns.bio", "upnshare"),
        "voe" to listOf("voe", "tubelessceliolymph", "simpulumlamerop", "urochsunloath", "nathanfromsubject", "yip.", "metagnathtuggers", "donaldlineelse"),
        "mp4upload" to listOf("mp4upload"),
        "player.zilla" to listOf("player.zilla", "zilla-networks"),
    )

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        val langPref = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT)!!
        return this.sortedWith(
            compareBy(
                { it.videoTitle.contains(langPref, true) },
                { it.videoTitle.contains("MP4 - ") },
                { it.videoTitle.contains(quality) },
                { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Servidor preferido"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_LANG_KEY
            title = "Idioma preferido"
            entries = PREF_LANG_ENTRIES
            entryValues = PREF_LANG_VALUES
            setDefaultValue(PREF_LANG_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Calidad preferida"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        screen.addSwitchPreference(
            key = PREF_MEGA_SOFTWARE_DECODING_KEY,
            default = true,
            title = "Decodificación por software para Mega",
            summary = "Evita las líneas verdes en el reproductor integrado. Desactívala para usar el decodificador configurado en tu reproductor.",
        )
    }
}
