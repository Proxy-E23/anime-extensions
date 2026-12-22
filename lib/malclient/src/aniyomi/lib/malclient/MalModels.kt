package aniyomi.lib.malclient

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Anime de MyAnimeList ya listo para usar (sin detalles de red). */
data class MalAnime(
    val id: Int,
    val title: String,
    val altTitles: List<String> = emptyList(),
    val status: String? = null,
    val numEpisodes: Int = 0,
    val startDate: String? = null,
    val endDate: String? = null,
    val mediaType: String? = null,
    val picture: String? = null,
    val synopsis: String? = null,
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val seasonName: String? = null,
    val seasonYear: Int? = null,
) {
    val allTitles: List<String> get() = listOf(title) + altTitles
    val year: String? get() = startDate?.take(4)?.takeIf { it.length == 4 }

    /** Etiqueta "Otoño 2026". Si MAL no manda start_season se deduce del mes de start_date. */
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

/** Resultado de comparar un nombre con MAL: [best] solo si la coincidencia es clara. */
class MalMatch(val best: MalAnime?, val candidates: List<MalAnime>)

// ── DTOs de la API v2 ────────────────────────────────────────────────────────

@Serializable
internal class MalSearchDto(val data: List<MalNodeDto> = emptyList())

@Serializable
internal class MalNodeDto(val node: MalAnimeDto)

@Serializable
internal class MalAltTitlesDto(
    val synonyms: List<String> = emptyList(),
    val en: String? = null,
    val ja: String? = null,
)

@Serializable
internal class MalPictureDto(val medium: String? = null, val large: String? = null)

@Serializable
internal class MalNamedDto(val name: String? = null)

@Serializable
internal class MalSeasonDto(val year: Int? = null, val season: String? = null)

@Serializable
internal class MalAnimeDto(
    val id: Int,
    val title: String,
    @SerialName("alternative_titles") val alternativeTitles: MalAltTitlesDto? = null,
    val status: String? = null,
    @SerialName("num_episodes") val numEpisodes: Int = 0,
    @SerialName("start_date") val startDate: String? = null,
    @SerialName("end_date") val endDate: String? = null,
    @SerialName("media_type") val mediaType: String? = null,
    @SerialName("main_picture") val mainPicture: MalPictureDto? = null,
    val synopsis: String? = null,
    val genres: List<MalNamedDto> = emptyList(),
    val studios: List<MalNamedDto> = emptyList(),
    @SerialName("start_season") val startSeason: MalSeasonDto? = null,
)

private fun String?.nonBlankOrNull(): String? = this?.takeIf { it.isNotBlank() }

internal fun MalAnimeDto.toDomain(): MalAnime {
    val alt = alternativeTitles
    return MalAnime(
        id = id,
        title = title,
        altTitles = buildList {
            alt?.en.nonBlankOrNull()?.let(::add)
            alt?.ja.nonBlankOrNull()?.let(::add)
            alt?.synonyms?.filter { it.isNotBlank() }?.let(::addAll)
        },
        status = status.nonBlankOrNull(),
        numEpisodes = numEpisodes,
        startDate = startDate.nonBlankOrNull(),
        endDate = endDate.nonBlankOrNull(),
        mediaType = mediaType.nonBlankOrNull(),
        picture = mainPicture?.large.nonBlankOrNull() ?: mainPicture?.medium.nonBlankOrNull(),
        synopsis = synopsis.nonBlankOrNull(),
        genres = genres.mapNotNull { it.name.nonBlankOrNull() },
        studios = studios.mapNotNull { it.name.nonBlankOrNull() },
        seasonName = startSeason?.season.nonBlankOrNull(),
        seasonYear = startSeason?.year?.takeIf { it > 0 },
    )
}
