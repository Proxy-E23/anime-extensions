package aniyomi.lib.malclient

import java.security.MessageDigest

/** Nombre de la opción de Ajustes para quitar un enlace guardado; las descripciones lo mencionan. */
const val REMOVE_ENTRY_SETTING = "Eliminar anime guardado"

private const val ID_PREFIX = "id="
private const val ID_LENGTH = 8

/**
 * ID corto y estable de una entrada: los primeros 8 caracteres del SHA-1 de [source], que es la URL de un
 * enlace guardado o el handle de una carpeta de la nube. No se guarda en ninguna parte, se calcula cada vez;
 * mientras [source] no cambie, el ID tampoco (aunque cambie el nombre o el título que se ve).
 */
fun savedEntryId(source: String): String = MessageDigest.getInstance("SHA-1")
    .digest(source.trim().toByteArray())
    .joinToString("") { "%02x".format(it) }
    .take(ID_LENGTH)

/** El ID tal como se pega en Ajustes: "id=a3f9c2b1". */
fun savedEntryIdText(source: String): String = ID_PREFIX + savedEntryId(source)

/** Clave canónica de un ID, la que se usa para emparejar ediciones: "id=a3f9c2b1". */
fun entryIdKey(id: String): String = ID_PREFIX + id.lowercase()

private val entryIdRegex = Regex("""(?i)^\s*(?:id\s*=\s*)?([0-9a-f]{$ID_LENGTH})\s*$""")

/** Si [input] es un ID ("id=a3f9c2b1") devuelve el ID en minúsculas; si es un nombre o una URL, null. */
fun parseEntryId(input: String): String? = entryIdRegex.find(input)?.groupValues?.get(1)?.lowercase()

/**
 * El ID en una línea para copiar tal cual: `ID=a3f9c2b1`, entre acentos graves. En una carpeta de la nube
 * ([cloud]) lleva ☁️ antes, fuera de las comillas, para que al copiar el ID no se pegue el emoji.
 */
fun entryIdLine(id: String, cloud: Boolean = false): String = (if (cloud) "☁️ " else "") + "`ID=$id`"

/** Cómo eliminar una entrada guardada: la línea de la descripción con su [id], en código markdown para copiarlo limpio. */
fun deleteHint(id: String): String = "Para eliminar este anime, pega en Ajustes → $REMOVE_ENTRY_SETTING:\n\n" +
    "🗑️ `$ID_PREFIX$id`"

/** Igual que [deleteHint], para quien solo tiene la URL del enlace guardado. */
fun savedEntryHint(entryUrl: String): String = deleteHint(savedEntryId(entryUrl))
