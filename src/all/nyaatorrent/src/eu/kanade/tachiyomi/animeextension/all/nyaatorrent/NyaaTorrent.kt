package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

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
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.cancellation.CancellationException

@Source
abstract class NyaaTorrent :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences by getPreferencesLazy()

    // Nyaa y Sukebei comparten esta clase: cada una es una fuente generada por el DSL con su
    // propio nombre (antes eran parámetros del constructor de la fábrica).
    private val isSukebei: Boolean get() = name.contains("sukebe", ignoreCase = true)

    private val defaultUrl: String get() = if (isSukebei) "https://sukebei.nyaa.si" else "https://nyaa.si"

    // Categoría por defecto: "Todas" (1_0) en Nyaa y "Anime" (1_1) en Sukebei.
    private val defaultCategoryParam: String get() = if (isSukebei) "1_1" else "1_0"

    // Dominio personalizable desde Ajustes. Con getter (no lazy) para que el cambio aplique
    // sin reiniciar. El valor del DSL solo se usa como metadato y para el deeplink.
    override val baseUrl: String
        get() = preferences.getString(PREF_DOMAIN_KEY, defaultUrl)?.trim()
            .takeIf { !it.isNullOrEmpty() }
            ?.trimEnd('/')
            ?: defaultUrl

    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", baseUrl)

    // ============================== Shared ===============================
    private val animeSelector = "table.torrent-list tbody tr"
    private val animeTitleLinkSelector = "td:nth-child(2) a:not(.comments)"
    private val animeNextPageSelector = "ul.pagination a[rel='next']"
    private val videoExtensions = setOf("mkv", "mp4", "avi", "ogm", "wmv", "ts", "m2ts", "flv")

    private fun animeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.select("td:nth-child(2) a").attr("href"))
        anime.title = element.select(animeTitleLinkSelector).attr("title")
        return anime
    }

    // Datos de la página de un torrent (/view/ID).
    private fun magnetOf(document: Document): String = document.selectFirst("a[href^='magnet:']")?.attr("href").orEmpty()

    // Nyaa publica la fecha en UTC y la guarda también como marca de tiempo exacta en data-timestamp.
    // Se usa esa marca; si no existe, se lee el texto como UTC (antes se leía con la zona del teléfono).
    private fun torrentDateOf(document: Document): Long {
        val element = document.selectFirst("div.panel-body > div:nth-child(1) > div:nth-child(4)") ?: return 0L
        element.attr("data-timestamp").trim().toLongOrNull()?.let { return it * 1000L }
        return parseDate(element.text())
    }

    private fun torrentSizeOf(document: Document): String = document.select("div.panel-body > div:nth-child(4) > div:nth-child(2)").text()

    private fun seedersOf(document: Document): String = document.select("div.panel-body > div:nth-child(2) > div:nth-child(4)").text()

    private fun leechersOf(document: Document): String = document.select("div.panel-body > div:nth-child(3) > div:nth-child(4) > span").text()

    // ======================== Resolution filtering =========================
    // Detecta menciones de resolución en un título o nombre de archivo.
    // Devuelve el set de resoluciones detectadas usando las claves internas
    // ("4k", "1080p", "720p", "480p") sin importar la variante textual usada
    // (ej. "2160p" y "4K" mapean ambos a "4k").
    private val resolutionRegexes: List<Pair<Regex, String>> = listOf(
        Regex("""(?i)\b(2160p|4k|uhd)\b""") to "4k",
        Regex("""(?i)\b1080p\b""") to "1080p",
        Regex("""(?i)\b720p\b""") to "720p",
        Regex("""(?i)\b480p\b""") to "480p",
    )

    private fun detectResolutions(text: String): Set<String> = resolutionRegexes.mapNotNullTo(mutableSetOf()) { (regex, key) ->
        key.takeIf { regex.containsMatchIn(text) }
    }

    private fun ignoredResolutions(): Set<String> = preferences.getStringSet(PREF_IGNORED_RES_KEY, emptySet()) ?: emptySet()

    // Un torrent se oculta por completo solo si TODAS las resoluciones que
    // menciona su título están ignoradas. Si el título es mixto (ej. batch
    // "1080p+720p") y solo una de las dos está ignorada, el torrent se
    // conserva: el filtrado fino de esa resolución concreta ocurre luego a
    // nivel de archivo/episodio dentro del torrent.
    private fun isAnimeFullyIgnored(title: String): Boolean {
        val ignored = ignoredResolutions()
        if (ignored.isEmpty()) return false
        val detected = detectResolutions(title)
        if (detected.isEmpty()) return false
        return detected.all { it in ignored }
    }

    // Nota: se probó también un filtro a nivel de archivo/episodio individual
    // (útil para batches mixtos con varias resoluciones), pero el SDK
    // (SAnime) no expone si el anime ya está en la biblioteca, así que no es
    // posible aplicar ese filtro solo a descubrimiento sin arriesgar afectar
    // también las actualizaciones de anime ya guardado. Por eso el filtrado
    // se queda únicamente a nivel de torrent (ver isAnimeFullyIgnored).

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get("$baseUrl/?f=0&c=$defaultCategoryParam&p=$page&s=seeders&o=desc", headers).useAsJsoup()
        return parseAnimeList(document)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get("$baseUrl/?f=0&c=$defaultCategoryParam&p=$page", headers).useAsJsoup()
        return parseAnimeList(document)
    }

    // Listado de torrents (Populares, Recientes y Búsqueda): filas de la tabla, siguiente
    // página y descarte de los torrents cuyas resoluciones están todas ignoradas.
    private fun parseAnimeList(document: Document): AnimesPage {
        val animes = document.select(animeSelector).map(::animeFromElement)
        val hasNextPage = document.selectFirst(animeNextPageSelector) != null
        return AnimesPage(animes.filterNot { isAnimeFullyIgnored(it.title) }, hasNextPage)
    }

    // ====================== Título del sintético (group) ======================
    // El título es lo que Aniyomi usa para buscar en los trackers, así que debe ser el nombre de la
    // serie y nada más: sin etiquetas de grupo, resolución, códec ni operadores de búsqueda.
    // 1) Se toma del primer resultado de la búsqueda (el nombre real de la publicación).
    // 2) Solo se acepta si contiene todas las palabras de la búsqueda; si no (o si la petición
    //    falla), se usa el texto de la búsqueda ya limpio.
    private val torrentTagRegex = Regex("""\[[^\]]*]|\{[^}]*\}|\([^)]*\)""")

    // Nombre de la serie a partir del título de un torrent:
    // "[Erai-raws] Kusuriya no Hitorigoto 3rd Season - 01v2 [1080p ...]" -> "Kusuriya no Hitorigoto 3rd Season".
    private fun seriesTitleFromTorrentTitle(torrentTitle: String): String {
        val withoutTags = torrentTitle.replace(torrentTagRegex, " ").replace(whitespaceRegex, " ").trim()
        var series = withoutTags
        for (pattern in releasePatterns) {
            val match = pattern.find(withoutTags) ?: continue
            series = withoutTags.substring(0, match.range.first)
            break
        }
        return series.trim().trimEnd('-', ' ').trim()
    }

    private fun titleMatchesQuery(title: String, query: String): Boolean {
        val haystack = title.lowercase()
        return malTokens(query).all { haystack.contains(it) }
    }

    private fun chooseGroupTitle(query: String, firstResultTitle: String?): String {
        val fromQuery = cleanGroupQuery(query).ifEmpty { query.trim() }
        val fromResults = firstResultTitle?.let { seriesTitleFromTorrentTitle(it) }.orEmpty()
        return if (fromResults.isNotEmpty() && titleMatchesQuery(fromResults, fromQuery)) fromResults else fromQuery
    }

    private suspend fun groupTitle(query: String, encodedQuery: String, categoryParam: String): String {
        val firstTitle = tryOrNull {
            val searchUrl = "$baseUrl/?f=0&c=$categoryParam&s=id&o=desc&q=$encodedQuery&p=1"
            val document = client.get(searchUrl, headers).useAsJsoup()
            document.selectFirst("$animeSelector $animeTitleLinkSelector")?.attr("title")
        }
        return chooseGroupTitle(query, firstTitle)
    }

    // ======================= MyAnimeList (API oficial v2) =======================
    // El cliente y los datos de MAL viven en Mal.kt. Aquí solo se conecta con los Ajustes y la caché.
    private val malClient: MalClient by lazy {
        MalClient(client, { preferences.getString(PREF_MAL_CLIENT_ID_KEY, "").orEmpty() }, torrentCache)
    }

    // Empareja el texto de la búsqueda con MAL, quitando antes etiquetas, grupos y calidades como en group.
    private fun findMalMatch(rawQuery: String): MalMatch = malClient.findMatch(cleanGroupQuery(rawQuery).ifEmpty { rawQuery.trim() })

    // Entrada sintética (group). Con "mal" lleva el ID en la URL (&mal=ID), y desde ahí el estado,
    // la portada y el título salen de MyAnimeList.
    private fun buildGroupAnime(groupRequest: GroupRequest, mal: MalAnime?, title: String, note: String? = null): SAnime {
        val options = groupRequest.options
        val realQuery = options.query
        val encodedQuery = URLEncoder.encode(realQuery, "UTF-8")
        // gmode solo viaja en la URL cuando no es "agrupar todo": así las URLs de los
        // sintéticos ya guardados (sin gmode) siguen idénticas y se comportan igual.
        val modeParam = if (groupRequest.mode != GROUP_MODE_ALL) "&gmode=${groupRequest.mode}" else ""
        // gstatus sigue la misma lógica: solo viaja en la URL cuando no es "desconocido".
        val statusParam = statusUrlParam(options.status)
        val malParam = malUrlParam(mal)
        val effectiveStatus = resolveStatus(mal, options.status)
        val extraLabels = groupExtraLabels(groupRequest.mode, effectiveStatus)
        return SAnime.create().apply {
            this.title = title
            url = "/?f=0&c=$defaultCategoryParam&s=id&o=desc&q=$encodedQuery&p=1&grouped=1$modeParam$statusParam$malParam"
            thumbnail_url = mal?.picture ?: NyaaCovers.groupUrl(groupRequest.mode)
            status = effectiveStatus
            description = buildString {
                append("Búsqueda agrupada: \"$realQuery\"\n\nTodos los episodios de todos los torrents que coincidan con esta búsqueda.")
                append(extraLabels)
                if (mal != null) append("\n\n${malSummaryLine(mal)}")
                if (note != null) append("\n\n$note")
            }
        }
    }

    private suspend fun searchGrouped(groupRequest: GroupRequest): AnimesPage {
        val options = groupRequest.options
        val realQuery = options.query

        // ::mal=ID → anime exacto de MAL.
        val malId = options.malId
        if (malId != null) {
            val mal = withContext(Dispatchers.IO) { malClient.details(malId) }
                ?: throw Exception("No se pudo leer el anime $malId de MyAnimeList. Revisa el ID y tu Client ID en Ajustes.")
            return AnimesPage(listOf(buildGroupAnime(groupRequest, mal, mal.title)), false)
        }

        // ::mal → coincidencia clara = sintético directo; si no, lista de candidatos para elegir.
        // Si MAL se pidió solo desde el panel (modo silencioso) y no hay Client ID o MAL falla,
        // se agrupa como siempre, sin MAL.
        var note: String? = null
        val useMal = options.malRequested && !(options.malQuiet && !malClient.isConfigured)
        if (useMal) {
            val match = try {
                withContext(Dispatchers.IO) { findMalMatch(realQuery) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!options.malQuiet) throw e
                note = "No se pudo consultar MyAnimeList: ${e.message}"
                null
            }
            if (match != null) {
                val best = match.best
                if (best != null) {
                    return AnimesPage(listOf(buildGroupAnime(groupRequest, best, best.title)), false)
                }
                if (match.candidates.isNotEmpty()) {
                    val repeated = repeatedTitles(match.candidates)
                    val animes = match.candidates.map { mal -> buildGroupAnime(groupRequest, mal, matchTitle(mal, repeated)) }
                    return AnimesPage(animes, false)
                }
                note = "No se encontró una coincidencia en MyAnimeList."
            }
        }

        val encodedQuery = URLEncoder.encode(realQuery, "UTF-8")
        val seriesTitle = groupTitle(realQuery, encodedQuery, defaultCategoryParam)
        return AnimesPage(listOf(buildGroupAnime(groupRequest, null, seriesTitle, note)), false)
    }

    // ================== Group: versiones de un capítulo (01 / 01v2) ==================
    // Modos de agrupación (solo aplican a group):
    //  - GROUP_MODE_ALL (0): comportamiento original, se cargan todos los torrents.
    //  - GROUP_MODE_LATEST (1): si un capítulo tiene varias versiones (01, 01v2...), se queda la más alta.
    //  - GROUP_MODE_ORIGINAL (2): se queda la versión original (la más baja) e ignora las nuevas.
    // Dos torrents son "el mismo capítulo" si tienen el mismo número de episodio y el resto del
    // título es idéntico (sin el CRC). Si cambia cualquier otra cosa (resolución, audio, grupo) se
    // conservan ambos. Los torrents sin número de episodio claro (batches) nunca se descartan.
    private data class GroupRequest(val options: SyntheticOptions, val mode: Int)

    private data class ReleaseInfo(val episode: Float, val version: Int, val key: String)

    private val crcRegex = Regex("""\[[0-9A-Fa-f]{8}]""")
    private val releasePatterns = listOf(
        // "Título - 01v2 [1080p ...]" / "Título - 12.5 (1080p)"
        Regex("""\s-\s(\d{1,4}(?:\.\d)?)(?:[vV](\d+))?(?=\s|\[|\(|$)"""),
        // "Título S01E05v2"
        Regex("""\b[Ss]\d{1,2}[Ee](\d{1,4})(?:[vV](\d+))?(?![A-Za-z0-9])"""),
    )

    private fun parseSyntheticOptions(rawQuery: String, filters: AnimeFilterList): SyntheticOptions {
        val panelState = filters.firstInstanceOrNull<GroupStatusFilter>()?.state
        val panelMal = panelState == PANEL_STATUS_MAL
        val panelStatus = if (panelState == null || panelMal) SAnime.UNKNOWN else panelState - 1
        val suffixes = splitSuffixes(rawQuery)
        val status = suffixes.status ?: panelStatus
        // El "Automático" del panel no se aplica si se escribió un estado manual (::e / ::c / ::d).
        val malRequested = suffixes.malRequested || (panelMal && suffixes.status == null)
        // Si MAL viene solo del panel (no se escribió ::mal), un fallo de MAL no rompe la búsqueda.
        val malQuiet = malRequested && !suffixes.malRequested
        return SyntheticOptions(suffixes.query, status, malRequested, suffixes.malId, malQuiet, suffixes.name)
    }

    // Un prefijo numerado (group1:/group2:) manda sobre el panel de filtros.
    // "group:" y la casilla "Agrupar resultados" usan el modo elegido en "Modo de agrupación".
    // El sufijo "::e/::c/::d" manda sobre el filtro "Estado de emisión"; su opción "Automático (MyAnimeList)"
    // (la de por defecto) equivale a añadir "::mal" a la búsqueda.
    private fun parseGroupRequest(rawQuery: String, filters: AnimeFilterList): GroupRequest? {
        val panelMode = filters.firstInstanceOrNull<GroupModeFilter>()?.state?.let { groupModeFromPanel(it) } ?: GROUP_MODE_ALL
        val options = parseSyntheticOptions(rawQuery, filters)
        val query = options.query
        val shouldGroup = filters.firstInstanceOrNull<SyntheticTypeFilter>()?.state == SYNTH_GROUP && query.isNotEmpty()
        val (mode, groupQuery) = when {
            query.startsWith(PREFIX_GROUP_LATEST) -> GROUP_MODE_LATEST to query.removePrefix(PREFIX_GROUP_LATEST).trim()
            query.startsWith(PREFIX_GROUP_ORIGINAL) -> GROUP_MODE_ORIGINAL to query.removePrefix(PREFIX_GROUP_ORIGINAL).trim()
            query.startsWith(PREFIX_GROUP) -> panelMode to query.removePrefix(PREFIX_GROUP).trim()
            shouldGroup -> panelMode to query
            else -> return null
        }
        return GroupRequest(options.copy(query = groupQuery), mode)
    }

    // Extrae (número de episodio, versión, clave del resto del título) de un título de torrent.
    // La clave es el título sin el CRC y con el número+versión sustituidos por un marcador.
    private fun parseReleaseInfo(title: String): ReleaseInfo? {
        for (pattern in releasePatterns) {
            val match = pattern.find(title) ?: continue
            val episode = match.groupValues[1].toFloatOrNull() ?: continue
            val version = match.groupValues[2].toIntOrNull() ?: 1
            val key = title.replaceRange(match.range, " # ")
                .replace(crcRegex, "")
                .lowercase()
                .replace(whitespaceRegex, " ")
                .trim()
            return ReleaseInfo(episode, version, key)
        }
        return null
    }

    private fun <T> applyVersionMode(items: List<T>, mode: Int, titleOf: (T) -> String): List<T> {
        if (mode == GROUP_MODE_ALL) return items
        val infos = items.map { parseReleaseInfo(titleOf(it)) }
        val chosenVersion = HashMap<Pair<String, Float>, Int>()
        for (info in infos) {
            if (info == null) continue
            val id = info.key to info.episode
            val current = chosenVersion[id]
            chosenVersion[id] = when {
                current == null -> info.version
                mode == GROUP_MODE_LATEST -> maxOf(current, info.version)
                else -> minOf(current, info.version)
            }
        }
        return items.filterIndexed { index, _ ->
            val info = infos[index] ?: return@filterIndexed true
            chosenVersion[info.key to info.episode] == info.version
        }
    }

    // =============================== Search ===============================
    // Última búsqueda escrita en la barra (solo en memoria): permite saber si cambió la barra
    // o si se editó el campo del panel.
    private var lastBarQuery: String? = null

    // Texto efectivo de la búsqueda cuando el panel tiene el campo "Búsqueda para agrupar":
    // - barra vacía → manda el campo; campo vacío → manda la barra;
    // - barra distinta a la última → manda la barra (búsqueda nueva);
    // - barra igual a la última → manda el campo (se editó desde el panel).
    // Además el campo se rellena con el texto efectivo, para que al reabrir el panel muestre la búsqueda actual.
    private fun resolveSearchQuery(query: String, filters: AnimeFilterList): String {
        val field = filters.firstInstanceOrNull<GroupQueryFilter>() ?: return query
        val bar = query.trim()
        val panel = field.state.trim()
        val effective = when {
            bar.isEmpty() -> panel
            panel.isEmpty() -> bar
            bar != lastBarQuery -> bar
            else -> panel
        }
        lastBarQuery = bar
        field.state = effective
        return when (filters.firstInstanceOrNull<SyntheticTypeFilter>()?.state) {
            SYNTH_DBATCH -> toDbatchQuery(effective)
            SYNTH_SINGLE -> toCustomTorrentQuery(effective)
            else -> effective
        }
    }

    // "2170358", "2170358::1-12--5" o un enlace de Nyaa (con o sin "::rango") → "dbatch:ID[::rango]".
    // También se acepta el formato anterior con un solo ":". Si ya trae un prefijo escrito a mano
    // (dbatch:, group:...), se respeta tal cual.
    private val dbatchRangeRegex = Regex("""\s*::?\s*(\d[\d-]*)\s*$""")

    private fun toDbatchQuery(text: String): String {
        if (text.isBlank() || text.startsWith(PREFIX_DBATCH) || text.startsWith(PREFIX_GROUP)) return text
        // Los sufijos (::mal, ::e, ::N=...) se separan primero y se conservan al final. El rango también
        // usa "::", por eso no se corta en el primer "::" sino donde empiezan los sufijos reconocidos.
        val trimmed = text.trim()
        val main = splitSuffixes(trimmed).query
        val tail = trimmed.substring(main.length).trim().let { if (it.isEmpty()) "" else " $it" }
        val range = dbatchRangeRegex.find(main)
        val base = if (range != null) main.substring(0, range.range.first) else main
        val id = extractTorrentId(base)
            ?: throw Exception("Para dividir un batch escribe el ID o el enlace del torrent, con el rango opcional (ej. 2170358::1-12).")
        val dbatch = if (range != null) "$PREFIX_DBATCH$id::${range.groupValues[1]}" else "$PREFIX_DBATCH$id"
        return dbatch + tail
    }

    // "2120705" o un enlace de Nyaa (con sufijos opcionales) → "torrent:ID ...". Si ya trae un prefijo
    // escrito a mano, se respeta tal cual.
    private fun toCustomTorrentQuery(text: String): String {
        val prefixes = listOf(PREFIX_TORRENT, PREFIX_DBATCH, PREFIX_GROUP, PREFIX_GROUP_LATEST, PREFIX_GROUP_ORIGINAL)
        if (text.isBlank() || prefixes.any { text.startsWith(it) }) return text
        val trimmed = text.trim()
        val main = splitSuffixes(trimmed).query
        val tail = trimmed.substring(main.length).trim().let { if (it.isEmpty()) "" else " $it" }
        val id = extractTorrentId(main)
            ?: throw Exception("Para personalizar un torrent escribe su ID o su enlace de Nyaa (ej. 2120705).")
        return "$PREFIX_TORRENT$id$tail"
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = searchResolved(page, resolveSearchQuery(query, filters), filters)

    private suspend fun searchResolved(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val groupRequest = parseGroupRequest(query, filters)
        val looseTorrentId = extractTorrentId(query)
        return when {
            query.startsWith(PREFIX_TORRENT) -> {
                val options = parseSyntheticOptions(query, filters)
                val id = extractTorrentId(options.query.removePrefix(PREFIX_TORRENT))
                    ?: throw Exception("Para personalizar un torrent escribe su ID o su enlace de Nyaa (ej. 2120705).")
                customTorrentEntries(client.get("$baseUrl/view/$id", headers).useAsJsoup(), id, options)
            }
            query.startsWith(PREFIX_SEARCH) -> {
                val id = query.removePrefix(PREFIX_SEARCH).trim()
                searchAnimeByIdParse(client.get("$baseUrl/view/$id", headers).useAsJsoup(), id)
            }
            looseTorrentId != null -> {
                // ID suelto (2170358) o enlace de Nyaa (https://nyaa.si/view/2170358).
                // Si ese torrent no existe, se cae a la búsqueda normal con el mismo texto.
                val response = client.get("$baseUrl/view/$looseTorrentId", headers, ensureSuccess = false)
                if (response.isSuccessful) {
                    searchAnimeByIdParse(response.useAsJsoup(), looseTorrentId)
                } else {
                    response.close()
                    searchDefault(page, query, filters)
                }
            }
            query.startsWith(PREFIX_DBATCH) -> {
                val options = parseSyntheticOptions(query, filters)
                // "dbatch:ID" o "dbatch:ID::rango" (también vale el formato anterior "dbatch:ID:rango").
                val body = options.query.removePrefix(PREFIX_DBATCH)
                val id = body.substringBefore(":").trim()
                val rangeSpec = body.substringAfter(":", "").trimStart(':').trim().ifEmpty { null }
                searchAnimeByDbatchParse(client.get("$baseUrl/view/$id", headers).useAsJsoup(), id, rangeSpec, options)
            }
            groupRequest != null -> searchGrouped(groupRequest)
            else -> searchDefault(page, query, filters)
        }
    }

    private fun searchAnimeByIdParse(document: Document, torrentId: String): AnimesPage {
        // parseDetails no rellena url ni title, y en Aniyomi son obligatorios
        // (sin ellos el resultado falla con "lateinit property url has not been initialized").
        val details = parseDetails(document).apply {
            url = "/view/$torrentId"
            title = torrentPageTitle(document).ifEmpty { "Torrent $torrentId" }
        }
        return AnimesPage(listOf(details), false)
    }

    private fun parseRangeSpec(rangeSpec: String, videoFiles: List<VideoFile>): List<VideoFile> {
        val segments = rangeSpec.split("--")
        val excluded = segments.drop(1).mapNotNull { it.toIntOrNull() }.toSet()
        val rangeBounds = segments.first().split("-")
        val from = rangeBounds.getOrNull(0)?.toIntOrNull() ?: return emptyList()
        val to = rangeBounds.getOrNull(1)?.toIntOrNull() ?: return emptyList()
        return videoFiles.filter { it.index in from..to && it.index !in excluded }
    }

    // La página de un torrent tiene varios h3.panel-title ("File list", "Comments - N"...): el título del
    // torrent es solo el primero. Con select(...).text() se unían todos y el título salía contaminado.
    private fun torrentPageTitle(document: Document): String = document.selectFirst("h3.panel-title")?.text().orEmpty()

    private val squareCurlyTagRegex = Regex("""\[[^\]]*]|\{[^}]*\}""")

    // Título limpio de un torrent tipo batch: sin etiquetas [..], grupo, resolución, códec ni "batch".
    private fun cleanBatchTitle(torrentTitle: String): String {
        val series = seriesTitleFromTorrentTitle(torrentTitle)
        val cleaned = cleanGroupQuery(series).ifEmpty { series }
        if (cleaned.length >= 3) return cleaned
        // MAL no busca textos de menos de 3 caracteres ("86 (Eighty Six)" quedaría en "86"): en ese caso
        // se conserva también el texto entre paréntesis ("86 Eighty Six").
        var retry = torrentTitle.replace(squareCurlyTagRegex, " ").replace('(', ' ').replace(')', ' ')
            .replace(whitespaceRegex, " ").trim()
        for (pattern in releasePatterns) {
            val match = pattern.find(retry) ?: continue
            retry = retry.substring(0, match.range.first)
            break
        }
        retry = cleanGroupQuery(retry.trim().trimEnd('-', ' ').trim())
        return retry.ifEmpty { cleaned }.ifEmpty { torrentTitle }
    }

    // Entrada de un dbatch con rango. Con MAL lleva &mal=ID en la URL; el estado manual va en &gstatus=
    // y el nombre manual (::N=) en &name=, para poder rehacer la receta en los detalles.
    private fun buildDbatchRangeAnime(
        torrentId: String,
        indices: String,
        rangeSpec: String,
        torrentTitle: String,
        title: String,
        mal: MalAnime?,
        options: SyntheticOptions?,
    ): SAnime {
        val manualStatus = options?.status ?: SAnime.UNKNOWN
        val params = syntheticUrlParams(mal, manualStatus, options?.name)
        return SAnime.create().apply {
            this.title = title
            url = "/view/$torrentId?dbatch=$indices&range=$rangeSpec$params"
            thumbnail_url = mal?.picture ?: NyaaCovers.batchUrl()
            status = resolveStatus(mal, manualStatus)
            description = "Parte de: $torrentTitle\nRango: $rangeSpec"
        }
    }

    // Resuelve las coincidencias de MAL de un sintético: ::mal=ID fuerza un anime, ::mal (o el Automático del
    // panel) empareja por texto y, si no hay coincidencia clara, devuelve varios candidatos. Sin MAL → [null].
    private suspend fun resolveMalMatches(searchText: String, options: SyntheticOptions?): List<MalAnime?> {
        var matches: List<MalAnime?> = listOf(null)
        if (options != null && options.malRequested && !(options.malQuiet && !malClient.isConfigured)) {
            try {
                val malId = options.malId
                if (malId != null) {
                    val mal = withContext(Dispatchers.IO) { malClient.details(malId) }
                        ?: throw Exception("No se pudo leer el anime $malId de MyAnimeList. Revisa el ID y tu Client ID en Ajustes.")
                    matches = listOf(mal)
                } else {
                    val match = withContext(Dispatchers.IO) { findMalMatch(searchText) }
                    val best = match.best
                    matches = when {
                        best != null -> listOf(best)
                        match.candidates.isNotEmpty() -> match.candidates
                        else -> listOf(null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!options.malQuiet) throw e
            }
        }
        return matches
    }

    // "Personalizar torrent": un torrent completo (película, batch que no se divide...) con título limpio y,
    // si se pide, los datos de MAL. La lista de episodios es la de siempre para un torrent suelto.
    private suspend fun customTorrentEntries(document: Document, torrentId: String, options: SyntheticOptions): AnimesPage {
        val torrentTitle = torrentPageTitle(document).ifEmpty { "Torrent $torrentId" }
        val cleanTitle = cleanBatchTitle(torrentTitle)
        val customName = options.name
        val matches = resolveMalMatches(customName ?: cleanTitle, options)
        val base = parseDetails(document)
        val titles = syntheticTitles(matches, customName, cleanTitle)
        val animes = matches.zip(titles) { mal, title -> buildCustomTorrentAnime(torrentId, title, mal, options, base) }
        return AnimesPage(animes, false)
    }

    // La url lleva "custom=1" (marca de torrent personalizado), &mal=ID, &gstatus= y &name=, igual que en dbatch.
    private fun buildCustomTorrentAnime(torrentId: String, title: String, mal: MalAnime?, options: SyntheticOptions, base: SAnime): SAnime {
        val manualStatus = options.status
        val params = syntheticUrlParams(mal, manualStatus, options.name)
        return SAnime.create().apply {
            this.title = title
            url = "/view/$torrentId?custom=1$params"
            thumbnail_url = mal?.picture ?: base.thumbnail_url
            status = resolveStatus(mal, manualStatus)
            description = base.description
        }
    }

    // Detalles de un torrent personalizado (url con custom=1). Igual que en group y dbatch, MyAnimeList manda
    // sobre el estado manual (::e / ::c), que queda de respaldo.
    private fun applyCustomTorrentDetails(anime: SAnime, location: String, torrentId: String) {
        val malId = malIdFromUrl(location)
        val mal = malId?.let { malClient.details(it) }
        val manualStatus = groupStatusFromUrl(location)
        anime.status = resolveStatus(mal, manualStatus)
        val customName = urlParam(location, "name")?.let { URLDecoder.decode(it, "UTF-8") }
        val recipe = syntheticRecipe(torrentId, customName, malId, manualStatus)
        anime.description = if (mal != null) {
            malDescription(mal, recipe)
        } else {
            listOfNotNull(anime.description, "`$recipe`").joinToString("\n\n")
        }
        // Se conservan las etiquetas del torrent (seeders, leechers, tamaño) y se añaden las de MAL.
        if (mal != null) applyMalMetadata(anime, mal)
    }

    // Igual que en group: ::mal=ID fuerza un anime, ::mal (o el Automático del panel) empareja con MAL y, si no
    // hay coincidencia clara, devuelve varios candidatos para elegir. ::N=... manda sobre cualquier título.
    private suspend fun dbatchRangeEntries(
        torrentId: String,
        indices: String,
        rangeSpec: String,
        torrentTitle: String,
        options: SyntheticOptions?,
    ): List<SAnime> {
        val cleanTitle = cleanBatchTitle(torrentTitle)
        val customName = options?.name
        val matches = resolveMalMatches(customName ?: cleanTitle, options)
        val titles = syntheticTitles(matches, customName, cleanTitle)
        return matches.zip(titles) { mal, title ->
            buildDbatchRangeAnime(torrentId, indices, rangeSpec, torrentTitle, title, mal, options)
        }
    }

    private suspend fun searchAnimeByDbatchParse(
        document: Document,
        torrentId: String,
        rangeSpec: String? = null,
        options: SyntheticOptions? = null,
    ): AnimesPage {
        val magnet = magnetOf(document)
        if (magnet.isEmpty()) return AnimesPage(emptyList(), false)

        val videoFiles = extractVideoFiles(document)
        if (videoFiles.isEmpty()) return AnimesPage(emptyList(), false)

        val torrentTitle = torrentPageTitle(document)

        if (rangeSpec != null) {
            val filteredFiles = parseRangeSpec(rangeSpec, videoFiles)
            if (filteredFiles.isEmpty()) return AnimesPage(emptyList(), false)
            val indices = filteredFiles.joinToString(",") { it.index.toString() }
            return AnimesPage(dbatchRangeEntries(torrentId, indices, rangeSpec, torrentTitle, options), false)
        }

        data class GroupKey(val parent: String, val sub: String)
        val groups = videoFiles.groupBy { GroupKey(it.parentFolder, it.subFolder) }

        val animes = if (groups.size == 1) {
            videoFiles.map { file ->
                val fileName = file.fileName.substringBeforeLast(".")
                SAnime.create().apply {
                    title = "[${file.index}] $fileName"
                    url = "/view/$torrentId?dbatch=${file.index}"
                    thumbnail_url = NyaaCovers.batchUrl()
                    description = "Parte de: $torrentTitle"
                }
            }
        } else {
            groups.map { (key, files) ->
                val indices = files.joinToString(",") { it.index.toString() }
                val label = when {
                    key.parent.isNotEmpty() && key.sub.isNotEmpty() ->
                        "${key.parent} / ${key.sub}"
                    key.parent.isNotEmpty() -> key.parent
                    key.sub.isNotEmpty() -> key.sub
                    else -> torrentTitle
                }
                SAnime.create().apply {
                    title = label
                    url = "/view/$torrentId?dbatch=$indices"
                    thumbnail_url = NyaaCovers.batchUrl()
                    description = "Parte de: $torrentTitle"
                }
            }
        }

        return AnimesPage(animes, false)
    }

    // Búsqueda normal en la lista de Nyaa (con orden, filtro, categoría y agrupación).
    private suspend fun searchDefault(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val typeFilter = filters.firstInstanceOrNull<SyntheticTypeFilter>()
        val shouldGroup = typeFilter?.state == SYNTH_GROUP && query.isNotEmpty()
        val cleanQuery = when {
            shouldGroup -> query
            query.startsWith(PREFIX_GROUP) -> query.removePrefix(PREFIX_GROUP)
            else -> query
        }
        val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8")
        var sortParam = "id"
        var sortDirection = "desc"
        var filterParam = "0"
        var categoryParam = defaultCategoryParam
        filters.forEach { filter ->
            when (filter) {
                is SortList -> {
                    sortParam = availableSorts[filter.state?.index ?: 0].id
                    sortDirection = if (filter.state?.ascending == true) "asc" else "desc"
                }
                is FilterList -> filterParam = availableFilters[filter.state].id
                is CategoriesList -> categoryParam = availableCategories[filter.state].id
                else -> {}
            }
        }
        val groupedParam = if (shouldGroup) "&grouped=1" else ""
        val url = "$baseUrl/?f=$filterParam&c=$categoryParam&s=$sortParam&o=$sortDirection&q=$encodedQuery&p=$page$groupedParam"
        return parseAnimeList(client.get(url, headers).useAsJsoup())
    }

    // ======================= Anime Details / Episodes ======================
    // La página del anime se descarga una sola vez y se comparte entre detalles y episodios.
    // La url interna codifica el tipo de entrada (view, grouped=1, dbatch=...), y tanto los
    // detalles como los episodios la leen de la url final de la respuesta.
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val response = client.get(getAnimeUrl(anime), headers)
        val pageUrl = response.request.url
        val document = response.useAsJsoup()
        return SAnimeUpdate(
            anime = if (fetchDetails) withContext(Dispatchers.IO) { applyDetails(anime, document) } else anime,
            // Los episodios agrupados y los batches consultan más páginas de forma bloqueante.
            episodes = if (fetchEpisodes) withContext(Dispatchers.IO) { parseEpisodes(document, pageUrl) } else episodes,
        )
    }

    private fun applyDetails(anime: SAnime, document: Document): SAnime {
        val parsed = parseDetailsResult(document)
        val details = parsed.anime
        details.thumbnail_url?.let { anime.thumbnail_url = it }
        details.genre?.let { anime.genre = it }
        details.description?.let { anime.description = it }
        details.author?.let { anime.author = it }
        anime.status = details.status
        // Sintéticos con MAL: el título pasa a ser el de MAL (la app puede ignorarlo si ya hay uno guardado).
        parsed.malTitle?.let { anime.title = it }
        return anime
    }

    private val imageUrlRegex = Regex(
        """\b(http|https)?:\S+(?:jpg|png|gif|bmp|webp|tiff|jpeg)(?!\.html)\b""",
        RegexOption.IGNORE_CASE,
    )

    private fun statsGenre(seeders: String, leechers: String, size: String): String = "↑ Seeders: $seeders, ↓ Leechers: $leechers, Tamaño: $size"

    // Detalles leídos de la página y, en un group con MyAnimeList, el título de MAL (así no se pide dos veces).
    private class ParsedDetails(val anime: SAnime, val malTitle: String? = null)

    private fun parseDetails(document: Document): SAnime = parseDetailsResult(document).anime

    private fun parseDetailsResult(document: Document): ParsedDetails {
        val location = document.location()
        return if (location.contains("grouped=1")) {
            parseGroupedDetails(document, location)
        } else {
            ParsedDetails(parseTorrentDetails(document, location))
        }
    }

    // Sintético group: estadísticas sumadas de todos los torrents y, si hay MAL, sus datos.
    private fun parseGroupedDetails(document: Document, location: String): ParsedDetails {
        val anime = SAnime.create()
        val groupMode = groupModeFromUrl(location)
        val rows = applyVersionMode(document.select(animeSelector), groupMode) {
            it.select(animeTitleLinkSelector).attr("title")
        }
        val totalSeeders = rows.sumOf {
            it.select("td:nth-child(6)").text().trim().toIntOrNull() ?: 0
        }
        val totalLeechers = rows.sumOf {
            it.select("td:nth-child(7)").text().trim().toIntOrNull() ?: 0
        }
        val totalSize = sumSizeTexts(
            rows.mapNotNull { it.select("td:nth-child(4)").text().trim().takeIf { s -> s.isNotEmpty() } },
        )
        anime.genre = statsGenre(totalSeeders.toString(), totalLeechers.toString(), totalSize)
        anime.thumbnail_url = NyaaCovers.groupUrl(groupMode)

        // Extraer query de la URL para mostrarlo en la descripción
        val query = location.substringAfter("&q=").substringBefore("&")
            .replace("+", " ").let { URLDecoder.decode(it, "UTF-8") }
        val modePrefix = when (groupMode) {
            GROUP_MODE_LATEST -> PREFIX_GROUP_LATEST
            GROUP_MODE_ORIGINAL -> PREFIX_GROUP_ORIGINAL
            else -> PREFIX_GROUP
        }
        val groupStatus = groupStatusFromUrl(location)
        val malId = malIdFromUrl(location)
        val mal = malId?.let { malClient.details(it) }
        // MyAnimeList manda sobre el estado guardado en la URL (::e / ::c), que queda solo de respaldo.
        val effectiveStatus = resolveStatus(mal, groupStatus)
        anime.status = effectiveStatus
        if (mal != null) applyMalMetadata(anime, mal)
        val recipe = syntheticRecipe("$modePrefix$query", null, malId, groupStatus)
        anime.description = if (mal != null) {
            // Con MyAnimeList: enlace a su ficha y sinopsis arriba; la receta con la que se creó el sintético
            // va al final como código en línea (el prefijo group/group1/group2 ya indica el modo).
            malDescription(mal, recipe)
        } else {
            "$recipe${groupExtraLabels(groupMode, effectiveStatus)}"
        }
        return ParsedDetails(anime, mal?.title)
    }

    // Torrent suelto, dbatch con rango o torrent personalizado: los tres muestran las estadísticas del torrent.
    private fun parseTorrentDetails(document: Document, location: String): SAnime {
        val anime = SAnime.create()
        val torrentId = torrentIdFromUrl(location)
        anime.genre = statsGenre(seedersOf(document), leechersOf(document), torrentSizeOf(document))
        if (location.contains("dbatch=")) {
            applyDbatchDetails(anime, location, torrentId)
        } else {
            applySingleTorrentDetails(anime, document, location, torrentId)
        }
        return anime
    }

    private fun applyDbatchDetails(anime: SAnime, location: String, torrentId: String) {
        val rangeParam = urlParam(location, "range").orEmpty()
        val prefix = if (rangeParam.isNotEmpty()) "dbatch:$torrentId::$rangeParam" else "dbatch:$torrentId"
        val malId = malIdFromUrl(location)
        val mal = malId?.let { malClient.details(it) }
        val manualStatus = groupStatusFromUrl(location)
        // Igual que en group: MyAnimeList manda sobre el estado manual (::e / ::c), que queda de respaldo.
        anime.status = resolveStatus(mal, manualStatus)
        val customName = urlParam(location, "name")?.let { URLDecoder.decode(it, "UTF-8") }
        val recipe = syntheticRecipe(prefix, customName, malId, manualStatus)
        anime.description = if (mal != null) malDescription(mal, recipe) else recipe
        anime.thumbnail_url = NyaaCovers.batchUrl()
        if (mal != null) applyMalMetadata(anime, mal)
    }

    private fun applySingleTorrentDetails(anime: SAnime, document: Document, location: String, torrentId: String) {
        val desc = document.select("#torrent-description").text()
        anime.description = buildString {
            if (torrentId.isNotEmpty()) append("ID: $torrentId\n\n")
            append(desc)
        }
        anime.author = document.select("a[title=user]").text()
        imageUrlRegex.find(desc)?.let { anime.thumbnail_url = it.value }
        if (location.contains("custom=1")) applyCustomTorrentDetails(anime, location, torrentId)
    }

    // ============================== Episodes ==============================
    private fun extractSeedersLeechers(document: Document): String = "↑${seedersOf(document)} ↓${leechersOf(document)}"

    // Convierte tamaños tipo "364.9 MiB" o "1.4 GiB" a MiB, suma, y formatea.
    private fun sumSizeTexts(sizes: List<String>): String {
        val totalMiB = sizes.sumOf { raw ->
            val parts = raw.trim().split(" ")
            val value = parts.getOrNull(0)?.toDoubleOrNull() ?: 0.0
            when (parts.getOrNull(1)?.uppercase()) {
                "GIB" -> value * 1024.0
                "MIB" -> value
                "KIB" -> value / 1024.0
                else -> 0.0
            }
        }
        return if (totalMiB >= 1024.0) {
            "%.2f GiB".format(totalMiB / 1024.0)
        } else {
            "%.1f MiB".format(totalMiB)
        }
    }

    // `pageUrl` es la url final de la página del anime: indica si es agrupado, batch o torrent suelto.
    private fun parseEpisodes(document: Document, pageUrl: HttpUrl): List<SEpisode> {
        val urlString = pageUrl.toString()
        return when {
            urlString.contains("grouped=1") -> episodeListGroupedParse(urlString)
            urlString.contains("dbatch=") -> episodeListDbatchParse(document, pageUrl)
            else -> episodeListSingleParseDocument(document, torrentIdFromUrl(urlString), includeSeedersLeechers = false, malId = malIdFromUrl(urlString))
        }
    }

    private fun episodeListDbatchParse(document: Document, pageUrl: HttpUrl): List<SEpisode> {
        val magnet = magnetOf(document)
        if (magnet.isEmpty()) return emptyList()

        val torrentId = torrentIdFromUrl(pageUrl.toString())

        val rawDbatch = pageUrl.queryParameter("dbatch") ?: return emptyList()
        val allowedIndices = rawDbatch.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()

        val torrentDate = torrentDateOf(document)
        val useFilename = preferences.getBoolean(IS_FILENAME_KEY, IS_FILENAME_DEFAULT)
        val videoFiles = extractVideoFiles(document).filter { it.index in allowedIndices }

        if (videoFiles.isEmpty()) return emptyList()

        // allowedIndices viene en términos de índice-HTML (de searchAnimeByDbatchParse),
        // así que el filtro de arriba es correcto. Solo el index en la url
        // necesita resolverse al índice real del .torrent.
        val realIndexMap = if (torrentId.isNotEmpty()) {
            resolveRealIndices(videoFiles, torrentId)
        } else {
            emptyMap()
        }

        val unknownFolderMap = mutableMapOf<String, Int>()
        var partCounter = 1
        videoFiles
            .map { it.parentFolder }
            .filter { it.isNotEmpty() }
            .distinct()
            .forEach { folder ->
                if (extractShortFolderName(folder).isEmpty()) {
                    unknownFolderMap[folder] = partCounter++
                }
            }

        val episodeCounterByFolder = mutableMapOf<String, Int>()
        val extraCounterByFolder = mutableMapOf<String, Int>()

        val episodes = videoFiles.mapIndexed { localIndex, file ->
            val folderKey = file.parentFolder
            val isExtra = file.subFolder.isNotEmpty()
            val counter = if (isExtra) extraCounterByFolder else episodeCounterByFolder
            val current = (counter[folderKey] ?: 0) + 1
            counter[folderKey] = current

            val fileName = file.fileName
            val fileSize = file.fileSize
            val streamIndex = realIndexMap[file.index] ?: file.index

            SEpisode.create().apply {
                name = if (useFilename) {
                    fileName
                } else {
                    if (isExtra) "Extra $current" else "Episodio $current"
                }
                url = "$magnet&index=$streamIndex"
                episode_number = (localIndex + 1).toFloat()
                scanlator = fileSize
                date_upload = torrentDate
            }
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    private fun episodeListGroupedParse(groupedUrl: String): List<SEpisode> {
        val encodedQuery = groupedUrl.substringAfter("&q=").substringBefore("&")
        val categoryParam = groupedUrl.substringAfter("&c=").substringBefore("&")

        // Torrents encontrados (título, URL de detalle y seeders/leechers de la fila de la lista).
        // La regla de versiones se aplica al final, sobre todas las páginas juntas, porque 01 y
        // 01v2 pueden caer en páginas distintas.
        val candidates = mutableListOf<GroupTorrent>()
        var page = 1
        var hasNextPage = true
        while (hasNextPage) {
            val searchUrl = "$baseUrl/?f=0&c=$categoryParam&s=id&o=desc&q=$encodedQuery&p=$page"
            val searchDoc = client.executeWithRetry(GET(searchUrl, headers), requestGate)?.useAsJsoup() ?: break
            searchDoc.select(animeSelector).forEach { row ->
                val a = row.selectFirst(animeTitleLinkSelector) ?: return@forEach
                val href = a.attr("href")
                val title = a.attr("title")
                if (href.isNotEmpty() && !isAnimeFullyIgnored(title)) {
                    val seeders = row.select("td:nth-child(6)").text()
                    val leechers = row.select("td:nth-child(7)").text()
                    val stats = if (seeders.isNotEmpty() && leechers.isNotEmpty()) "↑$seeders ↓$leechers" else null
                    candidates.add(GroupTorrent(title, "$baseUrl$href", stats))
                }
            }
            hasNextPage = searchDoc.selectFirst(animeNextPageSelector) != null
            page++
            if (page > MAX_GROUP_PAGES) break
        }

        val groupMode = groupModeFromUrl(groupedUrl)
        val torrents = applyVersionMode(candidates, groupMode) { it.title }

        // Los torrents sin caché se piden de a varios a la vez; los resultados mantienen el orden de la lista.
        val allEpisodes = torrents.mapParallel(GROUP_PARALLEL_FETCHES) { torrent ->
            try {
                groupTorrentEpisodes(torrent)
            } catch (e: Exception) {
                emptyList<SEpisode>() // página inaccesible, se omite
            }
        }.flatten()

        // En group los torrents sueltos llegan con su número real de episodio (fuera de group llevan
        // 1f para evitar "missing items" al abrirlos individualmente; con todos en 1f la playlist del
        // reproductor se rompería). Los que no se pudieron leer (NO_NUMBER) toman su posición.
        allEpisodes.forEachIndexed { index, ep ->
            if (ep.episode_number == NO_NUMBER) ep.episode_number = (allEpisodes.size - index).toFloat()
        }

        return allEpisodes.sortedByDescending { it.episode_number }
    }

    // ============ Nombres y números de episodio (librería filenameutils) ============
    // filenameutils lee el número de episodio, la categoría (OP, ED, OVA, Movie, Special...), la
    // versión (v2) y el nombre a mostrar. Lo único que se hace antes de pasarle el nombre es
    // descartar el título del episodio: en "Show - 008 - Título.mkv" o "Show - S01E08 - Título.mkv"
    // lo que va tras el número puede traer otros números ("The 300-Limit", "100 Meters") que la
    // librería tomaría por el número de episodio.
    private val episodeTitleCutRegex = Regex("""(?i)\s-\s\d{1,4}(?:\.\d)?(?:v\d+)?(?=\s-\s)|\bs\d{1,2}e\d{1,4}(?:v\d+)?(?=\s*-\s)""")

    // Tras el recorte se añade una extensión: la librería toma el último punto por la extensión y,
    // sin ella, "Show - 05.5" perdería el ".5".
    private fun normalizeFileName(fileName: String): String = episodeTitleCutRegex.find(fileName)
        ?.let { fileName.substring(0, it.range.last + 1) + ".mkv" }
        ?: fileName

    private fun episodeDisplay(fileName: String): FilenameUtils.EpisodeDisplay = FilenameUtils.buildEpisodeDisplay(normalizeFileName(fileName), showFilename = false)

    // Número leído del nombre, o null si no se pudo leer.
    private fun readableNumber(display: FilenameUtils.EpisodeDisplay): Float? = display.episodeNumber.takeIf { it != NO_NUMBER }

    // "v2 · " solo para versiones corregidas, en la línea del scanlator: el nombre queda limpio.
    private fun versionPrefix(fileName: String): String = FilenameUtils.extractVersionNumber(fileName)?.takeIf { it >= 2 }?.let { "v$it · " }.orEmpty()

    // ============================== Folder-aware file extraction ==============================

    private data class VideoFile(
        val index: Int,
        val element: Element,
        val parentFolder: String,
        val subFolder: String,
    ) {
        val fileName: String get() = element.ownText().trim()
        val fileSize: String get() = element.select("span.file-size").text()
    }

    private val folderKeywordRegex = Regex(
        """(season|part|cour|temporada|s)[\s._-]*(\d+)""",
        RegexOption.IGNORE_CASE,
    )

    private fun extractShortFolderName(rawName: String): String {
        val match = folderKeywordRegex.find(rawName) ?: return ""
        // La regex solo captura estas palabras, así que "cour" es el único caso restante.
        val keyword = when (match.groupValues[1].lowercase()) {
            "s", "season", "temporada" -> "Temporada"
            "part" -> "Parte"
            else -> "Cour"
        }
        val number = match.groupValues[2].trimStart('0').ifEmpty { "1" }
        return "$keyword $number"
    }

    // ================== Caché de torrents ya abiertos ==================
    // El contenido de un torrent no cambia nunca: su infohash es el hash del contenido, así que si
    // algo cambia es otro torrent con otro ID (por eso existen las versiones v2/v3). Por eso la
    // página de un torrent ya abierto se guarda y, en los refrescos siguientes de un sintético,
    // solo se abren los torrents nuevos. Se guarda el HTML original (no los episodios ya
    // formateados) para que los cambios de nombre o de lógica de parseo se sigan aplicando; los
    // seeders/leechers se leen siempre frescos de la lista de resultados. El caché vive en
    // cacheDir: Android puede vaciarlo y, en ese caso, los torrents simplemente se vuelven a pedir.
    private data class GroupTorrent(val title: String, val url: String, val stats: String?)

    // Ajusta solo el ritmo de las peticiones a Nyaa: si responde "demasiadas peticiones", van de una en una.
    private val requestGate = RequestGate()

    private val torrentCache: TorrentCache by lazy {
        TorrentCache(File(applicationContext.cacheDir, "nyaatorrent_v$CACHE_VERSION"))
    }

    // Episodios de un torrent dentro de group: usa la página guardada si existe y, si no, la pide.
    private fun groupTorrentEpisodes(torrent: GroupTorrent): List<SEpisode> {
        val torrentId = torrentIdFromUrl(torrent.url)

        torrentCache.read(torrentId, "html")?.let { cachedHtml ->
            val cachedEpisodes = episodeListSingleParseDocument(
                Jsoup.parse(cachedHtml, torrent.url),
                torrentId,
                includeSeedersLeechers = true,
                liveStats = torrent.stats,
                forGroup = true,
            )
            if (cachedEpisodes.isNotEmpty()) return cachedEpisodes
        }

        val html = client.executeWithRetry(GET(torrent.url, headers), requestGate)?.use { it.body.string() } ?: return emptyList()
        val episodes = episodeListSingleParseDocument(
            Jsoup.parse(html, torrent.url),
            torrentId,
            includeSeedersLeechers = true,
            liveStats = torrent.stats,
            forGroup = true,
        )
        // Solo se guardan páginas válidas (con episodios): una página de error no debe quedar en caché.
        if (episodes.isNotEmpty()) torrentCache.write(torrentId, "html", html)
        return episodes
    }

    // ===================== Real file order (bencoding) =====================
    // nyaa.si lista los archivos alfabéticamente en el HTML, pero el motor de
    // torrent-streaming necesita el índice real de info.files del .torrent.
    // Se descarga el .torrent vía HTTP plano y se decodifica el bencoding
    // manualmente para mapear nombre→índice real sin tocar el servicio torrent.

    // Orden real de archivos del .torrent. Un torrent no cambia nunca, así que el resultado se
    // guarda en caché y el .torrent solo se descarga una vez.
    private fun fetchRealFileOrder(torrentId: String): List<String>? {
        torrentCache.readRealOrder(torrentId)?.let { return it }
        val order = downloadRealFileOrder(torrentId) ?: return null
        torrentCache.writeRealOrder(torrentId, order)
        return order
    }

    private fun downloadRealFileOrder(torrentId: String): List<String>? = tryOrNull {
        val torrentRequest = GET("$baseUrl/download/$torrentId.torrent", headers)
        val torrentBytes = client.executeWithRetry(torrentRequest, requestGate)?.use { it.body.bytes() }
        torrentBytes?.let { torrentFileNames(it) }
    }

    private fun resolveRealIndices(videoFiles: List<VideoFile>, torrentId: String): Map<Int, Int> {
        val realOrder = fetchRealFileOrder(torrentId) ?: return emptyMap()

        // Archivos con nombre repetido en distintas carpetas (ej. "NCED01.mkv"
        // en Season 1/Extras y Season 2/Extras) se emparejan por ORDEN DE
        // OCURRENCIA: la N-ésima aparición en el HTML con la N-ésima en el
        // .torrent, evitando que indexOf() siempre devuelva la primera.
        val realOrderQueueByName = mutableMapOf<String, ArrayDeque<Int>>()
        realOrder.forEachIndexed { realIndex, name ->
            realOrderQueueByName.getOrPut(name) { ArrayDeque() }.addLast(realIndex)
        }

        val result = mutableMapOf<Int, Int>()
        for (file in videoFiles) {
            val fileName = file.fileName
            val queue = realOrderQueueByName[fileName] ?: continue
            val realIndex = queue.removeFirstOrNull() ?: continue
            result[file.index] = realIndex
        }
        return result
    }

    private fun extractVideoFiles(document: Document): List<VideoFile> {
        val result = mutableListOf<VideoFile>()
        var globalIndex = 0

        val rootUl = document.selectFirst("div.torrent-file-list > ul") ?: return result

        fun getChildUl(li: Element): Element? = li.children().firstOrNull { it.tagName() == "ul" }

        fun isRootFolder(li: Element): Boolean = getChildUl(li)?.hasAttr("data-show") == true

        fun processFile(li: Element, parent: String, sub: String) {
            val fileName = li.ownText().trim()
            val ext = fileName.substringAfterLast(".").lowercase()
            if (ext in videoExtensions) {
                result.add(VideoFile(globalIndex, li, parent, sub))
            }
            globalIndex++
        }

        fun processSubFolderChildren(ul: Element, parent: String, sub: String) {
            for (li in ul.children()) {
                val childUl = getChildUl(li)
                if (childUl != null) {
                    for (leaf in childUl.children()) {
                        processFile(leaf, parent, sub)
                    }
                } else {
                    processFile(li, parent, sub)
                }
            }
        }

        fun processFolderChildren(ul: Element, parent: String) {
            for (li in ul.children()) {
                val childUl = getChildUl(li)
                if (childUl != null) {
                    val subName = li.selectFirst("a.folder")?.text()?.trim() ?: li.ownText().trim()
                    processSubFolderChildren(childUl, parent, subName)
                } else {
                    processFile(li, parent, "")
                }
            }
        }

        for (li in rootUl.children()) {
            val childUl = getChildUl(li)
            if (childUl != null && isRootFolder(li)) {
                for (child in childUl.children()) {
                    val childChildUl = getChildUl(child)
                    if (childChildUl != null) {
                        val folderName = child.selectFirst("a.folder")?.text()?.trim() ?: child.ownText().trim()
                        processFolderChildren(childChildUl, folderName)
                    } else {
                        processFile(child, "", "")
                    }
                }
            } else if (childUl != null) {
                val folderName = li.selectFirst("a.folder")?.text()?.trim() ?: li.ownText().trim()
                processFolderChildren(childUl, folderName)
            } else {
                processFile(li, "", "")
            }
        }

        return result
    }

    private fun buildEpisodeName(
        file: VideoFile,
        episodeNumber: Int,
        isExtra: Boolean,
        useFilename: Boolean,
        unknownFolderMap: Map<String, Int>,
        episodeLabel: String? = null,
    ): String {
        val fileName = file.fileName

        val parentLabel = if (file.parentFolder.isEmpty()) {
            ""
        } else {
            val short = extractShortFolderName(file.parentFolder)
            if (short.isNotEmpty()) {
                short
            } else {
                if (useFilename) {
                    file.parentFolder
                } else {
                    val partN = unknownFolderMap[file.parentFolder] ?: 1
                    "Parte $partN"
                }
            }
        }

        val subLabel = if (file.subFolder.isEmpty()) {
            ""
        } else {
            if (useFilename) file.subFolder else "Extras"
        }

        val prefix = when {
            parentLabel.isNotEmpty() && subLabel.isNotEmpty() -> "$parentLabel/$subLabel: "
            parentLabel.isNotEmpty() -> "$parentLabel: "
            subLabel.isNotEmpty() -> "$subLabel: "
            else -> ""
        }

        return if (useFilename) {
            "$prefix$fileName"
        } else {
            val label = if (isExtra) "Extra $episodeNumber" else (episodeLabel ?: "Episodio $episodeNumber")
            "$prefix$label"
        }
    }

    // liveStats: seeders/leechers frescos (de la fila de la lista) para cuando la página viene del caché.
    private fun episodeListSingleParseDocument(
        document: Document,
        torrentId: String,
        includeSeedersLeechers: Boolean = false,
        liveStats: String? = null,
        forGroup: Boolean = false,
        malId: Int? = null,
    ): List<SEpisode> {
        val magnet = magnetOf(document)
        if (magnet.isEmpty()) return emptyList()

        val torrentDate = torrentDateOf(document)
        // Los seeders y leechers cambian casi en cada refresco: si van en el scanlator, la app ve el episodio
        // como modificado, reinicia "last_update" y el calendario de Actualizaciones siempre marca +7 días.
        val seedersLeechers = if (SHOW_SEEDERS_LEECHERS && includeSeedersLeechers) " ${liveStats ?: extractSeedersLeechers(document)}" else ""
        val useFilename = preferences.getBoolean(IS_FILENAME_KEY, IS_FILENAME_DEFAULT)
        val videoFiles = extractVideoFiles(document)

        if (videoFiles.isEmpty()) return emptyList()

        // Caso especial: un solo archivo sin carpetas
        if (videoFiles.size == 1 && videoFiles[0].parentFolder.isEmpty() && videoFiles[0].subFolder.isEmpty()) {
            val singleFile = videoFiles[0]
            val fileName = singleFile.fileName
                .takeIf { it.isNotEmpty() }
                ?: torrentPageTitle(document)
            val fileSize = singleFile.fileSize
                .ifEmpty { torrentSizeOf(document) }
            val display = episodeDisplay(fileName)
            // Archivo sin clasificar en una entrada con MAL: se nombra según el tipo de anime.
            val label = if (display.isUnknown && !useFilename && malId != null) {
                when (malClient.details(malId)?.mediaType) {
                    "movie" -> "Movie"
                    "ova" -> "OVA"
                    "ona" -> "ONA"
                    "special", "tv_special" -> "Special"
                    else -> null
                }
            } else {
                null
            }
            return listOf(
                SEpisode.create().apply {
                    name = if (useFilename) fileName else label ?: display.name
                    url = magnet
                    // episode_number = 1f para evitar "missing items" cuando se abre individualmente.
                    // En group se usa el número real (o NO_NUMBER si no se pudo leer).
                    episode_number = if (forGroup) (readableNumber(display) ?: NO_NUMBER) else 1f
                    scanlator = "${versionPrefix(fileName)}$fileSize$seedersLeechers"
                    date_upload = torrentDate
                },
            )
        }

        // El índice HTML puede diferir del índice real del .torrent si el
        // uploader no añadió los archivos en orden alfabético. Se resuelve
        // descargando el .torrent; si falla, cae al índice HTML como fallback.
        val realIndexMap = if (torrentId.isNotEmpty()) {
            resolveRealIndices(videoFiles, torrentId)
        } else {
            emptyMap()
        }

        val unknownFolderMap = mutableMapOf<String, Int>()
        var partCounter = 1
        videoFiles
            .map { it.parentFolder }
            .filter { it.isNotEmpty() }
            .distinct()
            .forEach { folder ->
                if (extractShortFolderName(folder).isEmpty()) {
                    unknownFolderMap[folder] = partCounter++
                }
            }

        // Orden de aparición de carpetas en el HTML para agrupar temporadas
        // en la lista final (más reciente arriba) sin que temporadas con
        // numeración propia (ej. S01E26 y S02E26 → ambas "26") se intercalen.
        val folderAppearanceOrder = videoFiles
            .map { it.parentFolder }
            .distinct()
            .withIndex()
            .associate { (i, folder) -> folder to i }

        val episodeCounterByFolder = mutableMapOf<String, Int>()
        val extraCounterByFolder = mutableMapOf<String, Int>()

        val episodes = videoFiles.map { file ->
            val folderKey = file.parentFolder
            val isExtra = file.subFolder.isNotEmpty()

            val fileName = file.fileName
            val display = if (isExtra) null else episodeDisplay(fileName)
            // Archivos que la librería reconoce como OP, ED, OVA, Movie o Special (número 0): llevan
            // su propia etiqueta y no cuentan como episodio al numerar la carpeta.
            val hasOwnLabel = display != null && display.episodeNumber == 0f

            val counter = if (isExtra) extraCounterByFolder else episodeCounterByFolder
            val current = if (hasOwnLabel) 0 else (counter[folderKey] ?: 0) + 1
            if (!hasOwnLabel) counter[folderKey] = current

            // Extras: eje negativo (nunca choca con episodios reales al
            // ordenar descendente) pero proporcional a current para que
            // el extra de mayor número quede primero (Extra 4, 3, 2, 1).
            val realEpNumber = if (isExtra) {
                current.toFloat() - 1000f
            } else {
                display?.let { readableNumber(it) } ?: file.index.toFloat()
            }

            // Los episodios se nombran por su posición en la carpeta (Temporada 2: Episodio 1),
            // aunque los archivos traigan numeración absoluta (026, 027...).
            val epName = buildEpisodeName(file, current, isExtra, useFilename, unknownFolderMap, if (hasOwnLabel) display.name else null)
            val fileSize = file.fileSize
            val streamIndex = realIndexMap[file.index] ?: file.index
            val seasonOrder = folderAppearanceOrder[folderKey] ?: 0

            val episode = SEpisode.create().apply {
                name = epName
                url = "$magnet&index=$streamIndex"
                episode_number = realEpNumber
                scanlator = "${versionPrefix(fileName)}$fileSize$seedersLeechers"
                date_upload = torrentDate
            }
            // Los extras y los archivos con etiqueta propia (OP, ED, OVA...) van aparte de los episodios.
            Triple(episode, seasonOrder, isExtra || hasOwnLabel)
        }

        // Temporadas de la más nueva a la más antigua; dentro de cada una, primero los extras y luego
        // los episodios (cada grupo en orden descendente). Con el orden descendente de la app, cada
        // temporada muestra sus extras arriba, pegados al último episodio; con el ascendente, los
        // extras quedan al final de su temporada.
        return episodes
            .sortedWith(
                compareByDescending<Triple<SEpisode, Int, Boolean>> { it.second }
                    .thenByDescending { it.third }
                    .thenByDescending { it.first.episode_number },
            )
            .map { it.first }
    }

    // SimpleDateFormat no es seguro entre hilos y group lee varios torrents a la vez (mapParallel):
    // con un formateador compartido, a veces la fecha fallaba y el episodio quedaba con fecha 0.
    // Por eso se crea uno nuevo en cada llamada.
    private fun parseDate(dateStr: String): Long = runCatching {
        SimpleDateFormat(DATE_PATTERN, Locale.ENGLISH).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(dateStr)?.time
    }.getOrNull() ?: 0L

    // ============================== Hosters ===============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val magnetUrl = episode.url
        return listOf(Video(videoUrl = magnetUrl, videoTitle = episode.name)).toHosterList()
    }

    // ========================== Preferences ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) = setupPreferences(screen, preferences, defaultUrl)

    // ============================== Filters ==============================
    // Los filtros y su panel viven en Filters.kt. Aquí solo se conectan con el sitio y los Ajustes.

    // Lazy: depende de `name`, que lo genera el DSL y no existe aún al construir la clase.
    private val availableCategories by lazy { categoryOptions(isSukebei) }

    private val filtersMode: String
        get() = preferences.getString(PREF_FILTERS_MODE_KEY, FILTERS_MODE_ALL) ?: FILTERS_MODE_ALL

    override fun getFilterList(): AnimeFilterList = buildFilterList(filtersMode, availableCategories)

    companion object {
        const val PREFIX_SEARCH = "id:"
        const val PREFIX_GROUP = "group:"
        const val PREFIX_GROUP_LATEST = "group1:"
        const val PREFIX_GROUP_ORIGINAL = "group2:"
        const val PREFIX_DBATCH = "dbatch:"
        const val PREFIX_TORRENT = "torrent:"

        // Páginas de resultados que se recorren al armar un sintético group.
        private const val MAX_GROUP_PAGES = 10

        // Torrents de un group que se piden a la vez. Con 1 se vuelve a pedir uno por uno, como antes.
        private const val GROUP_PARALLEL_FETCHES = 3

        // Si es false, los episodios no llevan seeders/leechers en el scanlator (evita que el calendario se reinicie).
        private const val SHOW_SEEDERS_LEECHERS = false

        // Caché de torrents: subir CACHE_VERSION si cambia el HTML de Nyaa o el parseo lo exige.
        private const val CACHE_VERSION = 1

        // Marca "sin número" (la misma que usa filenameutils para nombres que no se pudieron leer).
        private const val NO_NUMBER = -9999f

        private const val DATE_PATTERN = "yyyy-MM-dd HH:mm"
    }
}
