package eu.kanade.tachiyomi.animeextension.es.hla

import android.app.Application
import android.content.SharedPreferences
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.network.GET
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale

object HLaFilters {

    private const val BASE_URL = "https://hentaila.com"
    private const val PREF_KEY = "hla_genres_cache"
    private const val TIME_KEY = "hla_genres_cache_time"
    private const val CACHE_DURATION_MS = 7 * 24 * 60 * 60 * 1000L

    private val prefs: SharedPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("hla_filters", 0)
    }

    @Volatile
    private var cachedGenres: List<Genre> = emptyList()

    @Volatile
    private var lastFetchTime: Long = 0L

    data class Genre(
        val name: String,
        val slug: String,
    )

    fun fetchGenres(client: OkHttpClient): List<Genre> {
        val now = System.currentTimeMillis()

        if (cachedGenres.isNotEmpty() &&
            now - lastFetchTime < CACHE_DURATION_MS
        ) {
            return cachedGenres
        }

        val cached = readFromPrefs()
        val cachedTime = prefs.getLong(TIME_KEY, 0L)

        if (cached.isNotEmpty() &&
            now - cachedTime < CACHE_DURATION_MS
        ) {
            cachedGenres = cached
            lastFetchTime = cachedTime
            return cached
        }

        return try {
            val html = client.newCall(
                GET("$BASE_URL/catalogo"),
            ).execute().use { response ->
                response.body?.string()
            } ?: return cached

            val genresMap = extractGenresMap(html) ?: return cached
            val genres = parseGenresFromJs(genresMap)

            if (genres.isNotEmpty()) {
                saveToPrefs(genres)
                cachedGenres = genres
                lastFetchTime = now
                genres
            } else {
                cached
            }
        } catch (_: Exception) {
            cached.ifEmpty { readFromPrefs() }
        }
    }

    /**
     * Extrae el objeto genresIdsMap respetando las llaves anidadas
     * y evitando confundir las llaves que aparecen dentro de strings.
     */
    private fun extractGenresMap(html: String): String? {
        val marker = Regex("""genresIdsMap\s*:\s*\{""")
            .find(html) ?: return null

        val start = marker.range.last
        var depth = 0
        var quote: Char? = null
        var escaped = false

        for (i in start until html.length) {
            val char = html[i]

            if (quote != null) {
                if (escaped) {
                    escaped = false
                } else if (char == '\\') {
                    escaped = true
                } else if (char == quote) {
                    quote = null
                }
                continue
            }

            when (char) {
                '"', '\'', '`' -> quote = char

                '{' -> depth++

                '}' -> {
                    depth--
                    if (depth == 0) {
                        return html.substring(start, i + 1)
                    }
                }
            }
        }

        return null
    }

    /**
     * Los elementos de genresIdsMap tienen esta estructura:
     * "1": {id:1,name:"3D",type:0,slug:"3d",malId:null}
     *
     * Se extraen los objetos individualmente para no depender
     * de convertir todo el JavaScript a JSON.
     */
    private fun parseGenresFromJs(js: String): List<Genre> {
        val genreRegex = Regex(
            """["']?(\d+)["']?\s*:\s*\{([^{}]*)\}""",
        )

        val nameRegex = Regex(
            """\bname\s*:\s*("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')""",
        )

        val slugRegex = Regex(
            """\bslug\s*:\s*("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')""",
        )

        return genreRegex.findAll(js).mapNotNull { match ->
            val content = match.groupValues[2]

            val nameRaw = nameRegex.find(content)?.groupValues?.get(1)
                ?: return@mapNotNull null

            val slugRaw = slugRegex.find(content)?.groupValues?.get(1)
                ?: return@mapNotNull null

            val name = decodeJsString(nameRaw)
            val slug = decodeJsString(slugRaw)

            if (name.isNotBlank() && slug.isNotBlank()) {
                Genre(name, slug)
            } else {
                null
            }
        }
            .distinctBy { it.slug }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .toList()
    }

    private fun decodeJsString(value: String): String = try {
        JSONArray("[$value]").getString(0)
    } catch (_: Exception) {
        value.removeSurrounding("\"").removeSurrounding("'")
    }

    private fun saveToPrefs(genres: List<Genre>) {
        val jsonArray = JSONArray()

        genres.forEach { genre ->
            val obj = JSONObject()
            obj.put("name", genre.name)
            obj.put("slug", genre.slug)
            jsonArray.put(obj)
        }

        prefs.edit()
            .putString(PREF_KEY, jsonArray.toString())
            .putLong(TIME_KEY, System.currentTimeMillis())
            .apply()
    }

    private fun readFromPrefs(): List<Genre> {
        val jsonStr = prefs.getString(PREF_KEY, null)
            ?: return emptyList()

        return try {
            val jsonArray = JSONArray(jsonStr)
            val genres = mutableListOf<Genre>()

            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                genres.add(
                    Genre(
                        obj.getString("name"),
                        obj.getString("slug"),
                    ),
                )
            }

            genres
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getFilterList(genres: List<Genre>): AnimeFilterList = AnimeFilterList(
        GenreFilter(genres),
        StatusFilter(),
    )

    class GenreFilter(genres: List<Genre>) :
        AnimeFilter.Select<String>(
            "Género",
            arrayOf("Todos") + genres.map { it.name }.toTypedArray(),
            0,
        ) {
        val slugs = genres.map { it.slug }
    }

    class StatusFilter :
        AnimeFilter.Select<String>(
            "Estado",
            arrayOf("Todos", "En emisión", "Finalizado"),
            0,
        )

    fun getSearchParameters(filters: AnimeFilterList): SearchParams {
        val params = SearchParams()

        filters.forEach { filter ->
            when (filter) {
                is GenreFilter -> {
                    if (filter.state > 0 &&
                        filter.state <= filter.slugs.size
                    ) {
                        params.filter +=
                            "&genre=${filter.slugs[filter.state - 1]}"
                    }
                }

                is StatusFilter -> {
                    if (filter.state != 0) {
                        params.filter +=
                            "&status=${if (filter.state == 1) "ongoing" else "completed"}"
                    }
                }

                else -> Unit
            }
        }

        return params
    }

    data class SearchParams(var filter: String = "") {
        fun getQuery(): String = filter
    }
}
