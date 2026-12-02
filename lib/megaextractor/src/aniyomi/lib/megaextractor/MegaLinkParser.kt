package aniyomi.lib.megaextractor

/**
 * Parsea los distintos formatos de link público de MEGA:
 *
 *  - Archivo legacy:   https://mega.nz/#!<handle>!<key>
 *  - Archivo nuevo:    https://mega.nz/file/<handle>#<key>
 *  - Archivo embed:    https://mega.nz/embed/<handle>#<key>
 *  - Carpeta legacy:   https://mega.nz/#F!<handle>!<key>
 *  - Carpeta nueva:    https://mega.nz/folder/<handle>#<key>
 *  - Archivo dentro de carpeta:
 *      https://mega.nz/folder/<handle>#<key>/file/<subHandle>
 *  - Transferencia de transfer.it (servicio de MEGA, sin clave en el link):
 *      https://transfer.it/t/<handle>
 *      https://transfer.it/t/<handle>#<nodeHandle>   (archivo concreto)
 */
internal object MegaLinkParser {

    private val FILE_NEW = Regex("""mega\.nz/(?:file|embed)/([\w-]+)#([\w-]+)""")
    private val FILE_LEGACY = Regex("""mega\.nz/#!([\w-]+)!([\w-]+)""")
    private val FOLDER_NEW = Regex("""mega\.nz/folder/([\w-]+)#([\w-]+)(?:/file/([\w-]+))?""")
    private val FOLDER_LEGACY = Regex("""mega\.nz/#F!([\w-]+)!([\w-]+)""")
    private val TRANSFER = Regex("""transfer\.it/t/([\w-]+)(?:#([\w-]+))?""")

    fun parse(rawUrl: String): MegaLink? {
        val url = rawUrl.trim()

        // Una transferencia de transfer.it se modela como una carpeta: es un
        // árbol de carpetas y archivos, igual que un link de carpeta de MEGA.
        // Así el `when` sobre MegaLink de las extensiones sigue siendo
        // exhaustivo sin cambios. No lleva clave: las node keys las entrega
        // el propio servidor al listar.
        TRANSFER.find(url)?.let { m ->
            return MegaLink.Folder(
                handle = m.groupValues[1],
                key = "",
                subFileHandle = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() },
                isTransfer = true,
            )
        }

        FOLDER_NEW.find(url)?.let { m ->
            val (handle, key, subHandle) = Triple(m.groupValues[1], m.groupValues[2], m.groupValues.getOrNull(3))
            return MegaLink.Folder(handle, key, subHandle?.takeIf { it.isNotBlank() })
        }
        FOLDER_LEGACY.find(url)?.let { m ->
            return MegaLink.Folder(m.groupValues[1], m.groupValues[2], null)
        }
        FILE_NEW.find(url)?.let { m ->
            return MegaLink.File(m.groupValues[1], m.groupValues[2])
        }
        FILE_LEGACY.find(url)?.let { m ->
            return MegaLink.File(m.groupValues[1], m.groupValues[2])
        }
        return null
    }

    fun isMegaUrl(url: String): Boolean = "mega.nz" in url || "mega.co.nz" in url || "transfer.it/t/" in url
}

/**
 * Resultado de parsear un link público de MEGA. Es el único tipo de esta
 * librería pensado para ser inspeccionado con un `when` desde la extensión
 * (p.ej. para decidir si tratar el enlace como archivo único o carpeta).
 */
sealed class MegaLink {
    data class File(val handle: String, val key: String) : MegaLink()

    /**
     * Carpeta pública de MEGA o transferencia de transfer.it.
     *
     * Cuando [isTransfer] es true, [handle] es el id de la transferencia y
     * [key] viene vacía (transfer.it no incluye clave en el link). El
     * parámetro tiene valor por defecto para que el código existente que
     * construye o desestructura una carpeta siga compilando igual.
     */
    data class Folder(
        val handle: String,
        val key: String,
        val subFileHandle: String?,
        val isTransfer: Boolean = false,
    ) : MegaLink()
}
