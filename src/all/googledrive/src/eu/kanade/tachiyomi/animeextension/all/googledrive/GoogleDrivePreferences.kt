package eu.kanade.tachiyomi.animeextension.all.googledrive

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

object GoogleDrivePreferences {

    /** [status] usa los valores de SAnime (UNKNOWN, ONGOING, COMPLETED). */
    data class Entry(val name: String, val url: String, val status: Int = SAnime.UNKNOWN, val mal: MalRef? = null, val fansub: String? = null)

    const val PREF_KEY = "googledrive_folder_list"
    const val REMOVE_ENTRY_KEY = "googledrive_remove_entry"

    // Cada línea: "Nombre::URL" o "Nombre::URL::e|c|d" (e = en emisión,
    // c = completado, d = desconocido; también se aceptan o = ongoing, u = unknown).

    const val PREF_INFO_INPUT_KEY = "googledrive_info_input"
    private const val PREF_INFO_KEY = "googledrive_saved_info"
    private const val ANIME_KEY_PREFIX = "googledrive_anime_"

    // Por cada anime visto: "<id raíz del enlace>::<nombre propio>". Sirve para buscar en MAL
    // con el nombre original y para saber qué enlace quitar a partir del ID.
    fun rememberAnime(prefs: SharedPreferences, id: String, rootId: String, name: String) {
        val value = "$rootId::$name"
        if (prefs.getString(ANIME_KEY_PREFIX + id, null) != value) prefs.edit().putString(ANIME_KEY_PREFIX + id, value).apply()
    }

    fun animeName(prefs: SharedPreferences, id: String): String? = prefs.getString(ANIME_KEY_PREFIX + id, null)?.substringAfter("::")

    fun animeRoot(prefs: SharedPreferences, id: String): String? = prefs.getString(ANIME_KEY_PREFIX + id, null)?.substringBefore("::")

    // Fansub escrito a mano por ID. Vacío significa "usar el detectado", aunque la línea del enlace traiga uno.
    private const val FANSUB_KEY_PREFIX = "googledrive_fansub_"
    private const val FANSUB_AUTO_KEY_PREFIX = "googledrive_fansub_auto_"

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
    // Portada propia de la carpeta en Drive, vista al abrir el anime.
    fun driveCover(prefs: SharedPreferences, id: String): String? = prefs.getString("googledrive_cover_$id", null)

    fun setDriveCover(prefs: SharedPreferences, id: String, url: String?) {
        prefs.edit().putString("googledrive_cover_$id", url).apply()
    }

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

    /**
     * Busca si una URL ya está guardada, para evitar agregarla dos veces
     * (ver getSearchAnime en GoogleDrive.kt).
     */
    fun findByUrl(prefs: SharedPreferences, url: String): Entry? = getEntries(prefs).firstOrNull { it.url == url }

