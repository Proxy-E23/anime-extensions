package aniyomi.lib.mp4fixproxy

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat

private const val PREF_KEY = "mp4_fix_enabled"

val SharedPreferences.isMp4FixEnabled: Boolean
    get() = getBoolean(PREF_KEY, false)

/** Agrega el interruptor a Ajustes, igual en todas las extensiones. */
fun PreferenceScreen.addMp4FixPreference() {
    SwitchPreferenceCompat(context).apply {
        key = PREF_KEY
        title = "Solucionar carga infinita en ciertos MP4"
        summary = "Si el audio y el video están muy separados dentro del archivo, se reordenan mientras se " +
            "reproduce. Puede tardar un poco más en abrir y al adelantar."
        setDefaultValue(false)
    }.also(::addPreference)
}
