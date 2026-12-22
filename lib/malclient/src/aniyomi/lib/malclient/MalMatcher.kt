package aniyomi.lib.malclient

// Lógica pura de emparejamiento nombre ↔ MAL (sin red ni Android, para poder probarla).

private val whitespaceRegex = Regex("""\s+""")
private val nonWordRegex = Regex("""[^\p{L}\p{N}]+""")
private val bracketTagRegex = Regex("""\[[^\]]*]""")

// Temporada escrita como "S2", "Season 2" o "2nd Season".
private val seasonRegex = Regex("""(?i)\b(?:s0?(\d{1,2})|season\s*0?(\d{1,2})|(\d{1,2})(?:st|nd|rd|th)\s+season)\b""")

/** MAL no busca textos de menos de 3 caracteres. */
internal const val MIN_QUERY_LENGTH = 3

internal fun malTokens(text: String): List<String> = text.lowercase().split(nonWordRegex).filter { it.isNotEmpty() }

// Etiquetas de calidad, fuente, códec y audio que suelen ir en el nombre de una carpeta ("mi serie 1080p BD x265").
private val noiseRegex = Regex(
    """(?i)(?<![\p{L}\p{N}])(?:\d{3,4}p|4k|uhd|bd(?:rip)?|blu-?ray|web-?dl|web-?rip|dvd(?:rip)?|hdtv|remux|""" +
        """x26[45]|h\.?26[45]|hevc|avc|10-?bit|8-?bit|hdr|aac|flac|ac3|dts|dual[ -]?audio|multi[ -]?(?:audio|subs?)|batch)(?![\p{L}\p{N}])""",
)
private val yearInParensRegex = Regex("""\(\s*(?:19|20)\d{2}\s*\)""")
private val emptyBracketsRegex = Regex("""\(\s*\)|\[\s*]""")

/**
 * Limpia el nombre antes de buscar en MAL: quita etiquetas entre corchetes ("[Grupo]"), el año entre
 * paréntesis y las etiquetas de calidad/fuente/códec. Un nombre sin espacios ("Serie.de.Prueba")
 * se separa por puntos y guiones bajos.
 */
fun cleanMalQuery(name: String): String {
    var text = name.replace(bracketTagRegex, " ").trim()
    if (!text.contains(' ')) text = text.replace('.', ' ').replace('_', ' ')
    return text.replace(yearInParensRegex, " ")
        .replace(noiseRegex, " ")
        .replace(emptyBracketsRegex, " ")
        .replace(whitespaceRegex, " ")
        .trim()
        .trim('-', '–', '_', '.', ' ')
}

private fun seasonNumber(match: MatchResult): Int? = (1..3).firstNotNullOfOrNull { match.groupValues[it].toIntOrNull() }

/** Separa la temporada del texto: "Mi anime S2" → ("Mi anime", 2). */
internal fun extractSeason(text: String): Pair<String, Int?> {
    val match = seasonRegex.find(text) ?: return text to null
    val cleaned = text.removeRange(match.range).replace(whitespaceRegex, " ").trim()
    return cleaned to seasonNumber(match)
}

internal fun malSeasonOf(mal: MalAnime): Int = mal.allTitles.firstNotNullOfOrNull { title -> seasonRegex.find(title)?.let { seasonNumber(it) } } ?: 1

internal fun ordinal(n: Int): String = when {
    n % 100 in 11..13 -> "${n}th"
    n % 10 == 1 -> "${n}st"
    n % 10 == 2 -> "${n}nd"
    n % 10 == 3 -> "${n}rd"
    else -> "${n}th"
}

/** Consultas a probar, de la más específica a la más general. MAL titula "2nd Season", no "S2". */
internal fun malQueriesFor(cleaned: String): List<String> {
    val (withoutSeason, season) = extractSeason(cleaned)
    val base = withoutSeason.ifBlank { cleaned }
    return buildList {
        if (season != null && season > 1) add("$base ${ordinal(season)} Season")
        add(base)
    }
}

/**
 * Elige entre los [results] de MAL. [MalMatch.best] solo se rellena si la coincidencia es clara:
 * un único resultado cuyo título contiene todas las palabras y, si se pidió temporada, la temporada coincide.
 */
internal fun pickMalMatch(results: List<MalAnime>, cleaned: String, limit: Int): MalMatch {
    val (withoutSeason, season) = extractSeason(cleaned)
    val base = withoutSeason.ifBlank { cleaned }
    val baseTokens = malTokens(base)
    if (baseTokens.isEmpty()) return MalMatch(null, emptyList())

    val matching = results.filter { mal -> mal.allTitles.any { title -> malTokens(title).toSet().containsAll(baseTokens) } }
    val best = if (season != null) {
        matching.filter { malSeasonOf(it) == season }.singleOrNull()
    } else {
        matching.filter { mal -> mal.allTitles.any { malTokens(it) == baseTokens } }.singleOrNull()
            ?: matching.singleOrNull()
    }
    return MalMatch(best, matching.ifEmpty { results }.take(limit))
}
