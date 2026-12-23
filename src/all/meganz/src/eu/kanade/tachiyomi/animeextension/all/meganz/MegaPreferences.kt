package eu.kanade.tachiyomi.animeextension.all.meganz

import android.content.SharedPreferences
import aniyomi.lib.filenameutils.FansubUtils
import aniyomi.lib.malclient.InfoEdit
import aniyomi.lib.malclient.InfoOverride
import aniyomi.lib.malclient.MalRef
import aniyomi.lib.malclient.entryIdKey
import aniyomi.lib.malclient.forEntry
import aniyomi.lib.malclient.formatInfoEdits
import aniyomi.lib.malclient.infoKey
import aniyomi.lib.malclient.mergeInfoEdit
import aniyomi.lib.malclient.parseEntryId
import aniyomi.lib.malclient.parseInfoEdits
import aniyomi.lib.malclient.parseInfoList
import aniyomi.lib.malclient.parseLineSuffixes
import aniyomi.lib.malclient.removeInfoEdit
import aniyomi.lib.malclient.resolveMal
import aniyomi.lib.malclient.savedEntryId
import aniyomi.lib.malclient.toSuffix
import eu.kanade.tachiyomi.animesource.model.SAnime
import org.json.JSONArray
import org.json.JSONObject

object MegaPreferences {

    /**
     * [status] usa los valores de SAnime (UNKNOWN, ONGOING, COMPLETED). [mal] viene del sufijo
     * ::mal o ::mal=ID; con él, el estado lo decide MyAnimeList y [status] queda de respaldo.
     */
    data class Entry(val name: String, val url: String, val status: Int = SAnime.UNKNOWN, val mal: MalRef? = null, val fansub: String? = null)

    const val PREF_KEY = "meganz_folder_list"
    const val REMOVE_ENTRY_KEY = "meganz_remove_entry"

    // Lista persistente de ediciones para carpetas de la nube (y restos de versiones anteriores).
    const val PREF_INFO_KEY = "meganz_saved_info"

    // Caja de edición de Ajustes: se aplica al guardar y se vacía; no guarda nada por sí misma.
    const val PREF_INFO_INPUT_KEY = "meganz_info_input"

    // Carpetas guardadas con videos en 2 o más carpetas ("t:handle" o "m:handle"): llevan la portada con ramas.
    private const val TREE_FOLDERS_KEY = "meganz_tree_folders"

    // Cada línea: "Nombre::URL" o "Nombre::URL::e|c|d" (e = en emisión,
    // c = completado, d = desconocido; también se aceptan o = ongoing, u = unknown).
    // Con MyAnimeList: "Nombre::URL::mal" (busca el anime con el nombre) o "Nombre::URL::mal=ID".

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

    /**
     * Ediciones guardadas para carpetas de la nube: líneas "Nombre::mal=ID", "Nombre::mal" o "Nombre::c" por
     * nombre de carpeta. Si algún enlace guardado conserva una edición aquí (de una versión anterior), tiene
     * prioridad sobre lo escrito en su línea.
     */
    fun getInfoOverrides(prefs: SharedPreferences): Map<String, InfoOverride> = parseInfoList(prefs.getString(PREF_INFO_KEY, "").orEmpty())

    private fun withOverride(entry: Entry, override: InfoOverride?): Entry = if (override == null) {
        entry
    } else {
        entry.copy(
            status = override.statusCode?.let { statusFromCode(it.toString()) } ?: entry.status,
            mal = override.resolveMal(entry.mal),
        )
    }

    // Fansub escrito a mano por ID. Vacío significa "usar el detectado", aunque la línea del enlace traiga uno.
    private const val FANSUB_KEY_PREFIX = "meganz_fansub_"
    private const val FANSUB_AUTO_KEY_PREFIX = "meganz_fansub_auto_"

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

    fun isTreeFolder(prefs: SharedPreferences, key: String): Boolean = prefs.getStringSet(TREE_FOLDERS_KEY, emptySet())?.contains(key) == true

