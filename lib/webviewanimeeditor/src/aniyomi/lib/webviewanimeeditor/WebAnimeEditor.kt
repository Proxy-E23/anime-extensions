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
    private val saved: () -> List<Saved> = { emptyList() },
    private val trash: (List<String>) -> Unit = {},
    private val hiddenItems: () -> List<Hidden> = { emptyList() },
    private val restore: (List<String>, String, String, Int?) -> Unit = { _, _, _, _ -> },
    private val purge: (List<String>, Boolean) -> Unit = { _, _ -> },
    private val add: (List<String>, String, Int?) -> String = { _, _, _ -> "" },
    private val backup: PreferencesBackup? = null,
) {
    /** Un anime guardado. [key] identifica su caché; [details] y [links] se consultan al desplegarlo. */
    class Saved(
        val key: String,
        val title: String,
        val type: String,
        val summary: List<String>,
        val details: () -> List<String>,
        val links: () -> List<Link>,
        /** Clave del guardado del que salió. */
        val parent: String? = null,
        /** Partes de una misma división. */
        val family: String? = null,
    )

    /** Dónde se puede restaurar un episodio sin asignar. */
    class Target(val id: String, val label: String)

    /** Algo en la papelera. Con [warning] además se puede borrar definitivamente, avisando antes. */
    class Hidden(
        val key: String,
        val title: String,
        val note: String,
        val warning: List<String> = emptyList(),
        /** Con destinos, al restaurar se pregunta a cuál; [group] junta los de una misma división. */
        val targets: List<Target> = emptyList(),
        val group: String = "",
    )

    @Volatile
    private var shownHidden: List<Hidden> = emptyList()

    // La última lista mostrada, para responder por posición al desplegar
    @Volatile
    private var savedItems: List<Saved> = emptyList()

    // Lo último que se vio de cada guardado, para mostrarlo al instante
    private val cache by lazy { context.getSharedPreferences("webviewanimeeditor_$packageName", Context.MODE_PRIVATE) }

    // Lo ya comprobado en esta sesión, para no repetir peticiones
    private val checked = ConcurrentHashMap<String, Boolean>()

    /** Un episodio; [key] lo identifica al guardar. */
    class Episode(val name: String, val key: String, val visible: Boolean)

    /** Lo que envía Aplicar. [name] es null si no se tocó y vacío para volver al original. */
    class Changes(val hidden: Set<String>, val name: String?, val malId: Int?, val status: String? = null)

    /** Un enlace con su ID y los episodios que aporta. */
    class Link(
        val name: String,
        val url: String,
        val id: String = "",
        val episodes: List<Episode> = emptyList(),
    )

    /** Una parte al dividir. */
    class Part(val name: String, val keys: List<String>, val malId: Int?)

    /** Acciones que no todos los animes permiten; null las oculta. */
    class Tools(
        val extract: ((List<String>) -> String)? = null,
        val split: ((List<Part>) -> String)? = null,
        val join: (() -> String)? = null,
        val status: String = "",
    )

    private class Page(
        val title: String,
        val links: () -> List<Link>,
        val save: ((Changes) -> String)? = null,
        val tools: Tools = Tools(),
    )

    private val linkPages = ConcurrentHashMap<String, Page>()
    private val editPages = ConcurrentHashMap<String, Page>()

    // Clave aleatoria para que otra aplicación no pueda adivinar la dirección
    private val key = UUID.randomUUID().toString()

    private val server by lazy {
        object : NanoHTTPD("127.0.0.1", 0) {
            override fun handle(session: IHTTPSession): Response = when {
                session.method != Method.POST -> respond(session.uri)
                session.uri == "/$key/saved/delete" -> change(session, { savedItems.getOrNull(it)?.key }, trash)
                session.uri == "/$key/hidden/delete" -> change(session, { shownHidden.getOrNull(it)?.takeIf { item -> item.warning.isNotEmpty() }?.key }) { keys ->
                    purge(keys, session.parameters["conservar"]?.firstOrNull() == "1")
                }
                session.uri == "/$key/hidden/restore" -> change(session, { shownHidden.getOrNull(it)?.key }) { keys ->
                    fun field(name: String) = session.parameters[name]?.firstOrNull().orEmpty()
                    restore(keys, field("destino"), field("nombre").trim(), field("mal").toIntOrNull())
                }
                session.uri == "/$key/add" -> addLinks(session)
                session.uri == "/$key/backup" -> restoreBackup(session)
                else -> saveChanges(session)
            }
        }.apply { start() }
    }

    private val icon: String? by lazy { iconDataUri() }

    private val css by lazy { asset("editor.css") }

    private val js by lazy { asset("editor.js") }

    /** Página de inicio. */
    val homeUrl: String get() = "http://127.0.0.1:${server.listeningPort}/$key/"

    /**
     * Edición de un anime. [links] se consulta al abrir la página, fuera del hilo principal,
     * [save] recibe los cambios al pulsar Aplicar y [tools] lo que además permite este anime.
     */
    fun animeUrl(
        id: String,
        title: String,
        links: () -> List<Link>,
        save: (Changes) -> String,
        tools: Tools = Tools(),
    ): String {
        editPages[id] = Page(title, links, save, tools)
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
        var status = Status.OK
        val message = runCatching {
            val page = editPages[session.uri.removePrefix(prefix)].takeIf { session.uri.startsWith(prefix) }
            val save = page?.save ?: return@runCatching "Vuelve a abrir la página desde el anime"
            session.parseBody(HashMap())
            fun field(name: String) = session.parameters[name]?.firstOrNull()
            val hidden = field("ocultos").orEmpty().split(',').filter { it.isNotEmpty() }.toSet()
            // Tras guardar, la lista vuelve a comprobar sus datos
            checked.clear()
            val separate = field("separar")
            val count = field("partes")?.toIntOrNull()
            val join = field("quitar") != null
            val tools = page?.tools ?: Tools()
            if (separate != null || count != null || join) {
                forgetCounts()
            }
            fun list(value: String?) = value.orEmpty().split(',').filter { it.isNotEmpty() }
            when {
                separate != null -> {
                    val extract = checkNotNull(tools.extract) { "este anime no permite separar episodios" }
                    extract(list(separate))
                }
                count != null -> {
                    val split = checkNotNull(tools.split) { "este anime no se puede dividir" }
                    val parts = (0 until count).map {
                        Part(field("nombre$it").orEmpty().trim(), list(field("claves$it")), field("mal$it")?.toIntOrNull())
                    }
                    check(parts.size > 1 && parts.all { it.keys.isNotEmpty() }) { "cada parte necesita episodios" }
                    split(parts)
                }
                join -> {
                    val undo = checkNotNull(tools.join) { "este anime no está dividido" }
                    undo()
                }
                else -> save(Changes(hidden, field("nombre")?.trim(), field("mal")?.toIntOrNull(), field("estado")))
            }
        }.getOrElse {
            status = Status.INTERNAL_ERROR
            "No se pudo completar: ${it.message}"
        }
        return newFixedLengthResponse(status, "text/plain; charset=utf-8", message)
    }

    private fun forgetCounts() {
        val editor = cache.edit()
        cache.all.keys.filter { it.startsWith("eps:") }.forEach { editor.remove(it) }
        editor.apply()
    }

    // Aplica una acción a lo marcado, que llega como posiciones de la última lista
    private fun change(session: IHTTPSession, keyAt: (Int) -> String?, action: (List<String>) -> Unit): Response = runCatching {
        session.parseBody(HashMap())
        val keys = session.parameters["indices"]?.firstOrNull().orEmpty().split(',')
            .mapNotNull { it.toIntOrNull()?.let(keyAt) }
        check(keys.isNotEmpty()) { "vuelve a abrir la lista" }
        action(keys)
        // Los conteos cambian; los enlaces guardados en caché siguen sirviendo
        forgetCounts()
        checked.clear()
        fragment(Status.OK, "Listo")
    }.getOrElse { fragment(Status.INTERNAL_ERROR, "No se pudo: ${it.message.orEmpty()}") }

    // Agrega o agrupa lo que envía la página Añadir
    private fun addLinks(session: IHTTPSession): Response = runCatching {
        session.parseBody(HashMap())
        fun field(name: String) = session.parameters[name]?.firstOrNull().orEmpty()
        val links = field("enlaces").split(',').filter { it.isNotBlank() }
        check(links.isNotEmpty()) { "Escribe al menos un enlace" }
        val message = add(links, field("nombre").trim(), field("mal").toIntOrNull())
        checked.clear()
        fragment(Status.OK, message)
    }.getOrElse { fragment(Status.INTERNAL_ERROR, it.message.orEmpty()) }

    private fun restoreBackup(session: IHTTPSession): Response = runCatching {
        session.parseBody(HashMap())
        checkNotNull(backup).restore(session.parameters["copia"]?.firstOrNull().orEmpty())
        cache.edit().clear().apply()
        checked.clear()
        fragment(Status.OK, "Copia restaurada. Actualiza el catálogo")
    }.getOrElse { fragment(Status.INTERNAL_ERROR, "No se pudo restaurar, no se cambió nada: ${it.message.orEmpty()}") }

    private fun backupPage(): String = """
        $back
        <h3>Exportar</h3>
        <p>Copia este texto y guárdalo en una nota o un archivo.</p>
        <textarea id="salida" readonly>${escape(backup?.export().orEmpty())}</textarea>
        <button id="copiar">Copiar</button>
        <h3>Importar</h3>
        <p>Pega una copia. Reemplaza todo lo guardado en esta extensión.</p>
        <textarea id="entrada"></textarea>
        <button id="restaurar">Restaurar copia</button>
        <p id="estado"></p>
    """

    private fun respond(uri: String): Response {
        if (!uri.startsWith("/$key/")) return newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "No encontrado")
        val path = uri.removePrefix("/$key/")
        if (path.startsWith("saved/")) return savedPart(path.removePrefix("saved/"))
        val (name, title, content) = runCatching {
            when {
                path.startsWith("links/") -> render("enlaces", linkPages[path.removePrefix("links/")], ::linkList)
                path.startsWith("anime/") -> {
                    val page = editPages[path.removePrefix("anime/")]
                    render("editar", page) { title, links -> editForm(title, links, page?.tools ?: Tools()) }
                }
                path == "saved" -> Triple("saved", "Enlaces guardados", savedPage())
                path == "add" -> Triple("add", "Añadir", addPage())
                path == "hidden" -> Triple("hidden", "Papelera", hiddenPage())
                path == "backup" -> Triple("backup", "Exportar e importar", backupPage())
                else -> Triple("inicio", escape(service), homeMenu())
            }
        }.getOrElse { Triple("error", "Error", "<p>No se pudo cargar: ${escape(it.message.orEmpty())}</p>") }
        return newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", page(name, title, content))
    }

    private fun homeMenu(): String = """
        <a class="boton" href="add">Añadir</a>
        <a class="boton" href="saved">Enlaces guardados</a>
        <a class="boton" href="hidden">Papelera</a>
        <a class="boton" href="backup">Exportar e importar</a>
    """

    private val back = """<p><a href="./">‹ Inicio</a></p>"""

    private fun savedPage(): String {
        savedItems = saved().sortedBy { it.title.lowercase() }
        val children = savedItems.withIndex().groupBy { it.value.parent }
        val rows = savedRows(children[null].orEmpty(), children)
        return """
            $back
            <h3>Enlaces guardados (${savedItems.count { it.parent == null }}) <span id="lupa">🔍</span></h3>
            <input id="busqueda" class="texto" placeholder="Buscar por nombre" hidden>
            <div id="lista">$rows</div>
            <button id="borrar">Enviar a la papelera</button>
            <div id="confirma"></div>
        """
    }

    private fun addPage(): String = """
        $back
        <h3>Añadir</h3>
        <p>URL o ID</p>
        <div id="campos"></div>
        <button id="otro">+ Otro enlace</button>
        <p>Nombre (obligatorio para agrupar)</p>
        <input id="nombre" class="texto">
        <details class="mal">
          <summary>🔍 MyAnimeList</summary>
        </details>
        <div id="lista"></div>
        <button id="guardar">Guardar</button>
        <button id="copiar">Copiar</button>
        <p id="estado"></p>
        <textarea id="salida" readonly></textarea>
    """

    private fun hiddenPage(): String {
        shownHidden = hiddenItems()
        val rows = shownHidden.mapIndexed { index, item ->
            val warning = item.warning.joinToString("") { "<p>${escape(it)}</p>" }
            val targets = item.targets.joinToString("") { "<span data-valor=\"${escape(it.id)}\">${escape(it.label)}</span>" }
            """
            <label><input type="checkbox" class="sel" value="$index" data-grupo="${escape(item.group)}"> ${escape(item.title)} <small>${escape(item.note)}</small></label>
            <div hidden>$warning</div>
            <div hidden>$targets</div>
            """
        }.joinToString("")
        return """
            $back
            <h3>Papelera (${shownHidden.size})</h3>
            $rows
            <button id="restaurar">Restaurar marcados</button>
            <button id="eliminar">Borrar definitivamente</button>
            <div id="confirma"></div>
        """
    }

    // Cada guardado lleva dentro lo que salió de él; las partes de una división van juntas
    private fun savedRows(items: List<IndexedValue<Saved>>, children: Map<String?, List<IndexedValue<Saved>>>): String = items.groupBy { it.value.family ?: it.value.key }.values.joinToString("") { members ->
        val rows = members.joinToString("") { (index, item) ->
            // La casilla queda fuera del menú para que marcarla no lo abra
            val box = "<input type=\"checkbox\" class=\"sel\" value=\"$index\">"
            """
            <div class="fila">$box
            <details class="guardado" data-i="$index">
              <summary>${escape(item.title)} <small>${escape(item.type)}</small></summary>
              ${item.summary.joinToString("") { "<p>${escape(it)}</p>" }}
              <div class="parte" data-parte="eps">Contando episodios...</div>
              <details class="enlaces">
                <summary>Enlaces</summary>
                <div class="parte" data-parte="links">Cargando...</div>
              </details>
              ${savedRows(children[item.key].orEmpty(), children)}
            </details>
            </div>
            """
        }
        if (members.size < 2) {
            rows
        } else {
            "<details class=\"familia\"><summary>${escape(members[0].value.title)} <small>dividido en ${members.size}</small></summary>$rows</details>"
        }
    }

    // Una parte del menú desplegado: "posición/eps" o "posición/links", con "/nuevo" para no usar la caché
    private fun savedPart(path: String): Response {
        val parts = path.split('/')
        val item = parts[0].toIntOrNull()?.let(savedItems::getOrNull)
            ?: return fragment(Status.NOT_FOUND, "Vuelve a abrir la lista")
        val part = parts.getOrNull(1).orEmpty()
        val cacheKey = "$part:${item.key}"
        val stored = cache.getString(cacheKey, null)
        if (stored != null && parts.size == 2) {
            return fragment(Status.OK, stored).apply { if (!checked.containsKey(cacheKey)) addHeader("X-Revisar", "1") }
        }
        return runCatching {
            val fresh = if (part == "links") {
                item.links().joinToString("") {
                    "<p><a href=\"${escape(it.url)}\">${escape(it.name)}</a><br><small>${escape(it.url)}</small></p>"
                }
            } else {
                item.details().joinToString("") { "<p>${escape(it)}</p>" }
            }
            cache.edit().putString(cacheKey, fresh).apply()
            checked[cacheKey] = true
            fragment(Status.OK, fresh)
        }.getOrElse { fragment(Status.INTERNAL_ERROR, "No se pudo cargar: ${it.message.orEmpty()}") }
    }

    private fun fragment(status: Status, html: String): Response = newFixedLengthResponse(status, "text/html; charset=utf-8", html)

    // Devuelve el título, ya escapado, y el contenido de la página
    private fun render(name: String, page: Page?, body: (String, List<Link>) -> String): Triple<String, String, String> {
        if (page == null) return Triple("error", "Enlaces", "<p>Vuelve a abrir la página desde el anime.</p>")
        val title = escape(page.title)
        return Triple(name, title, body(title, page.links()))
    }

    private fun linkList(title: String, links: List<Link>): String = "<h3>$title</h3>" + links.joinToString("") {
        "<p><a href=\"${escape(it.url)}\">${escape(it.name)}</a></p>"
    }

    private fun statusSection(status: String): String {
        val options = listOf("c" to "Completado", "e" to "En emisión", "u" to "Desconocido").joinToString("") { (code, label) ->
            "<option value=\"$code\"${if (code == status) " selected" else ""}>$label</option>"
        }
        val auto = status.isEmpty()
        return """
            <label><input type="checkbox" id="usarEstado" ${checked(auto)}> Usar la información de MyAnimeList</label>
            <select id="estadoManual" class="texto"${if (auto) " hidden" else ""}>$options</select>
        """
    }

    private fun editForm(title: String, links: List<Link>, tools: Tools): String {
        val several = links.sumOf { it.episodes.size } > 1
        val separate = if (tools.extract != null && several) separateSection() else ""
        val split = when {
            tools.join != null -> joinSection()
            tools.split != null && several -> splitSection()
            else -> ""
        }
        val rows = links.joinToString("", transform = ::linkRow)
        return """
            <h3>Editar anime</h3>
            <input id="nombre" class="texto" value="$title" placeholder="Vacío: vuelve al nombre original">
            <small>Si tiene ficha de MyAnimeList, la app muestra el título de la ficha.</small>
            <details class="mal">
              <summary>MyAnimeList</summary>
              ${statusSection(tools.status)}
            </details>
            $separate
            $split
            $rows
            <button id="aplicar">Aplicar</button>
            <button id="copiar">Copiar enlaces</button>
            <p id="estado"></p>
            <textarea id="salida"></textarea>
        """
    }

    // Separar usa las mismas casillas, desmarcadas mientras dura el modo
    private fun separateSection(): String = """
        <button id="modoSeparar">Separar episodios</button>
        <div id="panelSeparar" hidden>
          <p>Útil cuando una carpeta reúne varias películas u OVA y quieres que cada una sea un anime aparte.
          Marca solo los que quieras separar. Para cambiar su nombre o ficha, entra después a ese anime y abre su WebView.</p>
          <button id="confirmarSeparar">Separar marcados</button>
          <button id="cancelarSeparar">Cancelar</button>
          <div id="confirmaSeparar"></div>
        </div>
        <p id="avisoSeparar" style="white-space:pre-line"></p>
    """

    private fun joinSection(): String = """
        <button id="quitar">Quitar división</button>
        <p id="avisoQuitar">Este anime es una parte de una división. Al quitarla vuelve a ser uno solo.</p>
    """

    // Cada parte tiene su color y su número; las casillas toman el de la parte elegida
    private fun splitSection(): String = """
        <button id="modoDividir">Dividir</button>
        <div id="panelDividir" hidden>
          <p>Útil cuando una temporada está junta, pero se emitió en dos o más partes (cour) y quieres tenerlas
          por separado. Elige cuántas partes, toca una y marca sus episodios.</p>
          <p>Partes: <select id="cuantas" class="texto"><option>2</option><option>3</option><option>4</option><option>5</option><option>6</option></select></p>
          <label><input type="checkbox" id="seguidos"> Marcar seguidos: toca el primero y el último</label>
          <div id="partes"></div>
          <button id="confirmarDividir">Dividir así</button>
          <button id="cancelarDividir">Cancelar</button>
          <div id="confirmaDividir"></div>
        </div>
        <p id="avisoDividir"></p>
    """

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

    private fun page(name: String, title: String, content: String): String {
        val image = icon?.let { """<img src="$it" width="40" height="40">""" } ?: "<small>(sin icono)</small>"
        return """
            <!DOCTYPE html>
            <html lang="es">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>$title</title>
            <style>$css</style>
            </head>
            <body data-pagina="$name">
            <header>$image<strong>${escape(service)}</strong></header>
            $content
            <script>$js</script>
            </body>
            </html>
        """
    }

    // Los archivos de assets viajan dentro del APK de cada extensión
    private fun asset(name: String): String {
        val path = "assets/webviewanimeeditor/$name"
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)) { "falta $path" }
        return stream.bufferedReader().use { it.readText() }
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
