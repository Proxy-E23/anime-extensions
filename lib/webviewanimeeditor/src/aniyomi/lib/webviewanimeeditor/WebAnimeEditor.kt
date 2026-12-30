package aniyomi.lib.webviewanimeeditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.text.TextUtils
import android.util.Base64
import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.response.Response
import org.nanohttpd.protocols.http.response.Response.newFixedLengthResponse
import org.nanohttpd.protocols.http.response.Status
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val ICON_SIZE = 96

/**
 * Página de edición que abre "Ver en WebView", servida solo dentro del teléfono.
 * Cada extensión indica el nombre de su servicio y su paquete, de donde sale el icono.
 */
class WebAnimeEditor(
    private val context: Context,
    private val service: String,
    private val packageName: String,
) {
    /** Un enlace de un grupo, tal como se muestra en la página. */
    class Link(val name: String, val url: String)

    private val linkPages = ConcurrentHashMap<String, Pair<String, () -> List<Link>>>()

    // Clave aleatoria para que otra aplicación no pueda adivinar la dirección
    private val key = UUID.randomUUID().toString()

    private val server by lazy {
        object : NanoHTTPD("127.0.0.1", 0) {
            override fun handle(session: IHTTPSession): Response = respond(session.uri)
        }.apply { start() }
    }

    private val icon: String? by lazy { iconDataUri() }

    /** Lista de guardados. */
    val homeUrl: String get() = "http://127.0.0.1:${server.listeningPort}/$key/"

    /** Edición de un anime. */
    fun animeUrl(title: String): String = homeUrl + "anime/" + Uri.encode(title)

    /** Página con los enlaces de un grupo. [links] se consulta al abrirla, fuera del hilo principal. */
    fun linksUrl(id: String, title: String, links: () -> List<Link>): String {
        linkPages[id] = title to links
        return homeUrl + "links/" + id
    }

    // Cada página devuelve su título, ya escapado, y su contenido
    private fun linkList(id: String): Pair<String, String> {
        val (title, links) = linkPages[id] ?: return "Enlaces" to "<p>Vuelve a abrir la página desde el anime.</p>"
        val name = TextUtils.htmlEncode(title)
        val items = links().joinToString("") {
            "<p><a href=\"${TextUtils.htmlEncode(it.url)}\">${TextUtils.htmlEncode(it.name)}</a></p>"
        }
        return name to "<h3>$name</h3>$items"
    }

    private fun respond(uri: String): Response {
        if (!uri.startsWith("/$key/")) return newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "No encontrado")
        val anime = TextUtils.htmlEncode(uri.substringAfter("/anime/", ""))
        val (title, content) = when {
            uri.startsWith("/$key/links/") -> linkList(uri.substringAfter("/links/"))
            anime.isEmpty() -> "Lista de guardados" to "<h3>Lista de guardados</h3>"
            else -> anime to "<h3>Editar: $anime</h3>"
        }
        return newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", page(title, content))
    }

    private fun page(title: String, content: String): String {
        val image = icon?.let { """<img src="$it" width="40" height="40">""" } ?: "<small>(sin icono)</small>"
        return """
            <!DOCTYPE html>
            <html lang="es">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>$title</title>
            <style>
            body{background:#111;color:#eee;font-family:sans-serif;margin:0;padding:16px;word-break:break-word}
            header{display:flex;align-items:center;gap:12px;border-bottom:1px solid #333;padding-bottom:12px}
            small{color:#999}a{color:#6cb6ff}
            </style>
            </head>
            <body>
            <header>$image<strong>${TextUtils.htmlEncode(service)}</strong></header>
            $content
            </body>
            </html>
        """.trimIndent()
    }

    // El icono se toma de la extensión instalada; si no se puede, la página sigue sin él
    private fun iconDataUri(): String? = runCatching {
        val drawable = context.packageManager.getApplicationIcon(packageName)
        val bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, ICON_SIZE, ICON_SIZE)
        drawable.draw(Canvas(bitmap))
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        "data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
    }.getOrNull()
}