    fun setTreeFolder(prefs: SharedPreferences, key: String, tree: Boolean) {
        val current = prefs.getStringSet(TREE_FOLDERS_KEY, emptySet()).orEmpty()
        if ((key in current) == tree) return
        prefs.edit().putStringSet(TREE_FOLDERS_KEY, if (tree) current + key else current - key).apply()
    }

    class InfoEditResult(val savedLinks: Int, val cloud: Int, val updatedList: String)

    /**
     * Aplica lo escrito en la caja de "Editar info de animes". Si el ID o el nombre es el de un enlace guardado,
     * se reescribe su línea en "Enlaces guardados" (el cambio queda ahí, sin depender de la caja); si no, se
     * asume una carpeta de la nube y la edición se guarda en [PREF_INFO_KEY]. Un ::d o ::u lo deja como nuevo.
     */
    fun applyInfoEdits(prefs: SharedPreferences, edits: List<InfoEdit>): InfoEditResult {
        val lines = (prefs.getString(PREF_KEY, "") ?: "").lines().toMutableList()
        var store = parseInfoEdits(prefs.getString(PREF_INFO_KEY, "").orEmpty())
        var savedLinks = 0
        var cloud = 0
        edits.forEach { edit ->
            val key = infoKey(edit.name)
            var found = false
            lines.forEachIndexed { index, raw ->
                val entry = parseLine(raw.trim())
                val entryKey = entry?.let { entryIdKey(savedEntryId(it.url)) }
                if (entry != null && (infoKey(entry.name) == key || entryKey == key)) {
                    lines[index] = formatLine(withOverride(entry, edit.override))
                    // La edición ya quedó en la línea: se borra cualquier edición vieja de esta entrada (por nombre o por ID).
                    store = removeInfoEdit(removeInfoEdit(store, entry.name), entryKey.orEmpty())
                    found = true
                }
            }
            if (found) {
                savedLinks++
            } else {
                cloud++
                store = mergeInfoEdit(store, edit)
            }
        }
        val updatedList = lines.joinToString("\n")
        prefs.edit()
            .putString(PREF_KEY, updatedList)
            .putString(PREF_INFO_KEY, formatInfoEdits(store))
            .apply()
        return InfoEditResult(savedLinks, cloud, updatedList)
    }

    fun getEntries(prefs: SharedPreferences): List<Entry> {
        val raw = prefs.getString(PREF_KEY, "") ?: return emptyList()
        val overrides = getInfoOverrides(prefs)
        return raw.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .mapNotNull(::parseLine)
            .map { withOverride(it, overrides.forEntry(it.name, savedEntryId(it.url))) }
    }

    fun addEntry(prefs: SharedPreferences, name: String, url: String, status: Int = SAnime.UNKNOWN, mal: MalRef? = null, fansub: String? = null) {
        val current = prefs.getString(PREF_KEY, "") ?: ""
        val newLine = formatLine(Entry(name, url, status, mal, fansub))
        val updated = if (current.isBlank()) newLine else "$current\n$newLine"
        prefs.edit().putString(PREF_KEY, updated).apply()
    }

    /**
     * Busca si una URL ya está guardada, para evitar agregarla dos veces
     * (ver getSearchAnime en Mega.kt).
     */
    fun findByUrl(prefs: SharedPreferences, url: String): Entry? = getEntries(prefs).firstOrNull { it.url == url }

