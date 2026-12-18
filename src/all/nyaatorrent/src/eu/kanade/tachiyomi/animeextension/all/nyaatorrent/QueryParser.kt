package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

import eu.kanade.tachiyomi.animesource.model.SAnime

// ============================ Búsqueda por ID ============================
// ID suelto: solo dígitos, 6 o más (para no chocar con títulos numéricos como "86" o "100").
private val bareIdRegex = Regex("""^\d{6,}$""")

// Enlace compartido de Nyaa: https://nyaa.si/view/2170358
private val viewUrlRegex = Regex("""^https?://[^/\s]+/+view/(\d+)""")

internal fun extractTorrentId(query: String): String? {
    val text = query.trim()
    if (bareIdRegex.matches(text)) return text
    return viewUrlRegex.find(text)?.groupValues?.get(1)
}

// Sufijo de estado de emisión al final de la búsqueda: "::e" (en emisión), "::c" (completado),
// "::d" (desconocido). También se aceptan las letras en inglés: "::o" (ongoing), "::u" (unknown).
// Solo se reconoce al final del texto, así un "::" dentro de un título no se toca.
private val statusSuffixRegex = Regex("""(?i)\s*::\s*([eocdu])\s*$""")

private fun statusFromLetter(letter: String): Int = when (letter.lowercase()) {
    "e", "o" -> SAnime.ONGOING
    "c" -> SAnime.COMPLETED
    else -> SAnime.UNKNOWN
}

// Sufijo de MyAnimeList al final de la búsqueda: "::mal" (emparejar con MAL; muestra candidatos si
// no hay una coincidencia clara) o "::mal=ID" (forzar un anime concreto de MAL). Se puede combinar
// con el sufijo de estado en cualquier orden ("::mal=52991 ::e").
private val malSuffixRegex = Regex("""(?i)\s*::\s*mal(?:\s*=\s*(\d+))?\s*$""")

// Nombre manual al final de la búsqueda: "::N=Mi título" (también se aceptan "::nombre=" y "::name=").
// Por ahora solo lo usa dbatch.
// El nombre no puede contener "::", así que se puede combinar con los demás sufijos en cualquier orden.
private val nameSuffixRegex = Regex("""(?i)\s*::\s*(?:n|nombre|name)\s*=\s*((?:(?!::).)+?)\s*$""")

internal data class QuerySuffixes(
    val query: String,
    val status: Int?,
    val malRequested: Boolean,
    val malId: Int?,
    val name: String? = null,
)

internal fun splitSuffixes(rawQuery: String): QuerySuffixes {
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
        val statusMatch = statusSuffixRegex.find(query)
        if (statusMatch != null) {
            status = status ?: statusFromLetter(statusMatch.groupValues[1])
            query = query.substring(0, statusMatch.range.first).trim()
            continue
        }
        break
    }
    return QuerySuffixes(query, status, malRequested, malId, name)
}

// Opciones comunes de los sintéticos (group, dbatch y torrent personalizado): sufijos escritos + filtro "Estado de emisión".
internal data class SyntheticOptions(
    val query: String,
    val status: Int,
    val malRequested: Boolean,
    val malId: Int?,
    val malQuiet: Boolean,
    val name: String?,
)

private val queryExclusionRegex = Regex("""(?:^|\s)-(?:"[^"]*"|\S+)""")
private val queryBracketRegex = Regex("""\[[^\]]*]""")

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
internal fun cleanGroupQuery(query: String): String {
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
