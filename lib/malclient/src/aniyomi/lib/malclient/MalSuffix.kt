package aniyomi.lib.malclient

/**
 * Referencia a MyAnimeList escrita por el usuario al final de una línea guardada:
 * `::mal` (buscar la coincidencia automáticamente) o `::mal=ID` (anime exacto).
 */
sealed interface MalRef {
    data object Auto : MalRef

    data class Id(val id: Int) : MalRef
}

/** Sufijo tal como se guarda en la línea. */
fun MalRef.toSuffix(): String = when (this) {
    MalRef.Auto -> "::mal"
    is MalRef.Id -> "::mal=$id"
}

/**
 * Resultado de separar los sufijos del final de una línea guardada.
 * [statusCode] es la letra del estado manual (e, c, d, o, u) si la había; cada extensión la traduce.
 */
class LineSuffixes(val body: String, val mal: MalRef?, val statusCode: Char?)

// ::mal, ::mal=12345 o ::mal=https://myanimelist.net/anime/12345/Nombre
private val malSuffixRegex = Regex("""(?i)\s*::\s*mal(?:\s*=\s*(?:(\d+)|\S*myanimelist\.net/anime/(\d+)\S*))?\s*$""")
private val statusSuffixRegex = Regex("""(?i)\s*::\s*([ecdou])\s*$""")

/**
 * Quita del final de [text] los sufijos `::mal`, `::mal=ID` y el estado `::e|c|d|o|u`, en
 * cualquier orden, y devuelve lo que queda. Sin sufijos, [LineSuffixes.body] es [text] recortado.
 */
fun parseLineSuffixes(text: String): LineSuffixes {
    var body = text.trim()
    var mal: MalRef? = null
    var status: Char? = null
    var changed = true
    while (changed) {
        changed = false
        if (mal == null) {
            malSuffixRegex.find(body)?.let { match ->
                val id = match.groupValues[1].ifEmpty { match.groupValues[2] }.toIntOrNull()
                mal = if (id != null) MalRef.Id(id) else MalRef.Auto
                body = body.substring(0, match.range.first).trimEnd()
                changed = true
            }
        }
        if (status == null) {
            statusSuffixRegex.find(body)?.let { match ->
                status = match.groupValues[1].lowercase()[0]
                body = body.substring(0, match.range.first).trimEnd()
                changed = true
            }
        }
    }
    return LineSuffixes(body, mal, status)
}
