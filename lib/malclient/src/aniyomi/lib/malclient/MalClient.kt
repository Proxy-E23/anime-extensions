package aniyomi.lib.malclient

import eu.kanade.tachiyomi.network.GET
import keiyoushi.network.rateLimit
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds

private class MalProblemException(val problem: MalProblem) : Exception()

@Serializable
internal class AutoResultDto(val id: Int = 0, val candidates: List<MalCandidate> = emptyList())

/**
 * Cliente de la API de MyAnimeList (v2, solo datos públicos: basta el Client ID en el header
 * `X-MAL-CLIENT-ID`). Las funciones son bloqueantes: se llaman desde `Dispatchers.IO`.
 *
 * [clientId] se consulta en cada uso, así un cambio en Ajustes se aplica sin reiniciar.
 */
class MalClient(
    client: OkHttpClient,
    private val clientId: () -> String,
    private val cache: MalCache = MalCache.shared,
) {
    private val http = client.newBuilder()
        .rateLimit(permits = 3, period = 1.seconds) { it.host == API_HOST }
        .build()

    val isConfigured: Boolean get() = clientId().isNotBlank()

    private fun headers(): Headers {
        val id = clientId().trim()
        if (id.isEmpty()) throw MalProblemException(MalProblem.MissingClientId)
        return Headers.Builder().add("X-MAL-CLIENT-ID", id).build()
    }

    private fun fetch(url: HttpUrl): String = try {
        http.newCall(GET(url, headers())).execute().use { response ->
            if (!response.isSuccessful) throw MalProblemException(MalProblem.Http(response.code))
            response.body.string()
        }
    } catch (e: IOException) {
        throw MalProblemException(MalProblem.Network)
    }

    private inline fun <T> parsing(block: () -> T): T = try {
        block()
    } catch (e: SerializationException) {
        throw MalProblemException(MalProblem.Network)
    } catch (e: IllegalArgumentException) {
        throw MalProblemException(MalProblem.Network)
    }

    private fun search(query: String): List<MalAnime> {
        val text = query.trim().take(MAX_QUERY_LENGTH)
        if (text.length < MIN_QUERY_LENGTH) return emptyList()
        val url = "$API/anime".toHttpUrl().newBuilder()
            .addQueryParameter("q", text)
            .addQueryParameter("limit", SEARCH_LIMIT.toString())
            .addQueryParameter("nsfw", "true")
            .addQueryParameter("fields", SEARCH_FIELDS)
            .build()
        return parsing { fetch(url).parseAs<MalSearchDto>().data.map { it.node.toDomain() } }
    }

    private fun findMatch(cleaned: String): MalMatch {
        var results = emptyList<MalAnime>()
        for (query in malQueriesFor(cleaned)) {
            results = search(query)
            if (results.isNotEmpty()) break
        }
        return pickMalMatch(results, cleaned, SEARCH_LIMIT)
    }

    /**
     * Detalles con caché: los finalizados no se vuelven a pedir y el resto se renueva cada 24 h.
     * Si MAL falla (o falta el Client ID) y hay un dato guardado, se usa ese.
     */
    private fun loadDetails(id: Int): MalAnime {
        val stored = cache.read(KIND_DETAILS, id.toString())
        val cached = stored?.let { runCatching { it.payload.parseAs<MalAnimeDto>().toDomain() }.getOrNull() }
        val isFresh = cached != null && stored != null &&
            (cached.status == "finished_airing" || System.currentTimeMillis() - stored.savedAt < DETAILS_TTL_MS)
        if (isFresh) return cached!!

        val url = "$API/anime/$id".toHttpUrl().newBuilder().addQueryParameter("fields", DETAIL_FIELDS).build()
        return try {
            val raw = fetch(url)
            val fresh = parsing { raw.parseAs<MalAnimeDto>().toDomain() }
            cache.write(KIND_DETAILS, id.toString(), raw)
            fresh
        } catch (e: MalProblemException) {
            cached ?: throw e
        }
    }

    /**
     * Lo que MAL ya tiene en la caché para esta referencia, sin tocar la red. Sirve para pintar el
     * catálogo (portada y estado) sin disparar peticiones; null si aún no se ha resuelto.
     */
    fun peek(ref: MalRef, name: String): MalAnime? {
        val id = when (ref) {
            is MalRef.Id -> ref.id

            MalRef.Auto -> {
                val cleaned = cleanMalQuery(name)
                if (cleaned.length < MIN_QUERY_LENGTH) return null
                val stored = cache.read(KIND_AUTO, autoKey(cleaned)) ?: return null
                runCatching { stored.payload.parseAs<AutoResultDto>() }.getOrNull()?.id?.takeIf { it > 0 } ?: return null
            }
        }
        val stored = cache.read(KIND_DETAILS, id.toString()) ?: return null
        return runCatching { stored.payload.parseAs<MalAnimeDto>().toDomain() }.getOrNull()
    }

    /** Detalles de un anime de MAL, o null si no se pudo obtener. */
    fun details(id: Int): MalAnime? = try {
        loadDetails(id)
    } catch (e: MalProblemException) {
        null
    }

    /**
     * Resuelve la referencia escrita por el usuario. Con [MalRef.Auto] busca por [name] (el nombre
     * guardado del enlace) y recuerda el resultado en la caché compartida; con [MalRef.Id] pide ese anime.
     */
    fun resolve(ref: MalRef, name: String): MalResolution = try {
        when (ref) {
            is MalRef.Id -> MalResolution.Matched(loadDetails(ref.id))
            MalRef.Auto -> resolveAuto(cleanMalQuery(name))
        }
    } catch (e: MalProblemException) {
        MalResolution.Unavailable(e.problem)
    }

    private fun resolveAuto(cleaned: String): MalResolution {
        if (cleaned.length < MIN_QUERY_LENGTH) return MalResolution.NotFound
        val key = autoKey(cleaned)

        val stored = cache.read(KIND_AUTO, key)
        val auto = stored?.let { runCatching { it.payload.parseAs<AutoResultDto>() }.getOrNull() }
        if (stored != null && auto != null) {
            if (auto.id > 0) return MalResolution.Matched(loadDetails(auto.id))
            if (System.currentTimeMillis() - stored.savedAt < NEGATIVE_TTL_MS) return unresolved(auto.candidates)
        }

        val match = findMatch(cleaned)
        val best = match.best
        val candidates = match.candidates.map { MalCandidate(it.id, it.title, it.year) }
        val result = AutoResultDto(id = best?.id ?: 0, candidates = if (best == null) candidates else emptyList())
        cache.write(KIND_AUTO, key, jsonInstance.encodeToString(result))
        return if (best != null) MalResolution.Matched(loadDetails(best.id)) else unresolved(candidates)
    }

    private fun unresolved(candidates: List<MalCandidate>): MalResolution = if (candidates.isEmpty()) MalResolution.NotFound else MalResolution.Candidates(candidates)

    // La clave no usa el texto tal cual: el hash evita nombres de archivo raros y normaliza mayúsculas y símbolos.
    private fun autoKey(cleaned: String): String = MessageDigest.getInstance("SHA-1")
        .digest(malTokens(cleaned).joinToString(" ").toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(24)

    companion object {
        private const val API_HOST = "api.myanimelist.net"
        private const val API = "https://$API_HOST/v2"
        private const val SEARCH_LIMIT = 8
        private const val MAX_QUERY_LENGTH = 64
        private const val DETAILS_TTL_MS = 24L * 60 * 60 * 1000
        private const val NEGATIVE_TTL_MS = 6L * 60 * 60 * 1000
        private const val KIND_DETAILS = "details"
        private const val KIND_AUTO = "auto"
        private const val SEARCH_FIELDS = "alternative_titles,status,num_episodes,start_date,media_type,main_picture"
        private const val DETAIL_FIELDS = "alternative_titles,status,num_episodes,start_date,end_date,start_season," +
            "broadcast,media_type,main_picture,synopsis,genres,studios"
    }
}
