package eu.kanade.tachiyomi.animeextension.all.mediafire

import android.content.SharedPreferences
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
import aniyomi.lib.mediafireextractor.MediaFireExtractor
import aniyomi.lib.mediafireextractor.MediaFireFolderEntry
import aniyomi.lib.mediafireextractor.MediaFireLink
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
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class MediaFireSrc :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private var cachedAnimes: List<SAnime>? = null

    private val browserHeaders by lazy {
        headers.newBuilder()
            .set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
            .set("Referer", "$baseUrl/")
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .set("Accept-Language", "en-US,en;q=0.5")
            .build()
    }

    private val extractor by lazy { MediaFireExtractor(client, browserHeaders, baseUrl) }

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

    // ── Expansión recursiva ───────────────────────────────────────────────────

    private val missingText = "Esta carpeta fue eliminada o el link ya no es válido."

    private fun linkKey(url: String): String? = when (val link = extractor.parseLink(url)) {
        is MediaFireLink.File -> link.quickkey
        is MediaFireLink.Folder -> link.key
        null -> null
    }

    // El ID sale del tipo y la clave de MediaFire, sin el nombre: renombrar no lo cambia.
    private fun animeId(url: String): String = savedEntryId(
        when (val ref = parseAnimeUrl(url)) {
            is AnimeUrlRef.Missing -> "missing::${linkKey(ref.entryUrl)}"
            is AnimeUrlRef.RootFile -> "file::${linkKey(ref.entryUrl)}"
            is AnimeUrlRef.RootFolder -> "folder::${linkKey(ref.entryUrl)}"
            is AnimeUrlRef.ExpandedFile -> "file::${ref.quickkey}"
            is AnimeUrlRef.ExpandedFolder -> "folder::${ref.key}"
        },
    )

    /** true si el anime representa el enlace completo y no una parte de él. */
    private fun isWholeLink(entry: MediaFirePreferences.Entry, url: String): Boolean = when (val ref = parseAnimeUrl(url)) {
        is AnimeUrlRef.RootFile, is AnimeUrlRef.RootFolder -> true
        is AnimeUrlRef.ExpandedFolder -> ref.key == linkKey(entry.url)
        else -> false
    }

    /** Estado manual y referencia de MAL de un anime: lo escrito por su ID manda sobre la línea del enlace. */
    private fun infoFor(entry: MediaFirePreferences.Entry, url: String): Pair<MalRef?, Int> {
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
            else -> null
        }
        return MediaFirePreferences.getEntries(preferences).firstOrNull { linkKey(it.url) == rootKey }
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
        val mal = ref?.let { malClient.peek(it, nestedSearchName(item.title, entry.name)) }
        url = item.url
        title = mal?.title ?: item.title
        preferences.edit().putString("mediafire_shown_${animeId(item.url)}", title).apply()
        thumbnail_url = mal?.picture ?: ownCover(item.url)
        artist = fansubFor(entry, item.url)
        status = resolveStatus(mal, manualStatus)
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
    private fun listAnimes(entry: MediaFirePreferences.Entry, link: MediaFireLink): List<MediaFirePreferences.CachedAnime>? = when (link) {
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

    /**
     * Las carpetas completadas (a mano o según MyAnimeList) se guardan en disco y no se
     * vuelven a pedir; las demás se leen una vez por sesión.
     */
    private fun buildEntryAnimes(entries: List<MediaFirePreferences.Entry>): List<SAnime> {
        val diskCache = MediaFirePreferences.readCompletedCache(preferences)
        val newDiskCache = mutableMapOf<String, List<MediaFirePreferences.CachedAnime>>()
        val results = mutableListOf<SAnime>()

        entries.forEach { entry ->
            val link = extractor.parseLink(entry.url) ?: return@forEach
            // El nombre forma parte de la clave porque define los títulos ("Nombre - Subcarpeta").
            val cacheKey = "${linkKey(entry.url)}::${entry.name}"

            val cached = diskCache[cacheKey]?.takeIf { list -> list.all { toSAnime(entry, it).status == SAnime.COMPLETED } }
            val items = cached ?: listAnimes(entry, link)
            if (items == null) {
                // Una carpeta caída nunca se guarda en disco.
                results += missingAnime(entry)
                return@forEach
            }

            val animes = items.map { toSAnime(entry, it) }
            results += animes
            if (animes.isNotEmpty() && animes.all { it.status == SAnime.COMPLETED }) newDiskCache[cacheKey] = items
        }

        // Poda: solo quedan en disco las carpetas que siguen guardadas y completadas.
        if (newDiskCache != diskCache) MediaFirePreferences.writeCompletedCache(preferences, newDiskCache)
        return results.filterNot(::isHidden)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        cachedAnimes?.let { return AnimesPage(it, false) }

        // El extractor es bloqueante (lista carpetas y archivos): se ejecuta en IO.
        val animes = withContext(Dispatchers.IO) { buildEntryAnimes(MediaFirePreferences.getEntries(preferences)) }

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
        // Al final de la URL se acepta ::mal, ::mal=ID, ::fs=Nombre y ::e / ::c / ::d.
        val (urlText, urlFansub) = FansubUtils.splitManual(urlFilter?.state.orEmpty())
        val suffixes = parseLineSuffixes(urlText)
        val rawUrl = suffixes.body

        if (rawUrl.isNotBlank()) {
            val link = extractor.parseLink(rawUrl)
                ?: throw Exception("URL de MediaFire inválida")

            // Evita guardar la misma URL dos veces con nombres distintos.
            MediaFirePreferences.findByUrl(preferences, rawUrl)?.let { existing ->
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

            val manualStatus = suffixes.statusCode?.let { MediaFirePreferences.statusFromCode(it.toString()) }
                ?: statusFilter?.manualStatus
                ?: SAnime.UNKNOWN
            // "Automático" busca en MyAnimeList, salvo que haya un estado escrito a mano o falte el Client ID.
            val autoMal = MalRef.Auto.takeIf { suffixes.statusCode == null && statusFilter?.isAuto == true && malClient.isConfigured }
            val fansub = filters.firstInstanceOrNull<FansubFilter>()?.state?.replace(":", "")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: urlFansub?.ifBlank { null }
            val entry = MediaFirePreferences.Entry(resolvedName, rawUrl, manualStatus, suffixes.mal ?: autoMal, fansub)
            MediaFirePreferences.addEntry(preferences, entry)
            cachedAnimes = null

            val result = withContext(Dispatchers.IO) {
                listAnimes(entry, link)?.onEach { HiddenIds.unhide(preferences, animeId(it.url)) }?.onEach { preloadMal(entry, it) }?.map { toSAnime(entry, it) } ?: listOf(missingAnime(entry))
            }
            return AnimesPage(result, false)
        }

        val all = getPopularAnime(page)
        val results = if (query.isBlank()) {
            all.animes
        } else {
            val id = parseEntryId(query)
            val entries = MediaFirePreferences.getEntries(preferences).associateBy { linkKey(it.url) }
            all.animes.filter { anime ->
                val animeId = animeId(anime.url)
                val rootKey = MediaFirePreferences.animeRoot(preferences, animeId).orEmpty()
                // Título, nombre propio, nombre guardado del enlace, nombre en MediaFire o ID.
                id == animeId || listOfNotNull(
                    anime.title,
                    MediaFirePreferences.animeName(preferences, animeId),
                    entries[rootKey]?.name,
                    preferences.getString(sourceNameKey(rootKey), null),
                ).any { it.contains(query, ignoreCase = true) }
            }
        }
        return AnimesPage(results, false)
    }

    override fun getFilterList() = AnimeFilterList(
        InfoFilter("Pega una URL de carpeta o archivo MediaFire para agregarlo"),
        InfoFilter("Con \"Automático\" se busca en MyAnimeList (necesita el Client ID). Para un anime exacto agrega ::mal=ID al final de la URL"),
        SeparatorFilter(),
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
    }

    private fun parseAnimeUrl(url: String): AnimeUrlRef = when {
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
    override fun getAnimeUrl(anime: SAnime): String = when (val ref = parseAnimeUrl(anime.url)) {
        is AnimeUrlRef.Missing -> baseUrl
        is AnimeUrlRef.RootFile -> ref.entryUrl
        is AnimeUrlRef.RootFolder -> ref.entryUrl
        is AnimeUrlRef.ExpandedFile -> "$baseUrl/file/${ref.quickkey}"
        is AnimeUrlRef.ExpandedFolder -> "$baseUrl/folder/${ref.key}"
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
        val name = MediaFirePreferences.animeName(preferences, id) ?: anime.title
        val (ref, manualStatus) = infoFor(entry, animeUrl)

        anime.apply {
            // Se limpia lo que MAL haya puesto antes; si sigue habiendo MAL, se vuelve a aplicar.
            title = name
            genre = null
            author = null
            artist = fansubFor(entry, animeUrl)
            status = manualStatus
            ownCover(animeUrl)?.let { thumbnail_url = it }
            description = plainDescription(entry, animeUrl)

            if (ref != null) {
                val resolution = malClient.resolve(ref, nestedSearchName(name, entry.name))
                description = malResolutionDescription(resolution, ref, name, id, true)
                (resolution as? MalResolution.Matched)?.mal?.let { mal ->
                    applyMalMetadata(this, mal)
                    title = mal.title
                    status = resolveStatus(mal, manualStatus)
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

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> = withContext(Dispatchers.IO) { listEpisodes(anime) }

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
                    date_upload = 0L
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
                    date_upload = 0L
                },
            )
        }

        val key = when (ref) {
            is AnimeUrlRef.RootFolder -> (extractor.parseLink(ref.entryUrl) as? MediaFireLink.Folder)?.key
            is AnimeUrlRef.ExpandedFolder -> ref.key
            else -> null
        } ?: return emptyList()

        val videoFiles: List<MediaFireFolderEntry> = extractor.listFiles(key).filter { isVideo(it.filename) }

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

        val folderListPref = EditTextPreference(screen.context).apply {
            key = MediaFirePreferences.PREF_KEY
            title = "Enlaces guardados"
            summary = "Toca para editar tus enlaces guardados"
            dialogTitle = "Enlaces guardados"
            setDialogMessage(
                "Una entrada por línea.\n\nEjemplo:\nNombre::URL de MediaFire\n\n" +
                    "Al final puedes agregar ::mal o ::mal=12345 (MyAnimeList), ::e, ::c o ::d (estado) y ::fs=Fansub.\n" +
                    "Ejemplo: Mi anime::https://www.mediafire.com/folder/abc123::c\n\n" +
                    "Las carpetas marcadas como completadas se leen una sola vez y se guardan; si una cambia " +
                    "o se elimina, usa \"Refrescar enlaces guardados\".\n\n" +
                    "Para eliminar una entrada, borra la línea completa.\n\n" +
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
                val lineToRemove = (newValue as String).trim()
                if (hideNested(lineToRemove)) {
                    cachedAnimes = null
                    Toast.makeText(screen.context, "Anime oculto; el enlace se mantiene", Toast.LENGTH_LONG).show()
                    android.os.Handler(android.os.Looper.getMainLooper()).post { removeEntryPref.text = "" }
                } else if (lineToRemove.isNotBlank()) {
                    val updated = MediaFirePreferences.removeEntryByLine(preferences, lineToRemove, ::linkKey)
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
                prefSummary = "Las carpetas en emisión o desconocidas se leen al abrir Anikku; las completadas " +
                    "se guardan. Esto fuerza una nueva lectura de todas, completadas incluidas.",
                toastText = "Los enlaces se actualizarán al abrir el catálogo",
            ) {
                MediaFirePreferences.clearCompletedCache(preferences)
                cachedAnimes = null
            },
        )
    }
}
