package aniyomi.lib.megaextractor

import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * Punto de entrada público de la librería. Encapsula:
 *  - Parseo de links de MEGA (archivo/carpeta).
 *  - Listado de árboles de carpeta ya descifrados (nombres, tamaños).
 *  - Resolución de un [Video] reproducible a través de un proxy local que
 *    descifra el contenido al vuelo (ver [MegaProxyServer]).
 *
 * También soporta transferencias de transfer.it (https://transfer.it/t/<id>),
 * un servicio de MEGA. Se tratan como una carpeta más: [parseLink] devuelve
 * un [MegaLink.Folder] con `isTransfer = true`, y [listFolder] y
 * [videoFromNode] eligen solos el flujo correcto. A diferencia de MEGA, el
 * servidor de transfer.it entrega el video ya descifrado y con soporte de
 * `Range`, así que esos videos no pasan por el proxy local.
 *
 * El proxy se comparte (singleton por proceso) entre todos los videos
 * servidos por esta instancia, para no abrir un socket por episodio. No se
 * auto-apaga por inactividad; se detiene solo con [shutdown], pensado para
 * conectarse a un botón en los ajustes de cada extensión.
 */
class MegaExtractor(private val client: OkHttpClient) {

    private val api = MegaApi(client)

    // Se guarda la instancia actual (o null) en vez de usar `lazy`, para
    // poder crear una nueva si la anterior fue detenida con shutdown().
    @Volatile
    private var currentProxyServer: MegaProxyServer? = null

    private val proxyServerLock = Any()

    /** Devuelve el proxy activo, creando uno nuevo si no hay ninguno vivo. */
    private fun obtainProxyServer(): MegaProxyServer {
        synchronized(proxyServerLock) {
            currentProxyServer?.let { existing ->
                if (existing.isAlive) return existing
            }
            val fresh = MegaProxyServer(client = client)
            fresh.start()
            currentProxyServer = fresh
            return fresh
        }
    }

    // ── API de listado (usada por la fuente para construir el catálogo) ───

    fun parseLink(url: String): MegaLink? = MegaLinkParser.parse(url)

    /**
     * Lista el contenido de una carpeta pública ya descifrado. Lanza
     * [MegaApiException] si el link es inválido o fue eliminado.
     *
     * Filtra archivos que no sean de video (p.ej. .rar, .zip, .txt); las
     * carpetas siempre se conservan para no perder acceso a sus hijos.
     */
    fun listFolder(folderLink: MegaLink.Folder): List<MegaNode> {
        if (folderLink.isTransfer) {
            return api.listTransfer(folderLink.handle)
                .filter { it.isFolder || it.isVideo() }
        }

        val folderKeyRaw = MegaCrypto.megaBase64Decode(folderLink.key)
        return api.listFolder(folderLink.handle, folderKeyRaw)
            .filter { it.isFolder || it.isVideo() }
    }

    // ── Cuenta / login ──────────────────────────────────────────────────────
    //
    // La sesión vive en MegaApi (auto-cargada de MegaSessionStore al crear
    // esta instancia) y se adjunta sola a TODAS las llamadas de MegaApi.call,
    // incluidas las de listFolder/videoFromNode de más arriba -- por eso
    // cualquier extensión que use esta librería aprovecha el ancho de banda
    // de la cuenta apenas exista una sesión guardada, sin tener que cambiar
    // nada en su propio código ni loguearse aparte. Pensado para que solo la
    // extensión "MEGA" tenga UI de login.

    /** true si hay una sesión de MEGA activa (de esta extensión o de cualquier otra que use la librería). */
    fun isLoggedIn(): Boolean = api.currentSession != null

    /** Email de la cuenta logueada, o null si no hay sesión activa. */
    fun loggedInEmail(): String? = api.currentSession?.email

    /**
     * Inicia sesión con la cuenta de MEGA. Solo cuentas v2 (modernas, con
     * salt) por ahora. No devuelve nada: si no tira excepción, anduvo --
     * confirmar con [isLoggedIn]/[loggedInEmail].
     *
     * @param pin código de verificación en dos pasos, si la cuenta lo tiene
     * activo.
     * @throws MegaApiException code=-9 con email/contraseña
     * incorrectos, code=-26 si falta el código de 2FA.
     * @throws UnsupportedOperationException si la cuenta es v1 (legacy).
     */
    fun login(email: String, password: String, pin: String? = null) {
        api.login(email, password, pin)
    }

    /** Cierra la sesión para TODAS las extensiones que usan esta librería. */
    fun logout() = api.logout()

    /**
     * Lista el Cloud Drive (raíz) de la cuenta logueada. Requiere sesión
     * activa (ver [isLoggedIn]). Igual que [listFolder], filtra a carpetas +
     * archivos de video reconocidos.
     */
    fun listCloudDrive(): List<MegaNode> = api.listCloudDrive().filter { it.isFolder || it.isVideo() }

    companion object {
        private const val TRANSFER_REFERER = "https://transfer.it/"
        private val ALLOWED_DOWNLOAD_HOST_SUFFIXES = listOf(".mega.co.nz", ".mega.nz", ".mega.io")

        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "m4v", "3gp", "ts", "mpg", "mpeg",
        )

        /** True si el nodo es un archivo con extensión de video reproducible. */
        fun MegaNode.isVideo(): Boolean {
            if (isFolder) return false
            val ext = name.substringAfterLast('.', missingDelimiterValue = "").lowercase()
            return ext in VIDEO_EXTENSIONS
        }
    }

    // DIAGNÓSTICO TEMPORAL: expone el JSON crudo de la última llamada a "f"
    // para poder mostrarlo en pantalla sin logcat. Quitar una vez resuelto.
    fun lastRawFolderResponse(): String? = api.lastRawResponse

    /**
     * Resuelve el nombre y tamaño de un archivo único (link tipo /file/),
     * sin necesidad de listar ninguna carpeta.
     */
    fun resolveSingleFile(fileLink: MegaLink.File): SingleFileMeta {
        val fullKey = MegaCrypto.megaBase64Decode(fileLink.key)
        val keyMaterial = MegaCrypto.deriveFileKey(fullKey)
        val download = api.getDownloadUrl(fileLink.handle)
        val name = download.at?.let { api.decryptSingleFileName(it, keyMaterial.aesKey) } ?: fileLink.handle
        return SingleFileMeta(
            handle = fileLink.handle,
            name = name,
            size = download.s ?: 0L,
            keyMaterial = keyMaterial,
        )
    }

    data class SingleFileMeta(
        val handle: String,
        val name: String,
        val size: Long,
        val keyMaterial: MegaFileKeyMaterial,
    )

    // ── Resolución de video reproducible ───────────────────────────────────

    /**
     * Dado el handle de un archivo (obtenido al listar carpeta o de un link
     * de archivo único) y su material de clave, pide a MEGA la URL temporal
     * de descarga y registra un stream en el proxy local. Devuelve un
     * [Video] cuya URL apunta al proxy (127.0.0.1), no directamente a MEGA.
     */
    fun videoFromNode(node: MegaNode, folderHandle: String? = null): List<Video> {
        // Los nodos de transfer.it recuerdan su origen (ver MegaNode.transferHandle),
        // así la extensión no tiene que distinguirlos.
        node.transferHandle?.let { return videoFromTransferNode(node, it) }

        val keyMaterial = node.fileKey
            ?: return emptyList()

        val download = api.getDownloadUrl(node.handle, folderHandle)
        val downloadUrl = download.g ?: return emptyList()
        val totalSize = download.s ?: node.size

        return buildVideoFromDownload(
            downloadUrl = downloadUrl,
            keyMaterial = keyMaterial,
            totalSize = totalSize,
            displayName = node.name,
        )
    }

    /**
     * Resuelve un [Video] de un archivo de transfer.it. Pide la URL final de
     * descarga justo ahora (es temporal) y la entrega directa al reproductor
     * con el Referer que exige el servicio: no usa el proxy local porque el
     * contenido llega descifrado.
     */
    private fun videoFromTransferNode(node: MegaNode, transferHandle: String): List<Video> {
        if (node.isFolder) return emptyList()

        // Si el nombre no se pudo descifrar (queda como "(nombre no disponible)")
        // se usa el handle: el nombre solo viaja como etiqueta del archivo.
        val fileName = node.name.takeUnless { it.startsWith("(") } ?: node.handle
        val location = api.resolveTransferDownloadUrl(transferHandle, node.handle, fileName)
        val url = secureDownloadUrl(location)
        val headers = Headers.headersOf("Referer", TRANSFER_REFERER)
        return listOf(Video(videoUrl = url, videoTitle = node.name, headers = headers))
    }

    /**
     * Resuelve un [Video] de un archivo del propio Cloud Drive (requiere
     * sesión activa). Análogo a [videoFromNode], pero para nodos que salen
     * de [listCloudDrive] en vez de un link de carpeta público.
     */
    fun videoFromOwnFile(node: MegaNode): List<Video> {
        val keyMaterial = node.fileKey ?: return emptyList()

        val download = api.getOwnFileDownloadUrl(node.handle)
        val downloadUrl = download.g ?: return emptyList()
        val totalSize = download.s ?: node.size

        return buildVideoFromDownload(
            downloadUrl = downloadUrl,
            keyMaterial = keyMaterial,
            totalSize = totalSize,
            displayName = node.name,
        )
    }

    fun videoFromSingleFile(meta: SingleFileMeta): List<Video> {
        val download = api.getDownloadUrl(meta.handle)
        val downloadUrl = download.g ?: return emptyList()
        val totalSize = download.s ?: meta.size

        return buildVideoFromDownload(
            downloadUrl = downloadUrl,
            keyMaterial = meta.keyMaterial,
            totalSize = totalSize,
            displayName = meta.name,
        )
    }

    private fun buildVideoFromDownload(
        downloadUrl: String,
        keyMaterial: MegaFileKeyMaterial,
        totalSize: Long,
        displayName: String,
    ): List<Video> {
        val server = obtainProxyServer()

        val token = server.registerStream(
            MegaProxyServer.StreamInfo(
                downloadUrl = secureDownloadUrl(downloadUrl),
                aesKey = keyMaterial.aesKey,
                nonce = keyMaterial.nonce,
                totalSize = totalSize,
            ),
        )

        val localUrl = server.urlFor(token)
        return listOf(Video(videoUrl = localUrl, videoTitle = displayName))
    }

    /**
     * Verifica que la URL de descarga que devolvió la API apunte a un host de
     * MEGA y fuerza https, para que el proxy nunca pida bytes (ni envíe
     * cabeceras) a un servidor ajeno si la respuesta llegara manipulada.
     */
    private fun secureDownloadUrl(raw: String): String {
        val url = raw.toHttpUrlOrNull()
            ?: throw MegaApiException(-1, "URL de descarga inválida")
        if (ALLOWED_DOWNLOAD_HOST_SUFFIXES.none { url.host.endsWith(it) }) {
            throw MegaApiException(-1, "Host de descarga no permitido: ${url.host}")
        }
        return url.newBuilder().scheme("https").build().toString()
    }

    /**
     * Detiene el servidor proxy local. Es la única forma de apagarlo: no hay
     * auto-apagado por inactividad. Pensado para conectarse a un botón en
     * los ajustes de la extensión. Si luego se pide otro video, el proxy se
     * vuelve a levantar solo (ver [obtainProxyServer]).
     */
    fun shutdown() {
        synchronized(proxyServerLock) {
            currentProxyServer?.let { server ->
                if (server.isAlive) server.stop()
            }
            currentProxyServer = null
        }
    }

    /** True si el proxy local está corriendo ahora mismo. */
    fun isProxyRunning(): Boolean = currentProxyServer?.isAlive == true
}
