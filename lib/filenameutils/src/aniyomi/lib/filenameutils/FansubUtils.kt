package aniyomi.lib.filenameutils

// Fansubs: los escritos a mano con ::fs= y los detectados al inicio del nombre del archivo.
object FansubUtils {

    private val manualRegex = Regex("""(?i)\s*::\s*fs\s*=\s*([^:]*?)\s*(?=::|$)""")

    private val leadingTagRegex = Regex("""^\s*\[([^\[\]]+)]""")

    // Etiquetas entre corchetes que no son un fansub: resolución, códec, origen, idioma, hash o solo números.
    private val notFansubRegex = Regex(
        """(?i)^(\d+|[0-9a-f]{8}|\d{3,4}p|\d{3,4}x\d{3,4}|[xh]\.?26[45]|hevc|avc|aac|flac|bd|bdrip|web-?dl|webrip|""" +
            """10bits?|sub(\s?esp(añol)?)?|latino|castellano|multi(\s?subs?)?|ova|ona|especial)$""",
    )

    /** Separa ::fs=Nombre de una línea. Devuelve el resto y el fansub: null si no se escribió, vacío si es ::fs= sin nombre. */
    fun splitManual(line: String): Pair<String, String?> {
        val match = manualRegex.find(line) ?: return line to null
        return line.removeRange(match.range) to match.groupValues[1]
    }

    /** Todos los fansubs de los nombres, sin repetir y separados por comas; null si no hay ninguno. */
    fun detect(fileNames: List<String>): String? = fileNames
        .mapNotNull { leadingTagRegex.find(it)?.groupValues?.get(1)?.trim() }
        .filter { it.isNotEmpty() && !notFansubRegex.matches(it) }
        .distinctBy { it.lowercase() }
        .joinToString(", ")
        .ifEmpty { null }
}
