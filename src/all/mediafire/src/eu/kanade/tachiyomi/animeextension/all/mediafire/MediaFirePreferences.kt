package eu.kanade.tachiyomi.animeextension.all.mediafire

import android.content.SharedPreferences
import aniyomi.lib.filenameutils.FansubUtils
import aniyomi.lib.malclient.InfoEdit
import aniyomi.lib.malclient.InfoOverride
import aniyomi.lib.malclient.MalRef
import aniyomi.lib.malclient.entryIdKey
import aniyomi.lib.malclient.formatInfoEdits
import aniyomi.lib.malclient.infoKey
import aniyomi.lib.malclient.parseEntryId
import aniyomi.lib.malclient.parseInfoEdits
import aniyomi.lib.malclient.parseInfoList
import aniyomi.lib.malclient.parseLineSuffixes
import aniyomi.lib.malclient.removeInfoEdit
import aniyomi.lib.malclient.toSuffix
import eu.kanade.tachiyomi.animesource.model.SAnime
import org.json.JSONArray
import org.json.JSONObject

object MediaFirePreferences {

    /** [status] usa los valores de SAnime (UNKNOWN, ONGOING, COMPLETED). */
    data class Entry(val name: String, val url: String, val status: Int = SAnime.UNKNOWN, val mal: MalRef? = null, val fansub: String? = null)

    const val PREF_KEY = "mediafire_folder_list"
    const val REMOVE_ENTRY_KEY = "mediafire_remove_entry"

    const val PREF_INFO_INPUT_KEY = "mediafire_info_input"
    private const val PREF_INFO_KEY = "mediafire_saved_info"
    private const val ANIME_KEY_PREFIX = "mediafire_anime_"

    // Por cada anime visto: "<id raíz del enlace>::<nombre propio>". Sirve para buscar en MAL
    // con el nombre original y para saber qué enlace quitar a partir del ID.
    fun rememberAnime(prefs: SharedPreferences, id: String, rootId: String, name: String) {
        val value = "$rootId::$name"
        if (prefs.getString(ANIME_KEY_PREFIX + id, null) != value) prefs.edit().putString(ANIME_KEY_PREFIX + id, value).apply()
    }

    fun animeName(prefs: SharedPreferences, id: String): String? = prefs.getString(ANIME_KEY_PREFIX + id, null)?.substringAfter("::")

    fun animeRoot(prefs: SharedPreferences, id: String): String? = prefs.getString(ANIME_KEY_PREFIX + id, null)?.substringBefore("::")

    // Fansub escrito a mano por ID. Vacío significa "usar el detectado", aunque la línea del enlace traiga uno.
    private const val FANSUB_KEY_PREFIX = "mediafire_fansub_"
    private const val FANSUB_AUTO_KEY_PREFIX = "mediafire_fansub_auto_"

    fun manualFansub(prefs: SharedPreferences, id: String): String? = prefs.getString(FANSUB_KEY_PREFIX + id, null)

    fun setManualFansub(prefs: SharedPreferences, id: String, fansub: String?) {
        val key = FANSUB_KEY_PREFIX + id
        prefs.edit().apply { if (fansub == null) remove(key) else putString(key, fansub) }.apply()
    }

    fun detectedFansub(prefs: SharedPreferences, id: String): String? = prefs.getString(FANSUB_AUTO_KEY_PREFIX + id, null)

    fun rememberFansub(prefs: SharedPreferences, id: String, fansub: String?) {
        if (detectedFansub(prefs, id) == fansub) return
        prefs.edit().putString(FANSUB_AUTO_KEY_PREFIX + id, fansub).apply()
    }

    fun getInfoOverride(prefs: SharedPreferences, id: String): InfoOverride? = parseInfoList(prefs.getString(PREF_INFO_KEY, "").orEmpty())[entryIdKey(id)]

    /** Guarda las ediciones por ID; también los ::d, para anular lo que diga la línea del enlace. */
    fun saveInfoEdits(prefs: SharedPreferences, edits: List<InfoEdit>) {
        var store = parseInfoEdits(prefs.getString(PREF_INFO_KEY, "").orEmpty())
        edits.forEach { store = removeInfoEdit(store, infoKey(it.name)) + it }
        prefs.edit().putString(PREF_INFO_KEY, formatInfoEdits(store)).apply()
    }

    /** La ficha guardada de un ID, como texto. */
    fun exportInfo(prefs: SharedPreferences, id: String): String = formatInfoEdits(listOfNotNull(getInfoOverride(prefs, id)?.let { InfoEdit("ID=$id", it) }))

    /** Deja la ficha de un ID como estaba al exportarla. */
    fun importInfo(prefs: SharedPreferences, id: String, text: String) {
        val store = removeInfoEdit(parseInfoEdits(prefs.getString(PREF_INFO_KEY, "").orEmpty()), "ID=$id")
        prefs.edit().putString(PREF_INFO_KEY, formatInfoEdits(store + parseInfoEdits(text))).apply()
    }

