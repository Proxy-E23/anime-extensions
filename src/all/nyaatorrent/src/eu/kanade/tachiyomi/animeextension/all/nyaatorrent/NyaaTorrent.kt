package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import aniyomi.lib.filenameutils.FilenameUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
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
    private val animeNextPageSelector = "ul.pagination a[rel='next']"
    private val videoExtensions = setOf("mkv", "mp4", "avi", "ogm", "wmv", "ts", "m2ts", "flv")

    private fun animeFromElement(element: Element): SAnime {
        val anime = SAnime.create()
        anime.setUrlWithoutDomain(element.select("td:nth-child(2) a").attr("href"))
        anime.title = element.select("td:nth-child(2) a:not(.comments)").attr("title")
        return anime
    }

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
        val categoryParam = if (!isSukebei) "1_0" else "1_1"
        val document = client.get("$baseUrl/?f=0&c=$categoryParam&p=$page&s=seeders&o=desc", headers).useAsJsoup()
        return parseAnimeList(document)
    }

    // =============================== Latest ===============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val categoryParam = if (!isSukebei) "1_0" else "1_1"
        val document = client.get("$baseUrl/?f=0&c=$categoryParam&p=$page", headers).useAsJsoup()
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
    private val queryExclusionRegex = Regex("""(?:^|\s)-(?:"[^"]*"|\S+)""")
    private val queryBracketRegex = Regex("""\[[^\]]*]""")
    private val torrentTagRegex = Regex("""\[[^\]]*]|\{[^}]*\}|\([^)]*\)""")
    private val nonWordRegex = Regex("""[^\p{L}\p{N}]+""")

    // Grupos conocidos: solo se descartan si van al principio de la búsqueda.
    private val knownGroupNames = setOf("erai-raws", "subsplease", "judas", "ember", "toonshub", "yameii")

    // Palabras técnicas que no forman parte del nombre de la serie.
    private val queryNoiseWords = setOf(
        "480p", "540p", "576p", "720p", "1080p", "1440p", "2160p", "4k", "uhd",
        "avc", "x264", "h264", "h.264", "hevc", "x265", "h265", "h.265", "av1", "10bit", "8bit",
        "web-dl", "webdl", "webrip", "bluray", "blu-ray", "bdrip",
        "aac", "flac", "eac3", "ac3", "opus",
        "multisub", "multisubs", "multi-sub", "multi-subs", "eng-subs", "dual-audio", "batch",
    )

    // Texto de la búsqueda sin exclusiones (-hevc, -"season 2"), etiquetas [..], comillas,
    // grupo inicial ni palabras técnicas.
    private fun cleanGroupQuery(query: String): String {
        val words = query
            .replace(queryExclusionRegex, " ")
            .replace(queryBracketRegex, " ")
            .replace("\"", " ")
            .split(whitespaceRegex)
            .filter { it.isNotEmpty() }
        val first = words.firstOrNull()?.lowercase()
        val withoutGroup = if (first != null && first in knownGroupNames) words.drop(1) else words
        return withoutGroup.filterNot { it.lowercase() in queryNoiseWords }.joinToString(" ")
    }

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
        return query.lowercase().split(nonWordRegex).filter { it.isNotEmpty() }.all { haystack.contains(it) }
    }

    private fun chooseGroupTitle(query: String, firstResultTitle: String?): String {
        val fromQuery = cleanGroupQuery(query).ifEmpty { query.trim() }
        val fromResults = firstResultTitle?.let { seriesTitleFromTorrentTitle(it) }.orEmpty()
        return if (fromResults.isNotEmpty() && titleMatchesQuery(fromResults, fromQuery)) fromResults else fromQuery
    }

    private suspend fun groupTitle(query: String, encodedQuery: String, categoryParam: String): String = try {
        val searchUrl = "$baseUrl/?f=0&c=$categoryParam&s=id&o=desc&q=$encodedQuery&p=1"
        val document = client.get(searchUrl, headers).useAsJsoup()
        val firstTitle = document.selectFirst("$animeSelector td:nth-child(2) a:not(.comments)")?.attr("title")
        chooseGroupTitle(query, firstTitle)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        chooseGroupTitle(query, null)
    }

    // ======================= MyAnimeList (API oficial v2) =======================
    // Solo datos públicos: basta el Client ID en el header X-MAL-CLIENT-ID, sin login de usuario.
    // Sirve para emparejar el sintético con su anime de MAL, leer su estado de emisión real
    // ("currently_airing" / "finished_airing") y traer portada, géneros y estudio.
    private data class MalAnime(
        val id: Int,
        val title: String,
        val altTitles: List<String>,
        val status: String?,
        val numEpisodes: Int,
        val startDate: String?,
        val endDate: String?,
        val mediaType: String?,
        val picture: String?,
        val synopsis: String?,
        val genres: List<String>,
        val studios: List<String>,
        val seasonName: String?,
        val seasonYear: Int?,
    ) {
        val allTitles: List<String> get() = listOf(title) + altTitles
        val year: String? get() = startDate?.take(4)?.takeIf { it.length == 4 }

        // Etiqueta "Otoño 2026". MAL manda start_season; si falta se deduce del mes de start_date
        // (invierno ene-mar, primavera abr-jun, verano jul-sep, otoño oct-dic). Sin mes, solo el año.
        val seasonTag: String?
            get() {
                val month = startDate?.takeIf { it.length >= 7 }?.substring(5, 7)?.toIntOrNull()
                val season = seasonName ?: month?.let {
                    when (it) {
                        in 1..3 -> "winter"
                        in 4..6 -> "spring"
                        in 7..9 -> "summer"
                        else -> "fall"
                    }
                }
                val label = when (season) {
                    "winter" -> "Invierno"
                    "spring" -> "Primavera"
                    "summer" -> "Verano"
                    "fall" -> "Otoño"
                    else -> null
                }
                val yearText = seasonYear?.toString() ?: year
                return if (label != null && yearText != null) "$label $yearText" else yearText
            }
    }

    private data class MalMatch(val best: MalAnime?, val candidates: List<MalAnime>)

    private val groupCategoryParam: String get() = if (!isSukebei) "1_0" else "1_1"

    // Temporada escrita como "S2", "Season 2" o "2nd Season".
    private val seasonRegex = Regex("""(?i)\b(?:s0?(\d{1,2})|season\s*0?(\d{1,2})|(\d{1,2})(?:st|nd|rd|th)\s+season)\b""")

    private fun seasonNumber(match: MatchResult): Int? = (1..3).firstNotNullOfOrNull { match.groupValues[it].toIntOrNull() }

    private fun extractSeason(text: String): Pair<String, Int?> {
        val match = seasonRegex.find(text) ?: return text to null
        val cleaned = text.removeRange(match.range).replace(whitespaceRegex, " ").trim()
        return cleaned to seasonNumber(match)
    }

    private fun malSeasonOf(mal: MalAnime): Int = mal.allTitles.firstNotNullOfOrNull { title -> seasonRegex.find(title)?.let { seasonNumber(it) } } ?: 1

    private fun ordinal(n: Int): String = when {
        n % 100 in 11..13 -> "${n}th"
        n % 10 == 1 -> "${n}st"
        n % 10 == 2 -> "${n}nd"
        n % 10 == 3 -> "${n}rd"
        else -> "${n}th"
    }

    private fun malTokens(text: String): List<String> = text.lowercase().split(nonWordRegex).filter { it.isNotEmpty() }

    private fun malStatusToSAnime(status: String?): Int = when (status) {
        "currently_airing" -> SAnime.ONGOING
        "finished_airing" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    private fun malStatusLabel(status: String?): String? = when (status) {
        "currently_airing" -> "en emisión"
        "finished_airing" -> "finalizado"
        "not_yet_aired" -> "próximamente"
        else -> null
    }

    private fun malSummaryLine(mal: MalAnime): String = listOfNotNull(
        "MyAnimeList: ${mal.title}",
        mal.year,
        mal.mediaType?.uppercase(),
        malStatusLabel(mal.status),
        mal.numEpisodes.takeIf { it > 0 }?.let { "$it episodios" },
    ).joinToString(" · ")

    // MAL suele cerrar la sinopsis con "(Source: ...)" o "[Written by MAL Rewrite]": se recorta.
    private val malSynopsisTailRegex = Regex("""(?i)\s*(?:\[Written by MAL Rewrite]|\(Sources?:[^)]*\))\s*$""")

    private fun cleanMalSynopsis(synopsis: String?): String? {
        var text = synopsis?.replace("\r\n", "\n")?.trim() ?: return null
        while (true) {
            val cleaned = text.replace(malSynopsisTailRegex, "").trim()
            if (cleaned == text) break
            text = cleaned
        }
        return text.ifEmpty { null }
    }

    private fun malIdFromUrl(url: String): Int? = url.substringAfter("&mal=", "").substringBefore("&").toIntOrNull()

    private fun malHeaders(): Headers? {
        val clientId = preferences.getString(PREF_MAL_CLIENT_ID_KEY, "")?.trim().orEmpty()
        if (clientId.isEmpty()) return null
        return Headers.Builder()
            .add("X-MAL-CLIENT-ID", clientId)
            .add("User-Agent", MAL_USER_AGENT)
            .build()
    }

    private fun JSONObject.stringOrNull(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun JSONObject.namesOf(key: String): List<String> {
        val array = optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it)?.stringOrNull("name") }
    }

    private fun parseMalAnime(node: JSONObject): MalAnime {
        val alternative = node.optJSONObject("alternative_titles")
        val synonyms = alternative?.optJSONArray("synonyms")
        val altTitles = buildList {
            alternative?.stringOrNull("en")?.let { add(it) }
            alternative?.stringOrNull("ja")?.let { add(it) }
            if (synonyms != null) {
                for (i in 0 until synonyms.length()) {
                    synonyms.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        }
        val picture = node.optJSONObject("main_picture")
        val startSeason = node.optJSONObject("start_season")
        return MalAnime(
            id = node.getInt("id"),
            title = node.getString("title"),
            altTitles = altTitles,
            status = node.stringOrNull("status"),
            numEpisodes = node.optInt("num_episodes", 0),
            startDate = node.stringOrNull("start_date"),
            endDate = node.stringOrNull("end_date"),
            mediaType = node.stringOrNull("media_type"),
            picture = picture?.stringOrNull("large") ?: picture?.stringOrNull("medium"),
            synopsis = node.stringOrNull("synopsis"),
            genres = node.namesOf("genres"),
            studios = node.namesOf("studios"),
            seasonName = startSeason?.stringOrNull("season"),
            seasonYear = startSeason?.optInt("year", 0)?.takeIf { it > 0 },
        )
    }

    // Busca en MAL. Lanza una excepción con mensaje claro si falta el Client ID o MAL rechaza la petición.
    private fun searchMal(query: String): List<MalAnime> {
        val headers = malHeaders() ?: throw Exception(MAL_MISSING_CLIENT_ID)
        val text = query.trim().take(64)
        if (text.length < 3) return emptyList()
        val url = "$MAL_API/anime?q=${URLEncoder.encode(text, "UTF-8")}&limit=$MAL_SEARCH_LIMIT&nsfw=true&fields=$MAL_SEARCH_FIELDS"
        val body = client.newCall(GET(url, headers)).execute().use { response ->
            if (!response.isSuccessful) throw Exception("MyAnimeList respondió ${response.code}. Revisa tu Client ID en Ajustes.")
            response.body.string()
        }
        val data = JSONObject(body).optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            data.optJSONObject(index)?.optJSONObject("node")?.let { runCatching { parseMalAnime(it) }.getOrNull() }
        }
    }

    // Empareja el texto de la búsqueda con MAL. "best" solo se rellena si la coincidencia es clara:
    // un único resultado cuyo título contiene todas las palabras y, si se pidió temporada, la temporada coincide.
    private fun findMalMatch(rawQuery: String): MalMatch {
        val cleaned = cleanGroupQuery(rawQuery).ifEmpty { rawQuery.trim() }
        val (withoutSeason, season) = extractSeason(cleaned)
        val base = withoutSeason.ifBlank { cleaned }
        // MAL titula las temporadas como "2nd Season", no como "S2": se traduce solo para esta búsqueda.
        var results = if (season != null && season > 1) searchMal("$base ${ordinal(season)} Season") else emptyList()
        if (results.isEmpty()) results = searchMal(base)

        val baseTokens = malTokens(base)
        val matching = results.filter { mal -> mal.allTitles.any { title -> malTokens(title).toSet().containsAll(baseTokens) } }
        val best = if (season != null) {
            matching.filter { malSeasonOf(it) == season }.singleOrNull()
        } else {
            matching.filter { mal -> mal.allTitles.any { malTokens(it) == baseTokens } }.singleOrNull()
                ?: matching.singleOrNull()
        }
        return MalMatch(best, matching.ifEmpty { results }.take(MAL_SEARCH_LIMIT))
    }

    private fun fetchMalDetails(id: Int): String? {
        val headers = malHeaders() ?: return null
        return try {
            client.newCall(GET("$MAL_API/anime/$id?fields=$MAL_DETAIL_FIELDS", headers)).execute().use { response ->
                if (response.isSuccessful) response.body.string() else null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    // Detalles de un anime de MAL con caché: los finalizados no se vuelven a pedir y el resto se
    // renueva cada 24 h. Si no hay red o MAL falla, se usa el último dato guardado.
    private fun malDetails(id: Int): MalAnime? {
        val raw = readCache(id.toString(), "mal")
        val savedAt = raw?.substringBefore(CACHE_SEPARATOR)?.toLongOrNull()
        val cachedAnime = if (raw != null && savedAt != null) {
            runCatching { parseMalAnime(JSONObject(raw.substringAfter(CACHE_SEPARATOR))) }.getOrNull()
        } else {
            null
        }
        val isFresh = cachedAnime != null && savedAt != null &&
            (cachedAnime.status == "finished_airing" || System.currentTimeMillis() - savedAt < MAL_TTL_MS)
        if (isFresh) return cachedAnime

        val json = fetchMalDetails(id)
        val fresh = json?.let { runCatching { parseMalAnime(JSONObject(it)) }.getOrNull() }
        if (fresh != null) {
            writeCache(id.toString(), "mal", "${System.currentTimeMillis()}$CACHE_SEPARATOR$json")
            return fresh
        }
        return cachedAnime
    }

    // Entrada sintética (group). Con "mal" lleva el ID en la URL (&mal=ID), y desde ahí el estado,
    // la portada y el título salen de MyAnimeList.
    private fun buildGroupAnime(groupRequest: GroupRequest, mal: MalAnime?, title: String, note: String? = null): SAnime {
        val realQuery = groupRequest.query
        val encodedQuery = URLEncoder.encode(realQuery, "UTF-8")
        // gmode solo viaja en la URL cuando no es "agrupar todo": así las URLs de los
        // sintéticos ya guardados (sin gmode) siguen idénticas y se comportan igual.
        val modeParam = if (groupRequest.mode != GROUP_MODE_ALL) "&gmode=${groupRequest.mode}" else ""
        // gstatus sigue la misma lógica: solo viaja en la URL cuando no es "desconocido".
        val statusParam = if (groupRequest.status != SAnime.UNKNOWN) "&gstatus=${groupRequest.status}" else ""
        val malParam = if (mal != null) "&mal=${mal.id}" else ""
        val malStatus = mal?.let { malStatusToSAnime(it.status) } ?: SAnime.UNKNOWN
        val effectiveStatus = if (malStatus != SAnime.UNKNOWN) malStatus else groupRequest.status
        val extraLabels = groupExtraLabels(groupRequest.mode, effectiveStatus)
        return SAnime.create().apply {
            this.title = title
            url = "/?f=0&c=$groupCategoryParam&s=id&o=desc&q=$encodedQuery&p=1&grouped=1$modeParam$statusParam$malParam"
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
        val realQuery = groupRequest.query

        // ::mal=ID → anime exacto de MAL.
        val malId = groupRequest.malId
        if (malId != null) {
            val mal = withContext(Dispatchers.IO) { malDetails(malId) }
                ?: throw Exception("No se pudo leer el anime $malId de MyAnimeList. Revisa el ID y tu Client ID en Ajustes.")
            return AnimesPage(listOf(buildGroupAnime(groupRequest, mal, mal.title)), false)
        }

        // ::mal → coincidencia clara = sintético directo; si no, lista de candidatos para elegir.
        // Si MAL se pidió solo desde el panel (modo silencioso) y no hay Client ID o MAL falla,
        // se agrupa como siempre, sin MAL.
        var note: String? = null
        val useMal = groupRequest.malRequested && !(groupRequest.malQuiet && malHeaders() == null)
        if (useMal) {
            val match = try {
                withContext(Dispatchers.IO) { findMalMatch(realQuery) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!groupRequest.malQuiet) throw e
                note = "No se pudo consultar MyAnimeList: ${e.message}"
                null
            }
            if (match != null) {
                val best = match.best
                if (best != null) {
                    return AnimesPage(listOf(buildGroupAnime(groupRequest, best, best.title)), false)
                }
                if (match.candidates.isNotEmpty()) {
                    val repeated = match.candidates.groupingBy { it.title }.eachCount()
                    val animes = match.candidates.map { mal ->
                        // El año solo se añade si dos candidatos se llaman igual.
                        val title = if ((repeated[mal.title] ?: 0) > 1) "${mal.title} (${mal.year ?: "?"})" else mal.title
                        buildGroupAnime(groupRequest, mal, title)
                    }
                    return AnimesPage(animes, false)
                }
                note = "No se encontró una coincidencia en MyAnimeList."
            }
        }

        val encodedQuery = URLEncoder.encode(realQuery, "UTF-8")
        val seriesTitle = groupTitle(realQuery, encodedQuery, groupCategoryParam)
        return AnimesPage(listOf(buildGroupAnime(groupRequest, null, seriesTitle, note)), false)
    }

    // ============================ Búsqueda por ID ============================
    // ID suelto: solo dígitos, 6 o más (para no chocar con títulos numéricos como "86" o "100").
    private val bareIdRegex = Regex("""^\d{6,}$""")

    // Enlace compartido de Nyaa: https://nyaa.si/view/2170358
    private val viewUrlRegex = Regex("""^https?://[^/\s]+/+view/(\d+)""")

    private fun extractTorrentId(query: String): String? {
        val text = query.trim()
        if (bareIdRegex.matches(text)) return text
        return viewUrlRegex.find(text)?.groupValues?.get(1)
    }

    // ================== Group: versiones de un capítulo (01 / 01v2) ==================
    // Modos de agrupación (solo aplican a group):
    //  - GROUP_MODE_ALL (0): comportamiento original, se cargan todos los torrents.
    //  - GROUP_MODE_LATEST (1): si un capítulo tiene varias versiones (01, 01v2...), se queda la más alta.
    //  - GROUP_MODE_ORIGINAL (2): se queda la versión original (la más baja) e ignora las nuevas.
    // Dos torrents son "el mismo capítulo" si tienen el mismo número de episodio y el resto del
    // título es idéntico (sin el CRC). Si cambia cualquier otra cosa (resolución, audio, grupo) se
    // conservan ambos. Los torrents sin número de episodio claro (batches) nunca se descartan.
    private data class GroupRequest(
        val query: String,
        val mode: Int,
        val status: Int,
        val malRequested: Boolean = false,
        val malId: Int? = null,
        val malQuiet: Boolean = false,
    )

    private data class ReleaseInfo(val episode: Float, val version: Int, val key: String)

    private val crcRegex = Regex("""\[[0-9A-Fa-f]{8}]""")
    private val whitespaceRegex = Regex("""\s+""")
    private val releasePatterns = listOf(
        // "Título - 01v2 [1080p ...]" / "Título - 12.5 (1080p)"
        Regex("""\s-\s(\d{1,4}(?:\.\d)?)(?:[vV](\d+))?(?=\s|\[|\(|$)"""),
        // "Título S01E05v2"
        Regex("""\b[Ss]\d{1,2}[Ee](\d{1,4})(?:[vV](\d+))?(?![A-Za-z0-9])"""),
    )

    // Sufijo de estado de emisión al final de la búsqueda: "::e" (en emisión), "::c" (completado),
    // "::d" (desconocido). También se aceptan las letras en inglés: "::o" (ongoing), "::u" (unknown).
    // Solo se reconoce al final del texto, así un "::" dentro de un título no se toca.
    private val statusSuffixRegex = Regex("""(?i)\s*::\s*([eocdu])\s*$""")

    private data class StatusSuffix(val query: String, val status: Int?)

    private fun splitStatusSuffix(query: String): StatusSuffix {
        val match = statusSuffixRegex.find(query) ?: return StatusSuffix(query, null)
        val status = when (match.groupValues[1].lowercase()) {
            "e", "o" -> SAnime.ONGOING
            "c" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        return StatusSuffix(query.substring(0, match.range.first).trim(), status)
    }

    // Sufijo de MyAnimeList al final de la búsqueda: "::mal" (emparejar con MAL; muestra candidatos si
    // no hay una coincidencia clara) o "::mal=ID" (forzar un anime concreto de MAL). Se puede combinar
    // con el sufijo de estado en cualquier orden ("::mal=52991 ::e").
    private val malSuffixRegex = Regex("""(?i)\s*::\s*mal(?:\s*=\s*(\d+))?\s*$""")

    // Nombre manual al final de la búsqueda: "::N=Mi título" (también se aceptan "::nombre=" y "::name=").
    // Por ahora solo lo usa dbatch.
    // El nombre no puede contener "::", así que se puede combinar con los demás sufijos en cualquier orden.
    private val nameSuffixRegex = Regex("""(?i)\s*::\s*(?:n|nombre|name)\s*=\s*((?:(?!::).)+?)\s*$""")

    private data class QuerySuffixes(
        val query: String,
        val status: Int?,
        val malRequested: Boolean,
        val malId: Int?,
        val name: String? = null,
    )

    private fun splitSuffixes(rawQuery: String): QuerySuffixes {
        var query = rawQuery.trim()
        var status: Int? = null
        var malRequested = false
        var malId: Int? = null
        var name: String? = null
        while (true) {
            val malMatch = malSuffixRegex.find(query)
            if (malMatch != null) {
                malRequested = true
                malId = malId ?: malMatch.groupValues[1].toIntOrNull()
                query = query.substring(0, malMatch.range.first).trim()
                continue
            }
            val nameMatch = nameSuffixRegex.find(query)
            if (nameMatch != null) {
                name = name ?: nameMatch.groupValues[1].trim()
                query = query.substring(0, nameMatch.range.first).trim()
                continue
            }
            val statusSplit = splitStatusSuffix(query)
            if (statusSplit.status != null) {
                status = status ?: statusSplit.status
                query = statusSplit.query
                continue
            }
            break
        }
        return QuerySuffixes(query, status, malRequested, malId, name)
    }

    // Opciones comunes de los sintéticos (group y dbatch): sufijos escritos + filtro "Estado de emisión".
    private data class SyntheticOptions(
        val query: String,
        val status: Int,
        val malRequested: Boolean,
        val malId: Int?,
        val malQuiet: Boolean,
        val name: String?,
    )

    private fun parseSyntheticOptions(rawQuery: String, filters: AnimeFilterList): SyntheticOptions {
        val panelState = filters.filterIsInstance<GroupStatusFilter>().firstOrNull()?.state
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
        val panelMode = filters.filterIsInstance<GroupModeFilter>().firstOrNull()?.state?.let { groupModeFromPanel(it) } ?: GROUP_MODE_ALL
        val options = parseSyntheticOptions(rawQuery, filters)
        val query = options.query
        val status = options.status
        val malRequested = options.malRequested
        val malQuiet = options.malQuiet
        val shouldGroup = filters.filterIsInstance<SyntheticTypeFilter>().firstOrNull()?.state == SYNTH_GROUP && query.isNotEmpty()
        return when {
            query.startsWith(PREFIX_GROUP_LATEST) ->
                GroupRequest(query.removePrefix(PREFIX_GROUP_LATEST).trim(), GROUP_MODE_LATEST, status, malRequested, options.malId, malQuiet)
            query.startsWith(PREFIX_GROUP_ORIGINAL) ->
                GroupRequest(query.removePrefix(PREFIX_GROUP_ORIGINAL).trim(), GROUP_MODE_ORIGINAL, status, malRequested, options.malId, malQuiet)
            query.startsWith(PREFIX_GROUP) ->
                GroupRequest(query.removePrefix(PREFIX_GROUP).trim(), panelMode, status, malRequested, options.malId, malQuiet)
            shouldGroup -> GroupRequest(query, panelMode, status, malRequested, options.malId, malQuiet)
            else -> null
        }
    }

    private fun groupModeFromUrl(url: String): Int = url.substringAfter("gmode=", "").substringBefore("&").toIntOrNull()
        ?.takeIf { it in GROUP_MODE_LATEST..GROUP_MODE_ORIGINAL }
        ?: GROUP_MODE_ALL

    private fun groupStatusFromUrl(url: String): Int = url.substringAfter("gstatus=", "").substringBefore("&").toIntOrNull()
        ?.takeIf { it in SAnime.ONGOING..SAnime.COMPLETED }
        ?: SAnime.UNKNOWN

    private fun groupStatusLabel(status: Int): String? = when (status) {
        SAnime.ONGOING -> "Estado: en emisión."
        SAnime.COMPLETED -> "Estado: completado."
        else -> null
    }

    private fun groupStatusSuffix(status: Int): String = when (status) {
        SAnime.ONGOING -> " ::e"
        SAnime.COMPLETED -> " ::c"
        else -> ""
    }

    // Bloque de texto con el modo y el estado, listo para añadir a una descripción.
    private fun groupExtraLabels(mode: Int, status: Int): String = listOfNotNull(groupModeLabel(mode), groupStatusLabel(status))
        .joinToString("\n")
        .let { if (it.isEmpty()) "" else "\n\n$it" }

    private fun groupModeLabel(mode: Int): String? = when (mode) {
        GROUP_MODE_LATEST -> "Modo: priorizar la versión más alta de cada capítulo (v2 sobre v1)."
        GROUP_MODE_ORIGINAL -> "Modo: ignorar nuevas versiones de cada capítulo (se queda la original)."
        else -> null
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
        val field = filters.filterIsInstance<GroupQueryFilter>().firstOrNull() ?: return query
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
        return when (filters.filterIsInstance<SyntheticTypeFilter>().firstOrNull()?.state) {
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
        return try {
            val segments = rangeSpec.split("--")
            val rangePart = segments.first()
            val excluded = segments.drop(1).mapNotNull { it.toIntOrNull() }.toSet()
            val rangeBounds = rangePart.split("-")
            val from = rangeBounds.getOrNull(0)?.toIntOrNull() ?: return emptyList()
            val to = rangeBounds.getOrNull(1)?.toIntOrNull() ?: return emptyList()
            videoFiles.filter { it.index in from..to && it.index !in excluded }
        } catch (e: Exception) {
            emptyList()
        }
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
        val statusParam = if (manualStatus != SAnime.UNKNOWN) "&gstatus=$manualStatus" else ""
        val malParam = if (mal != null) "&mal=${mal.id}" else ""
        val nameParam = options?.name?.let { "&name=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        val malStatus = mal?.let { malStatusToSAnime(it.status) } ?: SAnime.UNKNOWN
        return SAnime.create().apply {
            this.title = title
            url = "/view/$torrentId?dbatch=$indices&range=$rangeSpec$malParam$statusParam$nameParam"
            thumbnail_url = mal?.picture ?: NyaaCovers.batchUrl()
            status = if (malStatus != SAnime.UNKNOWN) malStatus else manualStatus
            description = "Parte de: $torrentTitle\nRango: $rangeSpec"
        }
    }

    // Resuelve las coincidencias de MAL de un sintético: ::mal=ID fuerza un anime, ::mal (o el Automático del
    // panel) empareja por texto y, si no hay coincidencia clara, devuelve varios candidatos. Sin MAL → [null].
    private suspend fun resolveMalMatches(searchText: String, options: SyntheticOptions?): List<MalAnime?> {
        var matches: List<MalAnime?> = listOf(null)
        if (options != null && options.malRequested && !(options.malQuiet && malHeaders() == null)) {
            try {
                val malId = options.malId
                if (malId != null) {
                    val mal = withContext(Dispatchers.IO) { malDetails(malId) }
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
        val repeated = matches.filterNotNull().groupingBy { it.title }.eachCount()
        val animes = matches.map { mal ->
            val title = when {
                customName != null -> customName
                mal == null -> cleanTitle
                (repeated[mal.title] ?: 0) > 1 -> "${mal.title} (${mal.year ?: "?"})"
                else -> mal.title
            }
            buildCustomTorrentAnime(torrentId, title, mal, options, base)
        }
        return AnimesPage(animes, false)
    }

    // La url lleva "custom=1" (marca de torrent personalizado), &mal=ID, &gstatus= y &name=, igual que en dbatch.
    private fun buildCustomTorrentAnime(torrentId: String, title: String, mal: MalAnime?, options: SyntheticOptions, base: SAnime): SAnime {
        val manualStatus = options.status
        val statusParam = if (manualStatus != SAnime.UNKNOWN) "&gstatus=$manualStatus" else ""
        val malParam = if (mal != null) "&mal=${mal.id}" else ""
        val nameParam = options.name?.let { "&name=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        val malStatus = mal?.let { malStatusToSAnime(it.status) } ?: SAnime.UNKNOWN
        return SAnime.create().apply {
            this.title = title
            url = "/view/$torrentId?custom=1$malParam$statusParam$nameParam"
            thumbnail_url = mal?.picture ?: base.thumbnail_url
            status = if (malStatus != SAnime.UNKNOWN) malStatus else manualStatus
            description = base.description
        }
    }

    private fun urlParam(url: String, key: String): String? = url.substringAfter("?", "")
        .split("&")
        .firstOrNull { it.startsWith("$key=") }
        ?.substringAfter("=")
        ?.takeIf { it.isNotEmpty() }

    // Detalles de un torrent personalizado (url con custom=1). Igual que en group y dbatch, MyAnimeList manda
    // sobre el estado manual (::e / ::c), que queda de respaldo.
    private fun applyCustomTorrentDetails(anime: SAnime, location: String, torrentId: String) {
        val malId = malIdFromUrl(location)
        val mal = malId?.let { malDetails(it) }
        val manualStatus = groupStatusFromUrl(location)
        val malStatus = mal?.let { malStatusToSAnime(it.status) } ?: SAnime.UNKNOWN
        anime.status = if (malStatus != SAnime.UNKNOWN) malStatus else manualStatus
        val customName = urlParam(location, "name")?.let { URLDecoder.decode(it, "UTF-8") }
        val recipe = buildString {
            append(torrentId)
            if (customName != null) append(" ::N=$customName")
            if (malId != null) append(" ::mal=$malId")
            append(groupStatusSuffix(manualStatus))
        }
        anime.description = if (mal != null) {
            listOfNotNull("[MyAnimeList](https://myanimelist.net/anime/${mal.id})", cleanMalSynopsis(mal.synopsis), "`$recipe`")
                .joinToString("\n\n")
        } else {
            listOfNotNull(anime.description, "`$recipe`").joinToString("\n\n")
        }
        // Se conservan las etiquetas del torrent (seeders, leechers, tamaño) y se añaden las de MAL.
        anime.genre = listOfNotNull(anime.genre, mal?.seasonTag, mal?.genres?.joinToString(", ")?.ifEmpty { null })
            .joinToString(", ")
            .ifEmpty { null }
        mal?.studios?.joinToString(", ")?.ifEmpty { null }?.let { anime.author = it }
        mal?.picture?.let { anime.thumbnail_url = it }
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
        val repeated = matches.filterNotNull().groupingBy { it.title }.eachCount()
        return matches.map { mal ->
            val title = when {
                customName != null -> customName
                mal == null -> cleanTitle
                (repeated[mal.title] ?: 0) > 1 -> "${mal.title} (${mal.year ?: "?"})"
                else -> mal.title
            }
            buildDbatchRangeAnime(torrentId, indices, rangeSpec, torrentTitle, title, mal, options)
        }
    }

    private suspend fun searchAnimeByDbatchParse(
        document: Document,
        torrentId: String,
        rangeSpec: String? = null,
        options: SyntheticOptions? = null,
    ): AnimesPage {
        val magnet = document.selectFirst("a[href^='magnet:']")?.attr("href").orEmpty()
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
                val fileName = file.element.ownText().trim().substringBeforeLast(".")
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
        var categoryParam = if (!isSukebei) "1_0" else "1_1"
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
        val details = parseDetails(document)
        details.thumbnail_url?.let { anime.thumbnail_url = it }
        details.genre?.let { anime.genre = it }
        details.description?.let { anime.description = it }
        details.author?.let { anime.author = it }
        anime.status = details.status
        // Sintéticos con MAL: el título pasa a ser el de MAL (la app puede ignorarlo si ya hay uno guardado).
        val location = document.location()
        if (location.contains("grouped=1")) {
            malIdFromUrl(location)?.let { id -> malDetails(id)?.let { anime.title = it.title } }
        }
        return anime
    }

    private fun parseDetails(document: Document): SAnime {
        val anime = SAnime.create()
        val location = document.location()
        val isGrouped = location.contains("grouped=1")
        val isDbatch = location.contains("dbatch=")

        if (isGrouped) {
            val groupMode = groupModeFromUrl(location)
            val rows = applyVersionMode(document.select("table.torrent-list tbody tr"), groupMode) {
                it.select("td:nth-child(2) a:not(.comments)").attr("title")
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
            anime.genre = "↑ Seeders: $totalSeeders, ↓ Leechers: $totalLeechers, Tamaño: $totalSize"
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
            val mal = malId?.let { malDetails(it) }
            val malStatus = mal?.let { malStatusToSAnime(it.status) } ?: SAnime.UNKNOWN
            // MyAnimeList manda sobre el estado guardado en la URL (::e / ::c), que queda solo de respaldo.
            val effectiveStatus = if (malStatus != SAnime.UNKNOWN) malStatus else groupStatus
            anime.status = effectiveStatus
            if (mal != null) {
                anime.genre = listOfNotNull(anime.genre, mal.seasonTag, mal.genres.joinToString(", ").ifEmpty { null }).joinToString(", ")
                anime.author = mal.studios.joinToString(", ").ifEmpty { null }
                mal.picture?.let { anime.thumbnail_url = it }
            }
            val malSuffix = malId?.let { " ::mal=$it" }.orEmpty()
            val recipe = "$modePrefix$query$malSuffix${groupStatusSuffix(groupStatus)}"
            anime.description = if (mal != null) {
                // Con MyAnimeList: enlace a su ficha y sinopsis arriba; la receta con la que se creó el sintético
                // va al final como código en línea (el prefijo group/group1/group2 ya indica el modo).
                listOfNotNull("[MyAnimeList](https://myanimelist.net/anime/${mal.id})", cleanMalSynopsis(mal.synopsis), "`$recipe`")
                    .joinToString("\n\n")
            } else {
                "$recipe${groupExtraLabels(groupMode, effectiveStatus)}"
            }
        } else {
            val torrentId = location
                .substringAfter("/view/")
                .substringBefore("/")
                .substringBefore("#")
                .substringBefore("?")

            val filesize = document.select("div.panel-body > div:nth-child(4) > div:nth-child(2)").text()
            val seedersText = document.select("div.panel-body > div:nth-child(2) > div:nth-child(4)").text()
            val leechersText = document.select("div.panel-body > div:nth-child(3) > div:nth-child(4) > span").text()
            anime.genre = "↑ Seeders: $seedersText, ↓ Leechers: $leechersText, Tamaño: $filesize"

            if (isDbatch) {
                val queryParams = location.substringAfter("?", "")
                    .split("&")
                    .associate { param ->
                        val key = param.substringBefore("=")
                        val value = param.substringAfter("=", "")
                        key to value
                    }
                val rangeParam = queryParams["range"] ?: ""
                val prefix = if (rangeParam.isNotEmpty()) {
                    "dbatch:$torrentId::$rangeParam"
                } else {
                    "dbatch:$torrentId"
                }
                val malId = malIdFromUrl(location)
                val mal = malId?.let { malDetails(it) }
                val manualStatus = groupStatusFromUrl(location)
                val malStatus = mal?.let { malStatusToSAnime(it.status) } ?: SAnime.UNKNOWN
                // Igual que en group: MyAnimeList manda sobre el estado manual (::e / ::c), que queda de respaldo.
                anime.status = if (malStatus != SAnime.UNKNOWN) malStatus else manualStatus
                val customName = queryParams["name"]?.takeIf { it.isNotEmpty() }?.let { URLDecoder.decode(it, "UTF-8") }
                val recipe = buildString {
                    append(prefix)
                    if (customName != null) append(" ::N=$customName")
                    if (malId != null) append(" ::mal=$malId")
                    append(groupStatusSuffix(manualStatus))
                }
                anime.description = if (mal != null) {
                    listOfNotNull("[MyAnimeList](https://myanimelist.net/anime/${mal.id})", cleanMalSynopsis(mal.synopsis), "`$recipe`")
                        .joinToString("\n\n")
                } else {
                    recipe
                }
                anime.genre = listOfNotNull(
                    anime.genre,
                    mal?.seasonTag,
                    mal?.genres?.joinToString(", ")?.ifEmpty { null },
                ).joinToString(", ")
                anime.author = mal?.studios?.joinToString(", ")?.ifEmpty { null }
                anime.thumbnail_url = mal?.picture ?: NyaaCovers.batchUrl()
            } else {
                val desc = document.select("#torrent-description").text()
                anime.description = buildString {
                    if (torrentId.isNotEmpty()) append("ID: $torrentId\n\n")
                    append(desc)
                }
                anime.author = document.select("a[title=user]").text()
                val imageRegex = Regex(
                    """\b(http|https)?:\S+(?:jpg|png|gif|bmp|webp|tiff|jpeg)(?!\.html)\b""",
                    RegexOption.IGNORE_CASE,
                )
                imageRegex.find(desc)?.let { anime.thumbnail_url = it.value }
                if (location.contains("custom=1")) applyCustomTorrentDetails(anime, location, torrentId)
            }
        }
        return anime
    }

    // ============================== Episodes ==============================
    private fun extractSeedersLeechers(document: Document): String {
        val seeders = document.select("div.panel-body > div:nth-child(2) > div:nth-child(4)").text()
        val leechers = document.select("div.panel-body > div:nth-child(3) > div:nth-child(4) > span").text()
        return "↑$seeders ↓$leechers"
    }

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
            else -> episodeListSingleParseDocument(document, torrentIdFromUrl(urlString), includeSeedersLeechers = false)
        }
    }

    private fun episodeListDbatchParse(document: Document, pageUrl: HttpUrl): List<SEpisode> {
        val magnet = document.selectFirst("a[href^='magnet:']")?.attr("href").orEmpty()
        if (magnet.isEmpty()) return emptyList()

        val torrentId = pageUrl.toString()
            .substringAfter("/view/")
            .substringBefore("/")
            .substringBefore("#")
            .substringBefore("?")

        val rawDbatch = pageUrl.queryParameter("dbatch") ?: return emptyList()
        val allowedIndices = rawDbatch.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()

        val torrentDate = parseDate(
            document.select("div.panel-body > div:nth-child(1) > div:nth-child(4)").text(),
        )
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

            val fileName = file.element.ownText().trim()
            val fileSize = file.element.select("span.file-size").text()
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
            val searchDoc = client.newCall(GET(searchUrl)).execute().useAsJsoup()
            searchDoc.select(animeSelector).forEach { row ->
                val a = row.selectFirst("td:nth-child(2) a:not(.comments)") ?: return@forEach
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
            if (page > 10) break
        }

        val groupMode = groupModeFromUrl(groupedUrl)
        val torrents = applyVersionMode(candidates, groupMode) { it.title }

        val allEpisodes = mutableListOf<SEpisode>()
        for (torrent in torrents) {
            try {
                allEpisodes.addAll(groupTorrentEpisodes(torrent))
            } catch (e: Exception) {
                // página inaccesible, se omite
            }
        }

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
    )

    private val folderKeywordRegex = Regex(
        """(season|part|cour|temporada|s)[\s._-]*(\d+)""",
        RegexOption.IGNORE_CASE,
    )

    private fun extractShortFolderName(rawName: String): String {
        val match = folderKeywordRegex.find(rawName) ?: return ""
        val keyword = match.groupValues[1].lowercase().let { kw ->
            when {
                kw == "s" || kw == "season" -> "Temporada"
                kw == "part" -> "Parte"
                kw == "cour" -> "Cour"
                kw == "temporada" -> "Temporada"
                else -> kw.replaceFirstChar { it.uppercase() }
            }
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

    private val torrentCacheDir: File by lazy {
        File(applicationContext.cacheDir, "nyaatorrent_v$CACHE_VERSION").apply { mkdirs() }
    }

    private fun torrentIdFromUrl(url: String): String = url
        .substringAfter("/view/")
        .substringBefore("/")
        .substringBefore("#")
        .substringBefore("?")

    // Solo IDs numéricos: evita nombres de archivo raros si la URL no tiene el formato esperado.
    private fun cacheFile(torrentId: String, kind: String): File? = if (torrentId.isNotEmpty() && torrentId.all { it.isDigit() }) {
        File(torrentCacheDir, "$torrentId.$kind.gz")
    } else {
        null
    }

    private fun readCache(torrentId: String, kind: String): String? = try {
        cacheFile(torrentId, kind)?.takeIf { it.exists() }?.let { file ->
            file.setLastModified(System.currentTimeMillis()) // los más usados se conservan (LRU)
            GZIPInputStream(file.inputStream()).bufferedReader().use { it.readText() }
        }
    } catch (e: Exception) {
        null
    }

    private fun writeCache(torrentId: String, kind: String, content: String) {
        try {
            val file = cacheFile(torrentId, kind) ?: return
            GZIPOutputStream(file.outputStream()).bufferedWriter().use { it.write(content) }
            pruneCache()
        } catch (e: Exception) {
            // sin caché, el torrent se vuelve a pedir
        }
    }

    private fun pruneCache() {
        val files = torrentCacheDir.listFiles() ?: return
        if (files.size <= CACHE_MAX_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - CACHE_MAX_FILES).forEach { it.delete() }
    }

    private fun readCachedRealOrder(torrentId: String): List<String>? = readCache(torrentId, "order")
        ?.split(CACHE_SEPARATOR)
        ?.takeIf { it.isNotEmpty() && it.first().isNotEmpty() }

    private fun writeCachedRealOrder(torrentId: String, order: List<String>) {
        if (order.isNotEmpty()) writeCache(torrentId, "order", order.joinToString(CACHE_SEPARATOR))
    }

    // Episodios de un torrent dentro de group: usa la página guardada si existe y, si no, la pide.
    private fun groupTorrentEpisodes(torrent: GroupTorrent): List<SEpisode> {
        val torrentId = torrentIdFromUrl(torrent.url)

        readCache(torrentId, "html")?.let { cachedHtml ->
            val cachedEpisodes = episodeListSingleParseDocument(
                Jsoup.parse(cachedHtml, torrent.url),
                torrentId,
                includeSeedersLeechers = true,
                liveStats = torrent.stats,
                forGroup = true,
            )
            if (cachedEpisodes.isNotEmpty()) return cachedEpisodes
        }

        val html = client.newCall(GET(torrent.url)).execute().use { it.body.string() }
        val episodes = episodeListSingleParseDocument(
            Jsoup.parse(html, torrent.url),
            torrentId,
            includeSeedersLeechers = true,
            liveStats = torrent.stats,
            forGroup = true,
        )
        // Solo se guardan páginas válidas (con episodios): una página de error no debe quedar en caché.
        if (episodes.isNotEmpty()) writeCache(torrentId, "html", html)
        return episodes
    }

    // ===================== Real file order (bencoding) =====================
    // nyaa.si lista los archivos alfabéticamente en el HTML, pero el motor de
    // torrent-streaming necesita el índice real de info.files del .torrent.
    // Se descarga el .torrent vía HTTP plano y se decodifica el bencoding
    // manualmente para mapear nombre→índice real sin tocar el servicio torrent.

    private class BencodeDecoder(private val data: ByteArray) {
        var pos = 0

        fun decode(): Any = when (data[pos].toInt().toChar()) {
            'i' -> decodeInt()
            'l' -> decodeList()
            'd' -> decodeDict()
            else -> decodeString()
        }

        private fun decodeInt(): Long {
            pos++ // skip 'i'
            val end = indexOf('e'.code.toByte())
            val value = String(data, pos, end - pos, Charsets.US_ASCII).toLong()
            pos = end + 1
            return value
        }

        private fun decodeString(): ByteArray {
            val colon = indexOf(':'.code.toByte())
            val length = String(data, pos, colon - pos, Charsets.US_ASCII).toInt()
            val start = colon + 1
            val result = data.copyOfRange(start, start + length)
            pos = start + length
            return result
        }

        private fun decodeList(): List<Any> {
            pos++ // skip 'l'
            val result = mutableListOf<Any>()
            while (data[pos].toInt().toChar() != 'e') {
                result.add(decode())
            }
            pos++ // skip 'e'
            return result
        }

        private fun decodeDict(): Map<ByteArray, Any> {
            pos++ // skip 'd'
            val result = LinkedHashMap<ByteArray, Any>()
            while (data[pos].toInt().toChar() != 'e') {
                val key = decodeString()
                val value = decode()
                result[key] = value
            }
            pos++ // skip 'e'
            return result
        }

        private fun indexOf(target: Byte): Int {
            var i = pos
            while (data[i] != target) i++
            return i
        }
    }

    // Orden real de archivos del .torrent. Un torrent no cambia nunca, así que el resultado se
    // guarda en caché y el .torrent solo se descarga una vez.
    private fun fetchRealFileOrder(torrentId: String): List<String>? {
        readCachedRealOrder(torrentId)?.let { return it }
        val order = downloadRealFileOrder(torrentId) ?: return null
        writeCachedRealOrder(torrentId, order)
        return order
    }

    @Suppress("UNCHECKED_CAST")
    private fun downloadRealFileOrder(torrentId: String): List<String>? {
        return try {
            val torrentBytes = client.newCall(GET("$baseUrl/download/$torrentId.torrent"))
                .execute()
                .use { response ->
                    if (!response.isSuccessful) return null
                    response.body.bytes()
                }

            val decoded = BencodeDecoder(torrentBytes).decode() as? Map<ByteArray, Any> ?: return null
            val infoKey = decoded.keys.firstOrNull { it.toString(Charsets.UTF_8) == "info" } ?: return null
            val info = decoded[infoKey] as? Map<ByteArray, Any> ?: return null

            val filesKey = info.keys.firstOrNull { it.toString(Charsets.UTF_8) == "files" }
            if (filesKey != null) {
                val files = info[filesKey] as? List<Any> ?: return null
                files.mapNotNull { fileEntry ->
                    val fileDict = fileEntry as? Map<ByteArray, Any> ?: return@mapNotNull null
                    val pathKey = fileDict.keys.firstOrNull { it.toString(Charsets.UTF_8) == "path" }
                    val pathList = fileDict[pathKey] as? List<Any> ?: return@mapNotNull null
                    val pathParts = pathList.mapNotNull { (it as? ByteArray)?.toString(Charsets.UTF_8) }
                    pathParts.lastOrNull()
                }
            } else {
                val nameKey = info.keys.firstOrNull { it.toString(Charsets.UTF_8) == "name" } ?: return null
                val name = (info[nameKey] as? ByteArray)?.toString(Charsets.UTF_8) ?: return null
                listOf(name)
            }
        } catch (e: Exception) {
            null
        }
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
            val fileName = file.element.ownText().trim()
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
        val fileName = file.element.ownText().trim()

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
    ): List<SEpisode> {
        val magnet = document.selectFirst("a[href^='magnet:']")?.attr("href").orEmpty()
        if (magnet.isEmpty()) return emptyList()

        val torrentDate = parseDate(
            document.select("div.panel-body > div:nth-child(1) > div:nth-child(4)").text(),
        )
        val seedersLeechers = if (includeSeedersLeechers) " ${liveStats ?: extractSeedersLeechers(document)}" else ""
        val useFilename = preferences.getBoolean(IS_FILENAME_KEY, IS_FILENAME_DEFAULT)
        val videoFiles = extractVideoFiles(document)

        if (videoFiles.isEmpty()) return emptyList()

        // Caso especial: un solo archivo sin carpetas
        if (videoFiles.size == 1 && videoFiles[0].parentFolder.isEmpty() && videoFiles[0].subFolder.isEmpty()) {
            val singleFile = videoFiles[0]
            val fileName = singleFile.element.ownText().trim()
                .takeIf { it.isNotEmpty() }
                ?: torrentPageTitle(document)
            val fileSize = singleFile.element.select("span.file-size").text()
                .ifEmpty { document.select("div.panel-body > div:nth-child(4) > div:nth-child(2)").text() }
            val display = episodeDisplay(fileName)
            return listOf(
                SEpisode.create().apply {
                    name = if (useFilename) fileName else display.name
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

            val fileName = file.element.ownText().trim()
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
            val fileSize = file.element.select("span.file-size").text()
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

    private fun parseDate(dateStr: String): Long = runCatching { DATE_FORMATTER.parse(dateStr)?.time }
        .getOrNull() ?: 0L

    // ============================== Hosters ===============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val magnetUrl = episode.url
        return listOf(Video(videoUrl = magnetUrl, videoTitle = episode.name)).toHosterList()
    }

    // ========================== Preferences ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_DOMAIN_KEY
            title = "Enlace de dominio personalizado"
            dialogTitle = "Enlace de dominio personalizado"
            dialogMessage = "ej. https://nyaa.si/"
            setOnPreferenceChangeListener { _, newValue ->
                val trimmedValue = (newValue as String).trim()
                if (trimmedValue.isBlank()) {
                    preferences.edit().putString(key, defaultUrl).apply()
                    Toast.makeText(screen.context, "URL predeterminada restaurada. Reinicia la app para aplicar el nuevo ajuste.", Toast.LENGTH_LONG).show()
                } else {
                    preferences.edit().putString(key, trimmedValue).apply()
                    Toast.makeText(screen.context, "Reinicia la app para aplicar el nuevo ajuste.", Toast.LENGTH_LONG).show()
                }
                true
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_FILTERS_MODE_KEY
            title = "Filtros visibles"
            entries = arrayOf("Todos", "Básicos", "Solo sintéticos")
            entryValues = arrayOf(FILTERS_MODE_ALL, FILTERS_MODE_BASIC, FILTERS_MODE_GROUP)
            setDefaultValue(FILTERS_MODE_ALL)
            summary = "%s. Al cambiarlo, sal de la fuente y vuelve a entrar para ver el panel actualizado."
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = IS_FILENAME_KEY
            title = "Solo mostrar nombre del archivo"
            setDefaultValue(IS_FILENAME_DEFAULT)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
            summary = "No mostrará la ruta completa del episodio."
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_IGNORED_RES_KEY
            title = "Ignorar resoluciones"
            summary = "Oculta resultados nuevos que coincidan con las resoluciones seleccionadas."
            entries = RESOLUTION_ENTRIES
            entryValues = RESOLUTION_VALUES
            setDefaultValue(emptySet<String>())
            setOnPreferenceChangeListener { _, newValue ->
                @Suppress("UNCHECKED_CAST")
                preferences.edit().putStringSet(key, newValue as Set<String>).commit()
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_MAL_CLIENT_ID_KEY
            title = "Client ID de MyAnimeList"
            dialogTitle = "Client ID de MyAnimeList"
            summary = "Necesario para usar ::mal. Se crea gratis en myanimelist.net/apiconfig (tipo de app: other)."
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, (newValue as String).trim()).apply()
                true
            }
        }.also(screen::addPreference)
    }

    // ============================== Filters ==============================
    private data class Sort(val name: String, val id: String)
    private class SortList(availableSorts: Array<String>) : AnimeFilter.Sort("Ordenar", availableSorts, Selection(0, false))
    private val availableSorts = arrayOf(
        Sort("Fecha", "id"),
        Sort("Seeders", "seeders"),
        Sort("Leechers", "leechers"),
        Sort("Descargas", "downloads"),
    )

    private data class Filter(val name: String, val id: String) {
        override fun toString() = name
    }
    private class FilterList(availableFilters: Array<String>) : AnimeFilter.Select<String>("Filtro", availableFilters)
    private val availableFilters = arrayOf(
        Filter("Sin filtro", "0"),
        Filter("Sin remakes", "1"),
        Filter("Solo confiables", "2"),
    )

    private data class Category(val name: String, val id: String) {
        override fun toString() = name
    }
    private class CategoriesList(availableCategories: Array<String>) : AnimeFilter.Select<String>("Categoría", availableCategories)

    // Lazy: depende de `name`, que lo genera el DSL y no existe aún al construir la clase.
    private val availableCategories by lazy {
        if (!isSukebei) {
            listOf(
                Category("Todas", "1_0"),
                Category("Video musical de anime", "1_1"),
                Category("Traducido al inglés", "1_2"),
                Category("No traducido al inglés", "1_3"),
                Category("Raw", "1_4"),
            )
        } else {
            listOf(
                Category("Anime", "1_1"),
                Category("Real Life", "2_2"),
            )
        }
    }

    // Reemplaza a la casilla "Agrupar resultados": solo se agrupa o se divide un batch cuando se elige a propósito.
    // El orden de las opciones coincide con SYNTH_NORMAL (0), SYNTH_GROUP (1), SYNTH_DBATCH (2) y SYNTH_SINGLE (3).
    private class SyntheticTypeFilter :
        AnimeFilter.Select<String>(
            "Tipo de sintético",
            arrayOf("Búsqueda normal", "Agrupar episodios", "Dividir batch (dbatch)", "Personalizar torrent"),
        )

    // Texto del sintético (ver resolveSearchQuery): con "Agrupar" es la búsqueda; con "dbatch", el ID o enlace
    // del torrent con el rango opcional ("2170358::1-12--5").
    private class GroupQueryFilter : AnimeFilter.Text("Búsqueda o ID::rango")

    // El menú empieza por "Priorizar nuevas versiones" (la opción por defecto). Por eso la posición del menú
    // NO coincide con GROUP_MODE_*: se traduce con groupModeFromPanel.
    private class GroupModeFilter :
        AnimeFilter.Select<String>(
            "Modo de agrupación",
            arrayOf(
                "Priorizar nuevas versiones de un episodio",
                "Agrupar todos los episodios",
                "Ignorar las nuevas versiones de un episodio",
            ),
        )

    private fun groupModeFromPanel(position: Int): Int = when (position) {
        0 -> GROUP_MODE_LATEST
        2 -> GROUP_MODE_ORIGINAL
        else -> GROUP_MODE_ALL
    }

    // La primera opción (0) no es un estado: equivale a escribir "::mal" y es la opción por defecto.
    // Las otras tres son estados manuales: índice 1 = UNKNOWN, 2 = ONGOING, 3 = COMPLETED (índice - 1).
    private class GroupStatusFilter :
        AnimeFilter.Select<String>(
            "Estado de emisión",
            arrayOf("Automático (MyAnimeList)", "Desconocido", "En emisión", "Completado"),
        )

    private val filtersMode: String
        get() = preferences.getString(PREF_FILTERS_MODE_KEY, FILTERS_MODE_ALL) ?: FILTERS_MODE_ALL

    // Qué filtros se muestran depende del ajuste "Filtros visibles". El código lee los filtros por tipo y
    // usa valores por defecto si falta alguno, así que ocultarlos es seguro. Sin los de sintéticos,
    // "group:" solo usa MyAnimeList si se escribe "::mal".
    override fun getFilterList(): AnimeFilterList {
        val basic = listOf<AnimeFilter<*>>(
            SortList(availableSorts.map { it.name }.toTypedArray()),
            FilterList(availableFilters.map { it.name }.toTypedArray()),
            CategoriesList(availableCategories.map { it.name }.toTypedArray()),
        )
        val grouping = listOf<AnimeFilter<*>>(
            SyntheticTypeFilter(),
            GroupQueryFilter(),
            GroupStatusFilter(),
            GroupModeFilter(),
        )
        val visible = when (filtersMode) {
            FILTERS_MODE_BASIC -> basic
            FILTERS_MODE_GROUP -> grouping
            else -> basic + grouping
        }
        return AnimeFilterList(*visible.toTypedArray())
    }

    companion object {
        const val PREFIX_SEARCH = "id:"
        const val PREFIX_GROUP = "group:"
        const val PREFIX_GROUP_LATEST = "group1:"
        const val PREFIX_GROUP_ORIGINAL = "group2:"
        const val PREFIX_DBATCH = "dbatch:"
        const val PREFIX_TORRENT = "torrent:"

        private const val GROUP_MODE_ALL = 0
        private const val PANEL_STATUS_MAL = 0
        private const val SYNTH_GROUP = 1
        private const val SYNTH_DBATCH = 2
        private const val SYNTH_SINGLE = 3
        private const val GROUP_MODE_LATEST = 1
        private const val GROUP_MODE_ORIGINAL = 2

        // Caché de torrents: subir CACHE_VERSION si cambia el HTML de Nyaa o el parseo lo exige.
        private const val CACHE_VERSION = 1
        private const val CACHE_MAX_FILES = 400
        private const val CACHE_SEPARATOR = "\u001F"

        // Marca "sin número" (la misma que usa filenameutils para nombres que no se pudieron leer).
        private const val NO_NUMBER = -9999f

        private const val PREF_DOMAIN_KEY = "domain"
        private const val IS_FILENAME_KEY = "filename"
        private const val IS_FILENAME_DEFAULT = false
        private const val PREF_IGNORED_RES_KEY = "ignored_resolutions"
        private const val PREF_MAL_CLIENT_ID_KEY = "mal_client_id"
        private const val PREF_FILTERS_MODE_KEY = "filters_mode"
        private const val FILTERS_MODE_ALL = "all"
        private const val FILTERS_MODE_BASIC = "basic"
        private const val FILTERS_MODE_GROUP = "group"

        // MyAnimeList: el Client ID NO va en el código (MAL pide no divulgarlo). Cada quien lo guarda
        // solo en Ajustes, en "Client ID de MyAnimeList".
        private const val MAL_API = "https://api.myanimelist.net/v2"
        private const val MAL_USER_AGENT = "AniyomiNyaaExtension/1.0 (+https://github.com/Proxy-E23/anime-extensions)"
        private const val MAL_SEARCH_LIMIT = 8
        private const val MAL_TTL_MS = 24L * 60 * 60 * 1000
        private const val MAL_SEARCH_FIELDS = "alternative_titles,status,num_episodes,start_date,media_type,main_picture"
        private const val MAL_DETAIL_FIELDS = "alternative_titles,status,num_episodes,start_date,end_date,start_season,broadcast,media_type,main_picture,synopsis,genres,studios"
        private const val MAL_MISSING_CLIENT_ID = "Falta el Client ID de MyAnimeList. Agrégalo en Ajustes de la extensión."

        private val RESOLUTION_ENTRIES = arrayOf("4K", "1080p", "720p", "480p")
        private val RESOLUTION_VALUES = arrayOf("4k", "1080p", "720p", "480p")

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH)
        }
    }
}
