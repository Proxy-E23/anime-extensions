package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

import android.content.SharedPreferences
import android.text.InputType
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat

// Claves de los Ajustes. Se leen desde varios puntos de la extensión.
internal const val PREF_DOMAIN_KEY = "domain"
internal const val IS_FILENAME_KEY = "filename"
internal const val IS_FILENAME_DEFAULT = false
internal const val PREF_IGNORED_RES_KEY = "ignored_resolutions"
internal const val PREF_MAL_CLIENT_ID_KEY = "mal_client_id"
internal const val PREF_FILTERS_MODE_KEY = "filters_mode"
internal const val PREF_SAVED_SEARCHES_KEY = "saved_searches"

internal fun savedSearches(preferences: SharedPreferences): List<String> = preferences.getString(PREF_SAVED_SEARCHES_KEY, "").orEmpty()
    .lines()
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .distinct()

private val RESOLUTION_ENTRIES = arrayOf("4K", "1080p", "720p", "480p")
private val RESOLUTION_VALUES = arrayOf("4k", "1080p", "720p", "480p")

// Pantalla de Ajustes de la extensión. [defaultUrl] es el sitio por defecto (nyaa.si o sukebei.nyaa.si).
internal fun setupPreferences(screen: PreferenceScreen, preferences: SharedPreferences, defaultUrl: String) {
    EditTextPreference(screen.context).apply {
        key = PREF_DOMAIN_KEY
        title = "Enlace de dominio personalizado"
        dialogTitle = "Enlace de dominio personalizado"
        dialogMessage = "ej. https://nyaa.si/"
        setOnPreferenceChangeListener { _, newValue ->
            val trimmedValue = (newValue as String).trim()
            if (trimmedValue.isBlank()) {
                preferences.edit().putString(key, defaultUrl).apply()
                Toast.makeText(
                    screen.context,
                    "URL predeterminada restaurada. Reinicia la app para aplicar el nuevo ajuste.",
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                preferences.edit().putString(key, trimmedValue).apply()
                Toast.makeText(screen.context, "Reinicia la app para aplicar el nuevo ajuste.", Toast.LENGTH_LONG).show()
            }
            true
        }
    }.also(screen::addPreference)

    ListPreference(screen.context).apply {
        key = PREF_FILTERS_MODE_KEY
        title = "Filtros visibles"
        entries = arrayOf("Todos", "Básicos", "Solo sintéticos")
        entryValues = arrayOf(FILTERS_MODE_ALL, FILTERS_MODE_BASIC, FILTERS_MODE_GROUP)
        setDefaultValue(FILTERS_MODE_ALL)
        summary = "%s. Al cambiarlo, sal de la fuente y vuelve a entrar para ver el panel actualizado."
        setOnPreferenceChangeListener { _, newValue ->
            preferences.edit().putString(key, newValue as String).commit()
        }
    }.also(screen::addPreference)

    EditTextPreference(screen.context).apply {
        key = PREF_SAVED_SEARCHES_KEY
        title = "Búsquedas guardadas"
        dialogTitle = "Búsquedas guardadas"
        dialogMessage = "Una por línea, ej. \"Erai-raws\" 1080p \"AVC\""
        summary = "Aparecen como casillas en los filtros. Al cambiarlas, sal de la fuente y vuelve a entrar."
        setOnBindEditTextListener {
            it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
    }.also(screen::addPreference)

    SwitchPreferenceCompat(screen.context).apply {
        key = IS_FILENAME_KEY
        title = "Solo mostrar nombre del archivo"
        setDefaultValue(IS_FILENAME_DEFAULT)
        setOnPreferenceChangeListener { _, newValue ->
            preferences.edit().putBoolean(key, newValue as Boolean).commit()
        }
        summary = "No mostrará la ruta completa del episodio."
    }.also(screen::addPreference)

    MultiSelectListPreference(screen.context).apply {
        key = PREF_IGNORED_RES_KEY
        title = "Ignorar resoluciones"
        summary = "Oculta resultados nuevos que coincidan con las resoluciones seleccionadas."
        entries = RESOLUTION_ENTRIES
        entryValues = RESOLUTION_VALUES
        setDefaultValue(emptySet<String>())
        setOnPreferenceChangeListener { _, newValue ->
            @Suppress("UNCHECKED_CAST")
            preferences.edit().putStringSet(key, newValue as Set<String>).commit()
        }
    }.also(screen::addPreference)

    EditTextPreference(screen.context).apply {
        key = PREF_MAL_CLIENT_ID_KEY
        title = "Client ID de MyAnimeList"
        dialogTitle = "Client ID de MyAnimeList"
        summary = "Necesario para usar ::mal. Se crea gratis en myanimelist.net/apiconfig (tipo de app: other)."
        setOnPreferenceChangeListener { _, newValue ->
            preferences.edit().putString(key, (newValue as String).trim()).apply()
            true
        }
    }.also(screen::addPreference)
}