    // Cada línea: "Nombre::URL" o "Nombre::URL::e|c|d" (e = en emisión,
    // c = completado, d = desconocido; también se aceptan o = ongoing, u = unknown).
    fun statusFromCode(code: String): Int = when (code.lowercase()) {
        "e", "o" -> SAnime.ONGOING
        "c" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    private fun statusToCode(status: Int): String? = when (status) {
        SAnime.ONGOING -> "e"
        SAnime.COMPLETED -> "c"
        else -> null
    }

    fun parseLine(rawLine: String): Entry? {
        val line = rawLine.trim()
        val idx = line.indexOf("::")
        if (idx < 0) return null
        val name = line.substring(0, idx).trim()
        val rest = line.substring(idx + 2).trim()

        val (withoutFansub, fansub) = FansubUtils.splitManual(rest)
        val suffixes = parseLineSuffixes(withoutFansub)
        val url = suffixes.body
        val status = suffixes.statusCode?.let { statusFromCode(it.toString()) } ?: SAnime.UNKNOWN

        if (name.isBlank() || url.isBlank()) return null
        return Entry(name, url, status, suffixes.mal, fansub?.ifBlank { null })
    }

    internal fun formatLine(entry: Entry): String = buildString {
        append(entry.name).append("::").append(entry.url)
        statusToCode(entry.status)?.let { append("::").append(it) }
        entry.mal?.let { append(it.toSuffix()) }
        entry.fansub?.let { append("::fs=").append(it) }
    }

    fun getEntries(prefs: SharedPreferences): List<Entry> {
        val raw = prefs.getString(PREF_KEY, "") ?: return emptyList()
        return raw.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .mapNotNull(::parseLine)
    }

    fun addEntry(prefs: SharedPreferences, entry: Entry) {
        val current = prefs.getString(PREF_KEY, "") ?: ""
        val newLine = formatLine(entry)
        val updated = if (current.isBlank()) newLine else "$current\n$newLine"
        prefs.edit().putString(PREF_KEY, updated).apply()
    }

    /** Busca si una URL ya está guardada, para evitar duplicados al agregar. */
    fun findByUrl(prefs: SharedPreferences, url: String): Entry? = getEntries(prefs).firstOrNull { it.url == url }

    /**
     * Elimina una entrada por ID, o por nombre o URL exactos. Solo borra si el valor
     * identifica una única entrada; si hay ambigüedad, no borra nada.
     * También acepta la línea completa "Nombre::URL" o "Nombre::URL::c".
     */
    fun removeEntryByLine(prefs: SharedPreferences, pasted: String, keyOf: (String) -> String?): String {
        val input = pasted.trim()
        val entries = getEntries(prefs)
        // Si pegó una línea completa se usa su URL; si pegó solo la URL (o un nombre), se usa tal cual.
        val idKey = parseEntryId(input)?.let { animeRoot(prefs, it) }
        val inputUrl = entries.firstOrNull { idKey != null && keyOf(it.url) == idKey }?.url ?: parseLine(input)?.url ?: input

        val urlMatches = entries.filter { it.url == inputUrl }
        val nameMatches = entries.filter { it.name == input }

        val current = prefs.getString(PREF_KEY, "") ?: ""
        val updated = when {
            urlMatches.size == 1 -> current.lines().filterNot { parseLine(it)?.url == inputUrl }.joinToString("\n")
            nameMatches.size == 1 -> current.lines().filterNot { parseLine(it)?.name == input }.joinToString("\n")
            else -> current
        }
        prefs.edit().putString(PREF_KEY, updated).apply()
        return updated
    }

    // ── Preferencia: nombre de episodio ──────────────────────────────────────

    const val PREF_SHOW_FILENAME = "show_filename"
    private const val PREF_SHOW_FILENAME_DEFAULT = false

    fun showFilename(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_SHOW_FILENAME, PREF_SHOW_FILENAME_DEFAULT)

    // ── Caché en disco de carpetas completadas ───────────────────────────────
    //
    // Solo se guarda lo estructural (título y URL de cada anime ya expandido).
    // El estado de emisión NO se guarda: se lee de las entradas al construir
    // cada anime, para que los cambios en Ajustes se apliquen sin recargar.
    // La lista de episodios nunca se cachea: se lee en vivo.

    data class CachedAnime(val title: String, val url: String, val fansub: String? = null)

    private const val CACHE_COMPLETED_KEY = "mediafire_cache_completed_v2"

    /** Caché del catálogo por enlace. Clave: "<folderKey>::<nombre guardado>". */
    fun readCatalogCache(prefs: SharedPreferences): Map<String, List<CachedAnime>> {
        val raw = prefs.getString(CACHE_COMPLETED_KEY, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            obj.keys().asSequence().associateWith { key ->
                val arr = obj.getJSONArray(key)
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    CachedAnime(o.getString("t"), o.getString("u"), o.optString("f").ifEmpty { null })
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun writeCatalogCache(prefs: SharedPreferences, map: Map<String, List<CachedAnime>>) {
        val obj = JSONObject()
        map.forEach { (key, list) ->
            val arr = JSONArray()
            list.forEach { a -> arr.put(JSONObject().put("t", a.title).put("u", a.url).put("f", a.fansub)) }
            obj.put(key, arr)
        }
        prefs.edit().putString(CACHE_COMPLETED_KEY, obj.toString()).apply()
    }

    fun clearCatalogCache(prefs: SharedPreferences) {
        prefs.edit().remove(CACHE_COMPLETED_KEY).apply()
    }
}
