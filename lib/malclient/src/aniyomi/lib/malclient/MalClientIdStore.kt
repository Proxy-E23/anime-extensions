package aniyomi.lib.malclient

import android.content.Context
import android.content.SharedPreferences
import keiyoushi.utils.applicationContext

/**
 * Guarda el Client ID de MAL en dos sitios: en las preferencias de la extensión y en un archivo de
 * preferencias común a todas las extensiones que usan esta lib (viven en la misma app, así que lo
 * ven todas y sobrevive aunque se borre la extensión que lo configuró).
 *
 * Al leer se usa el compartido y, si falta uno de los dos, se repara con el otro.
 */
object MalClientIdStore {
    const val DEFAULT_KEY = "mal_client_id"
    private const val SHARED_NAME = "malclient"
    private const val SHARED_KEY = "client_id"

    private val shared: SharedPreferences get() = applicationContext.getSharedPreferences(SHARED_NAME, Context.MODE_PRIVATE)

    fun read(own: SharedPreferences, ownKey: String = DEFAULT_KEY): String {
        val common = shared.getString(SHARED_KEY, "").orEmpty().trim()
        val mine = own.getString(ownKey, "").orEmpty().trim()
        return when {
            common.isNotEmpty() -> {
                if (mine != common) own.edit().putString(ownKey, common).apply()
                common
            }

            mine.isNotEmpty() -> {
                shared.edit().putString(SHARED_KEY, mine).apply()
                mine
            }

            else -> ""
        }
    }

    /** Un valor vacío lo borra en todas partes (es lo que pidió el usuario al vaciar el campo). */
    fun write(own: SharedPreferences, value: String, ownKey: String = DEFAULT_KEY) {
        val trimmed = value.trim()
        own.edit().putString(ownKey, trimmed).apply()
        shared.edit().putString(SHARED_KEY, trimmed).apply()
    }
}
