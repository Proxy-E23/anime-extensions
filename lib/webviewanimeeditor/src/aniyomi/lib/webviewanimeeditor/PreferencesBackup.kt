package aniyomi.lib.webviewanimeeditor

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Copia de seguridad de las preferencias de una extensión, sin las claves que indique [excluded]. */
class PreferencesBackup(
    private val prefs: SharedPreferences,
    private val service: String,
    private val excluded: (String) -> Boolean,
    private val onRestore: () -> Unit,
) {
    fun export(): String {
        val data = JSONObject()
        prefs.all.filterKeys { !excluded(it) }.forEach { (key, value) ->
            val type = when (value) {
                is Boolean -> "b"
                is Int -> "i"
                is Long -> "l"
                is Float -> "f"
                is Set<*> -> "c"
                else -> "s"
            }
            data.put(key, JSONObject().put("t", type).put("v", if (value is Set<*>) JSONArray(value.toList()) else value))
        }
        return JSONObject().put("servicio", service).put("datos", data).toString()
    }

    /** Reemplaza lo guardado por la copia. Si la copia no es válida no cambia nada. */
    fun restore(text: String) {
        val copy = JSONObject(text.trim())
        check(copy.getString("servicio") == service) { "la copia es de otro servicio" }
        val data = copy.getJSONObject("datos")
        val editor = prefs.edit()
        prefs.all.keys.filterNot(excluded).forEach { editor.remove(it) }
        data.keys().asSequence().filterNot(excluded).forEach { key ->
            val item = data.getJSONObject(key)
            when (item.getString("t")) {
                "b" -> editor.putBoolean(key, item.getBoolean("v"))
                "i" -> editor.putInt(key, item.getInt("v"))
                "l" -> editor.putLong(key, item.getLong("v"))
                "f" -> editor.putFloat(key, item.getDouble("v").toFloat())
                "c" -> item.getJSONArray("v").let { list -> editor.putStringSet(key, (0 until list.length()).map(list::getString).toSet()) }
                else -> editor.putString(key, item.getString("v"))
            }
        }
        editor.apply()
        onRestore()
    }
}
