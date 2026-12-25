package eu.kanade.tachiyomi.animeextension.all.gofile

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
import aniyomi.lib.gofileextractor.GofileContent
import aniyomi.lib.gofileextractor.GofileExtractor
import aniyomi.lib.gofileextractor.GofileNode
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
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Source
abstract class GofileSrc :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences: SharedPreferences by getPreferencesLazy()

    private var cachedAnimes: List<SAnime>? = null

    private val extractor by lazy { GofileExtractor(client, headers, baseUrl) }

    // MyAnimeList: el Client ID se comparte con las demás extensiones que usan la lib.
    private val malClient by lazy { MalClient(client, { MalClientIdStore.read(preferences) }) }

    private fun shareUrl(id: String) = "$baseUrl/d/$id"

    private companion object {
        const val MAX_FOLDER_DEPTH = 10
    }

    // ── Formatos de SAnime.url ────────────────────────────────────────────────
    //  - "missing::<id>"                                          enlace eliminado, privado o inválido
    //  - "share::<id>"                                            raíz del enlace: un archivo, o una carpeta solo con videos
    //  - "folder::<id raíz>::<id carpeta>"                        subcarpeta hoja de un enlace
    //  - "single::<id raíz>::<id carpeta>::<id archivo>::<nombre>" video suelto dentro de una carpeta con subcarpetas
    //
    // Formato de SEpisode.url:
    //  - "file::<id carpeta>::<id archivo>::<nombre>"
    //    (si el enlace es un archivo suelto, la carpeta y el archivo tienen el mismo id)

    private fun rootIdFromAnimeUrl(url: String): String = url.substringAfter("::").substringBefore("::")

    private fun isMissing(url: String): Boolean = url.startsWith("missing::")

    private fun episodeUrl(parentId: String, fileId: String, filename: String) = "file::$parentId::$fileId::$filename"

    // ── Construcción de animes ────────────────────────────────────────────────

    private val missingText = "Este enlace fue eliminado, no es público, tiene contraseña o ya no es válido."

    // El ID sale de la URL interna, así que no cambia si cambia el nombre o el título.
    // En los videos sueltos se deja fuera el nombre del archivo, para que renombrarlo no cambie el ID.
    private fun animeId(url: String): String = savedEntryId(
        if (url.startsWith("single::")) url.split("::").take(4).joinToString("::") else url,
    )

    /** Estado manual y referencia de MAL de un anime: lo escrito por su ID manda sobre la línea del enlace. */
    private fun infoFor(entry: GofilePreferences.Entry?, url: String): Pair<MalRef?, Int> {
        val override = GofilePreferences.getInfoOverride(preferences, animeId(url))
        // Un ::mal=ID en la línea solo vale si el enlace es un único anime; ::mal (automático) vale para todos.
        val lineMal = entry?.mal?.takeIf { it == MalRef.Auto || url.startsWith("share::") }
        val status = override?.statusCode?.let { GofilePreferences.statusFromCode(it.toString()) }
            ?: entry?.status
            ?: SAnime.UNKNOWN
        return override.resolveMal(lineMal) to status
    }

    /** El fansub escrito por ID manda sobre el de la línea del enlace, y este sobre el detectado. */
    private fun fansubFor(entry: GofilePreferences.Entry?, url: String): String? {
        val id = animeId(url)
        val manual = GofilePreferences.manualFansub(preferences, id) ?: entry?.fansub
        return manual?.ifBlank { null } ?: GofilePreferences.detectedFansub(preferences, id)
    }

    private fun plainDescription(url: String): String = deleteHint(animeId(url)) +
        if (url.startsWith("share::")) "" else "\n\nAl eliminarlo se oculta solo este anime."

    // Nombre real del enlace en Gofile y si es un archivo suelto (la URL interna "share::" no lo dice).
    private fun sourceNameKey(rootId: String) = "gofile_source_name_$rootId"

    private fun fileLinkKey(rootId: String) = "gofile_file_link_$rootId"

    private fun ownCover(url: String): String? {
        val isFile = url.startsWith("single::") ||
            (url.startsWith("share::") && preferences.getBoolean(fileLinkKey(rootIdFromAnimeUrl(url)), false))
        return OwnCovers.url(if (isFile) CoverKind.FILE else CoverKind.FOLDER, CoverPalette.GOFILE)
    }

    private fun searchName(entry: GofilePreferences.Entry?, name: String): String = entry?.let { nestedSearchName(name, it.name) } ?: name

    /** Consulta MyAnimeList al agregar un enlace, para que el catálogo ya muestre portada, título y estado. */
    private fun preloadMal(entry: GofilePreferences.Entry, item: GofilePreferences.CachedAnime) {
        val ref = infoFor(entry, item.url).first ?: return
        malClient.resolve(ref, searchName(entry, item.title))
    }

    /** Portada, título y estado salen de la caché de MAL, sin pedir nada a la red. */
    private fun toSAnime(entry: GofilePreferences.Entry, item: GofilePreferences.CachedAnime): SAnime = SAnime.create().apply {
        val (ref, manualStatus) = infoFor(entry, item.url)
        val mal = ref?.let { malClient.peek(it, searchName(entry, item.title)) }
        GofilePreferences.rememberAnime(preferences, animeId(item.url), rootIdFromAnimeUrl(item.url), item.title)
        url = item.url
        GofilePreferences.rememberFansub(preferences, animeId(item.url), item.fansub)
        artist = fansubFor(entry, item.url)
        title = mal?.title ?: item.title
        preferences.edit().putString("gofile_shown_${animeId(item.url)}", title).apply()
        thumbnail_url = mal?.picture ?: ownCover(item.url)
        status = resolveStatus(mal, manualStatus)
        description = plainDescription(item.url)
    }

    private fun missingAnime(entry: GofilePreferences.Entry, id: String): SAnime = SAnime.create().apply {
        title = "❌ ${entry.name} (Enlace eliminado, privado o inválido)"
        thumbnail_url = "https://http.cat/404"
        url = "missing::$id"
        status = SAnime.UNKNOWN
        GofilePreferences.rememberAnime(preferences, animeId(url), id, entry.name)
        description = "$missingText\n\n" + deleteHint(animeId(url))
    }

    private fun folderUrl(rootId: String, folderId: String, depth: Int): String = if (depth == 0) "share::$rootId" else "folder::$rootId::$folderId"

    private fun singleUrl(rootId: String, parentId: String, file: GofileNode): String = "single::$rootId::$parentId::${file.id}::${file.name}"

    /**
     * Misma lógica que las extensiones de MediaFire y Drime:
     *  - Carpeta sin subcarpetas: un anime con sus videos como episodios.
     *  - Carpeta con subcarpetas: cada subcarpeta es un anime ("Padre - Subcarpeta")
     *    y cada video suelto de esa carpeta es un anime aparte.
     */
    private fun expandFolder(
        rootId: String,
        content: GofileContent,
        folderName: String,
        parentTitle: String,
        depth: Int = 0,
    ): List<GofilePreferences.CachedAnime> {
        if (depth > MAX_FOLDER_DEPTH) return emptyList()

        val subFolders = content.children.filter { it.isFolder }
        val videoFiles = content.children.filter { it.isVideo }
        val results = mutableListOf<GofilePreferences.CachedAnime>()

        if (subFolders.isEmpty()) {
            if (videoFiles.isNotEmpty()) {
                val displayTitle = if (parentTitle.isBlank()) folderName else "$parentTitle - $folderName"
                results += GofilePreferences.CachedAnime(
                    displayTitle,
                    folderUrl(rootId, content.root.id, depth),
                    FansubUtils.detect(videoFiles.map { it.name }),
                )
            }
        } else {
            videoFiles.forEach { file ->
                val baseName = file.name.substringBeforeLast('.')
                val displayTitle = if (parentTitle.isBlank()) baseName else "$parentTitle - $baseName"
                results += GofilePreferences.CachedAnime(
                    displayTitle,
                    singleUrl(rootId, content.root.id, file),
                    FansubUtils.detect(listOf(file.name)),
                )
            }

            subFolders.forEach { sub ->
                val subContent = extractor.fetchContent(sub.id) ?: return@forEach
                val subTitle = if (parentTitle.isBlank()) folderName else parentTitle
                results += expandFolder(rootId, subContent, sub.name, subTitle, depth + 1)
            }
        }

        return results
    }

    /** Animes (título propio y URL) que salen de un enlace. */
    private fun listAnimes(entry: GofilePreferences.Entry, id: String, content: GofileContent): List<GofilePreferences.CachedAnime> {
        preferences.edit()
            .putString(sourceNameKey(id), content.root.name)
            .putBoolean(fileLinkKey(id), !content.root.isFolder)
            .apply()
        return when {
            content.root.isFolder -> expandFolder(id, content, folderName = entry.name, parentTitle = "")
            content.root.isVideo -> listOf(GofilePreferences.CachedAnime(entry.name, "share::$id", FansubUtils.detect(listOf(content.root.name))))
            else -> emptyList()
        }
    }

    // ── Catálogo ──────────────────────────────────────────────────────────────

    /**
     * Los enlaces completados (a mano o según MyAnimeList) se guardan en disco y no se
     * vuelven a pedir; los demás se leen una vez por sesión.
     */
    private fun buildLinkAnimes(entries: List<GofilePreferences.Entry>): List<SAnime> {
        val diskCache = GofilePreferences.readPublicCache(preferences)
        val newDiskCache = mutableMapOf<String, List<GofilePreferences.CachedAnime>>()
        val results = mutableListOf<SAnime>()

        entries.forEach { entry ->
            val link = extractor.parseLink(entry.url) ?: return@forEach
            // El nombre forma parte de la clave porque define los títulos ("Nombre - Subcarpeta").
            val cacheKey = "${link.id}::${entry.name}"

            val cached = diskCache[cacheKey]?.takeIf { list -> list.all { toSAnime(entry, it).status == SAnime.COMPLETED } }
            val items = cached ?: run {
                val content = extractor.fetchContent(link.id)
                if (content == null) {
                    // Un enlace caído nunca se guarda en disco.
                    results += missingAnime(entry, link.id)
                    return@forEach
                }
                listAnimes(entry, link.id, content)
            }

            val animes = items.map { toSAnime(entry, it) }
            results += animes
            if (animes.isNotEmpty() && animes.all { it.status == SAnime.COMPLETED }) newDiskCache[cacheKey] = items
        }

        // Poda: solo quedan en disco los enlaces que siguen guardados y completados.
        if (newDiskCache != diskCache) GofilePreferences.writePublicCache(preferences, newDiskCache)
        return results.filterNot(::isHidden)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        cachedAnimes?.let { return AnimesPage(it, false) }

        val animes = buildLinkAnimes(GofilePreferences.getEntries(preferences))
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
        // Al final de la URL se acepta ::mal o ::mal=ID (y, si se quiere, ::e / ::c / ::d).
        val (urlText, urlFansub) = FansubUtils.splitManual(urlFilter?.state.orEmpty())
        val suffixes = parseLineSuffixes(urlText)
        val rawUrl = suffixes.body

        if (rawUrl.isNotBlank()) {
            val link = extractor.parseLink(rawUrl)
                ?: throw Exception("URL de Gofile inválida")

            // Evita guardar el mismo enlace dos veces con nombres distintos.
            GofilePreferences.findById(preferences, link.id)?.let { existing ->
                throw Exception("Este enlace ya está guardado como \"${existing.name}\"")
            }

            val content = extractor.fetchContent(link.id)
                ?: throw Exception("El enlace no existe, fue eliminado, no es público o requiere contraseña")

            val resolvedName = nameFilter?.state?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: if (content.root.isFolder) content.root.name else content.root.name.substringBeforeLast('.')

            val manualStatus = suffixes.statusCode?.let { GofilePreferences.statusFromCode(it.toString()) }
                ?: statusFilter?.manualStatus
                ?: SAnime.UNKNOWN
            // "Automático" busca en MyAnimeList, salvo que haya un estado escrito a mano o falte el Client ID.
            val autoMal = MalRef.Auto.takeIf { suffixes.statusCode == null && statusFilter?.isAuto == true && malClient.isConfigured }
            val fansub = filters.firstInstanceOrNull<FansubFilter>()?.state?.replace(":", "")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: urlFansub?.ifBlank { null }
            val entry = GofilePreferences.Entry(resolvedName, shareUrl(link.id), manualStatus, suffixes.mal ?: autoMal, fansub)

            // Se arman los animes antes de guardar: si no hay videos, no se guarda nada.
            val items = listAnimes(entry, link.id, content)
            if (items.isEmpty()) {
                throw Exception("No se encontraron videos en ese enlace")
            }

            GofilePreferences.addEntry(preferences, entry)
            cachedAnimes = null

            withContext(Dispatchers.IO) {
                items.forEach { HiddenIds.unhide(preferences, animeId(it.url)) }
                items.forEach { preloadMal(entry, it) }
            }
            return AnimesPage(items.map { toSAnime(entry, it) }, false)
        }

        val all = getPopularAnime(page)
        val results = if (query.isBlank()) {
            all.animes
        } else {
            val id = parseEntryId(query)
            all.animes.filter { anime ->
                val animeId = animeId(anime.url)
                val rootId = rootIdFromAnimeUrl(anime.url)
                // Título, nombre propio, nombre guardado del enlace, nombre en Gofile o ID.
                id == animeId || listOfNotNull(
                    anime.title,
                    GofilePreferences.animeName(preferences, animeId),
                    GofilePreferences.findById(preferences, rootId)?.name,
                    preferences.getString(sourceNameKey(rootId), null),
                ).any { it.contains(query, ignoreCase = true) }
            }
        }
        return AnimesPage(results, false)
    }

    override fun getFilterList() = AnimeFilterList(
        InfoFilter("Pega una URL de carpeta o archivo compartido de Gofile para agregarlo"),
        InfoFilter("Con \"Automático\" se busca en MyAnimeList (necesita el Client ID). Para un anime exacto agrega ::mal=ID al final de la URL"),
        SeparatorFilter(),
        UrlFilter(),
        NameFilter(),
        FansubFilter(),
        StatusFilter(),
        SeparatorFilter(),
        InfoFilter("Deja la URL vacía para buscar por nombre"),
    )

    // ── Detalles ──────────────────────────────────────────────────────────────

    // La url interna ("share::<id>...") no es una ruta del sitio: la del webview se arma
    // con el id de la carpeta o archivo raíz.
    override fun getAnimeUrl(anime: SAnime): String = shareUrl(rootIdFromAnimeUrl(anime.url))

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    // La descripción y el estado se reconstruyen siempre desde las preferencias,
    // para reflejar cambios hechos en Ajustes. Aquí es donde se consulta MyAnimeList.
    private suspend fun fetchDetails(anime: SAnime): SAnime = withContext(Dispatchers.IO) {
        val animeUrl = anime.url
        val id = animeId(animeUrl)

        if (isMissing(animeUrl)) {
            return@withContext anime.apply { description = "$missingText\n\n" + deleteHint(id) }
        }

        val entry = GofilePreferences.findById(preferences, rootIdFromAnimeUrl(animeUrl))
        val name = GofilePreferences.animeName(preferences, id) ?: anime.title
        val (ref, manualStatus) = infoFor(entry, animeUrl)

        anime.apply {
            // Se limpia lo que MAL haya puesto antes; si sigue habiendo MAL, se vuelve a aplicar.
            title = name
            genre = null
            author = null
            artist = fansubFor(entry, animeUrl)
            status = manualStatus
            ownCover(animeUrl)?.let { thumbnail_url = it }
            description = plainDescription(animeUrl)

            if (ref != null) {
                val resolution = malClient.resolve(ref, searchName(entry, name))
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
        val entry = GofilePreferences.findById(preferences, rootIdFromAnimeUrl(anime.url))
        val ref = infoFor(entry, anime.url).first ?: return null
        val name = GofilePreferences.animeName(preferences, animeId(anime.url)) ?: anime.title
        val resolution = malClient.resolve(ref, searchName(entry, name))
        return malEpisodeLabel((resolution as? MalResolution.Matched)?.mal)
    }

    private val showFilename: Boolean
        get() = GofilePreferences.showFilename(preferences)

    private fun episodesFromContent(anime: SAnime, content: GofileContent): List<SEpisode> {
        val videoFiles = content.children.filter { it.isVideo }

        val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(videoFiles, { it.name }, showFilename)
        val label = unknownLabel(anime, sorted.map { it.display })
        return sorted
            .map { seasoned ->
                SEpisode.create().apply {
                    url = episodeUrl(content.root.id, seasoned.item.id, seasoned.item.name)
                    name = label?.takeIf { seasoned.display.isUnknown } ?: seasoned.display.name
                    episode_number = seasoned.display.episodeNumber
                    // La app usa estas fechas para estimar el próximo episodio
                    // de los animes marcados como "En emisión".
                    date_upload = seasoned.item.created * 1000L
                }
            }
    }

    private fun singleEpisode(anime: SAnime, node: GofileNode, parentId: String): SEpisode {
        val display = FilenameUtils.buildEpisodeDisplay(node.name, showFilename)
        return SEpisode.create().apply {
            url = episodeUrl(parentId, node.id, node.name)
            name = unknownLabel(anime, listOf(display)) ?: display.name
            episode_number = 1f
            date_upload = node.created * 1000L
        }
    }

    private fun looseVideoNode(id: String, filename: String) = GofileNode(
        id = id,
        name = filename,
        type = "file",
        mimetype = "video/",
        size = 0,
        created = 0,
        link = null,
    )

    private fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val animeUrl = anime.url
        if (isMissing(animeUrl)) return emptyList()

        return when {
            // Video suelto: el archivo viene completo en la URL, sin pedir nada a la red.
            animeUrl.startsWith("single::") -> {
                val parts = animeUrl.split("::", limit = 5)
                listOf(singleEpisode(anime, looseVideoNode(parts[3], parts[4]), parts[2]))
            }

            // Subcarpeta hoja.
            animeUrl.startsWith("folder::") -> {
                val folderId = animeUrl.split("::", limit = 3)[2]
                val content = extractor.fetchContent(folderId) ?: return emptyList()
                episodesFromContent(anime, content)
            }

            // Raíz (un archivo o una carpeta solo con videos).
            else -> {
                val content = extractor.fetchContent(rootIdFromAnimeUrl(animeUrl)) ?: return emptyList()
                when {
                    content.root.isFolder -> episodesFromContent(anime, content)
                    content.root.isVideo -> listOf(singleEpisode(anime, content.root, content.root.id))
                    else -> emptyList()
                }
            }
        }
    }

    // ── Hosters / Videos ──────────────────────────────────────────────────────
    // Cada episodio es un archivo de Gofile, así que hay un único hoster. El enlace de
    // descarga depende de la sesión de invitado, por eso se resuelve recién al abrir el
    // hoster y no al listar los episodios.

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("::", limit = 4)
        if (parts.size < 4) return emptyList()

        return listOf(
            Hoster(
                hosterUrl = parts[1],
                hosterName = "Gofile",
                internalData = "${parts[2]}::${parts[3]}",
            ),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val parentId = hoster.hosterUrl
        val data = hoster.internalData.split("::", limit = 2)
        if (parentId.isBlank() || data.size < 2) return emptyList()

        return withContext(Dispatchers.IO) { extractor.videoFromFile(parentId, data[0], data[1]) }
    }

    // ── Preferencias ──────────────────────────────────────────────────────────

    /**
     * Botón de acción en Ajustes. Este proyecto no ofrece la clase Preference simple,
     * así que se usa un interruptor que ejecuta la acción al pulsarlo y rechaza el
     * cambio (devuelve false) para quedarse siempre apagado.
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
        val root = GofilePreferences.animeRoot(preferences, id) ?: return false
        if (id in listOf(savedEntryId("share::$root"), savedEntryId("missing::$root"))) return false
        HiddenIds.hide(preferences, id)
        refreshHidden()
        return true
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = GofilePreferences.PREF_SHOW_FILENAME
            title = "Mostrar nombre del archivo"
            summary = "Activado: muestra el nombre real del archivo.\nDesactivado: muestra \"Episodio 1\", \"Episodio 2\"…"
            setDefaultValue(false)
        }.also(screen::addPreference)

        screen.addPreference(
            actionPreference(
                screen = screen,
                prefKey = "refresh_public_links",
                prefTitle = "Refrescar enlaces",
                prefSummary = "Los enlaces en emisión o desconocidos se actualizan al abrir Anikku; los completados " +
                    "se guardan. Esto fuerza una nueva lectura de todos, completados incluidos.",
                toastText = "Los enlaces se actualizarán al abrir el catálogo",
            ) {
                GofilePreferences.clearPublicCache(preferences)
                cachedAnimes = null
            },
        )

        val linkListPref = EditTextPreference(screen.context).apply {
            key = GofilePreferences.PREF_KEY
            title = "Enlaces guardados"
            summary = "Toca para editar tus enlaces guardados"
            dialogTitle = "Enlaces guardados"
            setDialogMessage(
                "Una entrada por línea.\n\nEjemplo:\nNombre::URL de Gofile\n\n" +
                    "Al final puedes agregar ::mal o ::mal=12345 (MyAnimeList), ::e, ::c o ::d (estado) y ::fs=Fansub.\n" +
                    "Ejemplo: Mi anime::https://gofile.io/d/abc123::mal\n\n" +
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
            key = GofilePreferences.PREF_INFO_INPUT_KEY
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
                    if (edits.isNotEmpty()) GofilePreferences.saveInfoEdits(preferences, edits)
                    if (fansub != null) GofilePreferences.setManualFansub(preferences, id, fansub)
                    // ::d sin ::fs también quita el fansub escrito a mano.
                    if (fansub == null && edits.any { it.override.isReset }) GofilePreferences.setManualFansub(preferences, id, null)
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
            key = GofilePreferences.REMOVE_ENTRY_KEY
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
                    val updated = GofilePreferences.removeEntryByLine(preferences, lineToRemove)
                    cachedAnimes = null
                    linkListPref.text = updated

                    preferences.edit().putString(GofilePreferences.REMOVE_ENTRY_KEY, "").commit()
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        removeEntryPref.text = ""
                    }
                }
                true
            }
        }
        screen.addPreference(removeEntryPref)

        val restorePref = MultiSelectListPreference(screen.context).apply {
            key = "gofile_restore_hidden"
            title = "Restaurar animes ocultos"
            dialogTitle = "Marca los que quieres mostrar"
            setDefaultValue(emptySet<String>())
        }

        fun fillHidden() {
            val hidden = HiddenIds.all(preferences)
                .map { id ->
                    val name = preferences.getString("gofile_shown_$id", null)
                        ?: GofilePreferences.animeName(preferences, id)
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
    }
}
