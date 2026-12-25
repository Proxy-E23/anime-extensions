package eu.kanade.tachiyomi.animeextension.all.meganz

import android.content.Context
import android.content.SharedPreferences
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
import aniyomi.lib.malclient.HiddenIds
import aniyomi.lib.malclient.InfoOverride
import aniyomi.lib.malclient.MAL_INFO_SETTING
import aniyomi.lib.malclient.MalAnime
import aniyomi.lib.malclient.MalClient
import aniyomi.lib.malclient.MalClientIdStore
import aniyomi.lib.malclient.MalRef
import aniyomi.lib.malclient.MalResolution
import aniyomi.lib.malclient.REMOVE_ENTRY_SETTING
import aniyomi.lib.malclient.addMalClientIdPreference
import aniyomi.lib.malclient.applyMalMetadata
import aniyomi.lib.malclient.forEntry
import aniyomi.lib.malclient.forName
import aniyomi.lib.malclient.malEpisodeLabel
import aniyomi.lib.malclient.malResolutionDescription
import aniyomi.lib.malclient.parseEntryId
import aniyomi.lib.malclient.parseInfoEdits
import aniyomi.lib.malclient.parseLineSuffixes
import aniyomi.lib.malclient.resolveStatus
import aniyomi.lib.malclient.savedEntryHint
import aniyomi.lib.malclient.savedEntryId
import aniyomi.lib.megaextractor.MegaApiException
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.megaextractor.MegaLink
import aniyomi.lib.megaextractor.MegaNode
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
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Source
abstract class Mega :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val extractor by lazy { MegaExtractor(client) }

    // MyAnimeList: el Client ID se comparte con las demás extensiones que usan la lib (ver Ajustes).
    private val malClient by lazy { MalClient(client, { MalClientIdStore.read(preferences) }) }

    // Lo que MAL ya tiene en caché de esta entrada (sin red); null si no usa MAL o aún no se resolvió.
    private fun cachedMal(entry: MegaPreferences.Entry): MalAnime? = entry.mal?.let { malClient.peek(it, entry.name) }

    private var cachedAnimes: List<SAnime>? = null

    // Preferencia del email: se guarda para repintar el estado de la sesión sin reabrir Ajustes.
    private var emailPref: EditTextPreference? = null

    // Verdadero si la última carga del Cloud Drive falló (posible sesión vencida); pinta el estado en amarillo.
    private var cloudDriveLoadFailed = false

    // Caché en memoria del árbol de cada carpeta ya listada (handle -> nodos
    // descifrados), para no volver a golpear la API ni redescifrar al
    // navegar entre catálogo, detalles y episodios de la misma carpeta.
    private val nodeCache = mutableMapOf<String, List<MegaNode>>()

    // Caché en memoria de metadata de archivo único (handle -> meta), por la
    // misma razón.
    private val singleFileMetaCache = mutableMapOf<String, MegaExtractor.SingleFileMeta>()

    private fun resolveSingleFileCached(link: MegaLink.File): MegaExtractor.SingleFileMeta = singleFileMetaCache.getOrPut(link.handle) {
        extractor.resolveSingleFile(link).also {
            MegaPreferences.rememberFansub(preferences, "f:${link.handle}", FansubUtils.detect(listOf(it.name)))
        }
    }

    /**
     * Intenta iniciar sesión y muestra el resultado por Toast. [pin] llega
     * en el mismo llamado que [password] (parseado del campo único
     * "contraseña::código" en Ajustes) para no depender de que algún estado
     * sobreviva entre dos campos separados -- eso fue justamente lo que
     * fallaba antes.
     *
     * El trabajo real (red + PBKDF2 de 100.000 vueltas) corre en un hilo
     * aparte: llamarlo directo desde el listener de la preferencia lo
     * dejaba corriendo en el hilo principal, lo que congelaba la UI unos
     * segundos en equipos de gama baja -- eso era el "error" real, no una
     * excepción. Los Toast se postean de vuelta al hilo principal con
     * Handler/Looper, igual que ya hace el campo de eliminar enlace más
     * abajo en este archivo.
     */
    private fun attemptLogin(context: Context, email: String, password: String, pin: String?) {
        if (email.isBlank()) {
            Toast.makeText(context, "Primero escribe tu email de MEGA arriba.", Toast.LENGTH_SHORT).show()
            return
        }
        if (password.isBlank()) {
            Toast.makeText(context, "Escribe tu contraseña de MEGA.", Toast.LENGTH_SHORT).show()
            return
        }

        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        fun showToast(message: String, long: Boolean = false) {
            mainHandler.post { Toast.makeText(context, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show() }
        }

        showToast(
            "Iniciando sesión con MEGA... Si tu cuenta pide resolver un desafío de seguridad, " +
                "esto puede demorar bastante (hasta un par de minutos) -- no cierres la app mientras tanto.",
            long = true,
        )

        Thread {
            try {
                extractor.login(email, password, pin)
                MegaPreferences.clearCloudCache(preferences)
                cloudDriveLoadFailed = false
                cachedAnimes = null // para que el Cloud Drive aparezca (o desaparezca) en el catálogo
                refreshSessionSummary()
                showToast("Sesión de MEGA iniciada como $email.")
            } catch (e: MegaApiException) {
                when (e.code) {
                    -26 -> showToast(
                        "Esta cuenta tiene verificación en dos pasos. Escribe de nuevo la contraseña arriba, " +
                            "agregando \"::\" y el código, por ejemplo: tucontraseña::123456",
                        long = true,
                    )
                    -9 -> showToast("Email o contraseña incorrectos.")
                    else -> showToast("Error al iniciar sesión (código ${e.code}).")
                }
            } catch (e: UnsupportedOperationException) {
                showToast(e.message ?: "Esta cuenta de MEGA no está soportada todavía.", long = true)
            } catch (e: Exception) {
                showToast("Error al iniciar sesión: ${e.message}")
            }
        }.start()
    }

    private val showFilename: Boolean
        get() = MegaPreferences.showFilename(preferences)

    // ── Catálogo ──────────────────────────────────────────────────────────────

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        cachedAnimes?.let { return AnimesPage(it, false) }

        val animeList = mutableListOf<SAnime>()

        // Un fallo del Cloud Drive (sesión vencida, red) no debe tumbar los
        // enlaces guardados: se muestra un aviso y no se guarda el resultado
        // en memoria, para reintentar la próxima vez que se abra el catálogo.
        var cacheable = true
        if (MegaPreferences.showCloudDrive(preferences) && extractor.isLoggedIn()) {
            try {
                // El extractor es bloqueante (API de MEGA + descifrado): se ejecuta en IO.
                animeList += withContext(Dispatchers.IO) { loadCloudDriveAnimes() }
                cloudDriveLoadFailed = false
            } catch (e: Exception) {
                cloudDriveLoadFailed = true
                cacheable = false
                animeList += cloudDriveErrorAnime(e.message)
            }
        }

        animeList += withContext(Dispatchers.IO) { buildEntryAnimes(MegaPreferences.getEntries(preferences)) }

        if (cacheable) cachedAnimes = animeList
        return AnimesPage(animeList, false)
    }

    /**
     * Enlaces guardados. Las carpetas marcadas como completadas se comprueban
     * una sola vez y se recuerdan en disco; las demás (en emisión o
     * desconocido) se comprueban una vez por sesión. Los archivos únicos no
     * piden nada al construirse, así que no necesitan caché.
     */
    private fun buildEntryAnimes(entries: List<MegaPreferences.Entry>): List<SAnime> {
        val verified = MegaPreferences.readVerifiedFolders(preferences)
        val newVerified = mutableSetOf<String>()
        val results = mutableListOf<SAnime>()

        entries.forEach { entry ->
            val link = extractor.parseLink(entry.url) ?: return@forEach
            val mal = cachedMal(entry)

            when (link) {
                is MegaLink.File -> {
                    results += buildSingleFileAnime(entry.name, entry.url, status = resolveStatus(mal, entry.status), mal = mal)
                }

                is MegaLink.Folder -> {
                    val completed = resolveStatus(mal, entry.status) == SAnime.COMPLETED
                    if (completed && entry.url in verified) {
                        newVerified += entry.url
                        results += folderAnime(entry, link, mal)
                    } else {
                        val alive = isFolderAlive(link)
                        results += if (alive) folderAnime(entry, link, mal) else deletedFolderAnime(entry)
                        // Una carpeta que falló (borrada o error de red) nunca se guarda como verificada.
                        if (completed && alive) newVerified += entry.url
                    }
                }
            }
        }

        // Poda: solo quedan en disco las carpetas que siguen guardadas y completadas.
        if (newVerified != verified) MegaPreferences.writeVerifiedFolders(preferences, newVerified)
        return results
    }

    /**
     * El nombre real de un archivo único se resuelve de forma perezosa en
     * los detalles, igual que hacen Drive/MediaFire.
     */
    private fun buildSingleFileAnime(
        entryName: String,
        entryUrl: String,
        sizeLabel: String? = null,
        status: Int = SAnime.UNKNOWN,
        mal: MalAnime? = null,
    ): SAnime = SAnime.create().apply {
        title = mal?.title ?: entryName
        url = MegaLinkData(entryUrl, "single", sizeLabel?.let { MegaLinkDataInfo(entryName, it) }).toJsonString()
        thumbnail_url = mal?.picture ?: ownCover(CoverKind.FILE, isTransferUrl(entryUrl))
        description = removeEntryHint(entryUrl)
        this.status = status
        artist = linkFansub(entryUrl)
    }

    /**
     * Lista la carpeta para detectar si fue eliminada (entrada "fantasma" con
     * instrucciones de borrado) o si sigue viva. De paso deja los nodos en
     * [nodeCache] para el resto de la sesión.
     */
    private fun isFolderAlive(link: MegaLink.Folder): Boolean = try {
        extractor.listFolder(link).also {
            nodeCache[link.handle] = it
            rememberFolderShape(link, it)
        }
        true
    } catch (e: Exception) {
        false
    }

    private fun isTransferUrl(url: String): Boolean = "transfer.it/t/" in url

    // La forma de una carpeta (¿hay videos en 2 o más carpetas?) se recuerda por enlace: se calcula cuando se
    // cargan sus nodos (catálogo o episodios), así la portada no depende de que estén en memoria.
    private fun folderKey(link: MegaLink.Folder): String = "${if (link.isTransfer) "t" else "m"}:${link.handle}"

    private fun rememberFolderShape(link: MegaLink.Folder, nodes: List<MegaNode>) {
        val foldersWithVideos = nodes.filter { !it.isFolder && isVideoName(it.name) }.mapNotNull { it.parentHandle }.toSet()
        MegaPreferences.setTreeFolder(preferences, folderKey(link), foldersWithVideos.size >= 2)
        val names = nodes.filter { !it.isFolder && isVideoName(it.name) && (link.subFileHandle == null || it.handle == link.subFileHandle) }.map { it.name }
        MegaPreferences.rememberFansub(preferences, folderKey(link), FansubUtils.detect(names))
    }

    private fun folderCover(link: MegaLink.Folder): String? {
        val kind = when {
            link.subFileHandle != null -> CoverKind.FILE
            MegaPreferences.isTreeFolder(preferences, folderKey(link)) -> CoverKind.TREE
            else -> CoverKind.FOLDER
        }
        return ownCover(kind, link.isTransfer)
    }

    private fun ownCover(kind: CoverKind, transfer: Boolean): String? = OwnCovers.url(kind, if (transfer) CoverPalette.TRANSFER else CoverPalette.MEGA)

    // ── Fansub ──

    // Clave del fansub detectado: se calcula con los nombres de archivo de cada enlace.
    private fun fansubKey(url: String): String? = when (val link = extractor.parseLink(url)) {
        is MegaLink.Folder -> folderKey(link)
        is MegaLink.File -> "f:${link.handle}"
        null -> null
    }

    /** El fansub escrito por ID manda sobre el de la línea del enlace, y este sobre el detectado. */
    private fun fansubFor(id: String, autoKey: String?, lineFansub: String?): String? = (MegaPreferences.manualFansub(preferences, id) ?: lineFansub)?.ifBlank { null }
        ?: autoKey?.let { MegaPreferences.detectedFansub(preferences, it) }

    private fun linkFansub(url: String): String? = fansubFor(savedEntryId(url), fansubKey(url), MegaPreferences.findByUrl(preferences, url)?.fansub)

    // ── Ocultar carpetas de la nube ──

    // Actualiza la lista de "Restaurar animes ocultos" mientras Ajustes está abierto.
    private var refreshHidden: () -> Unit = {}

    private fun isHidden(anime: SAnime): Boolean = cloudHandle(anime.url)?.let { HiddenIds.contains(preferences, savedEntryId(it)) } == true

    /** Si el ID es de una carpeta de la nube, la oculta; los enlaces guardados se eliminan como siempre. */
    private fun hideCloudFolder(input: String): Boolean {
        val id = parseEntryId(input) ?: return false
        val email = extractor.loggedInEmail() ?: return false
        val isFolder = MegaPreferences.readCloudCache(preferences, email)
            ?.any { entry -> cloudHandle(entry.url)?.let(::savedEntryId) == id } == true
        if (!isFolder) return false
        HiddenIds.hide(preferences, id)
        refreshHidden()
        return true
    }

    private fun diskCover(): String? = ownCover(CoverKind.DISK, transfer = false)

    // Portada propia de un enlace guardado, para cuando MAL no pone una (o ya se quitó).
    private fun entryCover(type: String, url: String): String? = if (type == "single") {
        ownCover(CoverKind.FILE, isTransferUrl(url))
    } else {
        (extractor.parseLink(url) as? MegaLink.Folder)?.let(::folderCover) ?: ownCover(CoverKind.FOLDER, isTransferUrl(url))
    }

    private fun folderAnime(entry: MegaPreferences.Entry, link: MegaLink.Folder, mal: MalAnime? = null): SAnime = SAnime.create().apply {
        title = mal?.title ?: entry.name
        url = MegaLinkData(entry.url, "multi").toJsonString()
        thumbnail_url = mal?.picture ?: folderCover(link)
        description = removeEntryHint(entry.url)
        status = resolveStatus(mal, entry.status)
        artist = linkFansub(entry.url)
    }

    private fun deletedFolderAnime(entry: MegaPreferences.Entry): SAnime = SAnime.create().apply {
        title = "❌ ${entry.name} (Carpeta eliminada o inválida)"
        thumbnail_url = "https://http.cat/404"
        url = MegaLinkData(
            entry.url,
            "error404",
            MegaLinkDataInfo(entry.name, entry.url),
        ).toJsonString()
        status = SAnime.UNKNOWN
        description = "Esta carpeta fue eliminada o el link ya no es válido.\n\n" + removeEntryHint(entry.url)
    }

    private fun buildFolderAnime(entry: MegaPreferences.Entry, link: MegaLink.Folder): SAnime = if (isFolderAlive(link)) folderAnime(entry, link, cachedMal(entry)) else deletedFolderAnime(entry)

    /**
     * Texto reutilizado en la descripción de cada entrada para poder eliminarla desde
     * Ajustes → Eliminar anime guardado, pegando su ID (calculado a partir de la URL).
     */
    private fun removeEntryHint(entryUrl: String): String = savedEntryHint(entryUrl)

    /**
     * Entradas sintéticas del Cloud Drive de la cuenta logueada -- no vienen
     * de un link pegado a mano. La estructura se lee de MEGA una sola vez y
     * se guarda en disco: después se muestra al instante, sin pedir nada,
     * hasta que se pulse "Recargar mi Cloud Drive" en Ajustes o cambie la
     * cuenta. Si la lectura falla, se lanza la excepción para que
     * [getPopularAnime] muestre un aviso y no guarde nada.
     */
    private fun loadCloudDriveAnimes(): List<SAnime> {
        val email = extractor.loggedInEmail() ?: return emptyList()

        val overrides = MegaPreferences.getInfoOverrides(preferences)

        MegaPreferences.readCloudCache(preferences, email)?.let { cached ->
            return cached.map { cloudAnime(it, email, overrides) }.filterNot(::isHidden)
        }

        val entries = buildCloudDriveEntries()
        // Un Drive vacío no se guarda: podría ser una lectura fallida y así se reintenta.
        if (entries.isNotEmpty()) MegaPreferences.writeCloudCache(preferences, email, entries)
        return entries.map { cloudAnime(it, email, overrides) }.filterNot(::isHidden)
    }

    /**
     * Se genera una entrada por cada CARPETA DE PRIMER NIVEL del Cloud Drive,
     * más una entrada aparte para los videos que estén sueltos directo en la
     * raíz (fuera de cualquier carpeta), si los hay. Subcarpetas anidadas
     * dentro de una carpeta de primer nivel se aplanan: sus videos se listan
     * como episodios de esa misma entrada, sin crear más niveles.
     *
     * Una carpeta es "de primer nivel" si su padre no es, a su vez, otra
     * carpeta de la lista -- es decir, cuelga directo de la raíz del Cloud
     * Drive. No hace falta conocer el handle exacto de esa raíz (el nodo
     * tipo ROOT ya viene descartado desde MegaApi.listCloudDrive): alcanza
     * con ver que ningún nodo tiene ese handle como propio.
     */
    private fun buildCloudDriveEntries(): List<MegaPreferences.CloudEntry> {
        val nodes = extractor.listCloudDrive().also { nodeCache[CLOUD_DRIVE_HANDLE] = it }

        val folderHandles = nodes.filter { it.isFolder }.map { it.handle }.toSet()
        val topLevelFolders = nodes.filter { it.isFolder && it.parentHandle !in folderHandles }
        val rootLooseVideos = nodes.filter { !it.isFolder && it.parentHandle !in folderHandles && isVideoName(it.name) }

        // Fansubs de cada carpeta de primer nivel, incluidas sus subcarpetas.
        val parents = nodes.associate { it.handle to it.parentHandle }
        val topHandles = topLevelFolders.map { it.handle }.toSet()
        nodes.filter { !it.isFolder && isVideoName(it.name) }
            .groupBy { video -> generateSequence(video.parentHandle) { parents[it] }.firstOrNull { it in topHandles } }
            .forEach { (top, videos) ->
                if (top != null) MegaPreferences.rememberFansub(preferences, "c:$top", FansubUtils.detect(videos.map { it.name }))
            }

        val entries = mutableListOf<MegaPreferences.CloudEntry>()

        topLevelFolders.forEach { folder ->
            entries += MegaPreferences.CloudEntry(
                title = "☁️ ${folder.name}",
                url = MegaLinkData("https://mega.nz/fm", "cloud_folder", folderHandle = folder.handle).toJsonString(),
                isRoot = false,
            )
        }

        if (rootLooseVideos.isNotEmpty()) {
            entries += MegaPreferences.CloudEntry(
                title = "☁️ Mi Cloud Drive (raíz)",
                url = MegaLinkData("https://mega.nz/fm", "cloud").toJsonString(),
                isRoot = true,
            )
        }

        return entries
    }

    // La caché del Cloud Drive guarda los títulos con el prefijo "☁️ " (ya no se muestra); el nombre real es la clave de "Editar info de animes".
    private fun cloudFolderName(title: String): String = title.removePrefix("☁️ ").trim()

    private fun manualStatusOf(override: InfoOverride?): Int = override?.statusCode?.let { MegaPreferences.statusFromCode(it.toString()) } ?: SAnime.UNKNOWN

    private fun cloudDescription(email: String, id: String): String = "Carpeta de tu Cloud Drive de MEGA" + (if (email.isNotBlank()) " (cuenta: $email)" else "") + ".\n\n" +
        "Para traer datos de MyAnimeList, agrega en Ajustes → $MAL_INFO_SETTING la línea:\n`ID=$id::mal`\n\n" +
        "Para ocultarla, pega su ID en $REMOVE_ENTRY_SETTING."

    // Handle de la carpeta de la nube que representa una entrada del catálogo; con él se calcula su ID.
    private fun cloudHandle(url: String): String? = runCatching { json.decodeFromString<MegaLinkData>(url).folderHandle }.getOrNull()

    // Nombre real de una carpeta de la nube, de la caché del Cloud Drive: el título que se ve puede ser el de MyAnimeList.
    private fun cloudNameOf(handle: String?, email: String): String? = handle?.let { wanted ->
        MegaPreferences.readCloudCache(preferences, email)?.firstOrNull { cloudHandle(it.url) == wanted }?.title?.let(::cloudFolderName)
    }

    // La búsqueda también mira el nombre guardado, el de la carpeta de la nube y el ID, no solo el título.
    private fun searchNames(): Map<String, String> {
        val names = mutableMapOf<String, String>()
        MegaPreferences.getEntries(preferences).forEach { names[it.url] = it.name }
        extractor.loggedInEmail()?.let { email ->
            MegaPreferences.readCloudCache(preferences, email)?.forEach { entry ->
                cloudHandle(entry.url)?.let { names[it] = cloudFolderName(entry.title) }
            }
        }
        return names
    }

    // Las entradas de la nube (cloud, cloud_folder, cloud_error) se distinguen de los enlaces públicos por su tipo.
    private fun isCloud(anime: SAnime): Boolean = runCatching { json.decodeFromString<MegaLinkData>(anime.url).type.startsWith("cloud") }.getOrDefault(false)

    private fun matchesQuery(anime: SAnime, query: String, names: Map<String, String>): Boolean {
        if (anime.title.contains(query, ignoreCase = true)) return true
        val data = runCatching { json.decodeFromString<MegaLinkData>(anime.url) }.getOrNull() ?: return false
        val key = data.folderHandle ?: data.url
        return names[key]?.contains(query, ignoreCase = true) == true || parseEntryId(query) == savedEntryId(key)
    }

    private fun cloudAnime(entry: MegaPreferences.CloudEntry, email: String, overrides: Map<String, InfoOverride>): SAnime = SAnime.create().apply {
        url = entry.url
        val name = cloudFolderName(entry.title)
        val id = if (entry.isRoot) null else cloudHandle(entry.url)?.let(::savedEntryId)
        val override = when {
            entry.isRoot -> null
            id != null -> overrides.forEntry(name, id)
            else -> overrides.forName(name)
        }
        val mal = override?.mal?.let { malClient.peek(it, name) }
        title = if (entry.isRoot) entry.title else mal?.title ?: name
        thumbnail_url = mal?.picture ?: diskCover()
        if (id != null) {
            preferences.edit().putString("meganz_shown_$id", title).apply()
            artist = fansubFor(id, cloudHandle(entry.url)?.let { "c:$it" }, null)
        }
        status = resolveStatus(mal, manualStatusOf(override))
        description = if (entry.isRoot) {
            "Videos sueltos en la raíz de tu Cloud Drive de MEGA (cuenta: $email), fuera de cualquier carpeta."
        } else {
            cloudDescription(email, id.orEmpty())
        }
    }

    private fun cloudDriveErrorAnime(message: String?): SAnime = SAnime.create().apply {
        title = "⚠️ Cloud Drive: no se pudo cargar"
        url = MegaLinkData("https://mega.nz/fm", "cloud_error").toJsonString()
        thumbnail_url = ""
        status = SAnime.UNKNOWN
        description = (message ?: "Error desconocido") +
            "\n\nRevisa que la sesión de MEGA siga activa en Ajustes de la extensión y vuelve a abrir el catálogo."
    }

    // ── Búsqueda + Filtros (agregar nuevo enlace) ──────────────────────────

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val urlFilter = filters.firstInstanceOrNull<UrlFilter>()
        val nameFilter = filters.firstInstanceOrNull<NameFilter>()
        val statusFilter = filters.firstInstanceOrNull<StatusFilter>()
        // Al final de la URL se acepta ::mal o ::mal=ID (y, si se quiere, ::e / ::c / ::d).
        val (urlText, urlFansub) = FansubUtils.splitManual(urlFilter?.state.orEmpty())
        val suffixes = parseLineSuffixes(urlText)
        val rawUrl = suffixes.body

        if (rawUrl.isNotBlank()) {
            val link = extractor.parseLink(rawUrl)
                ?: throw Exception("URL de MEGA inválida")

            // Evita guardar la misma URL dos veces con nombres distintos.
            MegaPreferences.findByUrl(preferences, rawUrl)?.let { existing ->
                throw Exception("Este enlace ya está guardado como \"${existing.name}\"")
            }

            var sizeLabel: String? = null
            val resolvedName = nameFilter?.state?.trim()?.takeIf { it.isNotBlank() }
                ?: withContext(Dispatchers.IO) {
                    when (link) {
                        is MegaLink.File -> {
                            val meta = runCatching { resolveSingleFileCached(link) }.getOrNull()
                            sizeLabel = meta?.size?.let { formatBytes(it) }
                            meta?.name ?: link.handle
                        }
                        is MegaLink.Folder -> link.handle
                    }
                }

            val entryStatus = suffixes.statusCode?.let { MegaPreferences.statusFromCode(it.toString()) }
                ?: statusFilter?.manualStatus
                ?: SAnime.UNKNOWN
            // "Automático" busca en MyAnimeList, salvo que haya un estado escrito a mano o falte el Client ID.
            val autoMal = MalRef.Auto.takeIf { suffixes.statusCode == null && statusFilter?.isAuto == true && malClient.isConfigured }
            val fansub = filters.firstInstanceOrNull<FansubFilter>()?.state?.replace(":", "")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: urlFansub?.ifBlank { null }
            val entry = MegaPreferences.Entry(resolvedName, rawUrl, entryStatus, suffixes.mal ?: autoMal, fansub)
            MegaPreferences.addEntry(preferences, entry.name, entry.url, entry.status, entry.mal, entry.fansub)
            cachedAnimes = null

            val anime = withContext(Dispatchers.IO) {
                when (link) {
                    is MegaLink.File -> {
                        entry.mal?.let { malClient.resolve(it, entry.name) }
                        runCatching { resolveSingleFileCached(link) }
                        val mal = cachedMal(entry)
                        buildSingleFileAnime(entry.name, entry.url, sizeLabel, resolveStatus(mal, entry.status), mal)
                    }
                    is MegaLink.Folder -> {
                        entry.mal?.let { malClient.resolve(it, entry.name) }
                        buildFolderAnime(entry, link)
                    }
                }
            }
            return AnimesPage(listOf(anime), false)
        }

        val all = getPopularAnime(page)
        // En la lupa, "nube" o "publico" escritos solos eligen qué mostrar y mandan sobre el menú "Mostrar".
        val keyword = scopeKeyword(query)
        val scope = keyword ?: filters.firstInstanceOrNull<ShowFilter>()?.scope ?: CatalogScope.ALL
        val text = if (keyword != null) "" else query
        val names = if (text.isBlank()) emptyMap() else searchNames()
        val results = all.animes.filter { anime ->
            scope.accepts { isCloud(anime) } && (text.isBlank() || matchesQuery(anime, text, names))
        }
        return AnimesPage(results, false)
    }

    override fun getFilterList() = AnimeFilterList(
        InfoFilter("Pega una URL de archivo o carpeta de MEGA para agregarlo"),
        InfoFilter("Con \"Automático\" se busca en MyAnimeList (necesita el Client ID). Para un anime exacto agrega ::mal=ID al final de la URL"),
        SeparatorFilter(),
        UrlFilter(),
        NameFilter(),
        FansubFilter(),
        StatusFilter(),
        SeparatorFilter(),
        InfoFilter("Deja los campos vacíos para buscar por nombre entre tus animes guardados. En la lupa, escribir nube o publico muestra solo lo de tu nube o solo los públicos"),
        ShowFilter(),
    )

    // ── Detalles ──────────────────────────────────────────────────────────────

    // El botón "abrir en WebView" usa la URL que devuelve getAnimeUrl. Se navega al link
    // real de MEGA guardado en anime.url; si el parseo falla se usa baseUrl como fallback.
    override fun getAnimeUrl(anime: SAnime): String = try {
        json.decodeFromString<MegaLinkData>(anime.url).url
    } catch (e: Exception) {
        baseUrl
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

    private fun applyDetails(anime: SAnime): SAnime {
        val parsed = try {
            json.decodeFromString<MegaLinkData>(anime.url)
        } catch (e: Exception) {
            return anime
        }

        // Se reconstruye siempre (no solo al agregar el enlace) para que la
        // descripción con las instrucciones de "Eliminar anime guardado" se muestre
        // también en entradas que ya estaban guardadas antes de este campo.
        // El artista es el fansub.
        when (parsed.type) {
            "single", "multi" -> anime.artist = linkFansub(parsed.url)
            "cloud_folder" -> parsed.folderHandle?.let { anime.artist = fansubFor(savedEntryId(it), "c:$it", null) }
        }

        return when (parsed.type) {
            "error404" -> anime.apply {
                description = "Esta carpeta fue eliminada o el link ya no es válido.\n\n" +
                    removeEntryHint(parsed.url)
            }
            "single", "multi" -> anime.apply {
                val entry = MegaPreferences.findByUrl(preferences, parsed.url)
                val malRef = entry?.mal
                val cover = entryCover(parsed.type, parsed.url)
                if (entry != null && malRef != null) {
                    applyMalDetails(this, entry.name, savedEntryId(entry.url), true, malRef, entry.status, cover)
                } else {
                    // Siempre una portada con imagen: si estuviera vacía, la app conservaría la de MAL que ya se quitó.
                    cover?.let { thumbnail_url = it }
                    description = removeEntryHint(parsed.url)
                    // Sin MAL, el título vuelve a ser el nombre guardado.
                    entry?.let { title = it.name }
                    // Si antes tenía MAL, se borran el género y el estudio que puso.
                    genre = null
                    author = null
                    // El estado se lee siempre de las entradas guardadas para reflejar cambios hechos en Ajustes.
                    entry?.let { status = it.status }
                }
            }
            "cloud_folder" -> anime.apply {
                // Carpeta de la nube: el anime de MAL (y el estado) vienen de "Editar info de animes", por ID o por nombre.
                val handle = parsed.folderHandle
                val id = handle?.let(::savedEntryId)
                val email = extractor.loggedInEmail().orEmpty()
                // El título que se ve puede ser el de MAL: el nombre real sale de la caché del Cloud Drive.
                val name = cloudNameOf(handle, email) ?: cloudFolderName(anime.title)
                val overrides = MegaPreferences.getInfoOverrides(preferences)
                val override = if (id != null) overrides.forEntry(name, id) else overrides.forName(name)
                val malRef = override?.mal
                if (malRef != null && id != null) {
                    applyMalDetails(this, name, id, false, malRef, manualStatusOf(override), diskCover())
                } else {
                    // Sin MAL se devuelven valores explícitos: así lo que MAL puso antes se borra al quitar la línea.
                    title = name
                    diskCover()?.let { thumbnail_url = it }
                    description = cloudDescription(email, id.orEmpty())
                    genre = null
                    author = null
                    status = manualStatusOf(override)
                }
            }
            "cloud_error" -> anime.apply {
                description = "No se pudo cargar tu Cloud Drive.\n\n" +
                    "Revisa que la sesión de MEGA siga activa en Ajustes de la extensión y vuelve a abrir el catálogo."
            }
            else -> anime
        }
    }

    /**
     * Entrada con MyAnimeList: descripción, género, estudio, portada y estado vienen de MAL. [id] es la clave con la que se edita la
     * entrada y [deletable] es false en las carpetas de la nube (no se eliminan desde Ajustes); [titleOf] da el título final; [manualStatus] solo vale si MAL no da uno;
     * [fallbackCover] es la portada propia para cuando MAL no trae imagen.
     */
    private fun applyMalDetails(
        anime: SAnime,
        name: String,
        id: String,
        deletable: Boolean,
        ref: MalRef,
        manualStatus: Int,
        fallbackCover: String?,
        titleOf: (String) -> String = { it },
    ) {
        val resolution = malClient.resolve(ref, name)
        anime.description = malResolutionDescription(resolution, ref, name, id, deletable)
        val mal = (resolution as? MalResolution.Matched)?.mal
        anime.status = resolveStatus(mal, manualStatus)
        if (mal != null) applyMalMetadata(anime, mal)
        // El título de MAL si lo hay; si no, el nombre de la entrada (así, al quitar el MAL, el título se restablece).
        anime.title = titleOf(mal?.title ?: name)
        // La portada de MAL si la hay; si no, la propia (nunca vacía, por lo mismo de arriba).
        (mal?.picture ?: fallbackCover)?.let { anime.thumbnail_url = it }
    }

    // ── Episodios ─────────────────────────────────────────────────────────────

    /** Nombre según MAL para el único archivo sin clasificar de la entrada; null si no aplica. */
    private fun unknownLabel(anime: SAnime, displays: List<FilenameUtils.EpisodeDisplay>): String? {
        if (showFilename || displays.count { it.isUnknown } != 1) return null
        val parsed = json.decodeFromString<MegaLinkData>(anime.url)
        val (ref, name) = when (parsed.type) {
            "single", "multi" -> {
                val entry = MegaPreferences.findByUrl(preferences, parsed.url) ?: return null
                entry.mal to entry.name
            }
            "cloud_folder" -> {
                val handle = parsed.folderHandle ?: return null
                val name = cloudNameOf(handle, extractor.loggedInEmail().orEmpty()) ?: cloudFolderName(anime.title)
                MegaPreferences.getInfoOverrides(preferences).forEntry(name, savedEntryId(handle))?.mal to name
            }
            else -> return null
        }
        val resolution = malClient.resolve(ref ?: return null, name)
        return malEpisodeLabel((resolution as? MalResolution.Matched)?.mal)
    }

    private suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> = withContext(Dispatchers.IO) { listEpisodes(anime) }

    // Bloqueante (API de MEGA + descifrado): se llama desde Dispatchers.IO.
    private fun listEpisodes(anime: SAnime): List<SEpisode> {
        val parsed = json.decodeFromString<MegaLinkData>(anime.url)

        if (parsed.type == "error404" || parsed.type == "cloud_error") return emptyList()

        if (parsed.type == "single") {
            val link = extractor.parseLink(parsed.url) as? MegaLink.File ?: return emptyList()
            val meta = try {
                resolveSingleFileCached(link)
            } catch (e: Exception) {
                null
            }
            val display = FilenameUtils.buildEpisodeDisplay(meta?.name ?: "Video", showFilename)
            return listOf(
                SEpisode.create().apply {
                    name = unknownLabel(anime, listOf(display)) ?: display.name
                    scanlator = meta?.size?.let { formatBytes(it) } ?: (parsed.info?.size ?: "")
                    url = MegaEpisodeData(fileHandle = link.handle, fileKey = link.key, folderHandle = null).toJsonString()
                    episode_number = 1F
                    date_upload = -1L
                },
            )
        }

        if (parsed.type == "cloud" || parsed.type == "cloud_folder") {
            val nodes = nodeCache[CLOUD_DRIVE_HANDLE] ?: extractor.listCloudDrive().also { nodeCache[CLOUD_DRIVE_HANDLE] = it }

            if (nodes.isEmpty()) {
                throw Exception("Tu Cloud Drive de MEGA está vacío (o no se pudo listar: revisa que la sesión siga activa en Ajustes).")
            }

            val folderHandles = nodes.filter { it.isFolder }.map { it.handle }.toSet()
            val nodesByHandle = nodes.associateBy { it.handle }

            // true si [node] cuelga -- directa o indirectamente, a través de
            // cualquier cantidad de subcarpetas -- de la carpeta [ancestorHandle].
            // Así se aplanan subcarpetas anidadas dentro de una carpeta de
            // primer nivel: da igual a cuántos niveles de profundidad esté
            // el archivo, mientras algún ancestro suyo sea esa carpeta.
            fun isDescendantOf(node: MegaNode, ancestorHandle: String): Boolean {
                var current: MegaNode? = node
                var hops = 0
                while (current != null && hops < 64) { // límite defensivo anti ciclos
                    val parent = current.parentHandle ?: return false
                    if (parent == ancestorHandle) return true
                    current = nodesByHandle[parent]
                    hops++
                }
                return false
            }

            val relevantNodes = if (parsed.type == "cloud_folder") {
                val folderHandle = parsed.folderHandle ?: return emptyList()
                nodes.filter { !it.isFolder && isDescendantOf(it, folderHandle) }
            } else {
                // "cloud": solo videos sueltos directo en la raíz, fuera de
                // cualquier carpeta (mismo criterio que buildCloudDriveEntries).
                nodes.filter { !it.isFolder && it.parentHandle !in folderHandles }
            }

            val videoNodes = relevantNodes.filter { isVideoName(it.name) }
            if (videoNodes.isEmpty()) {
                throw Exception(
                    if (parsed.type == "cloud_folder") {
                        "No se encontraron videos en esta carpeta de tu Cloud Drive."
                    } else {
                        "No se encontraron videos sueltos en la raíz de tu Cloud Drive."
                    },
                )
            }

            val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(videoNodes, { it.name }, showFilename)
            val label = unknownLabel(anime, sorted.map { it.display })
            return sorted
                .map { seasoned ->
                    SEpisode.create().apply {
                        name = label?.takeIf { seasoned.display.isUnknown } ?: seasoned.display.name
                        url = MegaEpisodeData(fileHandle = seasoned.item.handle, fileKey = null, folderHandle = null, fromCloudDrive = true).toJsonString()
                        episode_number = seasoned.display.episodeNumber
                        date_upload = seasoned.item.timestamp
                        scanlator = formatBytes(seasoned.item.size)
                    }
                }
        }

        val link = extractor.parseLink(parsed.url) as? MegaLink.Folder ?: return emptyList()
        val nodes = nodeCache[link.handle] ?: extractor.listFolder(link).also { nodeCache[link.handle] = it }
        rememberFolderShape(link, nodes)

        if (nodes.isEmpty()) {
            throw Exception("MEGA no devolvió contenido para esta carpeta (posible link inválido o carpeta vacía)")
        }

        // Si el link apunta a un archivo específico dentro de la carpeta
        // (mega.nz/folder/H#K/file/subH), solo se expone ese archivo, no el
        // resto del contenido de la carpeta.
        val relevantNodes = if (link.subFileHandle != null) {
            nodes.filter { it.handle == link.subFileHandle }
        } else {
            nodes
        }

        val videoNodes = relevantNodes.filter { !it.isFolder && isVideoName(it.name) }

        if (videoNodes.isEmpty()) {
            val noKey = relevantNodes.count { !it.isFolder && it.fileKey == null }
            val withKeyButNoName = relevantNodes.count { !it.isFolder && it.fileKey != null && it.name == "(nombre no disponible)" }
            val detail = when {
                noKey > 0 -> " ($noKey de ${relevantNodes.size} archivos sin key resoluble -- problema al descifrar la node key)"
                withKeyButNoName > 0 -> " ($withKeyButNoName de ${relevantNodes.size} archivos con key pero el nombre no descifró -- problema al descifrar el atributo)"
                else -> " (se listaron ${relevantNodes.size} nodos, pero ninguno con extensión de video reconocida)"
            }
            throw Exception("No se encontraron videos en esta carpeta de MEGA.$detail")
        }

        // Orden y nombre resueltos juntos por
        // FilenameUtils.sortBySeasonAndEpisodeDescending: los especiales (OP,
        // ED, OVA, Special/Extra, etc.) van arriba de todo, luego los
        // episodios numerados de mayor a menor; nombre real del archivo (si
        // showFilename) o etiqueta genérica ("Episodio 24", "OP 2") según
        // categoría y número detectados.
        val sorted = FilenameUtils.sortBySeasonAndEpisodeDescending(videoNodes, { it.name }, showFilename)
        val label = unknownLabel(anime, sorted.map { it.display })
        return sorted
            .map { seasoned ->
                SEpisode.create().apply {
                    name = label?.takeIf { seasoned.display.isUnknown } ?: seasoned.display.name
                    url = MegaEpisodeData(fileHandle = seasoned.item.handle, fileKey = null, folderHandle = link.handle).toJsonString()
                    episode_number = seasoned.display.episodeNumber
                    date_upload = seasoned.item.timestamp
                    scanlator = formatBytes(seasoned.item.size)
                }
            }
    }

    private fun isVideoName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> "%.2f GB".format(bytes / 1_000_000_000.0)
        bytes >= 1_000_000 -> "%.2f MB".format(bytes / 1_000_000.0)
        bytes >= 1_000 -> "%.2f KB".format(bytes / 1_000.0)
        bytes > 0 -> "$bytes bytes"
        else -> ""
    }

    // ── Hosters ──────────────────────────────────────────────────────────────

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) { resolveVideos(episode).toHosterList() }

    // Bloqueante: se llama desde Dispatchers.IO.
    private fun resolveVideos(episode: SEpisode): List<Video> {
        val data = json.decodeFromString<MegaEpisodeData>(episode.url)

        if (data.fromCloudDrive) {
            val cached = nodeCache[CLOUD_DRIVE_HANDLE] ?: extractor.listCloudDrive().also { nodeCache[CLOUD_DRIVE_HANDLE] = it }
            val node = cached.find { it.handle == data.fileHandle } ?: return emptyList()
            return extractor.videoFromOwnFile(node)
        }

        // Archivo único (sin carpeta): resolver directo con su propia key.
        if (data.folderHandle == null) {
            val fileKey = data.fileKey ?: return emptyList()
            val link = MegaLink.File(handle = data.fileHandle, key = fileKey)
            val meta = resolveSingleFileCached(link)
            return extractor.videoFromSingleFile(meta)
        }

        // Archivo dentro de una carpeta: buscar el nodo ya cacheado (o
        // relistar la carpeta si el caché se perdió, p.ej. tras reiniciar
        // la app).
        val node = nodeCache[data.folderHandle]?.find { it.handle == data.fileHandle }
            ?: run {
                val entries = MegaPreferences.getEntries(preferences)
                val entry = entries.firstOrNull {
                    val link = extractor.parseLink(it.url)
                    link is MegaLink.Folder && link.handle == data.folderHandle
                } ?: return emptyList()

                val link = extractor.parseLink(entry.url) as? MegaLink.Folder ?: return emptyList()
                val nodes = extractor.listFolder(link)
                nodeCache[data.folderHandle] = nodes
                nodes.find { it.handle == data.fileHandle }
            } ?: return emptyList()

        return extractor.videoFromNode(node, folderHandle = data.folderHandle)
    }

    // ── Latest (no soportado) ──────────────────────────────────────────────

    // ── Utilidades de serialización ────────────────────────────────────────

    private fun MegaLinkData.toJsonString(): String = json.encodeToString(this)
    private fun MegaEpisodeData.toJsonString(): String = json.encodeToString(this)

    // ── Preferencias ──────────────────────────────────────────────────────────

    /**
     * Estado de la sesión para el campo del email, con color:
     *  - verde: hay una sesión guardada en el dispositivo;
     *  - amarillo: hay sesión, pero la última carga del Cloud Drive falló (puede haber vencido);
     *  - rojo: no hay sesión.
     * "Verde" significa que la sesión existe localmente: MEGA solo confirma que sigue válida
     * cuando se le hace una petición, por eso el amarillo se activa a partir de un fallo real.
     */
    private fun sessionSummary(): CharSequence {
        val email = extractor.loggedInEmail()
        return if (email != null) {
            val prefix = "Sesión iniciada como: "
            val warning = if (cloudDriveLoadFailed) {
                "\n⚠️ No se pudo cargar tu Cloud Drive: la sesión podría haber vencido. " +
                    "Si se repite, cierra sesión e inicia de nuevo."
            } else {
                ""
            }
            val color = if (cloudDriveLoadFailed) COLOR_SESSION_WARNING else COLOR_SESSION_OK
            SpannableString(prefix + email + warning).apply {
                setSpan(ForegroundColorSpan(color), prefix.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else {
            val status = "Sin sesión iniciada."
            val help = " Escribe tu email y después tu contraseña (abajo) para iniciar sesión."
            SpannableString(status + help).apply {
                setSpan(ForegroundColorSpan(COLOR_SESSION_ERROR), 0, status.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    private fun refreshSessionSummary() {
        android.os.Handler(android.os.Looper.getMainLooper()).post { emailPref?.summary = sessionSummary() }
    }

    /**
     * Botón de acción en Ajustes. Este proyecto no ofrece la clase Preference simple,
     * así que se usa un interruptor que ejecuta la acción al pulsarlo y rechaza el
     * cambio (devuelve false) para quedarse siempre apagado. No pide confirmación:
     * se usa solo para acciones inofensivas (recargar cachés, detener el servidor).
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

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addSwitchPreference(
            key = MegaPreferences.PREF_SHOW_FILENAME,
            default = false,
            title = "Mostrar nombre del archivo",
            summary = "Activado: muestra el nombre real del archivo.\nDesactivado: muestra \"Episodio 1\", \"Episodio 2\"…",
        )

        val folderListPref = EditTextPreference(screen.context).apply {
            key = MegaPreferences.PREF_KEY
            title = "Enlaces guardados"
            summary = "Toca para editar tus enlaces guardados"
            dialogTitle = "Enlaces guardados"
            setDialogMessage(
                "Una entrada por línea:\nNombre::URL de MEGA o de transfer.it\n\n" +
                    "Al final de la línea puedes agregar:\n" +
                    "::mal -- busca el anime en MyAnimeList con el nombre guardado\n" +
                    "::mal=ID -- anime exacto de MyAnimeList\n" +
                    "::e, ::c o ::d -- estado: en emisión, completado o desconocido\n" +
                    "Con ::mal el estado lo decide MyAnimeList (necesitas el Client ID de MyAnimeList, en esta misma pantalla).\n\n" +
                    "Ejemplos:\n" +
                    "Mi anime::https://mega.nz/folder/abc#clave::c\n" +
                    "Mi anime::https://mega.nz/folder/abc#clave::mal=12345\n" +
                    "Mi anime::https://transfer.it/t/abc123::c\n\n" +
                    "Para cambiar el anime de MyAnimeList o el estado sin tocar las URLs, usa \"$MAL_INFO_SETTING\".\n\n" +
                    "Las carpetas marcadas como completadas se comprueban una sola vez; si una se elimina " +
                    "o cambia, usa \"Refrescar enlaces guardados\".\n\n" +
                    "Para eliminar una entrada, borra la línea completa o usa \"$REMOVE_ENTRY_SETTING\".\n\n" +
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
            key = MegaPreferences.PREF_INFO_INPUT_KEY
            title = MAL_INFO_SETTING
            summary = "Escribe el ID de un anime y ::mal, ::mal=12345 o ::c para elegir su anime de MyAnimeList o su estado"
            dialogTitle = MAL_INFO_SETTING
            setDialogMessage(
                "Una línea por anime, con su ID (aparece al final de su descripción) o con su nombre exacto:\n\n" +
                    "ID=a3f9c2b1::mal -- busca el anime en MyAnimeList con su nombre\n" +
                    "ID=a3f9c2b1::mal=12345 -- anime exacto (12345 es el número de su página en MyAnimeList)\n" +
                    "ID=a3f9c2b1::e o ::c -- estado manual, sin MyAnimeList\n" +
                    "ID=a3f9c2b1::d -- quita la info y lo deja como nuevo\n" +
                    "ID=a3f9c2b1::fs=Nombre -- fansub, solo con ID (::fs= vacío vuelve a detectarlo)\n\n" +
                    "Mejor usa el ID: no cambia aunque cambie el título del anime. Si prefieres, puedes escribir el nombre en su lugar (Mi anime::mal).\n\n" +
                    "Al guardar, los cambios se aplican y se conservan, y esta caja queda vacía para editar otro anime. " +
                    "Si el ID o el nombre es el de un enlace guardado, se reescribe su línea en Enlaces guardados; " +
                    "si no, se asume que es una carpeta de la nube.\n\n" +
                    "Para ver los cambios reflejados en el catálogo, cierra y vuelve a abrir la extensión.",
            )
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                val input = newValue as String
                // ::fs= se separa y se guarda aparte; el resto sigue como siempre.
                var fansubs = 0
                val rest = input.lines().joinToString("\n") { line ->
                    val (text, fansub) = FansubUtils.splitManual(line.trim())
                    val id = parseEntryId(parseLineSuffixes(text).body)
                    if (id != null && fansub != null) {
                        MegaPreferences.setManualFansub(preferences, id, fansub)
                        fansubs++
                    } else if (id != null && parseInfoEdits(text).any { it.override.isReset }) {
                        MegaPreferences.setManualFansub(preferences, id, null)
                    }
                    text
                }
                val edits = parseInfoEdits(rest)
                if (fansubs > 0) {
                    cachedAnimes = null
                    Toast.makeText(screen.context, "Fansub aplicado: $fansubs", Toast.LENGTH_SHORT).show()
                }
                if (edits.isNotEmpty()) {
                    val result = MegaPreferences.applyInfoEdits(preferences, edits)
                    cachedAnimes = null
                    folderListPref.text = result.updatedList
                    Toast.makeText(
                        screen.context,
                        "Info aplicada: ${result.savedLinks} animes guardados, ${result.cloud} carpetas de la nube",
                        Toast.LENGTH_LONG,
                    ).show()
                } else if (input.isNotBlank() && fansubs == 0) {
                    Toast.makeText(
                        screen.context,
                        "No encontré líneas válidas. Usa ID=...::mal, ID=...::mal=12345 o ID=...::c",
                        Toast.LENGTH_LONG,
                    ).show()
                }

                preferences.edit().putString(MegaPreferences.PREF_INFO_INPUT_KEY, "").commit()
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    infoEditPref.text = ""
                }
                true
            }
        }
        screen.addPreference(infoEditPref)

        lateinit var removeEntryPref: EditTextPreference
        removeEntryPref = EditTextPreference(screen.context).apply {
            key = MegaPreferences.REMOVE_ENTRY_KEY
            title = REMOVE_ENTRY_SETTING
            summary = "Pega aquí el ID (ID=...) que aparece en la descripción del anime que quieres quitar"
            dialogTitle = REMOVE_ENTRY_SETTING
            setDialogMessage(
                "Pega el ID del anime que quieres quitar: aparece al final de su descripción en el catálogo, " +
                    "con la forma ID=a3f9c2b1.\n\n" +
                    "También puedes pegar el nombre guardado o la URL de MEGA (para una carpeta que funciona, el " +
                    "link que Anikku copia al mantener presionado el ícono de WebView).\n\n" +
                    "Si el nombre pegado coincide con más de una entrada guardada, no se elimina ninguna " +
                    "(usa el ID o la URL en ese caso, para no borrar la equivocada).\n\n" +
                    "Para ver los cambios reflejados en el catálogo, cierra y vuelve a abrir la extensión.",
            )
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                val lineToRemove = (newValue as String).trim()
                if (hideCloudFolder(lineToRemove)) {
                    cachedAnimes = null
                    Toast.makeText(screen.context, "Carpeta oculta; no se borra nada de tu nube", Toast.LENGTH_LONG).show()
                    android.os.Handler(android.os.Looper.getMainLooper()).post { removeEntryPref.text = "" }
                } else if (lineToRemove.isNotBlank()) {
                    val updated = MegaPreferences.removeEntryByLine(preferences, lineToRemove)
                    cachedAnimes = null
                    folderListPref.text = updated

                    preferences.edit().putString(MegaPreferences.REMOVE_ENTRY_KEY, "").commit()
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        removeEntryPref.text = ""
                    }
                }
                true
            }
        }
        screen.addPreference(removeEntryPref)

        val restorePref = MultiSelectListPreference(screen.context).apply {
            key = "meganz_restore_hidden"
            title = "Restaurar animes ocultos"
            dialogTitle = "Marca los que quieres mostrar"
            setDefaultValue(emptySet<String>())
        }

        fun fillHidden() {
            val hidden = HiddenIds.all(preferences)
                .map { id ->
                    val name = preferences.getString("meganz_shown_$id", null)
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

        screen.addPreference(
            actionPreference(
                screen = screen,
                prefKey = "meganz_refresh_saved_links",
                prefTitle = "Refrescar enlaces guardados",
                prefSummary = "Las carpetas en emisión o desconocidas se comprueban al abrir Anikku; las completadas " +
                    "se recuerdan. Esto fuerza una nueva comprobación de todas, completadas incluidas.",
                toastText = "Los enlaces se comprobarán al abrir el catálogo",
            ) {
                MegaPreferences.clearVerifiedFolders(preferences)
                cachedAnimes = null
            },
        )

        screen.addMalClientIdPreference(preferences)

        EditTextPreference(screen.context).apply {
            key = MegaPreferences.PREF_MEGA_EMAIL
            title = "Cuenta de MEGA (opcional) — Email"
            summary = sessionSummary()
            dialogTitle = "Email de MEGA"
            setDialogMessage(
                "Si inicias sesión, esta extensión y cualquier otra que use la misma librería " +
                    "descargan con la cuota de ancho de banda de tu cuenta en vez de la anónima -- " +
                    "útil sobre todo para video de mayor resolución o peso. Es opcional: sin sesión, " +
                    "todo sigue funcionando igual que antes.",
            )
            setDefaultValue("")
            emailPref = this
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = "meganz_account_password_input"
            title = "Contraseña de MEGA"
            summary = "Escribe aquí tu contraseña para iniciar sesión con el email de arriba. No se guarda: se usa una sola vez. " +
                "Si tu cuenta tiene verificación en dos pasos, agrega \"::\" y el código (ejemplo: tucontraseña::123456)."
            dialogTitle = "Contraseña de MEGA"
            setDialogMessage(
                "Se usa una sola vez para iniciar sesión. No queda guardada en ningún lado. Si tu cuenta " +
                    "tiene verificación en dos pasos activada, escribe la contraseña seguida de \"::\" y el " +
                    "código de verificación, por ejemplo: tucontraseña::123456",
            )
            setDefaultValue("")
            setOnPreferenceChangeListener { _, newValue ->
                val email = MegaPreferences.getSavedEmail(preferences)
                val raw = (newValue as String).trim()
                val hasCode = raw.contains("::")
                val password = if (hasCode) raw.substringBeforeLast("::") else raw
                val pin = if (hasCode) raw.substringAfterLast("::").trim().ifBlank { null } else null
                attemptLogin(screen.context, email, password, pin)
                false // ni la contraseña ni el código de 2FA se persisten
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = MegaPreferences.PREF_SHOW_CLOUD_DRIVE
            title = "Mostrar mi Cloud Drive en el catálogo"
            summary = "Solo se usa si hay una sesión de MEGA iniciada. Apagado: no se pide nada de tu cuenta al abrir el catálogo."
            setDefaultValue(true)
            setOnPreferenceChangeListener { _, _ ->
                cachedAnimes = null
                true
            }
        }.also(screen::addPreference)

        screen.addPreference(
            actionPreference(
                screen = screen,
                prefKey = "meganz_reload_cloud_drive",
                prefTitle = "Recargar mi Cloud Drive",
                prefSummary = "Vuelve a leer tus carpetas la próxima vez que abras el catálogo. " +
                    "Úsalo si creaste, moviste o renombraste carpetas en tu Cloud Drive.",
                toastText = "Tu Cloud Drive se recargará al abrir el catálogo",
            ) {
                MegaPreferences.clearCloudCache(preferences)
                nodeCache.remove(CLOUD_DRIVE_HANDLE)
                cachedAnimes = null
            },
        )

        EditTextPreference(screen.context).apply {
            key = "meganz_account_logout_button"
            title = "Cerrar sesión de MEGA"
            summary = "Cierra la sesión para esta y para todas las extensiones que usan la misma librería."
            dialogTitle = "Cerrar sesión de MEGA"
            setDialogMessage(
                "El cuadro de texto no se usa: toca Aceptar para cerrar sesión ahora, o Cancelar para no hacer nada.",
            )
            setOnPreferenceChangeListener { _, _ ->
                extractor.logout()
                cloudDriveLoadFailed = false
                refreshSessionSummary()
                MegaPreferences.clearCloudCache(preferences)
                nodeCache.remove(CLOUD_DRIVE_HANDLE)
                cachedAnimes = null
                Toast.makeText(screen.context, "Sesión de MEGA cerrada.", Toast.LENGTH_SHORT).show()
                false
            }
        }.also(screen::addPreference)

        screen.addPreference(
            actionPreference(
                screen = screen,
                // Key nueva a propósito: la anterior ("meganz_stop_proxy_button") ya tenía un texto guardado
                // del antiguo cuadro de diálogo, y leerlo como booleano hacía crashear Ajustes.
                prefKey = "meganz_stop_proxy_action",
                prefTitle = "Detener servidor de MEGA",
                prefSummary = "El servidor local que descifra y sirve los videos de MEGA se queda " +
                    "corriendo en segundo plano mientras la app esté abierta (el costo de " +
                    "dejarlo así es mínimo). Si prefieres apagarlo manualmente en vez de " +
                    "esperar a cerrar la app, actívalo aquí. Si estás reproduciendo algo ahora " +
                    "mismo, se cortará.",
                toastText = "Servidor de MEGA detenido.",
            ) {
                extractor.shutdown()
            },
        )
    }

    companion object {
        // Colores como números (ARGB) y no con Color.parseColor: este bloque se ejecuta al cargar la
        // clase, y el Inspector de CI corre en una JVM donde las APIs de Android son stubs que lanzan
        // "Stub!". Nada de Android debe ejecutarse al cargar la clase.
        private val COLOR_SESSION_OK = 0xFF4CAF50.toInt()
        private val COLOR_SESSION_WARNING = 0xFFFFC107.toInt()
        private val COLOR_SESSION_ERROR = 0xFFF44336.toInt()

        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "flv", "wmv", "ts", "m2ts")

        // Key sentinela para nodeCache: un handle real de MEGA siempre tiene
        // 8 caracteres, así que este valor (más largo, con guion bajo) no
        // puede chocar con uno real.
        private const val CLOUD_DRIVE_HANDLE = "CLOUD_DRIVE_ROOT"
    }
}
