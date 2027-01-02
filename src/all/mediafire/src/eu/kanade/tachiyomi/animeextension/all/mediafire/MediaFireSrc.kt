package eu.kanade.tachiyomi.animeextension.all.mediafire

import android.app.Application
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import aniyomi.lib.covers.CoverKind
import aniyomi.lib.covers.CoverPalette
import aniyomi.lib.covers.OwnCovers
import aniyomi.lib.filenameutils.FansubUtils
import aniyomi.lib.filenameutils.FilenameUtils
import aniyomi.lib.malclient.HiddenIds
import aniyomi.lib.malclient.InfoEdit
import aniyomi.lib.malclient.InfoOverride
import aniyomi.lib.malclient.MAL_INFO_SETTING
import aniyomi.lib.malclient.MalClient
import aniyomi.lib.malclient.MalClientIdStore
import aniyomi.lib.malclient.MalRef
import aniyomi.lib.malclient.MalResolution
import aniyomi.lib.malclient.REMOVE_ENTRY_SETTING
import aniyomi.lib.malclient.addMalClientIdPreference
import aniyomi.lib.malclient.applyMalMetadata
import aniyomi.lib.malclient.deleteHint
import aniyomi.lib.malclient.malEpisodeLabel
import aniyomi.lib.malclient.malResolutionDescription
import aniyomi.lib.malclient.nestedSearchName
import aniyomi.lib.malclient.parseEntryId
import aniyomi.lib.malclient.parseInfoEdits
import aniyomi.lib.malclient.parseLineSuffixes
import aniyomi.lib.malclient.resolveMal
import aniyomi.lib.malclient.resolveStatus
import aniyomi.lib.malclient.savedEntryId
import aniyomi.lib.malclient.toSuffix
import aniyomi.lib.mediafireextractor.MediaFireExtractor
import aniyomi.lib.mediafireextractor.MediaFireFolderEntry
import aniyomi.lib.mediafireextractor.MediaFireLink
import aniyomi.lib.webviewanimeeditor.PreferencesBackup
import aniyomi.lib.webviewanimeeditor.WebAnimeEditor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.concurrent.thread

private const val SITE_URL = "https://www.mediafire.com"
private const val WEB_EDITOR_KEY = "webview_anime_editor"

