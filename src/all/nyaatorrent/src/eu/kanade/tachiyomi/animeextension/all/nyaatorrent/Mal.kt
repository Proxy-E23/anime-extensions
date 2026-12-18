package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.network.GET
import okhttp3.Headers
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.net.URLEncoder

// ======================= MyAnimeList (API oficial v2) =======================
// Solo datos públicos: basta el Client ID en el header X-MAL-CLIENT-ID, sin login de usuario.
// Sirve para emparejar el sintético con su anime de MAL, leer su estado de emisión real
// ("currently_airing" / "finished_airing") y traer portada, géneros y estudio.
internal data class MalAnime(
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

internal data class MalMatch(val best: MalAnime?, val candidates: List<MalAnime>)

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

private val nonWordRegex = Regex("""[^\p{L}\p{N}]+""")

internal fun malTokens(text: String): List<String> = text.lowercase().split(nonWordRegex).filter { it.isNotEmpty() }

internal fun malStatusToSAnime(status: String?): Int = when (status) {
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

internal fun malSummaryLine(mal: MalAnime): String = listOfNotNull(
    "MyAnimeList: ${mal.title}",
    mal.year,
    mal.mediaType?.uppercase(),
    malStatusLabel(mal.status),
    mal.numEpisodes.takeIf { it > 0 }?.let { "$it episodios" },
).joinToString(" · ")

// MAL suele cerrar la sinopsis con "(Source: ...)" o "[Written by MAL Rewrite]": se recorta.
private val malSynopsisTailRegex = Regex("""(?i)\s*(?:\[Written by MAL Rewrite]|\(Sources?:[^)]*\))\s*$""")

internal fun cleanMalSynopsis(synopsis: String?): String? {
    var text = synopsis?.replace("\r\n", "\n")?.trim() ?: return null
    while (true) {
        val cleaned = text.replace(malSynopsisTailRegex, "").trim()
        if (cleaned == text) break
        text = cleaned
    }
    return text.ifEmpty { null }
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

/**
 * Cliente de la API de MyAnimeList. [clientId] se consulta en cada uso, así un cambio en Ajustes
 * se aplica sin reiniciar. Los datos de detalle se guardan en [cache].
 */
internal class MalClient(
    private val client: OkHttpClient,
    private val clientId: () -> String,
    private val cache: TorrentCache,
) {
    // Sin Client ID no se puede consultar a MAL.
    val isConfigured: Boolean get() = headers() != null

    private fun headers(): Headers? {
        val id = clientId().trim()
        if (id.isEmpty()) return null
        return Headers.Builder()
            .add("X-MAL-CLIENT-ID", id)
            .add("User-Agent", USER_AGENT)
            .build()
    }

    // Busca en MAL. Lanza una excepción con mensaje claro si falta el Client ID o MAL rechaza la petición.
    private fun search(query: String): List<MalAnime> {
        val headers = headers() ?: throw Exception(MISSING_CLIENT_ID)
        val text = query.trim().take(64)
        if (text.length < 3) return emptyList()
        val url = "$API/anime?q=${URLEncoder.encode(text, "UTF-8")}&limit=$SEARCH_LIMIT&nsfw=true&fields=$SEARCH_FIELDS"
        val body = client.newCall(GET(url, headers)).execute().use { response ->
            if (!response.isSuccessful) throw Exception("MyAnimeList respondió ${response.code}. Revisa tu Client ID en Ajustes.")
            response.body.string()
        }
        val data = JSONObject(body).optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            data.optJSONObject(index)?.optJSONObject("node")?.let { runCatching { parseMalAnime(it) }.getOrNull() }
        }
    }

    // Empareja el texto de la búsqueda (ya limpio) con MAL. "best" solo se rellena si la coincidencia es clara:
    // un único resultado cuyo título contiene todas las palabras y, si se pidió temporada, la temporada coincide.
    fun findMatch(cleaned: String): MalMatch {
        val (withoutSeason, season) = extractSeason(cleaned)
        val base = withoutSeason.ifBlank { cleaned }
        // MAL titula las temporadas como "2nd Season", no como "S2": se traduce solo para esta búsqueda.
        var results = if (season != null && season > 1) search("$base ${ordinal(season)} Season") else emptyList()
        if (results.isEmpty()) results = search(base)

        val baseTokens = malTokens(base)
        val matching = results.filter { mal -> mal.allTitles.any { title -> malTokens(title).toSet().containsAll(baseTokens) } }
        val best = if (season != null) {
            matching.filter { malSeasonOf(it) == season }.singleOrNull()
        } else {
            matching.filter { mal -> mal.allTitles.any { malTokens(it) == baseTokens } }.singleOrNull()
                ?: matching.singleOrNull()
        }
        return MalMatch(best, matching.ifEmpty { results }.take(SEARCH_LIMIT))
    }

    private fun fetchDetails(id: Int): String? {
        val headers = headers() ?: return null
        return tryOrNull {
            client.newCall(GET("$API/anime/$id?fields=$DETAIL_FIELDS", headers)).execute().use { response ->
                if (response.isSuccessful) response.body.string() else null
            }
        }
    }

    // Detalles de un anime de MAL con caché: los finalizados no se vuelven a pedir y el resto se
    // renueva cada 24 h. Si no hay red o MAL falla, se usa el último dato guardado.
    fun details(id: Int): MalAnime? {
        val raw = cache.read(id.toString(), "mal")
        val savedAt = raw?.substringBefore(TorrentCache.SEPARATOR)?.toLongOrNull()
        val cachedAnime = if (raw != null && savedAt != null) {
            runCatching { parseMalAnime(JSONObject(raw.substringAfter(TorrentCache.SEPARATOR))) }.getOrNull()
        } else {
            null
        }
        val isFresh = cachedAnime != null && savedAt != null &&
            (cachedAnime.status == "finished_airing" || System.currentTimeMillis() - savedAt < TTL_MS)
        if (isFresh) return cachedAnime

        val json = fetchDetails(id)
        val fresh = json?.let { runCatching { parseMalAnime(JSONObject(it)) }.getOrNull() }
        if (fresh != null) {
            cache.write(id.toString(), "mal", "${System.currentTimeMillis()}${TorrentCache.SEPARATOR}$json")
            return fresh
        }
        return cachedAnime
    }

    companion object {
        // MyAnimeList: el Client ID NO va en el código (MAL pide no divulgarlo). Cada quien lo guarda
        // solo en Ajustes, en "Client ID de MyAnimeList".
        private const val API = "https://api.myanimelist.net/v2"
        private const val USER_AGENT = "AniyomiNyaaExtension/1.0 (+https://github.com/Proxy-E23/anime-extensions)"
        private const val SEARCH_LIMIT = 8
        private const val TTL_MS = 24L * 60 * 60 * 1000
        private const val SEARCH_FIELDS = "alternative_titles,status,num_episodes,start_date,media_type,main_picture"
        private const val DETAIL_FIELDS = "alternative_titles,status,num_episodes,start_date,end_date,start_season," +
            "broadcast,media_type,main_picture,synopsis,genres,studios"
        private const val MISSING_CLIENT_ID = "Falta el Client ID de MyAnimeList. Agrégalo en Ajustes de la extensión."
    }
}
