package eu.kanade.tachiyomi.animeextension.all.googledrive

import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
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
import aniyomi.lib.googledriveextractor.GoogleDriveExtractor
import aniyomi.lib.googledrivescraper.FolderResult
import aniyomi.lib.googledrivescraper.GoogleDriveScraper
import aniyomi.lib.googledrivescraper.ScrapedDetails
import aniyomi.lib.googledrivescraper.ScrapedItem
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
import aniyomi.lib.malclient.entryIdLine
import aniyomi.lib.malclient.malEpisodeLabel
import aniyomi.lib.malclient.malResolutionDescription
import aniyomi.lib.malclient.nestedSearchName
import aniyomi.lib.malclient.parseEntryId
import aniyomi.lib.malclient.parseInfoEdits
import aniyomi.lib.malclient.parseLineSuffixes
import aniyomi.lib.malclient.resolveMal
import aniyomi.lib.malclient.resolveStatus
import aniyomi.lib.malclient.savedEntryId
import aniyomi.lib.mp4fixproxy.Mp4FixProxy
import aniyomi.lib.mp4fixproxy.addMp4FixPreference
import aniyomi.lib.mp4fixproxy.isMp4FixEnabled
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import uy.kohesive.injekt.injectLazy

@Source
abstract class GoogleDrive :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val json: Json by injectLazy()

    private val preferences by getPreferencesLazy()

    private val scraper by lazy { GoogleDriveScraper(client, headers) }

    private var cachedAnimes: List<SAnime>? = null

    // MyAnimeList: el Client ID se comparte con las demás extensiones que usan la lib.
    private val malClient by lazy { MalClient(client, { MalClientIdStore.read(preferences) }) }

    // Fila de ajustes con el estado de la sesión de Google, y si la última carga de Mi Drive falló.
    private var sessionPref: SwitchPreferenceCompat? = null
    private var cloudLoadFailed = false

    // Caché en memoria de detalles ya resueltos por entrada, para no repetir
    // las llamadas de red de los detalles al reabrir la misma entrada.
    // Guarda solo lo que viene de Drive (portada y details.json): el estado y el
    // aviso de "Eliminar enlace" se calculan en cada apertura desde las preferencias.
    private val detailsCache = mutableMapOf<String, ScrapedDetails>()

    // ============================== Popular ===============================

    private fun migrateLegacyPrefs() {
        val legacy = preferences.getString("domain_list", "") ?: return
        if (legacy.isBlank()) return

        legacy.split(";")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .forEach { url ->
                val match = DRIVE_FOLDER_REGEX.matchEntire(url) ?: return@forEach
                val name = match.groups["name"]?.value
                    ?.substringAfter("[")?.substringBeforeLast("]")
                    ?: match.groups["id"]!!.value
                GoogleDrivePreferences.addEntry(preferences, GoogleDrivePreferences.Entry(name, url))
            }

        preferences.edit().remove("domain_list").apply()
    }

    /** Resultado de armar una entrada guardada. [storable]: se puede guardar en disco si está completada. */
    private class EntryBuild(val animes: List<SAnime>, val storable: Boolean, val failed: Boolean)

    /** [cacheable] es falso si alguna entrada falló, para reintentar la próxima vez que se abra el catálogo. */
    private class CatalogBuild(val animes: List<SAnime>, val cacheable: Boolean)

    private fun catalogAnime(title: String, url: String, status: Int): SAnime = SAnime.create().apply {
        this.title = title
        this.url = url
        this.status = status
        thumbnail_url = ""
    }

    private fun catalogAnime(title: String, data: LinkData, status: Int): SAnime = catalogAnime(title, data.toJsonString(), status)

    private fun missingAnime(entry: GoogleDrivePreferences.Entry): SAnime = SAnime.create().apply {
        title = "❌ ${entry.name} (Carpeta eliminada)"
        thumbnail_url = "https://http.cat/404"
        url = LinkData(entry.url, "error404", LinkDataInfo(entry.name, entry.url)).toJsonString()
        status = SAnime.UNKNOWN
        description = "Esta carpeta fue eliminada o ya no está disponible.\n\n" + errorHint(entry)
    }

    /** Entrada visible cuando una carpeta no se pudo leer (red, sesión vencida...); no se guarda en ninguna caché. */
    private fun failedBuild(entry: GoogleDrivePreferences.Entry, message: String?): EntryBuild {
        val anime = SAnime.create().apply {
            title = "⚠️ ${entry.name} (No se pudo cargar)"
            url = LinkData(entry.url, "error", LinkDataInfo(entry.name, entry.url)).toJsonString()
            status = SAnime.UNKNOWN
            description = (message ?: "Error desconocido") +
                "\n\nRevisa tu conexión y que la sesión de Google siga iniciada; luego cierra y vuelve a abrir la extensión.\n\n" +
                errorHint(entry)
        }
        return EntryBuild(listOf(anime), storable = false, failed = true)
    }

    private fun errorHint(entry: GoogleDrivePreferences.Entry): String {
        val id = savedEntryId(itemKey(entry.url) ?: entry.url)
        GoogleDrivePreferences.rememberAnime(preferences, id, entry.url, entry.name)
        return deleteHint(id)
    }

    // ── MyAnimeList, ID, fansub y portadas ───────────────────────────────────

    private fun linkDataOf(url: String): LinkData? = runCatching { json.decodeFromString<LinkData>(url) }.getOrNull()

    // El ID sale del id de la carpeta o del archivo en Drive: renombrar no lo cambia.
    private fun animeId(data: LinkData): String = savedEntryId(itemKey(data.url) ?: data.url)

    /** true si el anime representa el enlace completo y no una parte de él. */
    private fun isWholeLink(entry: GoogleDrivePreferences.Entry, data: LinkData): Boolean = itemKey(data.url) == itemKey(entry.url)

    private fun searchName(entry: GoogleDrivePreferences.Entry?, data: LinkData, name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        val base = if (extension in VIDEO_EXTENSIONS) name.substringBeforeLast('.') else name
        if (entry == null || isWholeLink(entry, data)) return base
        return nestedSearchName("${entry.name} - $base", entry.name)
    }

    /** Estado manual y referencia de MAL de un anime: lo escrito por su ID manda sobre la línea del enlace. */
    private fun infoFor(entry: GoogleDrivePreferences.Entry?, data: LinkData): Pair<MalRef?, Int> {
        val override = GoogleDrivePreferences.getInfoOverride(preferences, animeId(data))
        // Un ::mal=ID en la línea solo vale si el enlace es un único anime; ::mal (automático) vale para todos.
        val lineMal = entry?.mal?.takeIf { it == MalRef.Auto || isWholeLink(entry, data) }
        val status = override?.statusCode?.let { GoogleDrivePreferences.statusFromCode(it.toString()) }
            ?: entry?.status
            ?: SAnime.UNKNOWN
        return override.resolveMal(lineMal) to status
    }

    /** Fansub escrito a mano (por ID o en la línea del enlace); null si hay que usar el detectado. */
    private fun manualFansub(entry: GoogleDrivePreferences.Entry?, data: LinkData): String? = (GoogleDrivePreferences.manualFansub(preferences, animeId(data)) ?: entry?.fansub)
        ?.ifBlank { null }

    /** Disco para Mi Drive; archivo o carpeta para los enlaces guardados. */
    private fun ownCover(data: LinkData): String? {
        val kind = when {
            data.isCloud() -> CoverKind.DISK
            data.isSingle() -> CoverKind.FILE
            else -> CoverKind.FOLDER
        }
        return OwnCovers.url(kind, CoverPalette.GDRIVE)
    }

    private fun hintFor(entry: GoogleDrivePreferences.Entry?, data: LinkData): String {
        val id = animeId(data)
        if (data.isCloud()) {
            val text = when (data.type) {
                CLOUD_ROOT -> "Videos sueltos en la raíz de tu Google Drive, fuera de cualquier carpeta."
                CLOUD_SINGLE -> "Archivo de tu cuenta de Google Drive."
                else -> "Carpeta de tu cuenta de Google Drive."
            }
            return entryIdLine(id, true) + "\n\n" + text
        }
        val whole = entry == null || isWholeLink(entry, data)
        return deleteHint(id) + if (whole) "" else "\n\nAl eliminarlo se oculta solo este anime."
    }

    /**
     * Anime del catálogo con todo lo guardado: título y portada de MAL (desde la caché, sin red),
     * estado, fansub e ID. La portada de la carpeta en Drive, si ya se vio, manda sobre las demás.
     */
    private fun decorate(entry: GoogleDrivePreferences.Entry?, title: String, url: String): SAnime {
        val data = linkDataOf(url) ?: return catalogAnime(title, url, SAnime.UNKNOWN)
        val id = animeId(data)
        val raw = title.removePrefix(CLOUD_PREFIX)
        GoogleDrivePreferences.rememberAnime(preferences, id, entry?.url ?: "cloud", raw)
        if (data.isSingle()) GoogleDrivePreferences.rememberFansub(preferences, id, FansubUtils.detect(listOf(raw)))

        val (ref, manualStatus) = infoFor(entry, data)
        val mal = ref?.let { malClient.peek(it, searchName(entry, data, raw)) }
        val shownTitle = mal?.title ?: title
        preferences.edit().putString("googledrive_shown_$id", shownTitle).apply()

        return catalogAnime(shownTitle, url, resolveStatus(mal, manualStatus)).apply {
            thumbnail_url = GoogleDrivePreferences.driveCover(preferences, id) ?: mal?.picture ?: ownCover(data)
            artist = manualFansub(entry, data) ?: GoogleDrivePreferences.detectedFansub(preferences, id)
            description = hintFor(entry, data)
        }
    }

    /** Detecta el fansub de una carpeta con los videos de su primera página (una petición). */
    private fun detectFolderFansub(data: LinkData) {
        val id = animeId(data)
        if (data.isSingle() || data.type == CLOUD_ROOT || GoogleDrivePreferences.detectedFansub(preferences, id) != null) return
        val folderId = itemKey(data.url) ?: return
        val result = runCatching { scraper.listFolderItemsResult(folderId, "") }.getOrNull() as? FolderResult.Success ?: return
        val names = result.page.items.filter { it.isVideo }.map { it.title }
        GoogleDrivePreferences.rememberFansub(preferences, id, FansubUtils.detect(names))
    }

    /** Al agregar un enlace: consulta MyAnimeList y detecta el fansub para que el catálogo ya salga completo. */
    private fun preload(entry: GoogleDrivePreferences.Entry, anime: SAnime) {
        val data = linkDataOf(anime.url)?.takeUnless { it.isError() } ?: return
        // decorate() registra el anime antes de consultar.
        decorate(entry, anime.title, anime.url)
        detectFolderFansub(data)
        val ref = infoFor(entry, data).first ?: return
        malClient.resolve(ref, searchName(entry, data, anime.title))
    }

    private fun decorateBuilt(entry: GoogleDrivePreferences.Entry, anime: SAnime): SAnime = if (linkDataOf(anime.url)?.isError() == false) decorate(entry, anime.title, anime.url) else anime

    /**
     * Lee una carpeta guardada y la convierte en animes:
     *  - Sin subcarpetas y con videos en la primera página: un solo anime (la propia carpeta).
     *  - Con subcarpetas: cada subcarpeta y cada video suelto es un anime.
     * Si cualquier página falla no se devuelve nada parcial, para no guardar en disco una lista incompleta.
     */
    private fun buildFolderEntry(entry: GoogleDrivePreferences.Entry, folderId: String, recurDepth: String): EntryBuild {
        val folderUrl = "https://drive.google.com/drive/folders/$folderId$recurDepth"
        val animes = mutableListOf<SAnime>()

        try {
            var pageToken: String? = ""
            // Solo la primera página decide si la raíz es un solo anime
            // (todo video, sin subcarpetas) o un catálogo de subcarpetas.
            var firstPage = true

            while (pageToken != null) {
                when (val result = scraper.listFolderItemsResult(folderId, pageToken)) {
                    is FolderResult.NotFound -> return EntryBuild(listOf(missingAnime(entry)), storable = false, failed = false)
                    FolderResult.NetworkError -> return failedBuild(entry, "No se pudo conectar con Google Drive.")
                    is FolderResult.Success -> {
                        val folders = result.page.items.filter { it.isFolder }
                        val videos = result.page.items.filter { it.isVideo }

                        if (firstPage && folders.isEmpty() && videos.isNotEmpty()) {
                            return EntryBuild(
                                listOf(catalogAnime(entry.name, LinkData(folderUrl, "multi"), entry.status)),
                                storable = true,
                                failed = false,
                            )
                        }

                        folders.forEach { item ->
                            animes += catalogAnime(
                                item.title,
                                LinkData("https://drive.google.com/drive/folders/${item.id}$recurDepth", "multi"),
                                entry.status,
                            )
                        }
                        videos.forEach { item ->
                            animes += catalogAnime(
                                item.title,
                                LinkData(
                                    "https://drive.google.com/uc?id=${item.id}",
                                    "single",
                                    LinkDataInfo(item.title, item.fileSize?.let { formatBytes(it) } ?: ""),
                                ),
                                entry.status,
                            )
                        }

                        pageToken = result.page.nextPageToken
                        firstPage = false
                    }
                }
            }
        } catch (e: Exception) {
            return failedBuild(entry, e.message)
        }

        return EntryBuild(animes, storable = animes.isNotEmpty(), failed = false)
    }

    /**
     * Enlaces guardados. Las entradas marcadas como completadas se guardan en disco y no se
     * vuelven a pedir (ni se comprueba si siguen existiendo); las demás (en emisión o
     * desconocido) se leen una vez por sesión. Los archivos sueltos no piden nada al
     * construirse, así que no necesitan caché. La lista de episodios siempre se lee en vivo
     * al abrir la entrada.
     */
    private fun buildEntryAnimes(entries: List<GoogleDrivePreferences.Entry>): CatalogBuild {
        val diskCache = GoogleDrivePreferences.readCompletedCache(preferences)
        val newDiskCache = mutableMapOf<String, List<GoogleDrivePreferences.CachedAnime>>()
        val results = mutableListOf<SAnime>()
        val built = mutableListOf<Pair<GoogleDrivePreferences.Entry, List<SAnime>>>()
        var cacheable = true

        entries.forEach { entry ->
            val fileMatch = DRIVE_FILE_REGEX.matchEntire(entry.url)

            val animes = if (fileMatch != null) {
                listOf(decorateBuilt(entry, fileAnime(entry, fileMatch)))
            } else {
                val match = DRIVE_FOLDER_REGEX.matchEntire(entry.url) ?: return@forEach
                val folderId = match.groups["id"]!!.value
                val recurDepth = match.groups["depth"]?.value ?: ""

                // El nombre forma parte de la clave porque define el título de las entradas de una sola carpeta.
                val cacheKey = "${entry.url}::${entry.name}"

                val cached = diskCache[cacheKey]?.takeIf { list ->
                    list.all { decorate(entry, it.title, it.url).status == SAnime.COMPLETED }
                }
                if (cached != null) {
                    newDiskCache[cacheKey] = cached
                    cached.map { decorate(entry, it.title, it.url) }
                } else {
                    val build = buildFolderEntry(entry, folderId, recurDepth)
                    if (build.failed) cacheable = false
                    val decorated = build.animes.map { decorateBuilt(entry, it) }
                    // Una carpeta caída, con error o vacía nunca se guarda en disco.
                    if (build.storable && decorated.all { it.status == SAnime.COMPLETED }) {
                        newDiskCache[cacheKey] = build.animes.map { GoogleDrivePreferences.CachedAnime(it.title, it.url) }
                    }
                    decorated
                }
            }

            results += animes
            built += entry to animes
        }

        // Poda: solo quedan en disco las entradas que siguen guardadas y completadas.
        if (newDiskCache != diskCache) GoogleDrivePreferences.writeCompletedCache(preferences, newDiskCache)
        updateOwners(entries, built)

        return CatalogBuild(results.filterNot(::isHidden), cacheable)
    }

    /** Actualiza el mapa "id de carpeta/archivo -> entrada guardada" (ver GoogleDrivePreferences.readOwners). */
    private fun updateOwners(
        entries: List<GoogleDrivePreferences.Entry>,
        built: List<Pair<GoogleDrivePreferences.Entry, List<SAnime>>>,
    ) {
        val old = GoogleDrivePreferences.readOwners(preferences)
        val savedUrls = entries.map { it.url }.toSet()
        val owners = old.filterValues { it in savedUrls }.toMutableMap()

        built.forEach { (entry, animes) ->
            animes.forEach { anime ->
                val itemUrl = runCatching { json.decodeFromString<LinkData>(anime.url).url }.getOrNull() ?: return@forEach
                itemKey(itemUrl)?.let { owners[it] = entry.url }
            }
        }

        if (owners != old) GoogleDrivePreferences.writeOwners(preferences, owners)
    }

    /** Entrada guardada a la que pertenece un anime del catálogo, o null si no se puede determinar. */
    private fun resolveEntry(itemUrl: String): GoogleDrivePreferences.Entry? {
        GoogleDrivePreferences.findByUrl(preferences, itemUrl)?.let { return it }
        val key = itemKey(itemUrl) ?: return null
        val ownerUrl = GoogleDrivePreferences.readOwners(preferences)[key] ?: return null
        return GoogleDrivePreferences.findByUrl(preferences, ownerUrl)
    }

    // ------------------------------- Mi Drive -------------------------------

    /**
     * Mi Drive: una entrada por cada carpeta de primer nivel de la cuenta, más una sola
     * entrada aparte para los videos sueltos en la raíz (fuera de cualquier carpeta), si
     * los hay; todas con el prefijo de nube. Es una sola petición, y el resultado se
     * guarda en disco hasta que se pulse "Recargar mi Drive" en Ajustes.
     */
    private fun buildCloudEntries(): List<GoogleDrivePreferences.CachedAnime> {
        if (!scraper.isLoggedIn()) {
            throw IllegalStateException("No hay una sesión de Google iniciada.")
        }

        val items = mutableListOf<ScrapedItem>()
        var accountEmail: String? = null
        var pageToken: String? = ""
        while (pageToken != null) {
            val page = scraper.listMyDriveRoot(pageToken)
            items += page.items
            if (accountEmail == null) accountEmail = page.accountEmail
            pageToken = page.nextPageToken
        }

        // Se guarda para mostrarlo en Ajustes (la lectura de preferencias no puede usar la red).
        accountEmail?.let { GoogleDrivePreferences.setAccountEmail(preferences, it) }

        val folders = items.filter { it.isFolder }.map { item ->
            val data = LinkData(
                "https://drive.google.com/drive/folders/${item.id}",
                CLOUD_MULTI,
                LinkDataInfo(item.title, ""),
            )
            GoogleDrivePreferences.CachedAnime("$CLOUD_PREFIX${item.title}", data.toJsonString())
        }
        // Los videos sueltos se agrupan en una sola entrada; sus episodios se leen al abrirla.
        val rootEntry = if (items.any { it.isVideo }) {
            val data = LinkData("https://drive.google.com/drive/my-drive", CLOUD_ROOT, LinkDataInfo(CLOUD_ROOT_NAME, ""))
            listOf(GoogleDrivePreferences.CachedAnime("$CLOUD_PREFIX$CLOUD_ROOT_NAME", data.toJsonString()))
        } else {
            emptyList()
        }

        return folders + rootEntry
    }

    private fun loadCloudAnimes(): List<SAnime> {
        val cached = GoogleDrivePreferences.readCloudCache(preferences)
            ?: buildCloudEntries().also { if (it.isNotEmpty()) GoogleDrivePreferences.writeCloudCache(preferences, it) }
        return cached.map { decorate(null, it.title, it.url) }.filterNot(::isHidden)
    }

    private fun cloudErrorAnime(message: String?): SAnime = SAnime.create().apply {
        title = "⚠️ Mi Drive: no se pudo cargar"
        url = LinkData(baseUrl, "error", LinkDataInfo("Mi Drive", "")).toJsonString()
        status = SAnime.UNKNOWN
        description = (message ?: "Error desconocido") +
            "\n\nRevisa que tengas la sesión de Google iniciada en el WebView de la extensión y vuelve a abrir el catálogo. " +
            "Si no quieres ver tu Drive aquí, desactiva \"Mostrar mi Drive en el catálogo\" en Ajustes."
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        cachedAnimes?.let { return AnimesPage(it, false) }

        migrateLegacyPrefs()

        val animeList = mutableListOf<SAnime>()
        var cacheable = true

        val entries = GoogleDrivePreferences.getEntries(preferences)
        if (entries.isNotEmpty()) {
            // El scraper es bloqueante (consulta Google Drive): se ejecuta en IO.
            val build = withContext(Dispatchers.IO) { buildEntryAnimes(entries) }
            animeList += build.animes
            if (!build.cacheable) cacheable = false
        }

        // Un fallo de Mi Drive (sesión vencida, red) no debe tumbar los enlaces guardados:
        // se muestra un aviso y no se guarda en caché para reintentar la próxima vez.
        if (GoogleDrivePreferences.showDrive(preferences)) {
            try {
                animeList += withContext(Dispatchers.IO) { loadCloudAnimes() }
                cloudLoadFailed = false
            } catch (e: Exception) {
                cacheable = false
                cloudLoadFailed = true
                animeList += cloudErrorAnime(e.message)
            }
            refreshSessionSummary()
        }

        if (cacheable) cachedAnimes = animeList
        return AnimesPage(animeList, false)
    }

    // =============================== Latest ===============================

    // =============================== Search ===============================

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val urlFilter = filterList.firstInstanceOrNull<UrlFilter>()
        val nameFilter = filterList.firstInstanceOrNull<NameFilter>()
        val statusFilter = filterList.firstInstanceOrNull<StatusFilter>()

        // Al final de la URL se acepta ::mal, ::mal=ID, ::fs=Nombre y ::e / ::c / ::d.
        val (urlText, urlFansub) = FansubUtils.splitManual(urlFilter?.state.orEmpty())
        val suffixes = parseLineSuffixes(urlText)
        val pastedUrl = suffixes.body
        val status = suffixes.statusCode?.let { GoogleDrivePreferences.statusFromCode(it.toString()) }
            ?: statusFilter?.manualStatus
            ?: SAnime.UNKNOWN
        // "Automático" busca en MyAnimeList, salvo que haya un estado escrito a mano o falte el Client ID.
        val autoMal = MalRef.Auto.takeIf { suffixes.statusCode == null && statusFilter?.isAuto == true && malClient.isConfigured }
        val mal = suffixes.mal ?: autoMal
        val fansub = filterList.firstInstanceOrNull<FansubFilter>()?.state?.replace(":", "")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: urlFansub?.ifBlank { null }

        return if (pastedUrl.isNotBlank()) {
            val folderMatch = DRIVE_FOLDER_REGEX.matchEntire(pastedUrl)

            if (folderMatch != null) {
                val folderId = folderMatch.groups["id"]!!.value
                val recurDepth = folderMatch.groups["depth"]?.value ?: ""
                val folderUrl = "https://drive.google.com/drive/folders/$folderId$recurDepth"

                GoogleDrivePreferences.findByUrl(preferences, folderUrl)?.let { existing ->
                    throw Exception("Este enlace ya está guardado como \"${existing.name}\"")
                }

                val entryName = nameFilter?.state?.trim()?.takeIf { it.isNotBlank() }
                    ?: folderMatch.groups["name"]?.value?.substringAfter("[")?.substringBeforeLast("]")
                    ?: folderId

                addAndLoad(GoogleDrivePreferences.Entry(entryName, folderUrl, status, mal, fansub))
            } else {
                val fileMatch = DRIVE_FILE_REGEX.matchEntire(pastedUrl)
                    ?: throw Exception("URL de Google Drive inválida")

                val fileId = fileMatch.groups["id1"]?.value ?: fileMatch.groups["id2"]!!.value
                val fileUrl = "https://drive.google.com/uc?id=$fileId"

                GoogleDrivePreferences.findByUrl(preferences, fileUrl)?.let { existing ->
                    throw Exception("Este enlace ya está guardado como \"${existing.name}\"")
                }

                val entryName = nameFilter?.state?.trim()?.takeIf { it.isNotBlank() }
                    ?: fileMatch.groups["name"]?.value?.substringAfter("[")?.substringBeforeLast("]")
                    ?: fileId

                addAndLoad(GoogleDrivePreferences.Entry(entryName, fileUrl, status, mal, fansub))
            }
        } else {
            val all = getPopularAnime(page)
            // El filtro "Mostrar" manda; también se puede escribir "nube" o "publico" en la lupa.
            val word = query.trim().lowercase()
            val scopeWords = listOf("nube", "publico", "público")
            val scope = filterList.firstInstanceOrNull<ScopeFilter>()?.state?.takeIf { it != 0 }
                ?: when (word) {
                    "nube" -> 1
                    in scopeWords -> 2
                    else -> 0
                }
            val text = if (word in scopeWords) "" else query.trim()
            val results = all.animes.filter { anime ->
                val data = linkDataOf(anime.url)
                val cloud = data?.isCloud() == true || anime.title.startsWith("⚠️ Mi Drive")
                (scope == 0 || cloud == (scope == 1)) && (text.isBlank() || matches(anime, data, text))
            }
            AnimesPage(results, false)
        }
    }

    /** Guarda el enlace, lo lee completo y consulta lo necesario para mostrarlo ya armado. */
    private suspend fun addAndLoad(entry: GoogleDrivePreferences.Entry): AnimesPage {
        GoogleDrivePreferences.addEntry(preferences, entry)
        cachedAnimes = null
        detailsCache.clear()

        val animes = withContext(Dispatchers.IO) {
            val fileMatch = DRIVE_FILE_REGEX.matchEntire(entry.url)
            val raw = if (fileMatch != null) {
                listOf(fileAnime(entry, fileMatch))
            } else {
                val match = DRIVE_FOLDER_REGEX.matchEntire(entry.url) ?: throw Exception("URL de Google Drive inválida")
                val build = buildFolderEntry(entry, match.groups["id"]!!.value, match.groups["depth"]?.value ?: "")
                updateOwners(GoogleDrivePreferences.getEntries(preferences), listOf(entry to build.animes))
                build.animes
            }
            raw.forEach { anime -> linkDataOf(anime.url)?.let { HiddenIds.unhide(preferences, animeId(it)) } }
            raw.forEach { preload(entry, it) }
            raw.map { decorateBuilt(entry, it) }
        }
        return AnimesPage(animes, false)
    }

    /** Título, nombre propio, nombre guardado del enlace o ID. */
    private fun matches(anime: SAnime, data: LinkData?, query: String): Boolean {
        if (data == null || data.isError()) return anime.title.contains(query, ignoreCase = true)
        val id = animeId(data)
        val entryName = GoogleDrivePreferences.animeRoot(preferences, id)
            ?.let { GoogleDrivePreferences.findByUrl(preferences, it)?.name }
        return parseEntryId(query) == id ||
            listOfNotNull(anime.title, GoogleDrivePreferences.animeName(preferences, id), entryName)
                .any { it.contains(query, ignoreCase = true) }
    }

    // ============================== FILTERS ===============================

    override fun getFilterList() = AnimeFilterList(
        InfoFilter("Pega una URL de carpeta o archivo de Google Drive para agregarlo"),
        InfoFilter("Con \"Automático\" se busca en MyAnimeList (necesita el Client ID). Para un anime exacto agrega ::mal=ID al final de la URL"),
        SeparatorFilter(),
        ScopeFilter(),
        SeparatorFilter(),
        UrlFilter(),
        NameFilter(),
        FansubFilter(),
        StatusFilter(),
        SeparatorFilter(),
        InfoFilter("Deja la URL vacía para buscar por nombre"),
    )

    // =========================== Anime Details ============================

    private fun LinkData.isError(): Boolean = type == "error404" || type == "error"

    private fun LinkData.isSingle(): Boolean = type == "single" || type == CLOUD_SINGLE

    private fun LinkData.isCloud(): Boolean = type == CLOUD_MULTI || type == CLOUD_SINGLE || type == CLOUD_ROOT

    // La url interna es un JSON (LinkData): la del webview es el enlace real de Drive que
    // guarda, o baseUrl si no se puede interpretar o es una entrada de error.
    override fun getAnimeUrl(anime: SAnime): String {
        val parsed = try {
            json.decodeFromString<LinkData>(anime.url)
        } catch (e: Exception) {
            return baseUrl
        }
        if (parsed.isError()) return baseUrl
        return parsed.url
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = SAnimeUpdate(
        anime = if (fetchDetails) withContext(Dispatchers.IO) { applyDetails(anime) } else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    // Todo se reconstruye en cada apertura desde las preferencias, MyAnimeList y Drive.
    // Lo que venga de la carpeta (cover y details.json) manda sobre MyAnimeList.
    // Bloqueante: se llama desde Dispatchers.IO.
    private fun applyDetails(anime: SAnime): SAnime {
        val data = linkDataOf(anime.url)?.takeUnless { it.isError() } ?: return anime
        val id = animeId(data)
        val entry = if (data.isCloud()) null else resolveEntry(data.url)
        val name = GoogleDrivePreferences.animeName(preferences, id) ?: anime.title.removePrefix(CLOUD_PREFIX)
        val (ref, manualStatus) = infoFor(entry, data)
        val prefix = if (data.isCloud()) CLOUD_PREFIX else ""
        val hint = hintFor(entry, data)

        // Se limpia lo que MAL haya puesto antes; si sigue habiendo MAL, se vuelve a aplicar.
        anime.title = prefix + name
        anime.genre = null
        anime.author = null
        anime.status = manualStatus
        anime.description = hint
        ownCover(data)?.let { anime.thumbnail_url = it }

        if (ref != null) {
            val resolution = malClient.resolve(ref, searchName(entry, data, name))
            anime.description = malResolutionDescription(resolution, ref, name, id, !data.isCloud())
            (resolution as? MalResolution.Matched)?.mal?.let { mal ->
                applyMalMetadata(anime, mal)
                anime.title = mal.title
                anime.status = resolveStatus(mal, manualStatus)
            }
        }

        detectFolderFansub(data)
        val detected = GoogleDrivePreferences.detectedFansub(preferences, id)
        anime.artist = manualFansub(entry, data) ?: detected

        // Un archivo suelto (o los videos sueltos de la raíz) no tiene carpeta propia donde buscar.
        if (data.isSingle() || data.type == CLOUD_ROOT) return anime

        // anime.url completa como key: dos entradas pueden apuntar al mismo folderId.
        val details = detailsCache[anime.url]
            ?: runCatching { scraper.scrapeFolderDetails(data.url) }.getOrNull()?.also { detailsCache[anime.url] = it }
            ?: return anime

        GoogleDrivePreferences.setDriveCover(preferences, id, details.coverUrl)
        details.coverUrl?.let { anime.thumbnail_url = it }
        details.author?.let { anime.author = it }
        details.artist?.let { anime.artist = manualFansub(entry, data) ?: it }
        details.genre?.let { anime.genre = it }
        // El estado elegido a mano manda; details.json completa cuando es "desconocido".
        if (manualStatus == SAnime.UNKNOWN) {
            details.status?.toIntOrNull()?.let { anime.status = it }
        }
        details.description?.takeIf { it.isNotBlank() }?.let { anime.description = "$it\n\n$hint" }
        return anime
    }

    // ============================== Episodes ==============================

    /** Nombre según MAL para el único archivo sin clasificar de la entrada; null si no aplica. */
    private fun unknownLabel(anime: SAnime, data: LinkData, displays: List<FilenameUtils.EpisodeDisplay>): String? {
        if (GoogleDrivePreferences.showFilename(preferences) || displays.count { it.isUnknown } != 1) return null
        val entry = if (data.isCloud()) null else resolveEntry(data.url)
        val ref = infoFor(entry, data).first ?: return null
        val name = GoogleDrivePreferences.animeName(preferences, animeId(data)) ?: anime.title.removePrefix(CLOUD_PREFIX)
        val resolution = malClient.resolve(ref, searchName(entry, data, name))
        return malEpisodeLabel((resolution as? MalResolution.Matched)?.mal)
    }

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> = withContext(Dispatchers.IO) { listEpisodes(anime) }

    // Bloqueante (consulta Google Drive): se llama desde Dispatchers.IO.
    private fun listEpisodes(anime: SAnime): List<SEpisode> {
        val parsed = json.decodeFromString<LinkData>(anime.url)

        if (parsed.isError()) return emptyList()

        if (parsed.isSingle()) {
            val fileId = parsed.url.substringAfter("id=")
            val metadata = scraper.fetchFileMetadata(fileId)

            val size = metadata?.fileSize?.let { formatBytes(it) } ?: ""

            // Mismo criterio que las carpetas: nombre real o "Episodio N" según showFilename.
            val display = FilenameUtils.buildEpisodeDisplay(
                metadata?.title ?: "Video",
                GoogleDrivePreferences.showFilename(preferences),
            )

            return listOf(
                SEpisode.create().apply {
                    name = unknownLabel(anime, parsed, listOf(display)) ?: display.name
                    scanlator = size
                    url = parsed.url
                    episode_number = display.episodeNumber
                    date_upload = metadata?.modifiedDateMillis ?: -1L
                },
            )
        }

        // Videos sueltos en la raíz de Mi Drive: se leen en vivo al abrir la entrada.
        if (parsed.type == CLOUD_ROOT) {
            val videos = mutableListOf<ScrapedItem>()
            var pageToken: String? = ""
            while (pageToken != null) {
                val page = scraper.listMyDriveRoot(pageToken)
                videos += page.items.filter { it.isVideo }
                pageToken = page.nextPageToken
            }

            if (videos.isEmpty()) {
                throw Exception("No se encontraron videos sueltos en la raíz de tu Drive.")
            }

            val showFilename = GoogleDrivePreferences.showFilename(preferences)
            return FilenameUtils.sortBySeasonAndEpisodeDescending(videos, { it.title }, showFilename)
                .map { seasoned ->
                    SEpisode.create().apply {
                        name = seasoned.display.name
                        url = "https://drive.google.com/uc?id=${seasoned.item.id}"
                        episode_number = seasoned.display.episodeNumber
                        date_upload = seasoned.item.modifiedDateMillis ?: -1L
                        scanlator = seasoned.item.fileSize?.let { formatBytes(it) } ?: ""
                    }
                }
        }

        val match = DRIVE_FOLDER_REGEX.matchEntire(parsed.url)!!
        val maxRecursionDepth = match.groups["depth"]?.let {
            it.value.substringAfter("#").substringBefore(",").toInt()
        } ?: 2
        val (start, stop) = match.groups["range"]?.let {
            it.value.substringAfter(",").split(",").map { it.toInt() }
        } ?: listOf(null, null)

        val scraped = scraper.scrapeEpisodes(parsed.url, maxRecursionDepth, start, stop)
        val showFilename = GoogleDrivePreferences.showFilename(preferences)

        // El rango start/stop ya se aplicó dentro de scrapeEpisodes, por posición original.
        val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(scraped, { it.name }, showFilename)
        val label = unknownLabel(anime, parsed, sorted.map { it.display })
        return sorted
            .map { seasoned ->
                SEpisode.create().apply {
                    name = label?.takeIf { seasoned.display.isUnknown } ?: seasoned.display.name
                    url = seasoned.item.url
                    episode_number = seasoned.display.episodeNumber
                    date_upload = seasoned.item.dateUploadMillis
                    scanlator = seasoned.item.sizeLabel
                }
            }
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        GoogleDriveExtractor(client, headers).videosFromUrl(episode.url.substringAfter("?id="))
            .map { video ->
                // MP4 mal intercalado: se sirve reordenado desde el servidor local
                val local = if (preferences.isMp4FixEnabled) {
                    Mp4FixProxy.register(client, video.videoUrl, video.headers ?: headers)
                } else {
                    null
                }
                if (local == null) video else video.copy(videoUrl = local, videoTitle = "Reordenado - ${video.videoTitle}")
            }
            .toHosterList()
    }

    // ============================= Utilities ==============================

    private fun fileAnime(entry: GoogleDrivePreferences.Entry, match: MatchResult): SAnime {
        val fileId = match.groups["id1"]?.value ?: match.groups["id2"]!!.value
        val data = LinkData("https://drive.google.com/uc?id=$fileId", "single", LinkDataInfo(entry.name, ""))
        return catalogAnime(entry.name, data, entry.status)
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> "%.2f GB".format(bytes / 1_000_000_000.0)
        bytes >= 1_000_000 -> "%.2f MB".format(bytes / 1_000_000.0)
        bytes >= 1_000 -> "%.2f KB".format(bytes / 1_000.0)
        bytes > 1 -> "$bytes bytes"
        bytes == 1L -> "$bytes byte"
        else -> ""
    }

    private fun LinkData.toJsonString(): String = json.encodeToString(this)

    companion object {
        // Tipos de LinkData para los elementos de Mi Drive (nunca se usan en entradas guardadas).
        private const val CLOUD_MULTI = "cloud_multi"
        private const val CLOUD_SINGLE = "cloud_single"
        private const val CLOUD_ROOT = "cloud_root"
        private const val CLOUD_ROOT_NAME = "Mi Drive (raíz)"

        private val COLOR_SESSION_OK = 0xFF4CAF50.toInt()
        private val COLOR_SESSION_WARNING = 0xFFFFC107.toInt()
        private val COLOR_SESSION_ERROR = 0xFFF44336.toInt()
        private const val CLOUD_PREFIX = "☁️ "
        private val VIDEO_EXTENSIONS = listOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "flv", "wmv", "ts", "m2ts")

        private val DRIVE_FOLDER_REGEX = Regex(
            """(?<n>\[[^\[\];]+\])?https?:\/\/(?:docs|drive)\.google\.com\/drive(?:\/[^\/]+)*?\/folders\/(?<id>[\w-]{28,})(?:\?[^;#]+)?(?<depth>#\d+(?<range>,\d+,\d+)?)?${'$'}""",
        )

        // Ej.: .../file/d/<id>/view?usp=sharing o .../uc?id=<id>
        private val DRIVE_FILE_REGEX = Regex(
            """(?<n>\[[^\[\];]+\])?https?:\/\/(?:docs|drive)\.google\.com\/(?:file\/d\/(?<id1>[\w-]{25,})(?:\/[^?]*)?|uc\?(?:[^&]*&)*id=(?<id2>[\w-]{25,}))(?:[?&][^;]*)?${'$'}""",
        )

        // Id de la carpeta o del archivo dentro de una URL del catálogo.
        private val ITEM_ID_REGEX = Regex("""(?:/folders/|[?&]id=)([\w-]{25,})""")

        private fun itemKey(url: String): String? = ITEM_ID_REGEX.find(url)?.groupValues?.get(1)
    }

    // ============================== Settings ==============================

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

    /**
     * Estado de la sesión de Google, con color:
     *  - verde: hay una sesión guardada en el dispositivo;
     *  - amarillo: hay sesión, pero la última carga de Mi Drive falló (puede haber vencido);
     *  - rojo: no hay sesión.
     * "Verde" significa que la cookie de sesión existe localmente: Google solo confirma que
     * sigue vigente cuando se le hace una petición, por eso el amarillo sale de un fallo real.
     * El correo se conoce solo después de haber cargado Mi Drive al menos una vez.
     */
    private fun sessionSummary(): CharSequence {
        if (!scraper.isLoggedIn()) {
            val status = "Sin sesión de Google iniciada."
            return SpannableString("$status Inicia sesión desde el WebView de la extensión.").apply {
                setSpan(ForegroundColorSpan(COLOR_SESSION_ERROR), 0, status.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        val email = GoogleDrivePreferences.accountEmail(preferences)
        val warning = if (cloudLoadFailed) {
            "\n⚠️ No se pudo cargar tu Mi Drive: la sesión podría haber vencido. Si se repite, cierra sesión e inicia de nuevo."
        } else {
            ""
        }
        val color = if (cloudLoadFailed) COLOR_SESSION_WARNING else COLOR_SESSION_OK

        return if (email != null) {
            val prefix = "Sesión iniciada como: "
            SpannableString(prefix + email + warning).apply {
                setSpan(ForegroundColorSpan(color), prefix.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else {
            val status = "Sesión de Google detectada."
            val help = " El correo aparecerá después de cargar Mi Drive (activa \"Mostrar mi Drive en el catálogo\" y abre el catálogo)."
            SpannableString(status + help + warning).apply {
                setSpan(ForegroundColorSpan(color), 0, status.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    private fun refreshSessionSummary() {
        android.os.Handler(android.os.Looper.getMainLooper()).post { sessionPref?.summary = sessionSummary() }
    }

    // Actualiza la lista de "Restaurar animes ocultos" mientras Ajustes está abierto.
    private var refreshHidden: () -> Unit = {}

    private fun isHidden(anime: SAnime): Boolean = linkDataOf(anime.url)?.let { HiddenIds.contains(preferences, animeId(it)) } == true

    /** Si el ID es de un anime dentro de un enlace, lo oculta en vez de borrar el enlace completo. */
    private fun hideNested(input: String): Boolean {
        val id = parseEntryId(input) ?: return false
        val root = GoogleDrivePreferences.animeRoot(preferences, id) ?: return false
        if (id in listOf(savedEntryId(itemKey(root) ?: root))) return false
        HiddenIds.hide(preferences, id)
        refreshHidden()
        return true
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = GoogleDrivePreferences.PREF_SHOW_FILENAME
            title = "Mostrar nombre del archivo"
            summary = "Activado: muestra el nombre real del archivo.\nDesactivado: muestra \"Episodio 1\", \"Episodio 2\"…"
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)

        // Fila informativa: es un interruptor que nunca se queda encendido (ver actionPreference).
        // Al pulsarla solo vuelve a calcular el texto.
        SwitchPreferenceCompat(screen.context).apply {
            key = "session_status"
            title = "Cuenta de Google"
            summary = sessionSummary()
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, _ ->
                refreshSessionSummary()
                false
            }
        }.also {
            sessionPref = it
            screen.addPreference(it)
        }

        SwitchPreferenceCompat(screen.context).apply {
            key = GoogleDrivePreferences.PREF_SHOW_DRIVE
            title = "Mostrar mi Drive en el catálogo"
            summary = "Muestra con ☁️ las carpetas de tu cuenta de Google (requiere haber iniciado sesión en el WebView)."
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, _ ->
                cachedAnimes = null
                true
            }
        }.also(screen::addPreference)

        screen.addPreference(
            actionPreference(
                screen = screen,
                prefKey = "reload_drive",
                prefTitle = "Recargar mi Drive",
                prefSummary = "Vuelve a leer tus carpetas la próxima vez que abras el catálogo. " +
                    "Úsalo si creaste, moviste o renombraste carpetas, o si cambiaste de cuenta de Google.",
                toastText = "Mi Drive se recargará al abrir el catálogo",
            ) {
                GoogleDrivePreferences.clearCloudCache(preferences)
                // El correo se vuelve a detectar con la próxima carga (por si cambió la cuenta).
                GoogleDrivePreferences.setAccountEmail(preferences, null)
                cachedAnimes = null
                refreshSessionSummary()
            },
        )

        screen.addPreference(
            actionPreference(
                screen = screen,
                prefKey = "refresh_saved_links",
                prefTitle = "Recargar enlaces guardados",
                prefSummary = "Las entradas en emisión o desconocidas se leen al abrir Anikku; las completadas " +
                    "se guardan. Esto fuerza una nueva lectura de todas, completadas incluidas.",
                toastText = "Los enlaces se actualizarán al abrir el catálogo",
            ) {
                GoogleDrivePreferences.clearCompletedCache(preferences)
                cachedAnimes = null
                detailsCache.clear()
            },
        )

        val folderListPref = EditTextPreference(screen.context).apply {
            key = GoogleDrivePreferences.PREF_KEY
            title = "Enlaces guardados"
            summary = "Toca para editar tus enlaces guardados"
            dialogTitle = "Enlaces guardados"
            setDialogMessage(
                "Una entrada por línea.\n\nEjemplo:\nNombre::URL de Google Drive\n\n" +
                    "Al final puedes agregar ::mal o ::mal=12345 (MyAnimeList), ::e, ::c o ::d (estado) y ::fs=Fansub.\n" +
                    "Ejemplo: Mi anime::https://drive.google.com/drive/folders/abc123::c\n\n" +
                    "Las entradas marcadas como completadas se leen una sola vez y se guardan; si una cambia " +
                    "o se elimina, usa \"Recargar enlaces guardados\".\n\n" +
                    "Para eliminar una entrada, borra la línea completa.\n\n" +
                    "Para ver los cambios reflejados en el catálogo, cierra y vuelve a abrir la extensión.",
            )
            setDefaultValue("")
            setOnPreferenceChangeListener { _, _ ->
                cachedAnimes = null
                detailsCache.clear()
                true
            }
        }.also(screen::addPreference)

        lateinit var infoEditPref: EditTextPreference
        infoEditPref = EditTextPreference(screen.context).apply {
            key = GoogleDrivePreferences.PREF_INFO_INPUT_KEY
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
                    if (edits.isNotEmpty()) GoogleDrivePreferences.saveInfoEdits(preferences, edits)
                    if (fansub != null) GoogleDrivePreferences.setManualFansub(preferences, id, fansub)
                    // ::d sin ::fs también quita el fansub escrito a mano.
                    if (fansub == null && edits.any { it.override.isReset }) GoogleDrivePreferences.setManualFansub(preferences, id, null)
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
            key = GoogleDrivePreferences.REMOVE_ENTRY_KEY
            title = REMOVE_ENTRY_SETTING
            summary = "Pega aquí el ID (ID=...) que aparece en la descripción del anime"
            dialogTitle = REMOVE_ENTRY_SETTING
            setDialogMessage(
                "Pega el ID que aparece en la descripción del anime.\n\n" +
                    "Si el anime viene de una carpeta con subcarpetas, se oculta solo ese. Para quitar todo el enlace, borra su línea en Enlaces guardados. " +
                    "Los elementos de Mi Drive no se pueden eliminar desde aquí.",
            )
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                val lineToRemove = (newValue as String).trim()
                if (hideNested(lineToRemove)) {
                    cachedAnimes = null
                    Toast.makeText(screen.context, "Anime oculto; el enlace se mantiene", Toast.LENGTH_LONG).show()
                    android.os.Handler(android.os.Looper.getMainLooper()).post { removeEntryPref.text = "" }
                } else if (lineToRemove.isNotBlank()) {
                    val updated = GoogleDrivePreferences.removeEntryByLine(preferences, lineToRemove)
                    cachedAnimes = null
                    detailsCache.clear()
                    folderListPref.text = updated

                    preferences.edit().putString(GoogleDrivePreferences.REMOVE_ENTRY_KEY, "").commit()
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        removeEntryPref.text = ""
                    }
                }
                true
            }
        }
        screen.addPreference(removeEntryPref)

        val restorePref = MultiSelectListPreference(screen.context).apply {
            key = "googledrive_restore_hidden"
            title = "Restaurar animes ocultos"
            dialogTitle = "Marca los que quieres mostrar"
            setDefaultValue(emptySet<String>())
        }

        fun fillHidden() {
            val hidden = HiddenIds.all(preferences)
                .map { id ->
                    val name = preferences.getString("googledrive_shown_$id", null)
                        ?: GoogleDrivePreferences.animeName(preferences, id)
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

        screen.addMp4FixPreference()
    }
}