    /**
     * Elimina una entrada a partir de la URL o el nombre que el usuario
     * pegue en "Eliminar enlace", por match exacto. Solo borra si el valor
     * identifica una única entrada; si hay ambigüedad, no borra nada.
     * También acepta la línea completa "Nombre::URL" o "Nombre::URL::c".
     */
    fun removeEntryByLine(prefs: SharedPreferences, pasted: String): String {
        val input = pasted.trim()
        val entries = getEntries(prefs)
        // Si pegó una línea completa se usa su URL; si pegó solo la URL (o un nombre), se usa tal cual.
        val inputUrl = parseEntryId(input)?.let { animeRoot(prefs, it) } ?: parseLine(input)?.url ?: input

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

    /**
     * No se usa actualmente en GoogleDrive.kt -- se deja como base para una
     * función futura de renombrado de entradas guardadas. No eliminar.
     */
    fun updateEntryName(prefs: SharedPreferences, url: String, newName: String) {
        val current = prefs.getString(PREF_KEY, "") ?: return
        val updated = current.lines().joinToString("\n") { line ->
            val entry = parseLine(line)
            if (entry != null && entry.url == url) formatLine(entry.copy(name = newName)) else line
        }
        prefs.edit().putString(PREF_KEY, updated).apply()
    }

    // ── Preferencia: nombre de episodio ──────────────────────────────────────

    const val PREF_SHOW_FILENAME = "show_filename"
    private const val PREF_SHOW_FILENAME_DEFAULT = false

    fun showFilename(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_SHOW_FILENAME, PREF_SHOW_FILENAME_DEFAULT)

    // ── Mi Drive (cuenta con sesión iniciada) ────────────────────────────────

    const val PREF_SHOW_DRIVE = "show_drive"

    private const val ACCOUNT_EMAIL_KEY = "googledrive_account_email"

    /** Correo de la cuenta de Google, detectado la última vez que se cargó Mi Drive (null si no se conoce). */
    fun accountEmail(prefs: SharedPreferences): String? = prefs.getString(ACCOUNT_EMAIL_KEY, null)?.takeIf { it.isNotBlank() }

    fun setAccountEmail(prefs: SharedPreferences, email: String?) {
        prefs.edit().apply { if (email == null) remove(ACCOUNT_EMAIL_KEY) else putString(ACCOUNT_EMAIL_KEY, email) }.apply()
    }

    // Desactivado por defecto: depende de la sesión de Google y puede traer muchas carpetas.
    fun showDrive(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_SHOW_DRIVE, false)

    // ── Cachés en disco ──────────────────────────────────────────────────────
    //
    // Solo se guarda lo estructural (título y URL de cada anime ya armado). El estado
    // de emisión NO se guarda: se lee de las entradas al construir cada anime, para
    // que los cambios en Ajustes se apliquen sin recargar. La lista de episodios
    // nunca se cachea: se lee en vivo al abrir la entrada.

    data class CachedAnime(val title: String, val url: String)

    private const val CACHE_COMPLETED_KEY = "googledrive_cache_completed"
    private const val CACHE_CLOUD_KEY = "googledrive_cache_cloud"
    private const val OWNERS_KEY = "googledrive_item_owners"

    private fun encodeAnimes(list: List<CachedAnime>): JSONArray = JSONArray().also { arr ->
        list.forEach { a -> arr.put(JSONObject().put("t", a.title).put("u", a.url)) }
    }

    private fun decodeAnimes(arr: JSONArray): List<CachedAnime> = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        CachedAnime(o.getString("t"), o.getString("u"))
    }

    /** Caché de entradas marcadas como completadas. Clave: "<URL guardada>::<nombre guardado>". */
    fun readCompletedCache(prefs: SharedPreferences): Map<String, List<CachedAnime>> {
        val raw = prefs.getString(CACHE_COMPLETED_KEY, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            obj.keys().asSequence().associateWith { key -> decodeAnimes(obj.getJSONArray(key)) }
        }.getOrDefault(emptyMap())
    }

    fun writeCompletedCache(prefs: SharedPreferences, map: Map<String, List<CachedAnime>>) {
        val obj = JSONObject()
        map.forEach { (key, list) -> obj.put(key, encodeAnimes(list)) }
        prefs.edit().putString(CACHE_COMPLETED_KEY, obj.toString()).apply()
    }

    fun clearCompletedCache(prefs: SharedPreferences) {
        prefs.edit().remove(CACHE_COMPLETED_KEY).apply()
    }

    /** null si no hay caché (o está dañada), para que el llamador reconstruya. */
    fun readCloudCache(prefs: SharedPreferences): List<CachedAnime>? {
        val raw = prefs.getString(CACHE_CLOUD_KEY, null) ?: return null
        return runCatching { decodeAnimes(JSONArray(raw)) }.getOrNull()
    }

    fun writeCloudCache(prefs: SharedPreferences, list: List<CachedAnime>) {
        prefs.edit().putString(CACHE_CLOUD_KEY, encodeAnimes(list).toString()).apply()
    }

    fun clearCloudCache(prefs: SharedPreferences) {
        prefs.edit().remove(CACHE_CLOUD_KEY).apply()
    }

    // ── Dueño de cada elemento del catálogo ──────────────────────────────────
    //
    // Las URLs de los animes no llevan la entrada guardada de la que salieron (cambiarlas
    // rompería los animes ya agregados a la biblioteca). Para saber a qué entrada pertenece
    // una subcarpeta al abrirla (estado de emisión y aviso de "Eliminar enlace"), se
    // guarda aparte este mapa: id de carpeta/archivo -> URL de la entrada guardada.

    fun readOwners(prefs: SharedPreferences): Map<String, String> {
        val raw = prefs.getString(OWNERS_KEY, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            obj.keys().asSequence().associateWith { key -> obj.getString(key) }
        }.getOrDefault(emptyMap())
    }

    fun writeOwners(prefs: SharedPreferences, owners: Map<String, String>) {
        val obj = JSONObject()
        owners.forEach { (itemId, entryUrl) -> obj.put(itemId, entryUrl) }
        prefs.edit().putString(OWNERS_KEY, obj.toString()).apply()
    }
}
