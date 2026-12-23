package aniyomi.lib.malclient

import android.content.SharedPreferences

/** Animes de una subcarpeta que se quitaron del catálogo sin borrar el enlace guardado. */
object HiddenIds {
    private const val KEY = "hidden_anime_ids"

    fun all(prefs: SharedPreferences): Set<String> = prefs.getStringSet(KEY, emptySet()).orEmpty()

    fun contains(prefs: SharedPreferences, id: String): Boolean = id in all(prefs)

    fun hide(prefs: SharedPreferences, id: String) = prefs.edit().putStringSet(KEY, all(prefs) + id).apply()

    fun unhide(prefs: SharedPreferences, id: String) {
        if (contains(prefs, id)) prefs.edit().putStringSet(KEY, all(prefs) - id).apply()
    }

    fun clear(prefs: SharedPreferences) = prefs.edit().remove(KEY).apply()
}