    /**
     * Elimina una entrada a partir del ID ("id=a3f9c2b1", el que muestra su
     * descripción), la URL o el nombre que el usuario pegue en "Eliminar anime
     * guardado", por match exacto. Solo borra si el valor identifica una única
     * entrada; si hay ambigüedad, no borra nada.
     * También acepta la línea completa "Nombre::URL" o "Nombre::URL::c"
     * (compatibilidad con el flujo de entradas con error404).
     */
    fun removeEntryByLine(prefs: SharedPreferences, pasted: String): String {
        val input = pasted.trim()
        val entries = getEntries(prefs)
        // Si pegó una línea completa se usa su URL; si pegó solo la URL (o un nombre), se usa tal cual.
        val inputUrl = parseLine(input)?.url ?: input

        val id = parseEntryId(input)
        val idMatches = if (id != null) entries.filter { savedEntryId(it.url) == id } else emptyList()
        val urlMatches = entries.filter { it.url == inputUrl }
        val nameMatches = entries.filter { it.name == input }

        val current = prefs.getString(PREF_KEY, "") ?: ""
        val updated = when {
            idMatches.size == 1 -> {
                val targetUrl = idMatches.single().url
                current.lines().filterNot { parseLine(it)?.url == targetUrl }.joinToString("\n")
            }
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

    // ── Preferencia: email de MEGA recordado ──────────────────────────────────
    //
    // Solo el email (para no tener que retipearlo cada vez); la contraseña
    // JAMÁS se guarda acá ni en ningún otro lado -- se usa una sola vez, en
    // memoria, para derivar la sesión (ver MegaSessionStore en la librería).

    const val PREF_MEGA_EMAIL = "meganz_account_email"

    fun getSavedEmail(prefs: SharedPreferences): String = prefs.getString(PREF_MEGA_EMAIL, "") ?: ""

    // ── Preferencia: mostrar el Cloud Drive en el catálogo ───────────────────

    const val PREF_SHOW_CLOUD_DRIVE = "meganz_show_cloud_drive"

    fun showCloudDrive(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_SHOW_CLOUD_DRIVE, true)

    // ── Caché en disco ───────────────────────────────────────────────────────
    //
    // Solo se guarda lo estructural. El estado de emisión NO se guarda: se lee
    // de las entradas al construir cada anime, para que los cambios en Ajustes
    // se apliquen sin recargar. Los episodios nunca se cachean: se leen en vivo.

    private const val CACHE_CLOUD_KEY = "meganz_cache_cloud_drive"
    private const val CACHE_VERIFIED_KEY = "meganz_cache_verified_folders"

    /** Una entrada del Cloud Drive; [url] es el MegaLinkData ya serializado y [isRoot] marca los videos sueltos de la raíz. */
    data class CloudEntry(val title: String, val url: String, val isRoot: Boolean)

    /**
     * Devuelve la caché del Cloud Drive, o null si no hay, está dañada o
     * pertenece a otra cuenta: el email va dentro para que un cambio de
     * sesión (también desde otra extensión que use la misma librería)
     * invalide la caché sola.
     */
    fun readCloudCache(prefs: SharedPreferences, email: String): List<CloudEntry>? {
        val raw = prefs.getString(CACHE_CLOUD_KEY, null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            if (!obj.getString("e").equals(email, ignoreCase = true)) return null
            val items = obj.getJSONArray("items")
            (0 until items.length()).map { i ->
                val o = items.getJSONObject(i)
                CloudEntry(o.getString("t"), o.getString("u"), o.getBoolean("r"))
            }
        }.getOrNull()
    }

    fun writeCloudCache(prefs: SharedPreferences, email: String, entries: List<CloudEntry>) {
        val items = JSONArray()
        entries.forEach { e ->
            items.put(JSONObject().put("t", e.title).put("u", e.url).put("r", e.isRoot))
        }
        val obj = JSONObject().put("e", email).put("items", items)
        prefs.edit().putString(CACHE_CLOUD_KEY, obj.toString()).apply()
    }

    fun clearCloudCache(prefs: SharedPreferences) {
        prefs.edit().remove(CACHE_CLOUD_KEY).apply()
    }

    /**
     * URLs de carpetas marcadas como completadas que ya se comprobaron vivas.
     * Mientras estén aquí no se vuelven a listar al abrir el catálogo.
     */
    fun readVerifiedFolders(prefs: SharedPreferences): Set<String> = prefs.getStringSet(CACHE_VERIFIED_KEY, null)?.toSet() ?: emptySet()

    fun writeVerifiedFolders(prefs: SharedPreferences, urls: Set<String>) {
        prefs.edit().putStringSet(CACHE_VERIFIED_KEY, urls.toSet()).apply()
    }

    fun clearVerifiedFolders(prefs: SharedPreferences) {
        prefs.edit().remove(CACHE_VERIFIED_KEY).apply()
    }
}
