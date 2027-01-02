package eu.kanade.tachiyomi.animeextension.all.mediafire

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Recuerda cómo estaba un anime antes de dividirlo, para poder reunificarlo. */
class SplitSnapshot(private val prefs: SharedPreferences) {

    private fun key(family: String) = "webview_anime_before_$family"

    private fun wrapperKey(family: String) = "webview_anime_wrapper_$family"

    /** El grupo se creó solo para poder dividir un anime. */
    fun markWrapper(family: String) {
        prefs.edit().putBoolean(wrapperKey(family), true).apply()
    }

    fun isWrapper(family: String): Boolean = prefs.getBoolean(wrapperKey(family), false)

    /** Guarda la línea, el nombre, el estado, la ficha y los episodios ocultos. */
    fun save(family: String, id: String, entry: MediaFirePreferences.Entry) {
        val data = JSONObject()
            .put("line", MediaFirePreferences.formatLine(entry))
            .put("name", prefs.getString("webview_anime_name_$id", null))
            .put("status", prefs.getString("webview_anime_status_$id", null))
            .put("info", MediaFirePreferences.exportInfo(prefs, id))
            .put("hidden", JSONArray(prefs.getStringSet("webview_anime_skip_$id", null).orEmpty().toList()))
        prefs.edit().putString(key(family), data.toString()).apply()
    }

    /** Devuelve lo guardado al anime que se conserva; false si no había copia. */
    fun restore(family: String, id: String, keep: MediaFirePreferences.Entry): Boolean {
        val data = JSONObject(prefs.getString(key(family), null) ?: return false)
        val hidden = data.getJSONArray("hidden").let { list -> (0 until list.length()).map(list::getString).toSet() }
        val editor = prefs.edit().putStringSet("webview_anime_skip_$id", hidden)
        listOf("name", "status").forEach {
            val name = "webview_anime_${it}_$id"
            if (data.has(it)) editor.putString(name, data.getString(it)) else editor.remove(name)
        }
        editor.apply()
        MediaFirePreferences.importInfo(prefs, id, data.getString("info"))

        val original = MediaFirePreferences.parseLine(data.getString("line")) ?: return true
        val lines = prefs.getString(MediaFirePreferences.PREF_KEY, "").orEmpty().lines()
        val text = lines.joinToString("\n") {
            if (MediaFirePreferences.parseLine(it)?.url == keep.url) {
                MediaFirePreferences.formatLine(original.copy(url = keep.url))
            } else {
                it
            }
        }
        prefs.edit().putString(MediaFirePreferences.PREF_KEY, text).apply()
        return true
    }

    fun clear(family: String) {
        prefs.edit().remove(key(family)).remove(wrapperKey(family)).apply()
    }
}
