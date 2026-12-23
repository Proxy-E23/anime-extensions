package aniyomi.lib.malclient

private val seasonOnlyRegex = Regex("""(?i)^(?:temporada|temp|season|s|t)?[\s._-]*0?(\d{1,2})(?:\s*(?:ra|da|ta|st|nd|rd|th)?\s*(?:temporada|season))?$""")
private val extraOnlyRegex = Regex("""(?i)^(ovas?|onas?|especial(?:es)?|specials?|pel[ií]culas?|movies?)$""")
private val noNameRegex = Regex("""(?i)^(?:\d{3,4}p|bd|latino|castellano|sub(?:\s*esp(?:añol)?)?|dual|extras?)$""")

/**
 * Nombre con el que buscar en MyAnimeList un anime de una subcarpeta, titulado "Enlace - Subcarpeta".
 * Si la subcarpeta ya se llama como un anime se usa solo ese nombre; si solo dice la temporada o el
 * tipo ("Temporada 2", "OVA"), se combina con el nombre del enlace. El título visible no cambia.
 */
fun nestedSearchName(title: String, linkName: String): String {
    if (!title.startsWith("$linkName - ")) return title
    val own = title.removePrefix("$linkName - ").trim()
    seasonOnlyRegex.find(own)?.let {
        val season = it.groupValues[1].toInt()
        return if (season <= 1) linkName else "$linkName Season $season"
    }
    val extra = extraOnlyRegex.find(own)?.value?.lowercase()
    return when {
        extra != null && extra.startsWith("ova") -> "$linkName OVA"
        extra != null && extra.startsWith("ona") -> "$linkName ONA"
        extra != null && (extra.startsWith("pel") || extra.startsWith("movie")) -> "$linkName Movie"
        extra != null -> "$linkName Special"
        noNameRegex.matches(own) -> linkName
        else -> own
    }
}
