package aniyomi.lib.webviewanimeeditor

import android.content.Context
import android.net.Uri
import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.request.Method
import org.nanohttpd.protocols.http.response.Response
import org.nanohttpd.protocols.http.response.Response.newFixedLengthResponse
import org.nanohttpd.protocols.http.response.Status
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
        /** Qué va a pasar al quitar la división. */
        val joinInfo: String = "",
        val trash: (() -> String)? = null,
        val hide: (() -> String)? = null,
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

    private val icon: String? by lazy { iconDataUri(context, packageName) }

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
            val trash = field("papelera") != null
            val hide = field("ocultar") != null
            val tools = page?.tools ?: Tools()
            if (separate != null || count != null || join || trash || hide) {
                forgetCounts()
            }
            fun list(value: String?) = value.orEmpty().split(',').filter { it.isNotEmpty() }
            when {
                trash -> checkNotNull(tools.trash) { "este anime no se puede enviar a la papelera" }()
                hide -> checkNotNull(tools.hide) { "este anime no se puede ocultar" }()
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
                path == "saved" -> {
                    savedItems = saved().sortedBy { it.title.lowercase() }
                    Triple("saved", "Enlaces guardados", savedPage(savedItems))
                }
                path == "add" -> Triple("add", "Añadir", addPage())
                path == "hidden" -> {
                    shownHidden = hiddenItems()
                    Triple("hidden", "Papelera", hiddenPage(shownHidden))
                }
                path == "backup" -> Triple("backup", "Exportar e importar", backupPage(backup?.export().orEmpty()))
                else -> Triple("inicio", escape(service), homeMenu())
            }
        }.getOrElse { Triple("error", "Error", "<p>No se pudo cargar: ${escape(it.message.orEmpty())}</p>") }
        return newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", pageHtml(name, title, content, service, icon, css, js))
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
}
