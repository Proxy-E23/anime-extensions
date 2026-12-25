package eu.kanade.tachiyomi.animeextension.es.wingzeroplus

import android.content.SharedPreferences

object WingZeroPlusPreferences {

    const val PREF_NSFW_MODE = "nsfw_mode"
    const val NSFW_ALL = "all"
    const val NSFW_HIDE = "sfw"
    const val NSFW_ONLY = "nsfw"

    fun nsfwMode(prefs: SharedPreferences): String = prefs.getString(PREF_NSFW_MODE, NSFW_HIDE) ?: NSFW_HIDE
}
