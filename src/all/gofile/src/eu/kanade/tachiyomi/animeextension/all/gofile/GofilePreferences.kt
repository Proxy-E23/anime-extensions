package eu.kanade.tachiyomi.animeextension.all.gofile

import android.content.SharedPreferences
import aniyomi.lib.filenameutils.FansubUtils
import aniyomi.lib.gofileextractor.GofileLinkParser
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

object GofilePreferences {

    /** [status] usa los valores de SAnime (UNKNOWN, ONGOING, COMPLETED). */
    data class Entry(val name: String, val url: String, val status: Int, val mal: MalRef? = null, val fansub: String? = null)

    const val PREF_KEY = "gofile_link_list"
    const val REMOVE_ENTRY_KEY = "gofile_remove_entry"
    const val PREF_INFO_INPUT_KEY = "gofile_info_input"
    private const val PREF_INFO_KEY = "gofile_saved_info"
    private const val ANIME_KEY_PREFIX = "gofile_anime_"

    // Por cada anime visto: "<id raíz del enlace>::<nombre propio>". Sirve para buscar en MAL
    // con el nombre original y para saber qué enlace quitar a partir del ID.
    fun rememberAnime(prefs: SharedPreferences, id: String, rootId: String, name: String) {
        val value = "$rootId::$name"
        if (prefs.getString(ANIME_KEY_PREFIX + id, null) != value) prefs.edit().putString(ANIME_KEY_PREFIX + id, value).apply()
    }

    fun animeName(prefs: SharedPreferences, id: String): String? = prefs.getString(ANIME_KEY_PREFIX + id, null)?.substringAfter("::")

    private fun animeRoot(prefs: SharedPreferences, id: String): String? = prefs.getString(ANIME_KEY_PREFIX + id, null)?.substringBefore("::")

    // Fansub escrito a mano por ID. Vacío significa "usar el detectado", aunque la línea del enlace traiga uno.
    private const val FANSUB_KEY_PREFIX = "gofile_fansub_"
    private const val FANSUB_AUTO_KEY_PREFIX = "gofile_fansub_auto_"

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

    private fun formatLine(entry: Entry): String = buildString {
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

    private fun idOf(entry: Entry): String? = GofileLinkParser.parse(entry.url)?.id

    /** Busca si un enlace ya está guardado (por id, sin importar el formato de la URL). */
    fun findById(prefs: SharedPreferences, id: String): Entry? = getEntries(prefs).firstOrNull { idOf(it) == id }

    /**
     * Elimina una entrada por nombre, URL o línea completa. Solo borra si el
     * valor identifica una única entrada; si hay ambigüedad, no borra nada.
     */
    fun removeEntryByLine(prefs: SharedPreferences, pasted: String): String {
        val input = pasted.trim()
        val inputId = parseEntryId(input)?.let { animeRoot(prefs, it) } ?: GofileLinkParser.parse(input)?.id
        val entries = getEntries(prefs)

        val idMatches = if (inputId != null) entries.filter { idOf(it) == inputId } else emptyList()
        val nameMatches = entries.filter { it.name == input }

        val current = prefs.getString(PREF_KEY, "") ?: ""
        val updated = when {
            idMatches.size == 1 -> current.lines()
                .filterNot { line -> parseLine(line)?.let { idOf(it) == inputId } == true }
                .joinToString("\n")
            nameMatches.size == 1 -> current.lines()
                .filterNot { line -> parseLine(line)?.name == input }
                .joinToString("\n")
            else -> current
        }
        prefs.edit().putString(PREF_KEY, updated).apply()
        return updated
    }

    // ── Preferencia: nombre de episodio ──────────────────────────────────────

    const val PREF_SHOW_FILENAME = "show_filename"
    private const val PREF_SHOW_FILENAME_DEFAULT = false

    fun showFilename(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_SHOW_FILENAME, PREF_SHOW_FILENAME_DEFAULT)

    // ── Caché en disco ───────────────────────────────────────────────────────
    //
    // Solo se guarda lo estructural (título y URL de cada anime). El estado de
    // emisión NO se guarda: se calcula al leer, para que los cambios en Ajustes
    // se apliquen sin recargar. La lista de episodios nunca se cachea: se lee en vivo.

    data class CachedAnime(val title: String, val url: String, val fansub: String? = null)

    private const val CACHE_PUBLIC_KEY = "cache_public_completed_v2"

    private fun encodeAnimes(list: List<CachedAnime>): JSONArray = JSONArray().also { arr ->
        list.forEach { a -> arr.put(JSONObject().put("t", a.title).put("u", a.url).put("f", a.fansub)) }
    }

    private fun decodeAnimes(arr: JSONArray): List<CachedAnime> = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        CachedAnime(o.getString("t"), o.getString("u"), o.optString("f").ifEmpty { null })
    }

    /** Caché de enlaces marcados como completados. Clave: "<id>::<nombre guardado>". */
    fun readPublicCache(prefs: SharedPreferences): Map<String, List<CachedAnime>> {
        val raw = prefs.getString(CACHE_PUBLIC_KEY, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            obj.keys().asSequence().associateWith { key -> decodeAnimes(obj.getJSONArray(key)) }
        }.getOrDefault(emptyMap())
    }

    fun writePublicCache(prefs: SharedPreferences, map: Map<String, List<CachedAnime>>) {
        val obj = JSONObject()
        map.forEach { (key, list) -> obj.put(key, encodeAnimes(list)) }
        prefs.edit().putString(CACHE_PUBLIC_KEY, obj.toString()).apply()
    }

    fun clearPublicCache(prefs: SharedPreferences) {
        prefs.edit().remove(CACHE_PUBLIC_KEY).apply()
    }
}
