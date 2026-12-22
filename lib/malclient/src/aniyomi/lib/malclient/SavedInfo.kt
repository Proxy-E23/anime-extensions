package aniyomi.lib.malclient

/** Nombre de la opción de Ajustes donde se editan estas líneas; las descripciones de las entradas la mencionan. */
const val MAL_INFO_SETTING = "Editar info de animes"

/** Lo que el usuario escribió para un enlace o carpeta: el anime de MAL y/o el estado manual (e, c, d, o, u). */
class InfoOverride(val mal: MalRef?, val statusCode: Char?) {
    /** ::d o ::u sin ::mal: deja el anime como nuevo (sin MAL y con estado desconocido). */
    val isReset: Boolean get() = mal == null && (statusCode == 'd' || statusCode == 'u')
}

/** Una línea de la caja de edición: el ID o el nombre tal como se escribió y lo que se pide para esa entrada. */
class InfoEdit(val name: String, val override: InfoOverride)

/**
 * Clave con la que se emparejan las líneas: un ID ("ID=A3F9C2B1" o "id = a3f9c2b1") se normaliza a
 * "id=a3f9c2b1"; un nombre, sin importar mayúsculas ni espacios sobrantes.
 */
fun infoKey(name: String): String = parseEntryId(name)?.let(::entryIdKey) ?: name.trim().lowercase()

fun Map<String, InfoOverride>.forName(name: String): InfoOverride? = this[infoKey(name)]

/** La edición de una entrada: la escrita con su ID manda sobre la escrita con su nombre. */
fun Map<String, InfoOverride>.forEntry(name: String, id: String): InfoOverride? = this[entryIdKey(id)] ?: this[infoKey(name)]

/**
 * El anime de MAL que vale para una entrada ([entryMal] es el de su propia línea guardada). Si la lista
 * trae ::mal, manda ese; si solo trae un estado manual (::e, ::c, ::d), la entrada deja de usar MAL;
 * sin línea en la lista, vale el de la propia entrada.
 */
fun InfoOverride?.resolveMal(entryMal: MalRef?): MalRef? = when {
    this == null -> entryMal
    mal != null -> mal
    statusCode != null -> null
    else -> entryMal
}

private fun isComment(line: String): Boolean = line.trimStart().startsWith("#")

// "ID=a3f9c2b1::mal=12345" o "Nombre::mal=12345" → (clave, override). Sin ::mal ni estado la línea se ignora.
private fun parseInfoLine(line: String): InfoEdit? {
    val suffixes = parseLineSuffixes(line)
    val name = suffixes.body
    if (name.isBlank() || (suffixes.mal == null && suffixes.statusCode == null)) return null
    return InfoEdit(name, InfoOverride(suffixes.mal, suffixes.statusCode))
}

/** Las líneas válidas del texto, en orden (las que empiezan con # son comentarios). Puede haber claves repetidas. */
fun parseInfoEdits(text: String): List<InfoEdit> = text.lines().filterNot(::isComment).mapNotNull { parseInfoLine(it.trim()) }

/** Lee una lista guardada como mapa por clave. Si una clave se repite, gana la última. */
fun parseInfoList(text: String): Map<String, InfoOverride> = buildMap {
    parseInfoEdits(text).forEach { put(infoKey(it.name), it.override) }
}

/** "ID=a3f9c2b1::c::mal=5": el estado (si hay) y luego ::mal; se lee igual en cualquier orden. */
fun formatInfoEdit(edit: InfoEdit): String = edit.name +
    (edit.override.statusCode?.let { "::$it" } ?: "") +
    (edit.override.mal?.toSuffix() ?: "")

fun formatInfoEdits(edits: List<InfoEdit>): String = edits.joinToString("\n", transform = ::formatInfoEdit)

fun removeInfoEdit(store: List<InfoEdit>, name: String): List<InfoEdit> = store.filterNot { infoKey(it.name) == infoKey(name) }

/**
 * Agrega [edit] a la lista [store] reemplazando la de la misma clave. Un ::d o ::u (que deja el anime
 * como nuevo) no se guarda: equivale a no tener info.
 */
fun mergeInfoEdit(store: List<InfoEdit>, edit: InfoEdit): List<InfoEdit> = removeInfoEdit(store, edit.name) + if (edit.override.isReset) emptyList() else listOf(edit)
