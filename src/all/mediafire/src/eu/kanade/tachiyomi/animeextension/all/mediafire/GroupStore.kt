package eu.kanade.tachiyomi.animeextension.all.mediafire

import android.content.SharedPreferences
import org.json.JSONArray
import java.util.UUID

/** Referencia de un grupo tal como aparece en la línea guardada: "grupo=a3f9c2b1". */
object GroupRef {
    const val PREFIX = "grupo="

    fun idOf(url: String): String? = url.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)

    fun urlOf(id: String): String = PREFIX + id
}

/** Lo que había antes de agrupar: líneas guardadas y animes ocultados. */
class GroupOrigins(val lines: List<String>, val hiddenIds: List<String>)

/** Guarda los enlaces de cada grupo. El ID es fijo: no cambia al editar sus enlaces. */
class GroupStore(private val prefs: SharedPreferences) {

    private fun key(id: String) = "webview_anime_group_$id"

    fun create(links: List<String>): String {
        var id: String
        do {
            id = UUID.randomUUID().toString().take(8)
        } while (prefs.contains(key(id)))
        setLinks(id, links)
        return id
    }

    fun links(id: String): List<String> {
        val array = JSONArray(prefs.getString(key(id), "[]"))
        return (0 until array.length()).map(array::getString)
    }

    fun setLinks(id: String, links: List<String>) {
        prefs.edit().putString(key(id), JSONArray(links).toString()).apply()
    }

    fun origins(id: String) = GroupOrigins(list(originKey(id, "lines")), list(originKey(id, "hidden")))

    fun setOrigins(id: String, origins: GroupOrigins) {
        prefs.edit()
            .putString(originKey(id, "lines"), JSONArray(origins.lines).toString())
            .putString(originKey(id, "hidden"), JSONArray(origins.hiddenIds).toString())
            .apply()
    }

    /** Borra los grupos que ya no tienen línea guardada y devuelve lo que había antes de crearlos. */
    fun removeUnused(activeIds: Set<String>): List<GroupOrigins> {
        val unused = prefs.all.keys.filter { it.startsWith(key("")) }.map { it.removePrefix(key("")) } - activeIds
        return unused.mapNotNull { id ->
            val origins = origins(id)
            // Si queda otra parte del mismo grupo, hereda lo que había antes de agrupar.
            val heir = family(id)?.let { family -> activeIds.firstOrNull { family(it) == family } }
            prefs.edit().remove(key(id)).remove(originKey(id, "lines")).remove(originKey(id, "hidden"))
                .remove(rangeKey(id)).remove(keysKey(id)).remove(familyKey(id)).apply()
            if (heir == null) return@mapNotNull origins
            val previous = origins(heir)
            setOrigins(heir, GroupOrigins(previous.lines + origins.lines, previous.hiddenIds + origins.hiddenIds))
            null
        }
    }

    /** Rango de episodios que muestra una parte; null si muestra todos. */
    fun range(id: String): IntRange? = prefs.getString(rangeKey(id), null)?.let {
        it.substringBefore('-').toInt()..it.substringAfter('-').toInt()
    }

    fun setRange(id: String, range: IntRange?) {
        prefs.edit().putString(rangeKey(id), range?.let { "${it.first}-${it.last}" }).remove(keysKey(id)).apply()
    }

    /** Archivos elegidos a mano para una parte; null si la parte no se armó así. */
    fun keys(id: String): Set<String>? = prefs.getStringSet(keysKey(id), null)

    fun setKeys(id: String, keys: Set<String>) {
        prefs.edit().putStringSet(keysKey(id), keys).remove(rangeKey(id)).apply()
    }

    fun isPart(id: String): Boolean = range(id) != null || keys(id) != null

    /** Identificador común de las partes de un mismo grupo dividido. */
    fun family(id: String): String? = prefs.getString(familyKey(id), null)

    fun setFamily(id: String, family: String) {
        prefs.edit().putString(familyKey(id), family).apply()
    }

    private fun rangeKey(id: String) = "webview_anime_range_$id"

    private fun keysKey(id: String) = "webview_anime_keys_$id"

    private fun familyKey(id: String) = "webview_anime_family_$id"

    private fun originKey(id: String, type: String) = "webview_anime_origin_${type}_$id"

    private fun list(prefKey: String): List<String> {
        val array = JSONArray(prefs.getString(prefKey, "[]"))
        return (0 until array.length()).map(array::getString)
    }

    companion object {
        /** Separa lo escrito en el filtro: varias URL o ID separados por comas. */
        fun split(input: String): List<String> = input.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
}
