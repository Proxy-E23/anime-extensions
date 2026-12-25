package aniyomi.lib.malclient

import eu.kanade.tachiyomi.animesource.model.SAnime

fun malStatusToSAnime(status: String?): Int = when (status) {
    "currently_airing" -> SAnime.ONGOING
    "finished_airing" -> SAnime.COMPLETED
    else -> SAnime.UNKNOWN
}

/** MAL manda; el estado manual (::e / ::c / ::d) queda solo de respaldo si MAL no da uno. */
fun resolveStatus(mal: MalAnime?, manualStatus: Int): Int {
    val malStatus = mal?.let { malStatusToSAnime(it.status) } ?: SAnime.UNKNOWN
    return if (malStatus != SAnime.UNKNOWN) malStatus else manualStatus
}

private fun malStatusLabel(status: String?): String? = when (status) {
    "currently_airing" -> "en emisión"
    "finished_airing" -> "finalizado"
    "not_yet_aired" -> "próximamente"
    else -> null
}

/** "Título · 2023 · TV · finalizado · 28 episodios" */
fun malSummaryLine(mal: MalAnime): String = listOfNotNull(
    mal.title,
    mal.year,
    mal.mediaType?.uppercase(),
    malStatusLabel(mal.status),
    mal.numEpisodes.takeIf { it > 0 }?.let { "$it episodios" },
).joinToString(" · ")

// MAL suele cerrar la sinopsis con "(Source: ...)" o "[Written by MAL Rewrite]": se recorta.
private val synopsisTailRegex = Regex("""(?i)\s*(?:\[Written by MAL Rewrite]|\(Sources?:[^)]*\))\s*$""")

fun cleanMalSynopsis(synopsis: String?): String? {
    var text = synopsis?.replace("\r\n", "\n")?.trim() ?: return null
    while (true) {
        val cleaned = text.replace(synopsisTailRegex, "").trim()
        if (cleaned == text) break
        text = cleaned
    }
    return text.ifEmpty { null }
}

/** Nombre de episodio según el tipo en MAL; null si es una serie o no se conoce. */
fun malEpisodeLabel(mal: MalAnime?): String? = when (mal?.mediaType) {
    "movie" -> "Movie"
    "ova" -> "OVA"
    "ona" -> "ONA"
    "special", "tv_special" -> "Special"
    else -> null
}
