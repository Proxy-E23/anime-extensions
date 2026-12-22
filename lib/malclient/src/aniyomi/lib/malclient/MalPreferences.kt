package aniyomi.lib.malclient

import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen

private const val HELP = "Necesario para usar ::mal. Se crea gratis en myanimelist.net/apiconfig (tipo de app: other)."
private const val CONFIGURED = "Configurado. Se comparte con las demás extensiones que usan MyAnimeList."

/** Agrega a Ajustes el campo del Client ID de MyAnimeList, igual en todas las extensiones. */
fun PreferenceScreen.addMalClientIdPreference(preferences: SharedPreferences) {
    val current = MalClientIdStore.read(preferences)
    EditTextPreference(context).apply {
        key = MalClientIdStore.DEFAULT_KEY
        title = "Client ID de MyAnimeList"
        dialogTitle = "Client ID de MyAnimeList"
        text = current
        summary = if (current.isEmpty()) HELP else CONFIGURED
        setOnPreferenceChangeListener { _, newValue ->
            val value = (newValue as String).trim()
            MalClientIdStore.write(preferences, value)
            summary = if (value.isEmpty()) HELP else CONFIGURED
            true
        }
    }.also(::addPreference)
}