@Source
abstract class MediaFireSrc :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val webEditor: Boolean
        get() = preferences.getBoolean(WEB_EDITOR_KEY, false)

    private val splitSnapshot by lazy { SplitSnapshot(preferences) }

    private val editorPage by lazy {
        WebAnimeEditor(Injekt.get<Application>(), "MediaFire", MediaFireSrc::class.java.name.substringBeforeLast('.'), ::savedList, ::trashSaved, ::hiddenList, ::restoreHidden, ::purgeSaved, ::addSaved, backup())
    }

    // Anikku abre baseUrl con el botón WebView del catálogo
    override val baseUrl: String
        get() = if (webEditor) editorPage.homeUrl else SITE_URL

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private var cachedAnimes: List<SAnime>? = null

    private val browserHeaders by lazy {
        headers.newBuilder()
            .set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
            .set("Referer", "$SITE_URL/")
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .set("Accept-Language", "en-US,en;q=0.5")
            .build()
    }

    private val extractor by lazy { MediaFireExtractor(client, browserHeaders, SITE_URL) }

    // MyAnimeList: el Client ID se comparte con las demás extensiones que usan la lib.
    private val malClient by lazy { MalClient(client, { MalClientIdStore.read(preferences) }) }

    // Caché en memoria de nombres de archivo ya resueltos (quickkey -> filename).
    private val fileNameCache = mutableMapOf<String, String>()

    private fun resolveFileName(quickkey: String, hint: String?): String = hint
        ?: fileNameCache.getOrPut(quickkey) { extractor.resolveFileName(quickkey, hint = null) }

    private fun isVideo(filename: String): Boolean {
        val ext = filename.substringAfterLast('.', "").lowercase()
        return ext in listOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "flv", "wmv", "ts", "m2ts")
    }

    private val rangeCommand = Regex("""(.+?)::(todo|\d+(?:-\d+)?(?:\s*,\s*\d+(?:-\d+)?)*)""", RegexOption.IGNORE_CASE)
    private val extractCommand = Regex("""(.+?)::extraer(?:::([\d,\s]+))?""", RegexOption.IGNORE_CASE)
    private val tagsRegex = Regex("""\[[^\]]*]|\([^)]*\)""")
    private val episodeLabel = Regex("""^Episodio (\d+)(?![\d.])""")

    private val groups by lazy {
        MediaFireGroups(extractor, GroupStore(preferences), ::isVideo) { resolveFileName(it.quickkey, it.filename) }
    }

    // ── Expansión recursiva ───────────────────────────────────────────────────

    private val missingText = "Esta carpeta fue eliminada o el link ya no es válido."

    private fun linkKey(url: String): String? = if (GroupRef.idOf(url) != null) {
        url
    } else {
        when (val link = extractor.parseLink(url)) {
            is MediaFireLink.File -> link.quickkey
            is MediaFireLink.Folder -> link.key
            null -> null
        }
    }

    // El ID sale del tipo y la clave de MediaFire, sin el nombre: renombrar no lo cambia.
    private fun animeId(url: String): String = savedEntryId(
        when (val ref = parseAnimeUrl(url)) {
            is AnimeUrlRef.Missing -> "missing::${linkKey(ref.entryUrl)}"
            is AnimeUrlRef.RootFile -> "file::${linkKey(ref.entryUrl)}"
            is AnimeUrlRef.RootFolder -> "folder::${linkKey(ref.entryUrl)}"
            is AnimeUrlRef.ExpandedFile -> "file::${ref.quickkey}"
            is AnimeUrlRef.ExpandedFolder -> "folder::${ref.key}"
            is AnimeUrlRef.Group -> "group::${ref.id}"
        },
    )

    /** true si el anime representa el enlace completo y no una parte de él. */
    private fun isWholeLink(entry: MediaFirePreferences.Entry, url: String): Boolean = when (val ref = parseAnimeUrl(url)) {
        is AnimeUrlRef.RootFile, is AnimeUrlRef.RootFolder, is AnimeUrlRef.Group -> true
        is AnimeUrlRef.ExpandedFolder -> ref.key == linkKey(entry.url)
        else -> false
    }

    /** Estado manual y referencia de MAL de un anime: lo escrito por su ID manda sobre la línea del enlace. */
    private fun infoFor(entry: MediaFirePreferences.Entry, url: String): Pair<MalRef?, Int> {
        pageStatus(animeId(url))?.let { return null to it }
        val override = MediaFirePreferences.getInfoOverride(preferences, animeId(url))
        // Un ::mal=ID en la línea solo vale si el enlace es un único anime; ::mal (automático) vale para todos.
        val lineMal = entry.mal?.takeIf { it == MalRef.Auto || isWholeLink(entry, url) }
        val status = override?.statusCode?.let { MediaFirePreferences.statusFromCode(it.toString()) } ?: entry.status
        return override.resolveMal(lineMal) to status
    }

    /** El fansub escrito por ID manda sobre el de la línea del enlace, y este sobre el detectado. */
    private fun fansubFor(entry: MediaFirePreferences.Entry, url: String): String? {
        val id = animeId(url)
        val manual = MediaFirePreferences.manualFansub(preferences, id) ?: entry.fansub
        return manual?.ifBlank { null } ?: MediaFirePreferences.detectedFansub(preferences, id)
    }

    /** Enlace guardado del que sale un anime; null si no se sabe. */
    private fun entryFor(url: String): MediaFirePreferences.Entry? {
        val rootKey = MediaFirePreferences.animeRoot(preferences, animeId(url)) ?: when (val ref = parseAnimeUrl(url)) {
            is AnimeUrlRef.RootFile -> linkKey(ref.entryUrl)
            is AnimeUrlRef.RootFolder -> linkKey(ref.entryUrl)
            is AnimeUrlRef.ExpandedFolder -> ref.key
            is AnimeUrlRef.Group -> GroupRef.urlOf(ref.id)
            else -> null
        }
        val entries = MediaFirePreferences.getEntries(preferences)
        return (entries + returnedEntries(entries)).firstOrNull { linkKey(it.url) == rootKey }
    }

    private fun plainDescription(entry: MediaFirePreferences.Entry, url: String): String = deleteHint(animeId(url)) +
        if (isWholeLink(entry, url)) "" else "\n\nAl eliminarlo se oculta solo este anime."

    /** Portada propia: archivo suelto o carpeta. */
    private fun ownCover(url: String): String? {
        val kind = when (parseAnimeUrl(url)) {
            is AnimeUrlRef.RootFile, is AnimeUrlRef.ExpandedFile -> CoverKind.FILE
            else -> CoverKind.FOLDER
        }
        return OwnCovers.url(kind, CoverPalette.MEDIAFIRE)
    }

    // Nombre real del enlace en MediaFire, para encontrarlo aunque se haya guardado con otro nombre.
    private fun sourceNameKey(key: String) = "mediafire_source_name_$key"

    private fun rememberSourceName(key: String, name: () -> String?) {
        if (preferences.contains(sourceNameKey(key))) return
        val value = runCatching(name).getOrNull() ?: return
        preferences.edit().putString(sourceNameKey(key), value).apply()
    }

    /** Portada, título y estado salen de la caché de MAL, sin pedir nada a la red. */
    private fun toSAnime(entry: MediaFirePreferences.Entry, item: MediaFirePreferences.CachedAnime): SAnime = SAnime.create().apply {
        val id = animeId(item.url)
        MediaFirePreferences.rememberAnime(preferences, id, linkKey(entry.url).orEmpty(), item.title)
        MediaFirePreferences.rememberFansub(preferences, id, item.fansub)
        val (ref, manualStatus) = infoFor(entry, item.url)
        val mal = ref?.let { malClient.peek(it, nestedSearchName(customName(id) ?: item.title, entry.name)) }
        url = item.url
        title = mal?.title ?: customName(id) ?: item.title
        preferences.edit().putString("mediafire_shown_${animeId(item.url)}", title).apply()
        thumbnail_url = mal?.picture ?: ownCover(item.url)
        artist = fansubFor(entry, item.url)
        status = pageStatus(id) ?: resolveStatus(mal, manualStatus)
        description = plainDescription(entry, item.url)
    }

    /** Consulta MyAnimeList al agregar un enlace, para que el catálogo ya muestre portada, título y estado. */
    private fun preloadMal(entry: MediaFirePreferences.Entry, item: MediaFirePreferences.CachedAnime) {
        val ref = infoFor(entry, item.url).first ?: return
        malClient.resolve(ref, nestedSearchName(item.title, entry.name))
    }

    private fun missingAnime(entry: MediaFirePreferences.Entry): SAnime = SAnime.create().apply {
        title = "❌ ${entry.name} (Carpeta eliminada o inválida)"
        thumbnail_url = "https://http.cat/404"
        url = "missing::${entry.url}"
        status = SAnime.UNKNOWN
        val id = animeId(url)
        MediaFirePreferences.rememberAnime(preferences, id, linkKey(entry.url).orEmpty(), entry.name)
        description = "$missingText\n\n" + deleteHint(id)
    }

    private fun expandFolder(
        key: String,
        folderName: String,
        parentTitle: String,
        depth: Int = 0,
    ): List<MediaFirePreferences.CachedAnime> {
        if (depth > 10) return emptyList()

        val subFolders = extractor.listSubFolders(key)
        val videoFiles = extractor.listFiles(key).filter { isVideo(it.filename) }

        val results = mutableListOf<MediaFirePreferences.CachedAnime>()

        if (subFolders.isEmpty()) {
            if (videoFiles.isNotEmpty()) {
                val displayTitle = if (parentTitle.isBlank()) {
                    folderName
                } else {
                    "$parentTitle - $folderName"
                }
                results += MediaFirePreferences.CachedAnime(
                    displayTitle,
                    "folder::$key::$folderName",
                    FansubUtils.detect(videoFiles.map { it.filename }),
                )
            }
        } else {
            videoFiles.forEach { file ->
                val displayTitle = if (parentTitle.isBlank()) {
                    file.filename.substringBeforeLast('.')
                } else {
                    "$parentTitle - ${file.filename.substringBeforeLast('.')}"
                }
                results += MediaFirePreferences.CachedAnime(
                    displayTitle,
                    "file::${file.quickkey}::${file.filename}",
                    FansubUtils.detect(listOf(file.filename)),
                )
            }

            subFolders.forEach { sub ->
                val subTitle = if (parentTitle.isBlank()) folderName else parentTitle
                results += expandFolder(
                    key = sub.key,
                    folderName = sub.name,
                    parentTitle = subTitle,
                    depth = depth + 1,
                )
            }
        }

        return results
    }

    // ── Catálogo ──────────────────────────────────────────────────────────────

    /** Animes (título propio y URL) que salen de un enlace; null si la carpeta ya no existe. */
    private fun listAnimes(entry: MediaFirePreferences.Entry): List<MediaFirePreferences.CachedAnime>? = GroupRef.idOf(entry.url)
        ?.let { listGroup(entry, it) }
        ?: extractor.parseLink(entry.url)?.let { listLink(entry, it) }

    /** Un grupo es un solo anime; null si ninguno de sus enlaces tiene videos. */
    private fun listGroup(entry: MediaFirePreferences.Entry, id: String): List<MediaFirePreferences.CachedAnime>? {
        val names = groups.files(id).map { it.file.filename }
        if (names.isEmpty()) return null
        return listOf(MediaFirePreferences.CachedAnime(entry.name, entry.url, FansubUtils.detect(names)))
    }

    private fun listLink(entry: MediaFirePreferences.Entry, link: MediaFireLink): List<MediaFirePreferences.CachedAnime>? = when (link) {
        is MediaFireLink.File -> {
            rememberSourceName(link.quickkey) { link.filename }
            listOf(
                MediaFirePreferences.CachedAnime(entry.name, "file::${entry.url}", FansubUtils.detect(listOfNotNull(link.filename))),
            )
        }
        is MediaFireLink.Folder -> if (extractor.isFolderMissing(link.key)) {
            null
        } else {
            rememberSourceName(link.key) { extractor.fetchFolderName(link.key) }
            expandFolder(key = link.key, folderName = entry.name, parentTitle = "")
        }
    }

    /** Usa lo guardado de cada enlace; solo lee de MediaFire lo que aún no está en caché. */
    private fun buildEntryAnimes(entries: List<MediaFirePreferences.Entry>): List<SAnime> {
        val diskCache = MediaFirePreferences.readCatalogCache(preferences)
        val newDiskCache = mutableMapOf<String, List<MediaFirePreferences.CachedAnime>>()
        val results = mutableListOf<SAnime>()
        val pending = mutableListOf<Pair<MediaFirePreferences.Entry, List<MediaFirePreferences.CachedAnime>>>()

        (entries + returnedEntries(entries)).forEach { entry ->
            if (linkKey(entry.url) == null) return@forEach
            // El nombre forma parte de la clave porque define los títulos ("Nombre - Subcarpeta").
            val cacheKey = "${linkKey(entry.url)}::${entry.name}"

            val cached = diskCache[cacheKey]
            val items = cached ?: listAnimes(entry)
            if (items == null) {
                // Una carpeta caída nunca se guarda en disco.
                results += missingAnime(entry)
                return@forEach
            }

            val animes = items.map { toSAnime(entry, it) }
            if (entry.url !in hiddenFolders()) results += animes
            if (animes.isNotEmpty()) newDiskCache[cacheKey] = items
            // Lo guardado se muestra ya; lo que puede cambiar se revisa después. Los grupos, al entrar.
            val canChange = GroupRef.idOf(entry.url) == null && animes.any { it.status != SAnime.COMPLETED }
            if (cached != null && canChange) pending += entry to cached
        }

        // Poda: solo quedan en disco los enlaces que siguen guardados.
        if (newDiskCache != diskCache) MediaFirePreferences.writeCatalogCache(preferences, newDiskCache)
        checkInBackground(pending)
        val grouped = groupedKeys(entries.filterNot { it.url in trashedFolders() })
        val extracted = savedFileKeys()
        return results.filterNot {
            isHidden(it) || isGrouped(it, grouped) || (parseAnimeUrl(it.url) as? AnimeUrlRef.ExpandedFile)?.quickkey in extracted
        }.sortedBy { it.title.lowercase() }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        cachedAnimes?.let { return AnimesPage(it, false) }

        // El extractor es bloqueante (lista carpetas y archivos): se ejecuta en IO.
        val animes = withContext(Dispatchers.IO) {
            restoreDissolvedGroups()
            buildEntryAnimes(MediaFirePreferences.getEntries(preferences))
        }

        cachedAnimes = animes
        return AnimesPage(animes, false)
    }

    // ── Búsqueda + Filtros ────────────────────────────────────────────────────

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val urlFilter = filters.firstInstanceOrNull<UrlFilter>()
        val nameFilter = filters.firstInstanceOrNull<NameFilter>()
        val statusFilter = filters.firstInstanceOrNull<StatusFilter>()
        // "ID::extraer" muestra los archivos de una carpeta; "ID::extraer::1,5" separa esos.
        extractCommand.matchEntire(urlFilter?.state.orEmpty().trim())?.let {
            return AnimesPage(extractFiles(it.groupValues[1], it.groupValues[2]), false)
        }
        // "ID::1-12,13-24" divide un grupo por rangos de episodios; "ID::todo" quita el rango.
        rangeCommand.matchEntire(urlFilter?.state.orEmpty().trim())?.let {
            return AnimesPage(splitGroup(it.groupValues[1], it.groupValues[2]), false)
        }
        // Al final de la URL se acepta ::mal, ::mal=ID, ::fs=Nombre y ::e / ::c / ::d.
        val (urlText, urlFansub) = FansubUtils.splitManual(urlFilter?.state.orEmpty())
        val suffixes = parseLineSuffixes(urlText)
        val rawUrl = suffixes.body

        val grouping = filters.firstInstanceOrNull<GroupFilter>()?.state == true
        // Con la casilla marcada y sin URL, se agrupa todo lo que coincide con la búsqueda.
        val groupByQuery = grouping && rawUrl.isBlank() && query.isNotBlank()

        if (rawUrl.isNotBlank() || groupByQuery) {
            val manualStatus = suffixes.statusCode?.let { MediaFirePreferences.statusFromCode(it.toString()) }
                ?: statusFilter?.manualStatus
                ?: SAnime.UNKNOWN
            // "Automático" busca en MyAnimeList, salvo que haya un estado escrito a mano o falte el Client ID.
            val autoMal = MalRef.Auto.takeIf { suffixes.statusCode == null && statusFilter?.isAuto == true && malClient.isConfigured }
            val fansub = filters.firstInstanceOrNull<FansubFilter>()?.state?.replace(":", "")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: urlFansub?.ifBlank { null }

            val parts = if (groupByQuery) {
                matching(getPopularAnime(1).animes, query)
                    .filterNot { parseAnimeUrl(it.url) is AnimeUrlRef.Missing }
                    .map { "ID=${animeId(it.url)}" }
            } else {
                GroupStore.split(rawUrl)
            }
            if (grouping) {
                val name = nameFilter?.state?.trim().orEmpty()
                if (name.isEmpty()) throw Exception("Escribe un nombre para la agrupación")
                val entry = MediaFirePreferences.Entry(name, "", manualStatus, suffixes.mal ?: autoMal, fansub)
                return AnimesPage(createGroup(entry, parts), false)
            }
            if (parts.size > 1) throw Exception("Para unir varios enlaces marca \"Agrupar enlaces\"")

            val link = extractor.parseLink(rawUrl)
                ?: throw Exception("URL de MediaFire inválida")

            // Evita guardar la misma URL dos veces con nombres distintos.
            MediaFirePreferences.findByUrl(preferences, rawUrl)?.let { existing ->
                check(existing.url !in hiddenFolders()) { "\"${existing.name}\" está en la papelera: restáuralo desde la página" }
                throw Exception("Este enlace ya está guardado como \"${existing.name}\"")
            }

            val resolvedName = nameFilter?.state?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: withContext(Dispatchers.IO) {
                    when (link) {
                        is MediaFireLink.File -> resolveFileName(link.quickkey, link.filename).substringBeforeLast('.')
                        is MediaFireLink.Folder -> extractor.fetchFolderName(link.key)
                    }
                }

            setHiddenFolders(hiddenFolders() - rawUrl)
            val entry = MediaFirePreferences.Entry(resolvedName, rawUrl, manualStatus, suffixes.mal ?: autoMal, fansub)
            MediaFirePreferences.addEntry(preferences, entry)
            cachedAnimes = null

            val result = withContext(Dispatchers.IO) {
                listAnimes(entry)?.onEach { HiddenIds.unhide(preferences, animeId(it.url)) }?.onEach { preloadMal(entry, it) }?.map { toSAnime(entry, it) } ?: listOf(missingAnime(entry))
            }
            return AnimesPage(result, false)
        }

        val all = getPopularAnime(page)
        val results = if (query.isBlank()) all.animes else matching(all.animes, query)
        return AnimesPage(results, false)
    }

    /** Coincidencias por título, nombre propio, nombre guardado del enlace, nombre en MediaFire o ID. */
    private fun matching(animes: List<SAnime>, query: String): List<SAnime> {
        val id = parseEntryId(query)
        val entries = MediaFirePreferences.getEntries(preferences).associateBy { linkKey(it.url) }
        return animes.filter { anime ->
            val animeId = animeId(anime.url)
            val rootKey = MediaFirePreferences.animeRoot(preferences, animeId).orEmpty()
            id == animeId || listOfNotNull(
                anime.title,
                MediaFirePreferences.animeName(preferences, animeId),
                entries[rootKey]?.name,
                preferences.getString(sourceNameKey(rootKey), null),
            ).any { it.contains(query, ignoreCase = true) }
        }
    }

    /** Enlace real que representa una parte del filtro: una URL o el ID de un anime del catálogo. */
    private fun groupLink(part: String, catalog: List<SAnime>): String {
        val id = parseEntryId(part)
        if (id == null) {
            val link = extractor.parseLink(part) ?: throw Exception("URL de MediaFire inválida: $part")
            if (link is MediaFireLink.Folder && extractor.isFolderMissing(link.key)) throw Exception("Carpeta no disponible: $part")
            return part
        }
        val anime = catalog.firstOrNull { animeId(it.url) == id } ?: throw Exception("No encontré el ID $id en el catálogo")
        return when (val ref = parseAnimeUrl(anime.url)) {
            is AnimeUrlRef.RootFile -> ref.entryUrl
            is AnimeUrlRef.RootFolder -> ref.entryUrl
            is AnimeUrlRef.ExpandedFile -> "$SITE_URL/file/${ref.quickkey}"
            is AnimeUrlRef.ExpandedFolder -> "$SITE_URL/folder/${ref.key}"
            is AnimeUrlRef.Group -> GroupRef.urlOf(ref.id)
            is AnimeUrlRef.Missing -> throw Exception("El ID $id no se puede agrupar")
        }
    }

    /**
     * Si entre las partes hay un grupo, el resto se suma a él. Si no, y ya existe uno con ese
     * nombre, solo se muestra: así refrescar no crea repetidos.
     */
    private suspend fun createGroup(draft: MediaFirePreferences.Entry, parts: List<String>): List<SAnime> {
        val catalog = getPopularAnime(1).animes
        return withContext(Dispatchers.IO) {
            val entries = MediaFirePreferences.getEntries(preferences)
            val groupIds = parts.mapNotNull { part ->
                val id = parseEntryId(part) ?: return@mapNotNull null
                val anime = catalog.firstOrNull { animeId(it.url) == id } ?: return@mapNotNull null
                (parseAnimeUrl(anime.url) as? AnimeUrlRef.Group)?.id
            }.distinctBy { groups.store.family(it) ?: it }
            if (groupIds.size > 1) throw Exception("No se pueden unir dos agrupaciones")

            val target = entries.firstOrNull { GroupRef.idOf(it.url) != null && GroupRef.idOf(it.url) == groupIds.firstOrNull() }
            if (target != null) {
                addToGroup(target, parts, catalog)
            } else {
                entries.firstOrNull { GroupRef.idOf(it.url) != null && it.name.equals(draft.name, ignoreCase = true) }
                    ?.let(::showGroup)
                    ?: newGroup(draft, parts, catalog)
            }
        }
    }

    private fun showGroup(entry: MediaFirePreferences.Entry): List<SAnime> = listAnimes(entry)
        ?.onEach { preloadMal(entry, it) }
        ?.map { toSAnime(entry, it) }
        ?: listOf(missingAnime(entry))

    private fun newGroup(draft: MediaFirePreferences.Entry, parts: List<String>, catalog: List<SAnime>): List<SAnime> {
        val links = parts.map { groupLink(it, catalog) }.distinctBy(::linkKey)
        if (links.size < 2) throw Exception("Una agrupación necesita al menos dos enlaces distintos")

        val absorbed = savedEntries(links)
        // Los fansubs escritos a mano solo se heredan si todos los enlaces traían uno.
        val inherited = absorbed.mapNotNull { it.fansub }
            .takeIf { it.size == links.size }
            ?.distinct()?.joinToString(", ")

        val id = groups.store.create(links)
        val entry = draft.copy(url = GroupRef.urlOf(id), fansub = draft.fansub ?: inherited)
        absorb(id, absorbed)
        MediaFirePreferences.addEntry(preferences, entry)
        return showGroup(entry)
    }

    private fun addToGroup(target: MediaFirePreferences.Entry, parts: List<String>, catalog: List<SAnime>): List<SAnime> {
        val id = GroupRef.idOf(target.url) ?: return showGroup(target)
        val current = groups.store.links(id)
        val currentKeys = current.map(::linkKey).toSet()
        // Los ID que ya están dentro no salen en el catálogo: se saltan.
        val memberIds = current.mapNotNull { url ->
            when (val link = extractor.parseLink(url)) {
                is MediaFireLink.File -> savedEntryId("file::${link.quickkey}")
                is MediaFireLink.Folder -> savedEntryId("folder::${link.key}")
                null -> null
            }
        }.toSet()

        val added = parts.filterNot { parseEntryId(it) in memberIds }
            .map { groupLink(it, catalog) }
            .filter { it != target.url && linkKey(it) !in currentKeys }
            .distinctBy(::linkKey)
        if (added.isNotEmpty()) {
            val absorbed = savedEntries(added)
            // Las partes de un grupo dividido comparten los enlaces.
            familyEntries(id).forEach { entry -> GroupRef.idOf(entry.url)?.let { groups.store.setLinks(it, current + added) } }
            absorb(id, absorbed)
            toast("Grupo actualizado: entra al anime y desliza para ver los episodios nuevos")
        }
        return showGroup(target)
    }

    /** El grupo y sus otras partes, ordenadas por rango. */
    private fun familyEntries(id: String): List<MediaFirePreferences.Entry> {
        val family = groups.store.family(id) ?: id
        return MediaFirePreferences.getEntries(preferences)
            .filter { entry -> GroupRef.idOf(entry.url)?.let { (groups.store.family(it) ?: it) == family } == true }
            .sortedBy { entry ->
                val range = GroupRef.idOf(entry.url)?.let { groups.store.range(it) }
                if (range?.last == 0) Int.MAX_VALUE else range?.first ?: 0
            }
    }

    /**
     * Con un rango, limita ese grupo. Con varios, crea una parte por rango usando los mismos
     * enlaces; repetirlo actualiza las partes que ya existen.
     */
    private suspend fun splitGroup(part: String, spec: String): List<SAnime> {
        val catalog = getPopularAnime(1).animes
        return withContext(Dispatchers.IO) {
            val targetId = parseEntryId(part) ?: throw Exception("Para dividir usa el ID de un grupo")
            val ranges = if (spec.equals("todo", ignoreCase = true)) {
                emptyList()
            } else {
                spec.split(',').map { it.trim().substringBefore('-').toInt()..it.trim().substringAfter('-').toInt() }
                    .sortedBy { if (it.last == 0) Int.MAX_VALUE else it.first }
            }
            if (ranges.any { it.isEmpty() }) throw Exception("Rango inválido: $spec")

            // En una carpeta, "todo" devuelve lo que se había separado.
            val folderKey = folderKeyOf(targetId, catalog)
            if (ranges.isEmpty() && folderKey != null) return@withContext restoreExtracted(targetId, folderKey)

            val anime = catalog.firstOrNull { animeId(it.url) == targetId }
            val groupId = anime?.let { (parseAnimeUrl(it.url) as? AnimeUrlRef.Group)?.id }
                // Al repetir el comando, la carpeta ya está dentro de un grupo y no sale en el catálogo.
                ?: groupContaining(targetId)
                ?: anime?.takeIf { ranges.isNotEmpty() }?.let { groupForSplit(it, catalog) }
                ?: throw Exception("No encontré el ID $targetId en el catálogo")

            val siblings = familyEntries(groupId)
            if (ranges.isNotEmpty()) saveBeforeSplit(groupId, siblings)
            val shown = if (ranges.size <= 1) {
                groups.store.setRange(groupId, ranges.firstOrNull())
                siblings.filter { it.url == GroupRef.urlOf(groupId) }
            } else {
                val base = siblings.firstOrNull() ?: throw Exception("No encontré ese grupo")
                val family = groups.store.family(groupId) ?: groupId
                val links = groups.store.links(groupId)
                val parts = ranges.mapIndexed { index, range ->
                    val entry = siblings.getOrNull(index) ?: base.copy(
                        name = "${base.name} ${index + 1}",
                        url = GroupRef.urlOf(groups.store.create(links)),
                        mal = MalRef.Auto.takeIf { malClient.isConfigured },
                    ).also { MediaFirePreferences.addEntry(preferences, it) }
                    GroupRef.idOf(entry.url)?.let {
                        groups.store.setRange(it, range)
                        groups.store.setFamily(it, family)
                    }
                    entry
                }
                siblings.drop(ranges.size).forEach { MediaFirePreferences.removeEntryByLine(preferences, it.url, ::linkKey) }
                restoreDissolvedGroups()
                parts
            }
            cachedAnimes = null
            toast("Rangos aplicados: entra a cada anime y desliza para actualizar")
            shown.flatMap(::showGroup)
        }
    }

    /** Grupo que ya tiene dentro el anime con este ID. */
    private fun groupContaining(targetId: String): String? = MediaFirePreferences.getEntries(preferences)
        .mapNotNull { GroupRef.idOf(it.url) }
        .firstOrNull { id ->
            groups.store.links(id).mapNotNull(::linkKey)
                .any { savedEntryId("folder::$it") == targetId || savedEntryId("file::$it") == targetId }
        }

    /** Envuelve un solo anime en un grupo para poder dividirlo. */
    private fun groupForSplit(anime: SAnime, catalog: List<SAnime>): String {
        val link = groupLink("ID=${animeId(anime.url)}", catalog)
        val saved = savedEntries(listOf(link)).firstOrNull()
        val source = entryFor(anime.url)
        val id = groups.store.create(listOf(link))
        val ownName = nestedSearchName(anime.title, source?.name.orEmpty()).replace(tagsRegex, " ").trim()
        val entry = MediaFirePreferences.Entry(
            saved?.name ?: ownName.ifEmpty { anime.title },
            GroupRef.urlOf(id),
            source?.status ?: SAnime.UNKNOWN,
            saved?.mal ?: MalRef.Auto.takeIf { malClient.isConfigured },
            saved?.fansub ?: source?.fansub,
        )
        absorb(id, listOfNotNull(saved))
        MediaFirePreferences.addEntry(preferences, entry)
        splitSnapshot.markWrapper(id)
        return id
    }

    private fun folderKeyOf(targetId: String, catalog: List<SAnime>): String? {
        val anime = catalog.firstOrNull { animeId(it.url) == targetId } ?: return null
        return when (val ref = parseAnimeUrl(anime.url)) {
            is AnimeUrlRef.RootFolder -> (extractor.parseLink(ref.entryUrl) as? MediaFireLink.Folder)?.key
            is AnimeUrlRef.ExpandedFolder -> ref.key
            else -> null
        }
    }

    /** Claves de los archivos guardados sueltos: ya no se muestran dentro de sus carpetas. */
    private fun savedFileKeys(entries: List<MediaFirePreferences.Entry> = activeEntries()): Set<String> = entries
        .mapNotNull { (extractor.parseLink(it.url) as? MediaFireLink.File)?.quickkey }
        .toSet()

    /** URL guardada del archivo suelto con este ID, para borrar su línea y no la de la carpeta. */
    private fun savedFileUrl(input: String): String? {
        val id = parseEntryId(input) ?: return null
        return MediaFirePreferences.getEntries(preferences).firstOrNull { entry ->
            val link = extractor.parseLink(entry.url) as? MediaFireLink.File
            link != null && savedEntryId("file::${link.quickkey}") == id
        }?.url
    }

    /**
     * Sin números, muestra cada archivo numerado sin guardar nada. Con números, guarda esos
     * archivos como animes aparte.
     */
    private suspend fun extractFiles(part: String, spec: String): List<SAnime> {
        val catalog = getPopularAnime(1).animes
        return withContext(Dispatchers.IO) {
            val targetId = parseEntryId(part) ?: throw Exception("Para extraer usa el ID de una carpeta")
            val folderKey = folderKeyOf(targetId, catalog) ?: throw Exception("El ID $targetId no es de una carpeta")
            // La numeración incluye lo ya separado, para que no se recorra.
            val files = groups.walk(folderKey, 0).sortedBy { it.filename.lowercase() }
            val saved = savedFileKeys(MediaFirePreferences.getEntries(preferences))
            val numbers = spec.split(',').mapNotNull { it.trim().toIntOrNull() }.distinct()
            if (numbers.isEmpty()) {
                return@withContext files.mapIndexed { index, file ->
                    val mark = if (file.quickkey in saved) " (separado)" else ""
                    SAnime.create().apply {
                        url = "file::${file.quickkey}::${file.filename}"
                        title = "[${index + 1}] ${file.filename.substringBeforeLast('.')}$mark"
                        ownCover(url)?.let { thumbnail_url = it }
                    }
                }
            }

            val chosen = numbers.map { files.getOrNull(it - 1) ?: throw Exception("No existe el archivo $it") }
            // Volver a extraer algo que estaba en la papelera lo restaura
            val picked = chosen.map { it.quickkey }.toSet()
            val trashedPicks = MediaFirePreferences.getEntries(preferences).filter { (extractor.parseLink(it.url) as? MediaFireLink.File)?.quickkey in picked }
            setHiddenFolders(hiddenFolders() - trashedPicks.map { it.url }.toSet())
            chosen.forEach { preferences.edit().putString("webview_anime_from_${it.quickkey}", folderKey).apply() }
            val names = chosen.filterNot { it.quickkey in saved }.map { file ->
                val name = cleanName(file.filename)
                val url = "$SITE_URL/file/${file.quickkey}/${Uri.encode(file.filename)}/file"
                val entry = MediaFirePreferences.Entry(
                    name,
                    url,
                    SAnime.UNKNOWN,
                    MalRef.Auto.takeIf { malClient.isConfigured },
                    FansubUtils.detect(listOf(file.filename)),
                )
                MediaFirePreferences.addEntry(preferences, entry)
                name
            }
            cachedAnimes = null
            if (names.isNotEmpty()) toast("Separado: ${names.joinToString(", ")}")

            val ids = chosen.map { savedEntryId("file::${it.quickkey}") } + targetId
            getPopularAnime(1).animes.filter { animeId(it.url) in ids }
        }
    }

    private suspend fun restoreExtracted(targetId: String, folderKey: String): List<SAnime> {
        val keys = groups.walk(folderKey, 0).map { it.quickkey }.toSet()
        MediaFirePreferences.getEntries(preferences)
            .filter { (extractor.parseLink(it.url) as? MediaFireLink.File)?.quickkey in keys }
            .forEach { MediaFirePreferences.removeEntryByLine(preferences, it.url, ::linkKey) }
        cachedAnimes = null
        toast("Archivos devueltos a la carpeta")
        return getPopularAnime(1).animes.filter { animeId(it.url) == targetId }
    }

    /** Quita etiquetas entre corchetes o paréntesis para titular y buscar en MyAnimeList. */
    private fun cleanName(filename: String): String {
        val base = filename.substringBeforeLast('.')
        return base.replace(tagsRegex, " ").replace('_', ' ').replace(Regex("\\s+"), " ").trim().ifEmpty { base }
    }

    private var updatesChecked = false

    /** Una vez por sesión: si algo cambió, actualiza la caché y avisa. */
    private fun checkInBackground(pending: List<Pair<MediaFirePreferences.Entry, List<MediaFirePreferences.CachedAnime>>>) {
        if (updatesChecked || pending.isEmpty()) return
        updatesChecked = true
        thread {
            val updates = CatalogUpdates(extractor, ::isVideo)
            val fresh = mutableMapOf<String, List<MediaFirePreferences.CachedAnime>?>()
            pending.forEach { (entry, items) ->
                // Si MediaFire falla, se conserva lo guardado.
                runCatching {
                    val key = (extractor.parseLink(entry.url) as? MediaFireLink.Folder)?.key ?: return@runCatching
                    val cacheKey = "$key::${entry.name}"
                    if (extractor.isFolderMissing(key)) {
                        fresh[cacheKey] = null
                    } else if (updates.changed(key, items)) {
                        val listed = listAnimes(entry)
                        if (!listed.isNullOrEmpty() && listed != items) fresh[cacheKey] = listed
                    }
                }
            }
            if (fresh.isEmpty()) return@thread
            val cache = MediaFirePreferences.readCatalogCache(preferences).toMutableMap()
            fresh.forEach { (cacheKey, items) -> if (items == null) cache.remove(cacheKey) else cache[cacheKey] = items }
            MediaFirePreferences.writeCatalogCache(preferences, cache)
            cachedAnimes = null
            toast("Hay cambios en tus enlaces: sal y vuelve a entrar a la extensión")
        }
    }

    private fun toast(message: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(Injekt.get<Application>(), message, Toast.LENGTH_LONG).show() }
    }

    /** Líneas guardadas que corresponden a estos enlaces. */
    private fun savedEntries(links: List<String>): List<MediaFirePreferences.Entry> {
        val saved = MediaFirePreferences.getEntries(preferences).associateBy { linkKey(it.url) }
        return links.mapNotNull { saved[linkKey(it)] }
    }

    /** Anota las líneas que absorbe el grupo (para devolverlas al deshacerlo) y las quita. */
    private fun absorb(id: String, absorbed: List<MediaFirePreferences.Entry>) {
        val origins = groups.store.origins(id)
        val lines = origins.lines + absorbed.map(MediaFirePreferences::formatLine)
        groups.store.setOrigins(id, GroupOrigins(lines, origins.hiddenIds))
        absorbed.forEach { MediaFirePreferences.removeEntryByLine(preferences, it.url, ::linkKey) }
        cachedAnimes = null
    }

    /** Al borrar la línea de un grupo vuelve lo que estaba guardado antes de agrupar. */
    private fun restoreDissolvedGroups() {
        val active = MediaFirePreferences.getEntries(preferences).mapNotNull { GroupRef.idOf(it.url) }.toSet()
        groups.store.removeUnused(active).forEach { origins ->
            val saved = MediaFirePreferences.getEntries(preferences).map { linkKey(it.url) }.toSet()
            origins.lines.mapNotNull(MediaFirePreferences::parseLine)
                .filter { linkKey(it.url) !in saved }
                .forEach { MediaFirePreferences.addEntry(preferences, it) }
            origins.hiddenIds.forEach { HiddenIds.unhide(preferences, it) }
        }
        // Versiones anteriores los mandaban a ocultos.
        MediaFirePreferences.getEntries(preferences).mapNotNull { GroupRef.idOf(it.url) }
            .forEach { id -> groups.store.origins(id).hiddenIds.forEach { HiddenIds.unhide(preferences, it) } }
    }

    /** Claves de los enlaces que están dentro de algún grupo. */
    private fun groupedKeys(entries: List<MediaFirePreferences.Entry>): Set<String> = entries
        .mapNotNull { GroupRef.idOf(it.url) }
        .flatMap { groups.store.links(it) }
        .mapNotNull(::linkKey)
        .toSet() - stringSet("webview_anime_released")

    /** Un anime de dentro de otro enlace que ya está en un grupo. */
    private fun isGrouped(anime: SAnime, grouped: Set<String>): Boolean {
        val key = when (val ref = parseAnimeUrl(anime.url)) {
            is AnimeUrlRef.ExpandedFile -> ref.quickkey
            is AnimeUrlRef.ExpandedFolder -> ref.key
            else -> return false
        }
        return key in grouped && MediaFirePreferences.animeRoot(preferences, animeId(anime.url)) != key
    }

    override fun getFilterList() = AnimeFilterList(
        InfoFilter("Pega una URL de carpeta o archivo MediaFire para agregarlo"),
        InfoFilter("Con \"Automático\" se busca en MyAnimeList (necesita el Client ID). Para un anime exacto agrega ::mal=ID al final de la URL"),
        InfoFilter("Para unir varios: marca \"Agrupar enlaces\", pon un nombre y separa las URL o ID con comas"),
        InfoFilter("Con la URL vacía se agrupan los resultados de la búsqueda"),
        InfoFilter("Dividir un grupo: ID::1-12,13-24 (ID::todo quita el rango)"),
        InfoFilter("Separar archivos de una carpeta: ID::extraer y luego ID::extraer::1,5"),
        SeparatorFilter(),
        GroupFilter(),
        UrlFilter(),
        NameFilter(),
        FansubFilter(),
        StatusFilter(),
        SeparatorFilter(),
        InfoFilter("Deja los campos vacios para buscar por nombre"),
    )

    // ── Detalles ──────────────────────────────────────────────────────────────

    // Formatos posibles de SAnime.url:
    //  - "missing::<URL>"            carpeta eliminada
    //  - "file::<URL>"                archivo único agregado por el usuario (raíz)
    //  - "file::<quickkey>::<name>"   archivo dentro de una carpeta expandida
    //  - "folder::<key>::<name>"      carpeta hoja dentro de una carpeta expandida
    //  - <URL>                        carpeta agregada por el usuario (raíz)
    // "file::<URL>" (raíz) se distingue de "file::<quickkey>::<name>" (sub-item)
    // por si el resto contiene "mediafire.com".
    private sealed class AnimeUrlRef {
        data class Missing(val entryUrl: String) : AnimeUrlRef()
        data class RootFile(val entryUrl: String) : AnimeUrlRef()
        data class RootFolder(val entryUrl: String) : AnimeUrlRef()
        data class ExpandedFile(val quickkey: String, val filename: String) : AnimeUrlRef()
        data class ExpandedFolder(val key: String, val name: String) : AnimeUrlRef()
        data class Group(val id: String) : AnimeUrlRef()
    }

    private fun parseAnimeUrl(url: String): AnimeUrlRef = when {
        url.startsWith(GroupRef.PREFIX) -> AnimeUrlRef.Group(url.removePrefix(GroupRef.PREFIX))
        url.startsWith("missing::") -> AnimeUrlRef.Missing(url.removePrefix("missing::"))
        url.startsWith("file::") -> {
            val rest = url.removePrefix("file::")
            if ("mediafire.com" in rest) {
                AnimeUrlRef.RootFile(rest)
            } else {
                val parts = rest.split("::", limit = 2)
                AnimeUrlRef.ExpandedFile(parts[0], parts.getOrElse(1) { "" })
            }
        }
        url.startsWith("folder::") -> {
            val parts = url.removePrefix("folder::").split("::", limit = 2)
            AnimeUrlRef.ExpandedFolder(parts[0], parts.getOrElse(1) { "" })
        }
        else -> AnimeUrlRef.RootFolder(url)
    }

    // La url interna no es una ruta del sitio (ver formatos arriba): la del webview se
    // reconstruye según el tipo de entrada.
    override fun getAnimeUrl(anime: SAnime): String = if (webEditor) editorPage.animeUrl(animeId(anime.url), anime.title, { editorLinks(anime) }, { saveEdits(anime, it) }, editTools(anime)) else siteUrl(anime)

    override fun getEpisodeUrl(episode: SEpisode): String = "$SITE_URL/file/${episode.url.split("::").getOrElse(1) { "" }}"

    private fun siteUrl(anime: SAnime): String = when (val ref = parseAnimeUrl(anime.url)) {
        is AnimeUrlRef.Missing -> SITE_URL
        is AnimeUrlRef.RootFile -> ref.entryUrl
        is AnimeUrlRef.RootFolder -> ref.entryUrl
        is AnimeUrlRef.ExpandedFile -> "$SITE_URL/file/${ref.quickkey}"
        is AnimeUrlRef.ExpandedFolder -> "$SITE_URL/folder/${ref.key}"
        is AnimeUrlRef.Group -> groupUrl(ref.id, anime)
    }

    // Un grupo de varios enlaces no tiene una dirección única: se listan en una página
    private fun groupUrl(id: String, anime: SAnime): String {
        val links = groups.store.links(id)
        // Las partes de un grupo dividido comparten enlaces: se listan solo sus episodios
        if (groups.store.isPart(id)) return editorPage.linksUrl(id, anime.title) { partLinks(anime, id) }
        if (links.size < 2) return links.firstOrNull() ?: SITE_URL
        return editorPage.linksUrl(id, anime.title) { links.mapNotNull { editorLink(it) } }
    }

    private fun partLinks(anime: SAnime, id: String): List<WebAnimeEditor.Link> = runCatching {
        val hidden = hiddenEpisodes(anime)
        listGroupEpisodes(anime, id).asReversed().filterNot { fileKey(it) in hidden }.map {
            WebAnimeEditor.Link(it.name, "$SITE_URL/file/${it.url.split("::")[1]}")
        }
    }.getOrDefault(emptyList())

    // Solo una carpeta permite separar archivos, igual que "ID::extraer"
    private fun extractAction(anime: SAnime): ((List<String>) -> String)? {
        val folder = when (val ref = parseAnimeUrl(anime.url)) {
            is AnimeUrlRef.RootFolder -> (extractor.parseLink(ref.entryUrl) as? MediaFireLink.Folder)?.key
            is AnimeUrlRef.ExpandedFolder -> ref.key
            else -> null
        } ?: return null
        return { keys ->
            val files = groups.walk(folder, 0).sortedBy { it.filename.lowercase() }
            val numbers = files.indices.filter { files[it].quickkey in keys }.map { it + 1 }
            check(numbers.isNotEmpty()) { "no encontré esos archivos en la carpeta" }
            val names = numbers.map { files[it - 1] }.map { resolveFileName(it.quickkey, it.filename) }
            runBlocking { extractFiles("ID=${animeId(anime.url)}", numbers.joinToString(",")) }
            "Separados:\n" + names.joinToString("\n") { "• $it" } +
                "\nPara cambiar su nombre o ficha, entra a ese anime y abre su WebView."
        }
    }

    // Qué se puede hacer con este anime además de ocultar, renombrar y cambiar la ficha
    private fun editTools(anime: SAnime): WebAnimeEditor.Tools {
        val group = (parseAnimeUrl(anime.url) as? AnimeUrlRef.Group)?.id
        val part = group?.takeIf { groups.store.isPart(it) }
        val extract = extractAction(anime)
        val split: ((List<WebAnimeEditor.Part>) -> String)? = if (part == null && (group != null || extract != null)) {
            { parts -> splitByKeys(anime, parts) }
        } else {
            null
        }
        val join: (() -> String)? = part?.let { { joinParts(it) } }
        val status = preferences.getString("webview_anime_status_${animeId(anime.url)}", null).orEmpty()
        return WebAnimeEditor.Tools(extract, split, join, status, part?.let(::joinInfo).orEmpty(), trashAction(anime), hideAction(anime))
    }

    // Envía este anime a la papelera, igual que desde "Enlaces guardados"
    private fun trashAction(anime: SAnime): (() -> String)? {
        // La carpeta que reaparece por una parte oculta no tiene línea propia: no se puede restaurar
        val saved = MediaFirePreferences.getEntries(preferences).map { it.url }.toSet()
        val entry = entryFor(anime.url)?.takeIf { it.url in saved } ?: return null
        val key = if (isWholeLink(entry, anime.url)) entry.url else "${entry.url}#${anime.url}"
        return {
            trashSaved(listOf(key))
            "Enviado a la papelera. Actualiza el catálogo"
        }
    }

    // Solo un grupo o una parte distingue entre ocultar y enviar a la papelera
    private fun hideAction(anime: SAnime): (() -> String)? {
        val url = entryFor(anime.url)?.url?.takeIf { GroupRef.idOf(it) != null } ?: return null
        if (MediaFirePreferences.getEntries(preferences).none { it.url == url }) return null
        return {
            concealGroup(url)
            "Oculto. Actualiza el catálogo"
        }
    }

    // Igual que "ID::rangos", pero cada parte guarda los archivos elegidos
    private fun splitByKeys(anime: SAnime, parts: List<WebAnimeEditor.Part>): String {
        val hidden = hiddenEpisodes(anime)
        val groupId = (parseAnimeUrl(anime.url) as? AnimeUrlRef.Group)?.id ?: runBlocking {
            val catalog = getPopularAnime(1).animes
            withContext(Dispatchers.IO) {
                val found = catalog.firstOrNull { animeId(it.url) == animeId(anime.url) }
                    ?: throw Exception("no encontré este anime en el catálogo")
                groupForSplit(found, catalog)
            }
        }
        // Lo que no entra en ninguna parte queda en la papelera
        val assigned = parts.flatMap { it.keys }.toSet()
        val unassigned = listEpisodes(anime).filterNot { fileKey(it) in assigned }.map { "${fileKey(it)}\t${it.name}" }.toSet()
        val siblings = familyEntries(groupId)
        val base = siblings.firstOrNull() ?: throw Exception("no encontré ese grupo")
        val family = groups.store.family(groupId) ?: groupId
        val links = groups.store.links(groupId)
        saveBeforeSplit(groupId, siblings)
        parts.forEachIndexed { index, part ->
            val entry = siblings.getOrNull(index) ?: base.copy(
                name = "${base.name} ${index + 1}",
                url = GroupRef.urlOf(groups.store.create(links)),
                mal = MalRef.Auto.takeIf { malClient.isConfigured },
            ).also { MediaFirePreferences.addEntry(preferences, it) }
            val partId = GroupRef.idOf(entry.url) ?: return@forEachIndexed
            groups.store.setKeys(partId, part.keys.toSet())
            groups.store.setFamily(partId, family)
            val name = part.name.takeIf { it.isNotEmpty() && it != entry.name }
            val changes = WebAnimeEditor.Changes(hidden.intersect(part.keys.toSet()), name, part.malId)
            val partAnime = SAnime.create().apply {
                url = entry.url
                title = name ?: entry.name
            }
            saveEdits(partAnime, changes)
        }
        siblings.drop(parts.size).forEach { MediaFirePreferences.removeEntryByLine(preferences, it.url, ::linkKey) }
        preferences.edit().putStringSet("webview_anime_unassigned_$family", unassigned).apply()
        restoreDissolvedGroups()
        cachedAnimes = null
        return "Dividido en ${parts.size}. Actualiza el catálogo para verlos"
    }

    // Solo la primera división guarda cómo estaba el anime
    private fun saveBeforeSplit(groupId: String, siblings: List<MediaFirePreferences.Entry>) {
        if (groups.store.isPart(groupId)) return
        val entry = siblings.firstOrNull { it.url == GroupRef.urlOf(groupId) } ?: return
        splitSnapshot.save(groups.store.family(groupId) ?: groupId, animeId(entry.url), entry)
    }

    // El grupo se creó solo para dividir: al reunificar vuelve la línea original
    private fun isSplitWrapper(family: String, id: String): Boolean {
        val link = groups.store.links(id).singleOrNull() ?: return false
        if (splitSnapshot.isWrapper(family)) return true
        // Divisiones hechas antes de guardar la marca
        val origin = groups.store.origins(id).lines.singleOrNull()?.let(MediaFirePreferences::parseLine) ?: return false
        return linkKey(origin.url) == linkKey(link)
    }

    private fun joinInfo(id: String): String {
        val current = GroupRef.urlOf(id)
        val others = familyEntries(id).filter { it.url != current }.joinToString(", ") {
            val name = customName(animeId(it.url)) ?: it.name
            if (it.url in hiddenFolders()) "$name (en la papelera)" else name
        }
        val start = if (others.isEmpty()) "Se quitará el filtro" else "Se reunificará con: $others"
        return "$start. Volverá a estar como antes de dividir."
    }

    // Reunifica las partes y devuelve el anime a como estaba antes de dividir
    private fun joinParts(id: String): String {
        val siblings = familyEntries(id)
        val keep = siblings.firstOrNull() ?: throw Exception("no encontré ese grupo")
        val keepId = GroupRef.idOf(keep.url) ?: throw Exception("no encontré ese grupo")
        val family = groups.store.family(keepId) ?: keepId
        val wrapper = isSplitWrapper(family, keepId)
        preferences.edit().remove("webview_anime_unassigned_$family").apply()
        setHiddenFolders(hiddenFolders() - siblings.map { it.url }.toSet())
        val removed = if (wrapper) siblings else siblings.drop(1)
        removed.forEach { MediaFirePreferences.removeEntryByLine(preferences, it.url, ::linkKey) }
        if (!wrapper) {
            groups.store.setRange(keepId, null)
            // Sin copia previa al menos se quita el nombre de la parte
            if (!splitSnapshot.restore(family, animeId(keep.url), keep)) {
                preferences.edit().remove("webview_anime_name_${animeId(keep.url)}").apply()
            }
        }
        splitSnapshot.clear(family)
        restoreDissolvedGroups()
        refreshReleased()
        cachedAnimes = null
        return "División quitada. Actualiza el catálogo"
    }

    private fun editorLink(url: String, episodes: List<WebAnimeEditor.Episode> = emptyList()): WebAnimeEditor.Link? {
        val (name, type, key) = when (val link = extractor.parseLink(url)) {
            is MediaFireLink.File -> Triple(
                runCatching { resolveFileName(link.quickkey, link.filename) }.getOrDefault(link.quickkey),
                "file",
                link.quickkey,
            )
            is MediaFireLink.Folder -> Triple(
                runCatching { extractor.fetchFolderName(link.key) }.getOrNull()?.ifBlank { null } ?: link.key,
                "folder",
                link.key,
            )
            null -> return null
        }
        return WebAnimeEditor.Link(name, "$SITE_URL/$type/$key", savedEntryId("$type::$key"), episodes)
    }

    private fun fileKey(episode: SEpisode): String = episode.url.split("::").getOrElse(1) { "" }

    private fun hiddenEpisodes(anime: SAnime): Set<String> = preferences.getStringSet("webview_anime_skip_${animeId(anime.url)}", null).orEmpty()

    // Nombre puesto a mano en la página; manda sobre el original y sobre el de MyAnimeList
    private fun customName(id: String): String? = preferences.getString("webview_anime_name_$id", null)

    // Estado fijado en la página; manda sobre el de MyAnimeList
    private fun pageStatus(id: String): Int? = preferences.getString("webview_anime_status_$id", null)
        ?.let(MediaFirePreferences::statusFromCode)

    // Si el enlace es un solo anime, su línea de Ajustes muestra lo elegido en la página
    private fun syncLine(anime: SAnime, malId: Int?) {
        val entry = entryFor(anime.url) ?: return
        val animes = MediaFirePreferences.readCatalogCache(preferences)["${linkKey(entry.url)}::${entry.name}"].orEmpty()
        if (!isWholeLink(entry, anime.url) || animes.size > 1) return
        val id = animeId(anime.url)
        val backupKey = "webview_anime_line_$id"
        val original = preferences.getString(backupKey, null)
        val status = pageStatus(id)
        val updated = if (status != null) {
            // Se recuerda la línea anterior para devolverla al marcar la casilla
            if (original == null) preferences.edit().putString(backupKey, MediaFirePreferences.formatLine(entry)).apply()
            entry.copy(mal = null, status = status)
        } else {
            val before = original?.let(MediaFirePreferences::parseLine)
            preferences.edit().remove(backupKey).apply()
            val restored = if (before == null) entry else entry.copy(mal = before.mal, status = before.status)
            if (malId == null) restored else restored.copy(mal = MalRef.Id(malId))
        }
        if (updated == entry) return
        val lines = preferences.getString(MediaFirePreferences.PREF_KEY, "").orEmpty().lines()
        val text = lines.joinToString("\n") {
            if (MediaFirePreferences.parseLine(it)?.url == entry.url) MediaFirePreferences.formatLine(updated) else it
        }
        preferences.edit().putString(MediaFirePreferences.PREF_KEY, text).apply()
    }

    private fun saveEdits(anime: SAnime, changes: WebAnimeEditor.Changes): String {
        val id = animeId(anime.url)
        preferences.edit().apply {
            putStringSet("webview_anime_skip_$id", changes.hidden)
            changes.status?.let {
                if (it.isEmpty()) remove("webview_anime_status_$id") else putString("webview_anime_status_$id", it)
            }
            changes.name?.let { if (it.isEmpty()) remove("webview_anime_name_$id") else putString("webview_anime_name_$id", it) }
        }.apply()
        changes.malId?.let { malId ->
            val status = MediaFirePreferences.getInfoOverride(preferences, id)?.statusCode
            val edit = InfoEdit("ID=$id", InfoOverride(MalRef.Id(malId), status))
            MediaFirePreferences.saveInfoEdits(preferences, listOf(edit))
            runCatching { malClient.resolve(MalRef.Id(malId), anime.title) }
        }
        syncLine(anime, changes.malId)
        cachedAnimes = null
        val warning = if (changes.malId != null && !malClient.isConfigured) " (la ficha necesita el Client ID de MyAnimeList)" else ""
        return "Guardado$warning. Vuelve al anime y desliza para actualizar"
    }

    // Guardados para la página. El resumen sale de la caché del catálogo, sin consultar MediaFire
    private fun savedList(): List<WebAnimeEditor.Saved> {
        val catalog = MediaFirePreferences.readCatalogCache(preferences)
        val entries = MediaFirePreferences.getEntries(preferences)
        // De qué guardado sale cada anime, según lo que ya se listó en el catálogo
        val parents = mutableMapOf<String, String>()
        entries.forEach { entry ->
            catalog["${linkKey(entry.url)}::${entry.name}"].orEmpty()
                .mapNotNull { childKey(it.url) }
                .filter { it != linkKey(entry.url) }
                .forEach { parents.getOrPut(it) { entry.url } }
        }
        val hiddenUrls = hiddenFolders()
        return entries.filterNot { it.url in hiddenUrls }.flatMap { entry ->
            val group = GroupRef.idOf(entry.url)
            val type = when {
                group == null -> if (extractor.parseLink(entry.url) is MediaFireLink.Folder) "Carpeta" else "Archivo"
                groups.store.range(group) != null -> groups.store.range(group)!!.let { "Episodios ${it.first} a ${it.last}" }
                groups.store.keys(group) != null -> "Parte de ${groups.store.keys(group)?.size} episodios"
                else -> "Grupo de ${groups.store.links(group).size} enlaces"
            }
            val known = catalog["${linkKey(entry.url)}::${entry.name}"].orEmpty()
            val animes = ownAnimes(known)
            val keys = group?.let { id -> groups.store.links(id).mapNotNull(::linkKey) }
                ?: listOfNotNull((extractor.parseLink(entry.url) as? MediaFireLink.File)?.quickkey)
            val parent = keys.firstNotNullOfOrNull { parentOf(it, parents, entries) }?.takeIf { it != entry.url && it !in hiddenUrls }
            // Una carpeta con varios animes muestra cada uno como su propio desplegable
            val inner = if (known.size > 1) animes else emptyList()
            val summary = (if (known.size > 1) emptyList() else savedIds(animes)) + savedState(entry, animes)
            WebAnimeEditor.Saved(
                entry.url,
                entry.name,
                type,
                summary,
                { savedDetails(entry, known) },
                { savedLinks(entry, group) },
                parent,
                group?.let { groups.store.family(it) },
            ).let { saved -> listOf(saved) + inner.map { childSaved(entry, it) } }
        }
    }

    private fun hiddenFolders(): Set<String> = preferences.getStringSet("webview_anime_hidden_folders", null).orEmpty()

    private fun setHiddenFolders(urls: Set<String>) = preferences.edit()
        .putStringSet("webview_anime_hidden_folders", urls)
        .putStringSet("webview_anime_concealed", stringSet("webview_anime_concealed").filter { it in urls }.toSet())
        .apply()

    // Lo oculto no se muestra, pero tampoco hace reaparecer lo anterior
    private fun trashedFolders(): Set<String> = hiddenFolders() - stringSet("webview_anime_concealed")

    private fun concealGroup(url: String) {
        setHiddenFolders(hiddenFolders() + url)
        preferences.edit().putStringSet("webview_anime_concealed", stringSet("webview_anime_concealed") + url).apply()
        cachedAnimes = null
    }

    // Lo que había antes de agrupar reaparece mientras todo el grupo está en la papelera
    private fun returnedEntries(entries: List<MediaFirePreferences.Entry>): List<MediaFirePreferences.Entry> {
        val trashed = trashedFolders()
        fun family(id: String) = groups.store.family(id) ?: id
        val released = stringSet("webview_anime_released")
        val active = entries.filterNot { it.url in trashed }.mapNotNull { GroupRef.idOf(it.url) }.map(::family).toSet()
        val saved = entries.map { linkKey(it.url) }.toSet()
        return entries.mapNotNull { GroupRef.idOf(it.url) }
            .flatMap { id ->
                val gone = family(id) !in active
                groups.store.origins(id).lines.mapNotNull(MediaFirePreferences::parseLine)
                    .filter { gone || linkKey(it.url) in released }
            }
            .filter { linkKey(it.url) !in saved }
            .distinctBy { linkKey(it.url) }
    }

    private fun activeEntries(): List<MediaFirePreferences.Entry> {
        val entries = MediaFirePreferences.getEntries(preferences)
        return entries.filterNot { it.url in trashedFolders() } + returnedEntries(entries)
    }

    // La copia no lleva la caché, los campos de acción ni el Client ID de MyAnimeList
    private fun backup() = PreferencesBackup(
        preferences,
        "MediaFire",
        { key ->
            key.startsWith("mediafire_cache") || "client_id" in key ||
                key in setOf("mediafire_info_input", "mediafire_remove_entry", "mediafire_restore_hidden")
        },
    ) {
        MediaFirePreferences.clearCatalogCache(preferences)
        cachedAnimes = null
    }

    // Usa los mismos filtros que "Filtrar", para agregar y agrupar igual que desde la app
    private fun addSaved(links: List<String>, name: String, malId: Int?): String {
        val suffix = malId?.let { "::mal=$it" }.orEmpty()
        val filters = AnimeFilterList(
            UrlFilter().apply { state = links.joinToString(",") + suffix },
            NameFilter().apply { state = name },
            StatusFilter(),
            GroupFilter().apply { state = links.size > 1 },
        )
        val title = runBlocking { getSearchAnime(1, "", filters) }.animes.firstOrNull()?.title
        return "Guardado: ${title ?: name}. Actualiza el catálogo para verlo"
    }

    private fun stringSet(key: String): Set<String> = preferences.getStringSet(key, null).orEmpty()

    // Archivos que ya usa otra parte: no deben repetirse en lo que reaparece
    private fun takenBy(anime: SAnime): Set<String> = if (parseAnimeUrl(anime.url) is AnimeUrlRef.Group) emptySet() else stringSet("webview_anime_taken")

    // Si falta una parte de una división, lo que ya no usa ninguna otra vuelve a mostrarse
    private fun refreshReleased() {
        val loose = stringSet("webview_anime_loose")
        val trashed = trashedFolders()
        val released = mutableSetOf<String>()
        val taken = mutableSetOf<String>()
        MediaFirePreferences.getEntries(preferences)
            .filterNot { it.url in trashed }
            .mapNotNull { entry -> GroupRef.idOf(entry.url)?.let { it to entry } }
            .groupBy { groups.store.family(it.first) }
            .filterKeys { it != null && it in loose }
            .forEach { (family, parts) ->
                runCatching {
                    val unassigned = stringSet("webview_anime_unassigned_$family").map { it.substringBefore('\t') }.toSet()
                    val used = parts.flatMap { (id, entry) ->
                        val anime = SAnime.create().apply {
                            url = entry.url
                            title = entry.name
                        }
                        listGroupEpisodes(anime, id)
                    }.map(::fileKey).toSet()
                    val extracted = savedFileKeys(MediaFirePreferences.getEntries(preferences))
                    released += groups.files(parts.first().first)
                        .filterNot { it.file.quickkey in used || it.file.quickkey in extracted || it.file.quickkey in unassigned }
                        .mapNotNull { linkKey(it.source) }
                    taken += used + unassigned
                }
            }
        preferences.edit().putStringSet("webview_anime_released", released).putStringSet("webview_anime_taken", taken).apply()
    }

    // Nada se borra aquí: lo enviado solo deja de mostrarse
    private fun trashSaved(keys: List<String>) {
        val (inner, entries) = keys.partition { '#' in it }
        inner.forEach { HiddenIds.hide(preferences, animeId(it.substringAfter('#'))) }
        setHiddenFolders(hiddenFolders() + entries)
        val families = entries.mapNotNull { url -> GroupRef.idOf(url)?.let(groups.store::family) }
        preferences.edit().putStringSet("webview_anime_loose", stringSet("webview_anime_loose") + families).apply()
        refreshReleased()
        cachedAnimes = null
    }

    // Lo agrupado o extraído a partir de este enlace
    private fun derivedFrom(entry: MediaFirePreferences.Entry, entries: List<MediaFirePreferences.Entry>): List<MediaFirePreferences.Entry> {
        val catalog = MediaFirePreferences.readCatalogCache(preferences)
        val keys = catalog["${linkKey(entry.url)}::${entry.name}"].orEmpty().mapNotNull { childKey(it.url) }.toSet()
        return entries.filter { other ->
            val links = GroupRef.idOf(other.url)?.let { groups.store.links(it) } ?: listOf(other.url)
            other.url != entry.url && links.mapNotNull(::linkKey).any {
                it in keys || preferences.getString("webview_anime_from_$it", null) == linkKey(entry.url)
            }
        }
    }

    // Borrado definitivo. Con [keep] se conserva lo que se armó a partir de una carpeta
    private fun purgeSaved(urls: List<String>, keep: Boolean) {
        val entries = MediaFirePreferences.getEntries(preferences)
        val derived = if (keep) emptyList() else entries.filter { it.url in urls }.flatMap { derivedFrom(it, entries) }
        val targets = urls.toSet() + derived.map { it.url }
        targets.forEach { MediaFirePreferences.removeEntryByLine(preferences, it, ::linkKey) }
        setHiddenFolders(hiddenFolders() - targets)
        restoreDissolvedGroups()
        refreshReleased()
        cachedAnimes = null
    }

    private fun restoreHidden(keys: List<String>, destination: String, customTitle: String, malId: Int?) {
        val (episodes, others) = keys.partition { it.startsWith("ep:") }
        if (episodes.isNotEmpty()) restoreEpisodes(episodes, destination, customTitle, malId)
        if (others.isNotEmpty()) restoreItems(others)
    }

    // Suma los episodios sin asignar a una parte, o a una nueva llamada "sobrante"
    private fun restoreEpisodes(keys: List<String>, destination: String, customTitle: String, malId: Int?) {
        val family = keys.first().split(':', limit = 3)[1]
        val chosen = keys.map { it.split(':', limit = 3)[2] }.toSet()
        val parts = MediaFirePreferences.getEntries(preferences)
            .filter { entry -> GroupRef.idOf(entry.url)?.let(groups.store::family) == family }
        val base = parts.firstOrNull() ?: throw Exception("esa división ya no existe")
        if (destination == "nuevo") {
            val links = groups.store.links(GroupRef.idOf(base.url) ?: throw Exception("no encontré ese grupo"))
            val id = groups.store.create(links)
            val names = parts.map { it.name }.toSet()
            val spare = generateSequence(1) { it + 1 }
                .map { if (it == 1) "${base.name} sobrante" else "${base.name} sobrante $it" }
                .first { it !in names }
            val entry = base.copy(name = spare, url = GroupRef.urlOf(id))
            MediaFirePreferences.addEntry(preferences, entry)
            val created = SAnime.create().apply {
                url = entry.url
                title = customTitle.ifEmpty { spare }
            }
            saveEdits(created, WebAnimeEditor.Changes(emptySet(), customTitle.takeIf { it.isNotEmpty() && it != spare }, malId))
            groups.store.setKeys(id, chosen)
            groups.store.setFamily(id, family)
        } else {
            val entry = parts.firstOrNull { GroupRef.idOf(it.url) == destination } ?: throw Exception("esa parte ya no existe")
            val current = groups.store.keys(destination) ?: listGroupEpisodes(
                SAnime.create().apply {
                    url = entry.url
                    title = entry.name
                },
                destination,
            ).map(::fileKey).toSet()
            groups.store.setKeys(destination, current + chosen)
        }
        val name = "webview_anime_unassigned_$family"
        preferences.edit().putStringSet(name, stringSet(name).filterNot { it.substringBefore('\t') in chosen }.toSet()).apply()
        restoreDissolvedGroups()
        refreshReleased()
        cachedAnimes = null
    }

    // Los episodios sin asignar de cada división que siga existiendo
    private fun unassignedList(entries: List<MediaFirePreferences.Entry>): List<WebAnimeEditor.Hidden> = entries
        .mapNotNull { entry -> GroupRef.idOf(entry.url)?.let { id -> groups.store.family(id)?.let { it to entry } } }
        .groupBy({ it.first }, { it.second })
        .flatMap { (family, parts) ->
            val base = parts.first().name
            val spare = generateSequence(1) { it + 1 }
                .map { if (it == 1) "$base sobrante" else "$base sobrante $it" }
                .first { name -> parts.none { it.name == name } }
            val targets = parts.map {
                WebAnimeEditor.Target(GroupRef.idOf(it.url).orEmpty(), customName(animeId(it.url)) ?: it.name)
            } + WebAnimeEditor.Target("nuevo", "Nuevo: $spare")
            stringSet("webview_anime_unassigned_$family").map {
                val key = it.substringBefore('\t')
                WebAnimeEditor.Hidden("ep:$family:$key", it.substringAfter('\t'), "Sin asignar de $base", targets = targets, group = family)
            }.sortedBy { it.title }
        }

    private fun restoreItems(keys: List<String>) {
        setHiddenFolders(hiddenFolders() - keys.toSet())
        keys.filter { it.startsWith("id:") }.forEach { HiddenIds.unhide(preferences, it.removePrefix("id:")) }
        val stillTrashed = trashedFolders().mapNotNull { url -> GroupRef.idOf(url)?.let(groups.store::family) }.toSet()
        val restored = keys.mapNotNull { url -> GroupRef.idOf(url)?.let(groups.store::family) }.toSet() - stillTrashed
        preferences.edit().putStringSet("webview_anime_loose", stringSet("webview_anime_loose") - restored).apply()
        refreshReleased()
        cachedAnimes = null
    }

    private fun hiddenList(): List<WebAnimeEditor.Hidden> {
        val entries = MediaFirePreferences.getEntries(preferences)
        val trashed = entries.filter { it.url in hiddenFolders() }.map { entry ->
            if (entry.url in stringSet("webview_anime_concealed")) {
                return@map WebAnimeEditor.Hidden(entry.url, entry.name, "Oculto", emptyList())
            }
            val derived = derivedFrom(entry, entries).map { it.name }
            val group = GroupRef.idOf(entry.url) != null
            val warning = listOfNotNull(
                "Se borra: ${entry.name}",
                derived.takeIf { it.isNotEmpty() }?.let { "Salió de ella y también se borra: ${it.joinToString(", ")}" },
                "Vuelve lo que había antes de agrupar".takeIf { group },
            )
            WebAnimeEditor.Hidden(entry.url, entry.name, if (group) "Grupo" else "Enlace", warning)
        }
        val animes = HiddenIds.all(preferences).map { id ->
            val name = preferences.getString("mediafire_shown_$id", null) ?: MediaFirePreferences.animeName(preferences, id) ?: "ID=$id"
            val root = MediaFirePreferences.animeRoot(preferences, id)
            val folder = entries.firstOrNull { linkKey(it.url) == root }?.name
            WebAnimeEditor.Hidden("id:$id", name, folder?.let { "Anime de $it" } ?: "Anime")
        }
        return trashed + animes.sortedBy { it.title.lowercase() } + unassignedList(entries)
    }

    // Sin lo que ya se sacó a un grupo o se extrajo, para no contarlo dos veces
    private fun ownAnimes(animes: List<MediaFirePreferences.CachedAnime>): List<MediaFirePreferences.CachedAnime> {
        val grouped = groupedKeys(MediaFirePreferences.getEntries(preferences).filterNot { it.url in hiddenFolders() })
        val extracted = savedFileKeys()
        return animes.filterNot {
            val anime = SAnime.create().apply { url = it.url }
            isHidden(anime) || isGrouped(anime, grouped) || (parseAnimeUrl(it.url) as? AnimeUrlRef.ExpandedFile)?.quickkey in extracted
        }
    }

    // Un anime de dentro de una carpeta: sus episodios se cuentan solo al desplegarlo
    private fun childSaved(entry: MediaFirePreferences.Entry, item: MediaFirePreferences.CachedAnime): WebAnimeEditor.Saved {
        val anime = SAnime.create().apply {
            url = item.url
            title = item.title
        }
        val id = animeId(item.url)
        val name = preferences.getString("mediafire_shown_$id", null) ?: customName(id) ?: item.title
        val one = listOf(item)
        return WebAnimeEditor.Saved(
            "${entry.url}#${item.url}",
            name,
            if (parseAnimeUrl(item.url) is AnimeUrlRef.ExpandedFile) "Archivo" else "Carpeta",
            savedIds(one) + savedState(entry, one),
            { savedDetails(entry, one) },
            { listOfNotNull(editorLink(siteUrl(anime))) },
            entry.url,
        )
    }

    private fun childKey(url: String): String? = when (val ref = parseAnimeUrl(url)) {
        is AnimeUrlRef.ExpandedFile -> ref.quickkey
        is AnimeUrlRef.ExpandedFolder -> ref.key
        else -> null
    }

    // Un extraído puede venir de una subcarpeta: se busca entonces el guardado que la contiene
    private fun parentOf(key: String, parents: Map<String, String>, entries: List<MediaFirePreferences.Entry>): String? {
        parents[key]?.let { return it }
        val folder = preferences.getString("webview_anime_from_$key", null) ?: return null
        return entries.firstOrNull { linkKey(it.url) == folder }?.url ?: parents[folder]
    }

    private fun savedIds(animes: List<MediaFirePreferences.CachedAnime>): List<String> {
        val single = animes.singleOrNull() ?: return animes.map { "${it.title} · ID=${animeId(it.url)}" }
        val name = customName(animeId(single.url))?.let { "Nombre puesto a mano: $it" }
        return listOfNotNull("ID=${animeId(single.url)}", name)
    }

    private fun savedState(entry: MediaFirePreferences.Entry, animes: List<MediaFirePreferences.CachedAnime>): String {
        val (mal, status) = animes.singleOrNull()?.let { infoFor(entry, it.url) } ?: (entry.mal to entry.status)
        val code = when (animes.singleOrNull()?.let { pageStatus(animeId(it.url)) } ?: status) {
            SAnime.ONGOING -> "::e"
            SAnime.COMPLETED -> "::c"
            else -> null
        }
        return "Estado: " + listOfNotNull(mal?.toSuffix(), code).joinToString(" ").ifEmpty { "sin datos" }
    }

    private fun savedLinks(entry: MediaFirePreferences.Entry, group: String?): List<WebAnimeEditor.Link> {
        val urls = group?.let { groups.store.links(it) } ?: listOf(entry.url)
        return urls.mapNotNull { editorLink(it) }
    }

    private fun savedDetails(entry: MediaFirePreferences.Entry, known: List<MediaFirePreferences.CachedAnime>): List<String> {
        if (known.size > 1) return listOf("Contiene ${ownAnimes(known).size} animes")
        val all = known.ifEmpty { listAnimes(entry).orEmpty() }
        val animes = ownAnimes(all)
        var total = 0
        var hidden = 0
        animes.forEach { item ->
            val anime = SAnime.create().apply {
                url = item.url
                title = item.title
            }
            val skipped = hiddenEpisodes(anime)
            val keys = listEpisodes(anime).map(::fileKey).filterNot { it in takenBy(anime) }
            total += keys.size
            hidden += keys.count { it in skipped }
        }
        // Un fallo no debe reemplazar lo que ya se había visto
        check(total > 0 || animes.size < all.size) { "puede estar caído" }
        val ids = if (known.isEmpty()) savedIds(animes) else emptyList()
        return ids + "Episodios: $total · Ocultos: $hidden"
    }

    // Los episodios de la app, incluidos los ocultos, repartidos entre los enlaces que los aportan
    private fun editorLinks(anime: SAnime): List<WebAnimeEditor.Link> {
        val hidden = hiddenEpisodes(anime)
        val episodes = listEpisodes(anime).asReversed()
        fun rows(list: List<SEpisode>) = list.map {
            WebAnimeEditor.Episode(it.name, fileKey(it), fileKey(it) !in hidden)
        }
        val ref = parseAnimeUrl(anime.url)
        if (ref !is AnimeUrlRef.Group) return listOfNotNull(editorLink(siteUrl(anime), rows(episodes)))
        // El listado de arriba ya anotó de qué enlace sale cada archivo
        val bySource = episodes.groupBy { groups.sourceOf(fileKey(it)) }
        val isPart = groups.store.isPart(ref.id)
        return groups.store.links(ref.id).mapNotNull { url ->
            val own = bySource[url].orEmpty()
            if (isPart && own.isEmpty()) null else editorLink(url, rows(own))
        }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) applyDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    // La descripción y el estado se reconstruyen siempre desde las preferencias,
    // para reflejar cambios hechos en Ajustes. Aquí es donde se consulta MyAnimeList.
    private suspend fun applyDetails(anime: SAnime): SAnime = withContext(Dispatchers.IO) {
        val animeUrl = anime.url
        val id = animeId(animeUrl)

        if (parseAnimeUrl(animeUrl) is AnimeUrlRef.Missing) {
            return@withContext anime.apply { description = "$missingText\n\n" + deleteHint(id) }
        }

        // Sin saber de qué enlace viene, se deja como está.
        val entry = entryFor(animeUrl) ?: return@withContext anime
        val name = customName(id) ?: MediaFirePreferences.animeName(preferences, id) ?: anime.title
        val (ref, manualStatus) = infoFor(entry, animeUrl)

        anime.apply {
            // Se limpia lo que MAL haya puesto antes; si sigue habiendo MAL, se vuelve a aplicar.
            title = name
            val withoutMal = pageStatus(id) != null
            genre = "".takeIf { withoutMal }
            author = "".takeIf { withoutMal }
            artist = fansubFor(entry, animeUrl)
            status = pageStatus(id) ?: manualStatus
            ownCover(animeUrl)?.let { thumbnail_url = it }
            description = plainDescription(entry, animeUrl)

            if (ref != null) {
                val resolution = malClient.resolve(ref, nestedSearchName(name, entry.name))
                description = malResolutionDescription(resolution, ref, name, id, true)
                (resolution as? MalResolution.Matched)?.mal?.let { mal ->
                    applyMalMetadata(this, mal)
                    title = mal.title
                    status = pageStatus(id) ?: resolveStatus(mal, manualStatus)
                }
            }
        }
    }

    // ── Episodios ─────────────────────────────────────────────────────────────

    /** Nombre según MAL para el único archivo sin clasificar de la entrada; null si no aplica. */
    private fun unknownLabel(anime: SAnime, displays: List<FilenameUtils.EpisodeDisplay>): String? {
        if (showFilename || displays.count { it.isUnknown } != 1) return null
        val entry = entryFor(anime.url) ?: return null
        val ref = infoFor(entry, anime.url).first ?: return null
        val name = MediaFirePreferences.animeName(preferences, animeId(anime.url)) ?: anime.title
        val resolution = malClient.resolve(ref, nestedSearchName(name, entry.name))
        return malEpisodeLabel((resolution as? MalResolution.Matched)?.mal)
    }

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> = withContext(Dispatchers.IO) {
        val hidden = hiddenEpisodes(anime) + takenBy(anime)
        listEpisodes(anime).filterNot { fileKey(it) in hidden }
    }

    // Un archivo suelto no viene en ningún listado: su fecha se pide una vez y se guarda
    private fun fileCreated(quickkey: String): String {
        val key = "mediafire_cache_created_$quickkey"
        preferences.getString(key, null)?.let { return it }
        return extractor.fetchFileCreated(quickkey).also {
            if (it.isNotEmpty()) preferences.edit().putString(key, it).apply()
        }
    }

    private fun uploadDate(created: String): Long = runCatching { dateFormat.parse(created)?.time ?: 0L }.getOrDefault(0L)

    // Bloqueante (consulta MediaFire): se llama desde Dispatchers.IO.
    private fun listEpisodes(anime: SAnime): List<SEpisode> {
        val ref = parseAnimeUrl(anime.url)

        // Entrada de error — sin episodios
        if (ref is AnimeUrlRef.Missing) return emptyList()

        // Archivo único: FilenameUtils solo resuelve el nombre a mostrar;
        // episode_number queda fijo en 1f.
        if (ref is AnimeUrlRef.ExpandedFile) {
            val display = FilenameUtils.buildEpisodeDisplay(ref.filename, showFilename)
            return listOf(
                SEpisode.create().apply {
                    this.url = "file::${ref.quickkey}::${ref.filename}"
                    name = unknownLabel(anime, listOf(display)) ?: display.name
                    episode_number = 1f
                    date_upload = uploadDate(fileCreated(ref.quickkey))
                },
            )
        }

        if (ref is AnimeUrlRef.RootFile) {
            val link = extractor.parseLink(ref.entryUrl) as? MediaFireLink.File ?: return emptyList()
            val filename = resolveFileName(link.quickkey, link.filename)
            val display = FilenameUtils.buildEpisodeDisplay(filename, showFilename)
            return listOf(
                SEpisode.create().apply {
                    this.url = "file::${link.quickkey}::$filename"
                    name = unknownLabel(anime, listOf(display)) ?: display.name
                    episode_number = 1f
                    date_upload = uploadDate(fileCreated(link.quickkey))
                },
            )
        }

        if (ref is AnimeUrlRef.Group) return listGroupEpisodes(anime, ref.id)

        val key = when (ref) {
            is AnimeUrlRef.RootFolder -> (extractor.parseLink(ref.entryUrl) as? MediaFireLink.Folder)?.key
            is AnimeUrlRef.ExpandedFolder -> ref.key
            else -> null
        } ?: return emptyList()

        val extracted = savedFileKeys()
        val videoFiles: List<MediaFireFolderEntry> = extractor.listFiles(key)
            .filter { isVideo(it.filename) && it.quickkey !in extracted }

        val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(videoFiles, { it.filename }, showFilename)
        val label = unknownLabel(anime, sorted.map { it.display })
        return sorted
            .map { seasoned ->
                SEpisode.create().apply {
                    this.url = "file::${seasoned.item.quickkey}::${seasoned.item.filename}"
                    name = label?.takeIf { seasoned.display.isUnknown } ?: seasoned.display.name
                    episode_number = seasoned.display.episodeNumber
                    date_upload = runCatching {
                        dateFormat.parse(seasoned.item.created)?.time ?: 0L
                    }.getOrElse { 0L }
                }
            }
    }

    /** Episodios de todos los enlaces juntos; cada uno muestra su fansub. */
    private fun listGroupEpisodes(anime: SAnime, id: String): List<SEpisode> {
        val forced = entryFor(anime.url)
            ?.let { MediaFirePreferences.manualFansub(preferences, animeId(anime.url)) ?: it.fansub }
            ?.ifBlank { null }
        val extracted = savedFileKeys()
        val files = groups.files(id).filterNot { it.file.quickkey in extracted }
        val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(files, { it.file.filename }, showFilename)
        val range = groups.store.range(id)
        // OVAs, especiales y archivos sin número quedan en la primera parte.
        val chosen = groups.store.keys(id)
        val visible = if (chosen != null) {
            sorted.filter { it.item.file.quickkey in chosen }
        } else if (range == null) {
            sorted
        } else {
            sorted.filter {
                if (isNumbered(it.item.file.filename)) it.display.episodeNumber.toInt() in range else range.first <= 1 && range.last >= 1
            }
        }
        // Una parte armada a mano también empieza a numerar en 1
        val first = visible.filter { isNumbered(it.item.file.filename) }.minOfOrNull { it.display.episodeNumber.toInt() }
        val offset = when {
            chosen != null -> (first ?: 1) - 1
            range == null -> 0
            range.last == 0 -> -1
            else -> (range.first - 1).coerceAtLeast(0)
        }
        val label = unknownLabel(anime, visible.map { it.display })
        return visible.map { seasoned ->
            val file = seasoned.item.file
            val shift = if (isNumbered(file.filename)) offset else 0
            val number = seasoned.display.episodeNumber - shift
            SEpisode.create().apply {
                url = "file::${file.quickkey}::${file.filename}"
                name = label?.takeIf { seasoned.display.isUnknown } ?: renumber(seasoned.display.name, shift)
                episode_number = number
                scanlator = forced ?: seasoned.item.fansub
                date_upload = uploadDate(file.created.ifEmpty { fileCreated(file.quickkey) })
            }
        }
    }

    private fun isNumbered(filename: String) = FilenameUtils.detectCategory(filename) == FilenameUtils.EpisodeCategory.EPISODE

    /** "Episodio 13" pasa a "Episodio 1" en la segunda parte; otros nombres no cambian. */
    private fun renumber(name: String, shift: Int): String = if (shift == 0) {
        name
    } else {
        episodeLabel.replace(name) { "Episodio ${it.groupValues[1].toInt() - shift}" }
    }

    // ── Hosters ───────────────────────────────────────────────────────────────

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("::")
        val quickkey = parts[1]
        val filename = parts[2]
        return withContext(Dispatchers.IO) { extractor.videoFromFile(quickkey, filename).toHosterList() }
    }

    private val showFilename: Boolean
        get() = MediaFirePreferences.showFilename(preferences)

    // ── Preferencias ──────────────────────────────────────────────────────────

    /**
     * Botón de acción en Ajustes. Este proyecto no ofrece la clase Preference simple,
     * así que se usa un interruptor que ejecuta la acción al pulsarlo y rechaza el
     * cambio (devuelve false) para quedarse siempre apagado. No pide confirmación:
     * se usa solo para acciones inofensivas (recargar cachés).
     */
    private fun actionPreference(
        screen: PreferenceScreen,
        prefKey: String,
        prefTitle: String,
        prefSummary: String,
        toastText: String,
        action: () -> Unit,
    ): SwitchPreferenceCompat = SwitchPreferenceCompat(screen.context).apply {
        key = prefKey
        title = prefTitle
        summary = prefSummary
        setDefaultValue(false)
        setOnPreferenceChangeListener { _, _ ->
            action()
            Toast.makeText(screen.context, toastText, Toast.LENGTH_SHORT).show()
            false
        }
    }

    // Actualiza la lista de "Restaurar animes ocultos" mientras Ajustes está abierto.
    private var refreshHidden: () -> Unit = {}

    private fun isHidden(anime: SAnime): Boolean = HiddenIds.contains(preferences, animeId(anime.url))

    /** Si el ID es de un anime dentro de un enlace, lo oculta en vez de borrar el enlace completo. */
    private fun hideNested(input: String): Boolean {
        val id = parseEntryId(input) ?: return false
        val root = MediaFirePreferences.animeRoot(preferences, id) ?: return false
        // Un grupo nunca se oculta: se borra su línea para deshacerlo.
        if (GroupRef.idOf(root) != null) {
            HiddenIds.unhide(preferences, id)
            return false
        }
        if (id in listOf(savedEntryId("folder::$root"), savedEntryId("file::$root"), savedEntryId("missing::$root"))) return false
        HiddenIds.hide(preferences, id)
        refreshHidden()
        return true
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = MediaFirePreferences.PREF_SHOW_FILENAME
            title = "Mostrar nombre del archivo"
            summary = "Activado: muestra el nombre real del archivo.\nDesactivado: muestra \"Episodio 1\", \"Episodio 2\"…"
            setDefaultValue(false)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = WEB_EDITOR_KEY
            title = "Ajustes avanzados vía WebView"
            summary = "Activado: \"Abrir en WebView\" muestra la página de edición en vez de MediaFire."
            setDefaultValue(false)
        }.also(screen::addPreference)

        val folderListPref = EditTextPreference(screen.context).apply {
            key = MediaFirePreferences.PREF_KEY
            title = "Enlaces guardados"
            summary = "Toca para editar tus enlaces guardados"
            dialogTitle = "Enlaces guardados"
            setDialogMessage(
                "Una entrada por línea.\n\nEjemplo:\nNombre::URL de MediaFire\n\n" +
                    "Al final puedes agregar ::mal o ::mal=12345 (MyAnimeList), ::e, ::c o ::d (estado) y ::fs=Fansub.\n" +
                    "Ejemplo: Mi anime::https://www.mediafire.com/folder/abc123::c\n\n" +
                    "El catálogo se guarda y las carpetas en emisión se revisan de fondo; si una completada cambia, " +
                    "usa \"Refrescar enlaces guardados\".\n\n" +
                    "Para eliminar una entrada, borra la línea completa.\n\n" +
                    "Una línea con grupo=ID es una agrupación: al borrarla se deshace y vuelven los enlaces que ya tenías guardados.\n\n" +
                    "Para ver los cambios reflejados en el catálogo, cierra y vuelve a abrir la extensión.",
            )
            setDefaultValue("")
            setOnPreferenceChangeListener { _, _ ->
                cachedAnimes = null
                true
            }
        }.also(screen::addPreference)

        lateinit var infoEditPref: EditTextPreference
        infoEditPref = EditTextPreference(screen.context).apply {
            key = MediaFirePreferences.PREF_INFO_INPUT_KEY
            title = MAL_INFO_SETTING
            summary = "Usa el ID del anime para elegir su ficha de MyAnimeList, su estado o su fansub"
            dialogTitle = MAL_INFO_SETTING
            setDialogMessage(
                "Una línea por anime, con el ID que aparece en su descripción:\n\n" +
                    "ID=a3f9c2b1::mal -- busca en MyAnimeList con su nombre\n" +
                    "ID=a3f9c2b1::mal=12345 -- anime exacto\n" +
                    "ID=a3f9c2b1::e o ::c -- estado manual, sin MyAnimeList\n" +
                    "ID=a3f9c2b1::d -- quita la info\n" +
                    "ID=a3f9c2b1::fs=Nombre -- fansub (::fs= vacío vuelve a detectarlo)",
            )
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                var applied = 0
                (newValue as String).lines().forEach { line ->
                    val (rest, fansub) = FansubUtils.splitManual(line.trim())
                    val id = parseEntryId(parseLineSuffixes(rest).body) ?: return@forEach
                    val edits = parseInfoEdits(rest)
                    if (edits.isNotEmpty()) MediaFirePreferences.saveInfoEdits(preferences, edits)
                    if (fansub != null) MediaFirePreferences.setManualFansub(preferences, id, fansub)
                    // ::d sin ::fs también quita el fansub escrito a mano.
                    if (fansub == null && edits.any { it.override.isReset }) MediaFirePreferences.setManualFansub(preferences, id, null)
                    if (fansub != null || edits.isNotEmpty()) applied++
                }
                val message = if (applied == 0) {
                    "No encontré líneas válidas. Usa ID=...::mal, ID=...::c o ID=...::fs=Nombre"
                } else {
                    cachedAnimes = null
                    "Info aplicada: $applied"
                }
                Toast.makeText(screen.context, message, Toast.LENGTH_LONG).show()
                android.os.Handler(android.os.Looper.getMainLooper()).post { infoEditPref.text = "" }
                true
            }
        }
        screen.addPreference(infoEditPref)

        lateinit var removeEntryPref: EditTextPreference
        removeEntryPref = EditTextPreference(screen.context).apply {
            key = MediaFirePreferences.REMOVE_ENTRY_KEY
            title = REMOVE_ENTRY_SETTING
            summary = "Pega aquí el ID (ID=...) que aparece en la descripción del anime"
            dialogTitle = REMOVE_ENTRY_SETTING
            setDialogMessage(
                "Pega el ID que aparece en la descripción del anime.\n\n" +
                    "Si el anime viene de una carpeta con subcarpetas, se oculta solo ese. Para quitar todo el enlace, borra su línea en Enlaces guardados.",
            )
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                val input = (newValue as String).trim()
                val lineToRemove = savedFileUrl(input) ?: input
                if (hideNested(lineToRemove)) {
                    cachedAnimes = null
                    Toast.makeText(screen.context, "Anime oculto; el enlace se mantiene", Toast.LENGTH_LONG).show()
                    android.os.Handler(android.os.Looper.getMainLooper()).post { removeEntryPref.text = "" }
                } else if (lineToRemove.isNotBlank()) {
                    MediaFirePreferences.removeEntryByLine(preferences, lineToRemove, ::linkKey)
                    restoreDissolvedGroups()
                    val updated = preferences.getString(MediaFirePreferences.PREF_KEY, "").orEmpty()
                    cachedAnimes = null
                    folderListPref.text = updated

                    preferences.edit().putString(MediaFirePreferences.REMOVE_ENTRY_KEY, "").commit()
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        removeEntryPref.text = ""
                    }
                }
                true
            }
        }
        screen.addPreference(removeEntryPref)

        val restorePref = MultiSelectListPreference(screen.context).apply {
            key = "mediafire_restore_hidden"
            title = "Restaurar animes ocultos"
            dialogTitle = "Marca los que quieres mostrar"
            setDefaultValue(emptySet<String>())
        }

        fun fillHidden() {
            val hidden = HiddenIds.all(preferences)
                .map { id ->
                    val name = preferences.getString("mediafire_shown_$id", null)
                        ?: MediaFirePreferences.animeName(preferences, id)
                        ?: "Sin nombre"
                    id to "$name  ($id)"
                }
                .sortedBy { it.second.lowercase() }
            restorePref.entries = hidden.map { it.second }.toTypedArray()
            restorePref.entryValues = hidden.map { it.first }.toTypedArray()
            restorePref.values = emptySet()
            restorePref.isEnabled = hidden.isNotEmpty()
            restorePref.summary = if (hidden.isEmpty()) "No hay animes ocultos" else "Ocultos: ${hidden.size}"
        }

        restorePref.setOnPreferenceChangeListener { _, newValue ->
            val selected = (newValue as Set<*>).filterIsInstance<String>()
            selected.forEach { HiddenIds.unhide(preferences, it) }
            if (selected.isNotEmpty()) {
                cachedAnimes = null
                Toast.makeText(screen.context, "Restaurados: ${selected.size}", Toast.LENGTH_LONG).show()
                android.os.Handler(android.os.Looper.getMainLooper()).post { fillHidden() }
            }
            false
        }
        refreshHidden = ::fillHidden
        fillHidden()
        screen.addPreference(restorePref)

        screen.addMalClientIdPreference(preferences)

        screen.addPreference(
            actionPreference(
                screen = screen,
                prefKey = "mediafire_refresh_saved_links",
                prefTitle = "Refrescar enlaces guardados",
                prefSummary = "El catálogo abre desde lo guardado y busca cambios de fondo. " +
                    "Esto fuerza una nueva lectura de todo.",
                toastText = "Los enlaces se actualizarán al abrir el catálogo",
            ) {
                MediaFirePreferences.clearCatalogCache(preferences)
                cachedAnimes = null
            },
        )
    }
}
