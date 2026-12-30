package aniyomi.lib.webviewanimeeditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.text.TextUtils
import android.util.Base64
import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.request.Method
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
    /** Un episodio; [key] lo identifica al guardar. */
    class Episode(val name: String, val key: String, val visible: Boolean)

    /** Un enlace con su ID y los episodios que aporta. */
    class Link(
        val name: String,
        val url: String,
        val id: String = "",
        val episodes: List<Episode> = emptyList(),
    )

    private class Page(
        val title: String,
        val links: () -> List<Link>,
        val save: ((Set<String>) -> String)? = null,
    )

    private val linkPages = ConcurrentHashMap<String, Page>()
    private val editPages = ConcurrentHashMap<String, Page>()

    // Clave aleatoria para que otra aplicación no pueda adivinar la dirección
    private val key = UUID.randomUUID().toString()

    private val server by lazy {
        object : NanoHTTPD("127.0.0.1", 0) {
            override fun handle(session: IHTTPSession): Response = if (session.method == Method.POST) saveChanges(session) else respond(session.uri)
        }.apply { start() }
    }

    private val icon: String? by lazy { iconDataUri() }

    /** Lista de guardados. */
    val homeUrl: String get() = "http://127.0.0.1:${server.listeningPort}/$key/"

    /**
     * Edición de un anime. [links] se consulta al abrir la página, fuera del hilo principal,
     * y [save] recibe los episodios ocultos al pulsar Aplicar.
     */
    fun animeUrl(id: String, title: String, links: () -> List<Link>, save: (Set<String>) -> String): String {
        editPages[id] = Page(title, links, save)
        return homeUrl + "anime/" + Uri.encode(id)
    }

    /** Página con los enlaces de un grupo. */
    fun linksUrl(id: String, title: String, links: () -> List<Link>): String {
        linkPages[id] = Page(title, links)
        return homeUrl + "links/" + Uri.encode(id)
    }

    // Guarda lo que envía el botón Aplicar y responde con un mensaje
    private fun saveChanges(session: IHTTPSession): Response {
        val prefix = "/$key/anime/"
        val message = runCatching {
            val page = editPages[session.uri.removePrefix(prefix)].takeIf { session.uri.startsWith(prefix) }
            val save = page?.save ?: return@runCatching "Vuelve a abrir la página desde el anime"
            session.parseBody(HashMap())
            val hidden = session.parameters["ocultos"]?.firstOrNull().orEmpty()
            save(hidden.split(',').filter { it.isNotEmpty() }.toSet())
        }.getOrElse { "No se pudo guardar: ${it.message}" }
        return newFixedLengthResponse(Status.OK, "text/plain; charset=utf-8", message)
    }

    private fun respond(uri: String): Response {
        if (!uri.startsWith("/$key/")) return newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "No encontrado")
        val path = uri.removePrefix("/$key/")
        val (title, content) = runCatching {
            when {
                path.startsWith("links/") -> render(linkPages[path.removePrefix("links/")], ::linkList)
                path.startsWith("anime/") -> render(editPages[path.removePrefix("anime/")], ::editForm)
                else -> "Lista de guardados" to "<h3>Lista de guardados</h3>"
            }
        }.getOrElse { "Error" to "<p>No se pudo cargar: ${escape(it.message.orEmpty())}</p>" }
        return newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", page(title, content))
    }

    // Devuelve el título, ya escapado, y el contenido de la página
    private fun render(page: Page?, body: (String, List<Link>) -> String): Pair<String, String> {
        if (page == null) return "Enlaces" to "<p>Vuelve a abrir la página desde el anime.</p>"
        val title = escape(page.title)
        return title to body(title, page.links())
    }

    private fun linkList(title: String, links: List<Link>): String = "<h3>$title</h3>" + links.joinToString("") {
        "<p><a href=\"${escape(it.url)}\">${escape(it.name)}</a></p>"
    }

    private fun editForm(title: String, links: List<Link>): String {
        val rows = links.joinToString("", transform = ::linkRow)
        return """
            <h3>Editar anime</h3>
            <input class="texto" value="$title" readonly>
            $rows
            <button onclick="aplicar()">Aplicar</button>
            <button onclick="copiar()">Copiar enlaces</button>
            <p id="estado"></p>
            <textarea id="salida"></textarea>
            <script>
            function avisar(texto) {
              document.getElementById('estado').textContent = texto;
            }
            function aplicar() {
              var todos = document.querySelectorAll('.ep');
              var ocultos = Array.from(todos).filter(function (c) { return !c.checked; });
              if (todos.length && ocultos.length === todos.length) {
                avisar('Deja al menos un episodio marcado');
                return;
              }
              var datos = new URLSearchParams({ ocultos: ocultos.map(function (c) { return c.value; }).join(',') });
              fetch(location.href, { method: 'POST', body: datos })
                .then(function (r) { return r.text(); })
                .then(avisar)
                .catch(function () { avisar('Sin respuesta: vuelve a abrir la página desde el anime'); });
            }
            function copiar() {
              var marcados = Array.from(document.querySelectorAll('.enlace:checked'));
              var salida = document.getElementById('salida');
              salida.value = marcados.map(function (c) { return c.value; }).join(',');
              salida.select();
              avisar(document.execCommand('copy') ? 'Copiado' : 'Copia el texto del cuadro');
            }
            // La casilla del enlace marca sus episodios, y al revés
            document.addEventListener('change', function (e) {
              var fila = e.target.closest('.fila');
              if (!fila) return;
              var enlace = fila.querySelector('.enlace');
              var episodios = Array.from(fila.querySelectorAll('.ep'));
              if (e.target === enlace) {
                episodios.forEach(function (c) { c.checked = enlace.checked; });
              } else {
                enlace.checked = episodios.some(function (c) { return c.checked; });
              }
            });
            </script>
        """
    }

    // La casilla queda fuera de <details> para que marcarla no abra el menú
    private fun linkRow(link: Link): String {
        val single = link.episodes.size == 1
        // Con un solo episodio basta la casilla del enlace
        val hide = if (single) " hidden" else ""
        val episodes = link.episodes.joinToString("") {
            "<label$hide><input type=\"checkbox\" class=\"ep\" value=\"${escape(it.key)}\" ${checked(it.visible)}> ${escape(it.name)}</label>"
        }
        val count = if (link.episodes.size > 1) " (${link.episodes.size} episodios)" else ""
        val active = link.episodes.isEmpty() || link.episodes.any { it.visible }
        return """
            <div class="fila">
              <input type="checkbox" class="enlace" value="${escape(link.url)}" ${checked(active)}>
              <details>
                <summary>${escape(link.name)}$count</summary>
                <a href="${escape(link.url)}">${escape(link.url)}</a><br>
                <small>ID=${escape(link.id)}</small>
                $episodes
              </details>
            </div>
        """
    }

    private fun checked(value: Boolean): String = if (value) "checked" else ""

    private fun escape(text: String): String = TextUtils.htmlEncode(text)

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
            .fila{display:flex;align-items:flex-start;gap:12px;margin:16px 0}
            details{flex:1}summary{cursor:pointer}label{display:block;margin:12px 0}
            input[type=checkbox]{width:20px;height:20px;margin:0;vertical-align:middle}
            .texto,textarea{box-sizing:border-box;width:100%;padding:12px;background:#222;color:#eee;border:1px solid #555}
            button{display:block;width:100%;padding:14px;margin:8px 0}
            </style>
            </head>
            <body>
            <header>$image<strong>${escape(service)}</strong></header>
            $content
            </body>
            </html>
        """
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
