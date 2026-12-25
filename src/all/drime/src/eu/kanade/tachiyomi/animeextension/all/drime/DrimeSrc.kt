package eu.kanade.tachiyomi.animeextension.all.drime

import android.content.SharedPreferences
import android.text.InputType
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import aniyomi.lib.covers.CoverKind
import aniyomi.lib.covers.CoverPalette
import aniyomi.lib.covers.OwnCovers
import aniyomi.lib.drimeextractor.DrimeExtractor
import aniyomi.lib.drimeextractor.DrimeNode
import aniyomi.lib.drimeextractor.DrimeShare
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
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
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
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class DrimeSrc :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences: SharedPreferences by getPreferencesLazy()

    // Drime entrega las fechas en ISO 8601 UTC ("2026-10-07T03:15:54.000000Z");
    // se usan solo los primeros 19 caracteres.
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private var cachedAnimes: List<SAnime>? = null

    private val extractor by lazy { DrimeExtractor(client, headers, baseUrl) }

    // MyAnimeList: el Client ID se comparte con las demás extensiones que usan la lib.
    private val malClient by lazy { MalClient(client, { MalClientIdStore.read(preferences) }) }

    private fun parseDate(raw: String): Long = runCatching { dateFormat.parse(raw.take(19))?.time ?: 0L }.getOrElse { 0L }

    private fun shareUrl(hash: String) = "$baseUrl/drive/s/$hash"

    private companion object {
        const val MAX_FOLDER_DEPTH = 10
    }

    // ── Formatos de SAnime.url ────────────────────────────────────────────────
    // Enlaces públicos:
    //  - "missing::<hash>"                                       enlace eliminado o inválido
    //  - "share::<hash>"                                         raíz del enlace: un archivo, o una carpeta solo con videos
    //  - "folder::<hash>::<hash carpeta>"                        subcarpeta hoja de un enlace
    //  - "single::<hash>::<id enlace>::<hash archivo>::<nombre>" video suelto dentro de una carpeta con subcarpetas
    // Mi Drive (token):
    //  - "drive::<hash carpeta>"                                 carpeta hoja de la cuenta
    //  - "dsingle::<hash archivo>::<nombre>"                     video suelto dentro de una carpeta con subcarpetas
    //  - "error::drive"                                          aviso cuando no se pudo cargar Mi Drive
    //
    // Formatos de SEpisode.url:
    //  - "file::<hash>::<id enlace>::<hash archivo>::<nombre>"   enlace público
    //  - "dfile::<hash archivo>::<nombre>"                       Mi Drive

    private fun hashFromAnimeUrl(url: String): String = url.substringAfter("::").substringBefore("::")

    private fun isMissing(url: String): Boolean = url.startsWith("missing::")

    private fun isError(url: String): Boolean = url.startsWith("error::")

    private fun isDriveUrl(url: String): Boolean = url.startsWith("drive::") || url.startsWith("dsingle::")

    private fun episodeUrl(shareHash: String, linkId: Long, entryHash: String, filename: String) = "file::$shareHash::$linkId::$entryHash::$filename"

    private fun requireToken(): String = DrimePreferences.getToken(preferences)
        .ifBlank { throw Exception("Configura tu token de Drime en Ajustes de la extensión") }

    // ── Navegación de carpetas (común a enlaces públicos y Mi Drive) ──────────

    private class Listing(val folder: DrimeNode, val children: List<DrimeNode>, val owner: String?)

    private interface FolderBrowser {
        /** Contenido de una subcarpeta, o null si ya no existe. */
        fun list(folder: DrimeNode): Listing?
        fun folderUrl(folder: DrimeNode, depth: Int): String
        fun singleUrl(file: DrimeNode): String
    }

    private fun publicBrowser(share: DrimeShare): FolderBrowser = object : FolderBrowser {
        override fun list(folder: DrimeNode): Listing? = extractor.fetchShare(share.hash, folder.hash)
            ?.let { Listing(it.root, it.children, it.owner) }

        override fun folderUrl(folder: DrimeNode, depth: Int): String = if (depth == 0) "share::${share.hash}" else "folder::${share.hash}::${folder.hash}"

        override fun singleUrl(file: DrimeNode): String = "single::${share.hash}::${share.linkId}::${file.hash}::${file.name}"
    }

    private fun driveBrowser(token: String): FolderBrowser = object : FolderBrowser {
        override fun list(folder: DrimeNode): Listing? = extractor.listDrive(token, folder.hash)
            ?.let { Listing(it.root ?: folder, it.children, null) }

        override fun folderUrl(folder: DrimeNode, depth: Int): String = "drive::${folder.hash}"

        override fun singleUrl(file: DrimeNode): String = "dsingle::${file.hash}::${file.name}"
    }

    // ── Construcción de animes ────────────────────────────────────────────────

    private val missingText = "Este enlace fue eliminado, está protegido o ya no es válido."

    // El ID sale de la URL interna sin el nombre del archivo: renombrar no lo cambia.
    private fun animeId(url: String): String = savedEntryId(
        when {
            url.startsWith("single::") -> url.split("::", limit = 5).let { "single::${it[1]}::${it[3]}" }
            url.startsWith("dsingle::") -> url.split("::", limit = 3).let { "dsingle::${it[1]}" }
            else -> url
        },
    )

    private fun sourceNameKey(hash: String) = "drime_source_name_$hash"

    private fun fileLinkKey(hash: String) = "drime_file_link_$hash"

    private fun ownerKey(id: String) = "drime_owner_$id"

    /** Nombre de la carpeta raíz de un anime de Mi Drive, o null si todavía no se ha visto. */
    private fun driveRoot(url: String): String? = DrimePreferences.animeRoot(preferences, animeId(url))?.removePrefix("drive:")

    /** Nombre del enlace (o de la carpeta raíz de Mi Drive) que encabeza los títulos anidados. */
    private fun searchName(entry: DrimePreferences.Entry?, url: String, name: String): String {
        val parent = if (isDriveUrl(url)) driveRoot(url) else entry?.name
        return parent?.let { nestedSearchName(name, it) } ?: name
    }

    /** Estado manual y referencia de MAL de un anime: lo escrito por su ID manda sobre lo demás. */
    private fun infoFor(entry: DrimePreferences.Entry?, url: String): Pair<MalRef?, Int> {
        val override = DrimePreferences.getInfoOverride(preferences, animeId(url))
        // Un ::mal=ID en la línea solo vale si el enlace es un único anime; ::mal (automático) vale para todos.
        val lineMal = entry?.mal?.takeIf { it == MalRef.Auto || url.startsWith("share::") }
        val status = override?.statusCode?.let { DrimePreferences.statusFromCode(it.toString()) }
            ?: entry?.status
            ?: SAnime.UNKNOWN
        return override.resolveMal(lineMal) to status
    }

    /** El fansub escrito por ID manda sobre el de la línea del enlace, y este sobre el detectado. */
    private fun fansubFor(entry: DrimePreferences.Entry?, url: String): String? {
        val id = animeId(url)
        val manual = DrimePreferences.manualFansub(preferences, id) ?: entry?.fansub
        return manual?.ifBlank { null } ?: DrimePreferences.detectedFansub(preferences, id)
    }

    /** Portada propia: disco para Mi Drive; archivo o carpeta para los enlaces públicos. */
    private fun ownCover(url: String): String? {
        val kind = when {
            isDriveUrl(url) -> CoverKind.DISK
            url.startsWith("single::") -> CoverKind.FILE
            url.startsWith("share::") && preferences.getBoolean(fileLinkKey(hashFromAnimeUrl(url)), false) -> CoverKind.FILE
            else -> CoverKind.FOLDER
        }
        return OwnCovers.url(kind, CoverPalette.DRIME)
    }

    private fun plainDescription(url: String): String = when {
        isDriveUrl(url) -> entryIdLine(animeId(url), true) + "\n\nCarpeta de tu cuenta de Drime."
        url.startsWith("share::") -> deleteHint(animeId(url))
        else -> deleteHint(animeId(url)) + "\n\nAl eliminarlo se oculta solo este anime."
    }

    /** Portada, título y estado salen de la caché de MAL, sin pedir nada a la red. */
    private fun toSAnime(entry: DrimePreferences.Entry?, item: DrimePreferences.CachedAnime): SAnime = SAnime.create().apply {
        val id = animeId(item.url)
        val root = if (isDriveUrl(item.url)) "drive:${item.root ?: item.title}" else hashFromAnimeUrl(item.url)
        DrimePreferences.rememberAnime(preferences, id, root, item.title)
        DrimePreferences.rememberFansub(preferences, id, item.fansub)
        preferences.edit().putString(ownerKey(id), item.author).apply()
        val (ref, manualStatus) = infoFor(entry, item.url)
        val mal = ref?.let { malClient.peek(it, searchName(entry, item.url, item.title)) }
        url = item.url
        title = mal?.title ?: item.title
        preferences.edit().putString("drime_shown_${animeId(item.url)}", title).apply()
        thumbnail_url = mal?.picture ?: ownCover(item.url)
        author = mal?.studios?.joinToString()?.ifBlank { null } ?: item.author
        artist = fansubFor(entry, item.url)
        status = resolveStatus(mal, manualStatus)
        description = plainDescription(item.url)
    }

    /** Consulta MyAnimeList al agregar un enlace, para que el catálogo ya muestre portada, título y estado. */
    private fun preloadMal(entry: DrimePreferences.Entry, item: DrimePreferences.CachedAnime) {
        val ref = infoFor(entry, item.url).first ?: return
        malClient.resolve(ref, searchName(entry, item.url, item.title))
    }

    private fun missingAnime(entry: DrimePreferences.Entry, hash: String): SAnime = SAnime.create().apply {
        title = "❌ ${entry.name} (Enlace eliminado, privado o inválido)"
        thumbnail_url = "https://http.cat/404"
        url = "missing::$hash"
        status = SAnime.UNKNOWN
        val id = animeId(url)
        DrimePreferences.rememberAnime(preferences, id, hash, entry.name)
        description = "$missingText\n\n" + deleteHint(id)
    }

    private fun driveErrorAnime(message: String?): SAnime = SAnime.create().apply {
        title = "⚠️ Mi Drive: no se pudo cargar"
        url = "error::drive"
        status = SAnime.UNKNOWN
        description = (message ?: "Error desconocido") +
            "\n\nRevisa tu token en Ajustes de la extensión y vuelve a abrir el catálogo."
    }

    /**
     * Misma lógica que la extensión de MediaFire:
     *  - Carpeta sin subcarpetas: un anime con sus videos como episodios.
     *  - Carpeta con subcarpetas: cada subcarpeta es un anime ("Padre - Subcarpeta")
     *    y cada video suelto de esa carpeta es un anime aparte.
     */
    private fun expandFolder(
        browser: FolderBrowser,
        listing: Listing,
        folderName: String,
        parentTitle: String,
        depth: Int = 0,
    ): List<DrimePreferences.CachedAnime> {
        if (depth > MAX_FOLDER_DEPTH) return emptyList()

        val subFolders = listing.children.filter { it.isFolder }
        val videoFiles = listing.children.filter { it.isVideo }
        val results = mutableListOf<DrimePreferences.CachedAnime>()

        if (subFolders.isEmpty()) {
            if (videoFiles.isNotEmpty()) {
                val displayTitle = if (parentTitle.isBlank()) folderName else "$parentTitle - $folderName"
                results += DrimePreferences.CachedAnime(
                    displayTitle,
                    browser.folderUrl(listing.folder, depth),
                    listing.owner,
                    FansubUtils.detect(videoFiles.map { it.name }),
                )
            }
        } else {
            videoFiles.forEach { file ->
                val baseName = file.name.substringBeforeLast('.')
                val displayTitle = if (parentTitle.isBlank()) baseName else "$parentTitle - $baseName"
                results += DrimePreferences.CachedAnime(
                    displayTitle,
                    browser.singleUrl(file),
                    listing.owner,
                    FansubUtils.detect(listOf(file.name)),
                )
            }

            subFolders.forEach { sub ->
                val subListing = browser.list(sub) ?: return@forEach
                val subTitle = if (parentTitle.isBlank()) folderName else parentTitle
                results += expandFolder(browser, subListing, sub.name, subTitle, depth + 1)
            }
        }

        return results
    }

    /** Animes (título propio y URL) que salen de un enlace. */
    private fun listAnimes(entry: DrimePreferences.Entry, share: DrimeShare): List<DrimePreferences.CachedAnime> {
        preferences.edit()
            .putString(sourceNameKey(share.hash), share.root.name)
            .putBoolean(fileLinkKey(share.hash), !share.root.isFolder)
            .apply()

        // Enlace a un solo archivo.
        if (!share.root.isFolder) {
            if (!share.root.isVideo) return emptyList()
            val fansub = FansubUtils.detect(listOf(share.root.name))
            return listOf(DrimePreferences.CachedAnime(entry.name, "share::${share.hash}", share.owner, fansub))
        }

        val listing = Listing(share.root, share.children, share.owner)
        return expandFolder(publicBrowser(share), listing, folderName = entry.name, parentTitle = "")
    }

    /**
     * Mi Drive: cada carpeta de la raíz se expande con la misma lógica que un enlace
     * público; los videos sueltos de la raíz son animes aparte.
     */
    private fun listDriveAnimes(token: String): List<DrimePreferences.CachedAnime> {
        val rootListing = extractor.listDrive(token, null) ?: return emptyList()
        val browser = driveBrowser(token)
        val results = mutableListOf<DrimePreferences.CachedAnime>()

        rootListing.children.filter { it.isVideo }.forEach { file ->
            val baseName = file.name.substringBeforeLast('.')
            val fansub = FansubUtils.detect(listOf(file.name))
            results += DrimePreferences.CachedAnime(baseName, browser.singleUrl(file), null, fansub, baseName)
        }

        rootListing.children.filter { it.isFolder }.forEach { folder ->
            val listing = browser.list(folder) ?: return@forEach
            results += expandFolder(browser, listing, folder.name, parentTitle = "").map { it.copy(root = folder.name) }
        }

        return results
    }

    // ── Catálogo ──────────────────────────────────────────────────────────────

    /**
     * Enlaces públicos. Los completados (a mano o según MyAnimeList) se guardan en disco y no
     * se vuelven a pedir; los demás se leen una vez por sesión.
     */
    private fun buildLinkAnimes(entries: List<DrimePreferences.Entry>): List<SAnime> {
        val diskCache = DrimePreferences.readPublicCache(preferences)
        val newDiskCache = mutableMapOf<String, List<DrimePreferences.CachedAnime>>()
        val results = mutableListOf<SAnime>()

        entries.forEach { entry ->
            val link = extractor.parseLink(entry.url) ?: return@forEach
            // El nombre forma parte de la clave porque define los títulos ("Nombre - Subcarpeta").
            val cacheKey = "${link.hash}::${entry.name}"

            val cached = diskCache[cacheKey]?.takeIf { list -> list.all { toSAnime(entry, it).status == SAnime.COMPLETED } }
            val items = cached ?: run {
                val share = extractor.fetchShare(link.hash)
                if (share == null) {
                    // Un enlace caído nunca se guarda en disco.
                    results += missingAnime(entry, link.hash)
                    return@forEach
                }
                listAnimes(entry, share)
            }

            val animes = items.map { toSAnime(entry, it) }
            results += animes
            if (animes.isNotEmpty() && animes.all { it.status == SAnime.COMPLETED }) newDiskCache[cacheKey] = items
        }

        // Poda: solo quedan en disco los enlaces que siguen guardados y completados.
        if (newDiskCache != diskCache) DrimePreferences.writePublicCache(preferences, newDiskCache)
        return results.filterNot(::isHidden)
    }

    /** Mi Drive: se lee del disco; solo se reconstruye si no hay caché o se pide "Recargar mi Drive". */
    private fun loadDriveAnimes(token: String): List<SAnime> {
        val items = DrimePreferences.readDriveCache(preferences)
            ?: listDriveAnimes(token).also { DrimePreferences.writeDriveCache(preferences, it) }
        return items.map { toSAnime(null, it) }.filterNot(::isHidden)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        cachedAnimes?.let { return AnimesPage(it, false) }

        // El extractor es bloqueante (consulta la API de Drime): se ejecuta en IO.
        val linkAnimes = withContext(Dispatchers.IO) { buildLinkAnimes(DrimePreferences.getEntries(preferences)) }

        // Un fallo de Mi Drive (token inválido, red) no debe tumbar los enlaces públicos:
        // se muestra un aviso y no se guarda en caché para reintentar la próxima vez.
        var cacheable = true
        val token = DrimePreferences.getToken(preferences)
        val driveAnimes = if (token.isNotBlank() && DrimePreferences.showDrive(preferences)) {
            try {
                withContext(Dispatchers.IO) { loadDriveAnimes(token) }
            } catch (e: Exception) {
                cacheable = false
                listOf(driveErrorAnime(e.message))
            }
        } else {
            emptyList()
        }

        val animes = linkAnimes + driveAnimes
        if (cacheable) cachedAnimes = animes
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
                ?: throw Exception("URL de Drime inválida")

            // Evita guardar el mismo enlace dos veces con nombres distintos.
            DrimePreferences.findByHash(preferences, link.hash)?.let { existing ->
                throw Exception("Este enlace ya está guardado como \"${existing.name}\"")
            }

            val share = withContext(Dispatchers.IO) { extractor.fetchShare(link.hash) }
                ?: throw Exception("El enlace no existe, fue eliminado o requiere contraseña")

            val resolvedName = nameFilter?.state?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: if (share.root.isFolder) share.root.name else share.root.name.substringBeforeLast('.')

            val manualStatus = suffixes.statusCode?.let { DrimePreferences.statusFromCode(it.toString()) }
                ?: statusFilter?.manualStatus
                ?: SAnime.UNKNOWN
            // "Automático" busca en MyAnimeList, salvo que haya un estado escrito a mano o falte el Client ID.
            val autoMal = MalRef.Auto.takeIf { suffixes.statusCode == null && statusFilter?.isAuto == true && malClient.isConfigured }
            val fansub = filters.firstInstanceOrNull<FansubFilter>()?.state?.replace(":", "")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: urlFansub?.ifBlank { null }
            val entry = DrimePreferences.Entry(resolvedName, shareUrl(link.hash), manualStatus, suffixes.mal ?: autoMal, fansub)

            // Se arman los animes antes de guardar: si no hay videos, no se guarda nada.
            val items = withContext(Dispatchers.IO) { listAnimes(entry, share) }
            if (items.isEmpty()) {
                throw Exception("No se encontraron videos en ese enlace")
            }

            DrimePreferences.addEntry(preferences, entry)
            cachedAnimes = null

            val animes = withContext(Dispatchers.IO) {
                items.forEach { HiddenIds.unhide(preferences, animeId(it.url)) }
                items.forEach { preloadMal(entry, it) }
                items.map { toSAnime(entry, it) }
            }
            return AnimesPage(animes, false)
        }

        val all = getPopularAnime(page)
        // El filtro "Mostrar" manda; también se puede escribir "nube" o "publico" en la lupa.
        val word = query.trim().lowercase()
        val scope = filters.firstInstanceOrNull<ScopeFilter>()?.state?.takeIf { it != 0 }
            ?: when (word) {
                "nube" -> 1
                "publico", "público" -> 2
                else -> 0
            }
        val text = if (word in listOf("nube", "publico", "público")) "" else query.trim()
        val results = all.animes.filter { anime ->
            val cloud = isDriveUrl(anime.url) || isError(anime.url)
            (scope == 0 || cloud == (scope == 1)) && (text.isBlank() || matches(anime, text))
        }
        return AnimesPage(results, false)
    }

    /** Título, nombre propio, nombre guardado o de la carpeta raíz, nombre en Drime o ID. */
    private fun matches(anime: SAnime, query: String): Boolean {
        if (isError(anime.url)) return false
        val id = animeId(anime.url)
        val names = mutableListOf(anime.title, DrimePreferences.animeName(preferences, id))
        if (isDriveUrl(anime.url)) {
            names += driveRoot(anime.url)
        } else {
            val hash = hashFromAnimeUrl(anime.url)
            names += DrimePreferences.findByHash(preferences, hash)?.name
            names += preferences.getString(sourceNameKey(hash), null)
        }
        return parseEntryId(query) == id || names.any { it?.contains(query, ignoreCase = true) == true }
    }

    override fun getFilterList() = AnimeFilterList(
        InfoFilter("Pega una URL de carpeta o archivo compartido de Drime para agregarlo"),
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

    // ── Detalles ──────────────────────────────────────────────────────────────

    // La url interna no es una ruta del sitio (ver formatos arriba): la del webview se
    // reconstruye según el tipo de entrada.
    override fun getAnimeUrl(anime: SAnime): String = when {
        isDriveUrl(anime.url) || isError(anime.url) -> "$baseUrl/drive"
        else -> shareUrl(hashFromAnimeUrl(anime.url))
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
        if (isError(animeUrl)) return@withContext anime
        val id = animeId(animeUrl)
        if (isMissing(animeUrl)) {
            return@withContext anime.apply { description = "$missingText\n\n" + deleteHint(id) }
        }

        val cloud = isDriveUrl(animeUrl)
        val entry = if (cloud) null else DrimePreferences.findByHash(preferences, hashFromAnimeUrl(animeUrl))
        // Sin saber de dónde viene, se deja como está.
        if (if (cloud) driveRoot(animeUrl) == null else entry == null) return@withContext anime
        val name = DrimePreferences.animeName(preferences, id) ?: anime.title
        val (ref, manualStatus) = infoFor(entry, animeUrl)

        anime.apply {
            // Se limpia lo que MAL haya puesto antes; si sigue habiendo MAL, se vuelve a aplicar.
            title = name
            genre = null
            author = preferences.getString(ownerKey(id), null)
            artist = fansubFor(entry, animeUrl)
            status = manualStatus
            ownCover(animeUrl)?.let { thumbnail_url = it }
            description = plainDescription(animeUrl)

            if (ref != null) {
                val query = searchName(entry, animeUrl, name)
                val resolution = malClient.resolve(ref, query)
                description = malResolutionDescription(resolution, ref, name, id, !cloud)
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
        val url = anime.url
        val cloud = isDriveUrl(url)
        val entry = if (cloud) null else DrimePreferences.findByHash(preferences, hashFromAnimeUrl(url))
        if (if (cloud) driveRoot(url) == null else entry == null) return null
        val ref = infoFor(entry, url).first ?: return null
        val name = DrimePreferences.animeName(preferences, animeId(url)) ?: anime.title
        val resolution = malClient.resolve(ref, searchName(entry, url, name))
        return malEpisodeLabel((resolution as? MalResolution.Matched)?.mal)
    }

    private fun episodesFromChildren(anime: SAnime, children: List<DrimeNode>, urlOf: (DrimeNode) -> String): List<SEpisode> {
        val videoFiles = children.filter { it.isVideo }

        val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(videoFiles, { it.name }, showFilename)
        val label = unknownLabel(anime, sorted.map { it.display })
        return sorted
            .map { seasoned ->
                SEpisode.create().apply {
                    url = urlOf(seasoned.item)
                    name = label?.takeIf { seasoned.display.isUnknown } ?: seasoned.display.name
                    episode_number = seasoned.display.episodeNumber
                    // La app usa estas fechas para estimar el próximo episodio
                    // de los animes marcados como "En emisión".
                    date_upload = parseDate(seasoned.item.created)
                }
            }
    }

    private fun singleEpisode(anime: SAnime, node: DrimeNode, url: String): SEpisode {
        val display = FilenameUtils.buildEpisodeDisplay(node.name, showFilename)
        return SEpisode.create().apply {
            this.url = url
            name = unknownLabel(anime, listOf(display)) ?: display.name
            episode_number = 1f
            date_upload = parseDate(node.created)
        }
    }

    private fun looseVideoNode(hash: String, filename: String) = DrimeNode(
        id = 0,
        hash = hash,
        name = filename,
        type = "video",
        extension = filename.substringAfterLast('.', "").lowercase(),
        size = 0,
        created = "",
    )

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> = withContext(Dispatchers.IO) { listEpisodes(anime) }

    // Bloqueante (consulta la API de Drime): se llama desde Dispatchers.IO.
    private fun listEpisodes(anime: SAnime): List<SEpisode> {
        val animeUrl = anime.url
        if (isMissing(animeUrl) || isError(animeUrl)) return emptyList()

        return when {
            // Mi Drive: carpeta hoja.
            animeUrl.startsWith("drive::") -> {
                val listing = extractor.listDrive(requireToken(), hashFromAnimeUrl(animeUrl)) ?: return emptyList()
                episodesFromChildren(anime, listing.children) { "dfile::${it.hash}::${it.name}" }
            }

            // Mi Drive: video suelto (el archivo viene completo en la URL, sin pedir nada a la red).
            animeUrl.startsWith("dsingle::") -> {
                val parts = animeUrl.split("::", limit = 3)
                listOf(singleEpisode(anime, looseVideoNode(parts[1], parts[2]), "dfile::${parts[1]}::${parts[2]}"))
            }

            // Enlace público: video suelto.
            animeUrl.startsWith("single::") -> {
                val parts = animeUrl.split("::", limit = 5)
                val node = looseVideoNode(parts[3], parts[4])
                listOf(singleEpisode(anime, node, episodeUrl(parts[1], parts[2].toLong(), node.hash, node.name)))
            }

            // Enlace público: subcarpeta hoja.
            animeUrl.startsWith("folder::") -> {
                val hash = hashFromAnimeUrl(animeUrl)
                val folderHash = animeUrl.split("::", limit = 3)[2]
                val share = extractor.fetchShare(hash, folderHash) ?: return emptyList()
                episodesFromChildren(anime, share.children) { episodeUrl(share.hash, share.linkId, it.hash, it.name) }
            }

            // Enlace público: raíz (un archivo o una carpeta solo con videos).
            else -> {
                val share = extractor.fetchShare(hashFromAnimeUrl(animeUrl)) ?: return emptyList()
                when {
                    share.root.isFolder -> episodesFromChildren(anime, share.children) {
                        episodeUrl(share.hash, share.linkId, it.hash, it.name)
                    }
                    share.root.isVideo -> listOf(
                        singleEpisode(anime, share.root, episodeUrl(share.hash, share.linkId, share.root.hash, share.root.name)),
                    )
                    else -> emptyList()
                }
            }
        }
    }

    // ── Hosters ───────────────────────────────────────────────────────────────

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) { resolveVideos(episode).toHosterList() }

    // Bloqueante: se llama desde Dispatchers.IO.
    private fun resolveVideos(episode: SEpisode): List<Video> {
        if (episode.url.startsWith("dfile::")) {
            val parts = episode.url.split("::", limit = 3)
            return extractor.videoFromDriveFile(requireToken(), parts[1], parts[2])
        }

        val parts = episode.url.split("::", limit = 5)
        val shareHash = parts[1]
        val linkId = parts[2].toLong()
        val entryHash = parts[3]
        val filename = parts[4]
        return extractor.videoFromFile(shareHash, linkId, entryHash, filename)
    }

    private val showFilename: Boolean
        get() = DrimePreferences.showFilename(preferences)

    // ── Preferencias ──────────────────────────────────────────────────────────

    private fun tokenSummary(token: String) = if (token.isBlank()) "No configurado" else "Configurado (oculto)"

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
        val root = DrimePreferences.animeRoot(preferences, id) ?: return false
        if (id in listOf(savedEntryId("share::$root"), savedEntryId("missing::$root"))) return false
        HiddenIds.hide(preferences, id)
        refreshHidden()
        return true
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = DrimePreferences.PREF_SHOW_FILENAME
            title = "Mostrar nombre del archivo"
            summary = "Activado: muestra el nombre real del archivo.\nDesactivado: muestra \"Episodio 1\", \"Episodio 2\"…"
            setDefaultValue(false)
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = DrimePreferences.PREF_TOKEN
            title = "Token de API de Drime (Mi Drive)"
            summary = tokenSummary(DrimePreferences.getToken(preferences))
            dialogTitle = "Token de API de Drime"
            setDialogMessage(
                "Para ver las carpetas de tu cuenta en el catálogo:\n\n" +
                    "1. Entra a Drime → Configuración → Developers.\n" +
                    "2. En \"API access tokens\" pulsa \"Create token\" y elige el permiso \"Read Only\".\n" +
                    "3. Copia el token (se muestra una sola vez) y pégalo aquí.\n\n" +
                    "El token no caduca y puedes borrarlo desde Drime cuando quieras.\n\n" +
                    "Para ver los cambios, cierra y vuelve a abrir la extensión.",
            )
            setDefaultValue("")
            setOnBindEditTextListener { editText ->
                editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            setOnPreferenceChangeListener { pref, newValue ->
                cachedAnimes = null
                // Otra cuenta (o token) implica otro Drive: la caché anterior ya no sirve.
                DrimePreferences.clearDriveCache(preferences)
                pref.summary = tokenSummary((newValue as String).trim())
                true
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = DrimePreferences.PREF_SHOW_DRIVE
            title = "Mostrar mi Drive en el catálogo"
            summary = "Solo se usa si hay un token configurado."
            setDefaultValue(true)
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
                    "Úsalo si creaste, moviste o renombraste carpetas en tu Drive.",
                toastText = "Mi Drive se recargará al abrir el catálogo",
            ) {
                DrimePreferences.clearDriveCache(preferences)
                cachedAnimes = null
            },
        )

        screen.addPreference(
            actionPreference(
                screen = screen,
                prefKey = "refresh_public_links",
                prefTitle = "Refrescar enlaces públicos",
                prefSummary = "Los enlaces en emisión o desconocidos se actualizan al abrir Anikku; los completados " +
                    "se guardan. Esto fuerza una nueva lectura de todos, completados incluidos.",
                toastText = "Los enlaces se actualizarán al abrir el catálogo",
            ) {
                DrimePreferences.clearPublicCache(preferences)
                cachedAnimes = null
            },
        )

        val linkListPref = EditTextPreference(screen.context).apply {
            key = DrimePreferences.PREF_KEY
            title = "Enlaces guardados"
            summary = "Toca para editar tus enlaces guardados"
            dialogTitle = "Enlaces guardados"
            setDialogMessage(
                "Una entrada por línea.\n\nEjemplo:\nNombre::URL de Drime\n\n" +
                    "Al final puedes agregar ::mal o ::mal=12345 (MyAnimeList), ::e, ::c o ::d (estado) y ::fs=Fansub.\n" +
                    "Ejemplo: Mi anime::https://app.drime.cloud/drive/s/abc123::e\n\n" +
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
            key = DrimePreferences.PREF_INFO_INPUT_KEY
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
                    if (edits.isNotEmpty()) DrimePreferences.saveInfoEdits(preferences, edits)
                    if (fansub != null) DrimePreferences.setManualFansub(preferences, id, fansub)
                    // ::d sin ::fs también quita el fansub escrito a mano.
                    if (fansub == null && edits.any { it.override.isReset }) DrimePreferences.setManualFansub(preferences, id, null)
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
            key = DrimePreferences.REMOVE_ENTRY_KEY
            title = REMOVE_ENTRY_SETTING
            summary = "Pega aquí el ID (ID=...) que aparece en la descripción del anime"
            dialogTitle = REMOVE_ENTRY_SETTING
            setDialogMessage(
                "Pega el ID que aparece en la descripción del anime.\n\n" +
                    "Si el anime viene de una carpeta con subcarpetas, se oculta solo ese. Para quitar todo el enlace, borra su línea en Enlaces guardados. " +
                    "Las carpetas de Mi Drive no se pueden eliminar desde aquí.",
            )
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                val lineToRemove = (newValue as String).trim()
                if (hideNested(lineToRemove)) {
                    cachedAnimes = null
                    Toast.makeText(screen.context, "Anime oculto; el enlace se mantiene", Toast.LENGTH_LONG).show()
                    android.os.Handler(android.os.Looper.getMainLooper()).post { removeEntryPref.text = "" }
                } else if (lineToRemove.isNotBlank()) {
                    val updated = DrimePreferences.removeEntryByLine(preferences, lineToRemove)
                    cachedAnimes = null
                    linkListPref.text = updated

                    preferences.edit().putString(DrimePreferences.REMOVE_ENTRY_KEY, "").commit()
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        removeEntryPref.text = ""
                    }
                }
                true
            }
        }
        screen.addPreference(removeEntryPref)

        val restorePref = MultiSelectListPreference(screen.context).apply {
            key = "drime_restore_hidden"
            title = "Restaurar animes ocultos"
            dialogTitle = "Marca los que quieres mostrar"
            setDefaultValue(emptySet<String>())
        }

        fun fillHidden() {
            val hidden = HiddenIds.all(preferences)
                .map { id ->
                    val name = preferences.getString("drime_shown_$id", null)
                        ?: DrimePreferences.animeName(preferences, id)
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
