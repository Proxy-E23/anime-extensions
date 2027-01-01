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
                cache.edit().apply { cache.all.keys.filter { it.startsWith("eps:") }.forEach { remove(it) } }.apply()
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

    // Aplica una acción a lo marcado, que llega como posiciones de la última lista
    private fun change(session: IHTTPSession, keyAt: (Int) -> String?, action: (List<String>) -> Unit): Response = runCatching {
        session.parseBody(HashMap())
        val keys = session.parameters["indices"]?.firstOrNull().orEmpty().split(',')
            .mapNotNull { it.toIntOrNull()?.let(keyAt) }
        check(keys.isNotEmpty()) { "vuelve a abrir la lista" }
        action(keys)
        // Los conteos cambian; los enlaces guardados en caché siguen sirviendo
        cache.edit().apply { cache.all.keys.filter { it.startsWith("eps:") }.forEach { remove(it) } }.apply()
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
        <script>
        var estado = document.getElementById('estado');
        var seguro = false;
        document.getElementById('copiar').onclick = function () {
          document.getElementById('salida').select();
          estado.textContent = document.execCommand('copy') ? 'Copiado' : 'Copia el texto del cuadro';
        };
        var boton = document.getElementById('restaurar');
        var entrada = document.getElementById('entrada');
        entrada.oninput = function () {
          seguro = false;
          boton.textContent = 'Restaurar copia';
        };
        boton.onclick = function () {
          if (!entrada.value.trim()) {
            estado.textContent = 'Pega primero la copia';
            return;
          }
          if (!seguro) {
            seguro = true;
            boton.textContent = 'Toca otra vez para reemplazar todo';
            return;
          }
          fetch('backup', { method: 'POST', body: new URLSearchParams({ copia: entrada.value }) })
            .then(function (r) { return r.text(); })
            .then(function (t) { estado.textContent = t; })
            .catch(function () { estado.textContent = 'Sin respuesta: vuelve a abrir la página'; });
          entrada.oninput();
        };
        </script>
    """

    private fun respond(uri: String): Response {
        if (!uri.startsWith("/$key/")) return newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "No encontrado")
        val path = uri.removePrefix("/$key/")
        if (path.startsWith("saved/")) return savedPart(path.removePrefix("saved/"))
        val (title, content) = runCatching {
            when {
                path.startsWith("links/") -> render(linkPages[path.removePrefix("links/")], ::linkList)
                path.startsWith("anime/") -> {
                    val page = editPages[path.removePrefix("anime/")]
                    render(page) { title, links -> editForm(title, links, page?.tools ?: Tools()) }
                }
                path == "saved" -> "Enlaces guardados" to savedPage()
                path == "add" -> "Añadir" to addPage()
                path == "hidden" -> "Papelera" to hiddenPage()
                path == "backup" -> "Exportar e importar" to backupPage()
                else -> escape(service) to homeMenu()
            }
        }.getOrElse { "Error" to "<p>No se pudo cargar: ${escape(it.message.orEmpty())}</p>" }
        return newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", page(title, content))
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
            $helpers
            <script>
            function titulo(menu) {
              return menu.querySelector('summary').firstChild.textContent.trim();
            }
            function limpio(texto) {
              return texto.normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase();
            }
            // Muestra las coincidencias y abre los menús que las contienen
            function filtrar(caja, texto, heredado) {
              var hay = false;
              caja.querySelectorAll(':scope > .fila, :scope > .familia').forEach(function (nodo) {
                var menu = nodo.classList.contains('fila') ? nodo.querySelector(':scope > .guardado') : nodo;
                var propio = heredado || limpio(titulo(menu)).includes(texto);
                var dentro = filtrar(menu, texto, texto !== '' && propio);
                nodo.style.display = propio || dentro ? '' : 'none';
                if (texto && dentro && !propio && !menu.open) {
                  menu.open = true;
                  menu.dataset.abierto = '1';
                }
                if (!texto && menu.dataset.abierto) {
                  menu.open = false;
                  delete menu.dataset.abierto;
                }
                hay = hay || propio || dentro;
              });
              return hay;
            }
            var busqueda = document.getElementById('busqueda');
            busqueda.oninput = function () {
              filtrar(document.getElementById('lista'), limpio(busqueda.value.trim()), false);
            };
            document.getElementById('lupa').onclick = function () {
              busqueda.hidden = !busqueda.hidden;
              if (busqueda.hidden) {
                busqueda.value = '';
                busqueda.oninput();
              } else {
                busqueda.focus();
              }
            };
            // Antes de borrar se muestra qué se va y qué se queda
            document.getElementById('borrar').onclick = function () {
              var marcados = elegidos();
              var caja = document.getElementById('confirma');
              if (!marcados.length) {
                caja.textContent = 'Marca al menos uno';
                return;
              }
              var lineas = [];
              marcados.forEach(function (c) {
                var menu = c.parentNode.querySelector('.guardado');
                lineas.push('• ' + titulo(menu) + ' · ' + menu.querySelector('summary small').textContent);
              });
              lineas.push('No se borra nada: puedes restaurarlo desde la papelera.');
              confirmar(caja, lineas, 'saved/delete', marcados);
            };
            function leer(ruta) {
              return fetch(ruta).then(function (r) {
                var revisar = r.headers.get('X-Revisar');
                return r.text().then(function (t) {
                  if (!r.ok) throw new Error(t);
                  return { texto: t, revisar: revisar };
                });
              });
            }
            // Muestra lo guardado y, si toca, comprueba de fondo si cambió
            function cargar(caja, ruta) {
              return leer(ruta).then(function (actual) {
                caja.innerHTML = actual.texto;
                if (!actual.revisar) return;
                leer(ruta + '/nuevo').then(function (nuevo) {
                  if (nuevo.texto === actual.texto) return;
                  var boton = document.createElement('button');
                  boton.textContent = 'Hay cambios: actualizar';
                  boton.onclick = function () { caja.innerHTML = nuevo.texto; };
                  caja.insertBefore(boton, caja.firstChild);
                }).catch(function () {});
              }).catch(function (e) {
                caja.textContent = e.message;
              });
            }
            document.addEventListener('toggle', function (e) {
              var menu = e.target;
              if (!menu.classList.contains('guardado') || !menu.open || menu.dataset.cargado) return;
              menu.dataset.cargado = '1';
              var base = 'saved/' + menu.dataset.i + '/';
              // Primero los episodios; los enlaces después, para que no compitan
              cargar(menu.querySelector('[data-parte=eps]'), base + 'eps').then(function () {
                cargar(menu.querySelector('[data-parte=links]'), base + 'links');
              });
            }, true);
            </script>
        """
    }

    private fun addPage(): String = """
        $back
        <h3>Añadir</h3>
        <p>URL o ID</p>
        <div id="campos"></div>
        <button onclick="campo().focus()">+ Otro enlace</button>
        <p>Nombre (obligatorio para agrupar)</p>
        <input id="nombre" class="texto">
        <details class="mal">
          <summary>🔍 MyAnimeList</summary>
          <button onclick="buscar()">Buscar con el nombre de arriba</button>
          <div id="resultados"></div>
          <input id="manual" class="texto" placeholder="O pega el ID o enlace de MyAnimeList">
        </details>
        <div id="lista"></div>
        <button id="guardar">Guardar</button>
        <button id="copiar">Copiar</button>
        <p id="estado"></p>
        <textarea id="salida" readonly></textarea>
        $malHelpers
        <script>
        var lista = document.getElementById('lista');
        var salida = document.getElementById('salida');
        var estado = document.getElementById('estado');
        var quitados = new Set();
        function campo() {
          var entrada = document.createElement('input');
          entrada.className = 'texto campo';
          entrada.oninput = revisar;
          document.getElementById('campos').appendChild(entrada);
          return entrada;
        }
        function marcados() {
          return Array.from(lista.querySelectorAll('input:checked')).map(function (c) { return c.value; });
        }
        // Se pueden pegar varios en un mismo campo, separados por comas o espacios
        function revisar() {
          var enlaces = [];
          document.querySelectorAll('.campo').forEach(function (c) {
            c.value.split(/[,\s]+/).forEach(function (e) {
              if (e && enlaces.indexOf(e) < 0) enlaces.push(e);
            });
          });
          lista.textContent = '';
          enlaces.forEach(function (enlace) {
            var fila = document.createElement('label');
            var casilla = document.createElement('input');
            casilla.type = 'checkbox';
            casilla.value = enlace;
            casilla.checked = !quitados.has(enlace);
            casilla.onchange = function () {
              if (casilla.checked) quitados.delete(enlace);
              else quitados.add(enlace);
              salida.value = marcados().join(',');
            };
            fila.appendChild(casilla);
            fila.appendChild(document.createTextNode(' ' + enlace));
            lista.appendChild(fila);
          });
          salida.value = marcados().join(',');
        }
        document.getElementById('copiar').onclick = function () {
          salida.select();
          estado.textContent = document.execCommand('copy') ? 'Copiado' : 'Copia el texto del cuadro';
        };
        var guardar = document.getElementById('guardar');
        guardar.onclick = function () {
          var mal = malElegido();
          if (mal === null) {
            estado.textContent = 'El ID o enlace de MyAnimeList no es válido';
            return;
          }
          var datos = new URLSearchParams({
            enlaces: marcados().join(','),
            nombre: document.getElementById('nombre').value,
            mal: mal
          });
          guardar.disabled = true;
          estado.textContent = 'Guardando...';
          fetch('add', { method: 'POST', body: datos })
            .then(function (r) { return r.text(); })
            .then(function (t) { estado.textContent = t; })
            .catch(function () { estado.textContent = 'Sin respuesta: vuelve a abrir la página'; })
            .then(function () { guardar.disabled = false; });
        };
        campo();
        </script>
    """

    // Lo común a las listas con casillas
    private val helpers = """
        <script>
        function crear(etiqueta, texto) {
          var nodo = document.createElement(etiqueta);
          nodo.textContent = texto;
          return nodo;
        }
        function elegidos() {
          return Array.from(document.querySelectorAll('.sel:checked'));
        }
        function enviar(ruta, marcados, caja, conservar, destino, extra) {
          var indices = marcados.map(function (c) { return c.value; }).join(',');
          var datos = new URLSearchParams({ indices: indices, conservar: conservar ? '1' : '', destino: destino || '' });
          Object.keys(extra || {}).forEach(function (k) { datos.append(k, extra[k]); });
          fetch(ruta, { method: 'POST', body: datos })
            .then(function (r) {
              return r.text().then(function (t) { if (!r.ok) throw new Error(t); });
            })
            .then(function () { location.reload(); })
            .catch(function (e) { caja.textContent = e.message; });
        }
        function confirmar(caja, lineas, ruta, marcados, opcion) {
          caja.textContent = '';
          caja.appendChild(crear('h3', '¿Continuar?'));
          lineas.forEach(function (l) { caja.appendChild(crear('p', l)); });
          var casilla = document.createElement('input');
          casilla.type = 'checkbox';
          if (opcion) {
            var etiqueta = crear('label', ' ' + opcion);
            etiqueta.insertBefore(casilla, etiqueta.firstChild);
            caja.appendChild(etiqueta);
          }
          var cancelar = crear('button', 'Cancelar');
          cancelar.onclick = function () { caja.textContent = ''; };
          var aceptar = crear('button', 'Continuar de todos modos');
          aceptar.onclick = function () {
            aceptar.disabled = true;
            enviar(ruta, marcados, caja, casilla.checked);
          };
          caja.appendChild(cancelar);
          caja.appendChild(aceptar);
          caja.scrollIntoView();
        }
        </script>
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
            $helpers
            $malHelpers
            <script>
            var caja = document.getElementById('confirma');
            // El anime nuevo se puede nombrar y asignar a su ficha antes de crearlo
            function formularioNuevo(marcados, sugerido) {
              caja.textContent = '';
              caja.appendChild(crear('h3', 'Anime nuevo'));
              var nombre = document.createElement('input');
              nombre.className = 'texto';
              nombre.value = sugerido;
              var menu = document.createElement('details');
              menu.className = 'mal';
              menu.appendChild(crear('summary', '🔍 MyAnimeList'));
              var buscarBoton = crear('button', 'Buscar con este nombre');
              var resultados = document.createElement('div');
              buscarBoton.onclick = function () { buscarFicha(nombre.value, resultados, 'nuevo'); };
              var manual = document.createElement('input');
              manual.className = 'texto';
              manual.placeholder = 'O pega el ID o enlace de MyAnimeList';
              menu.appendChild(buscarBoton);
              menu.appendChild(resultados);
              menu.appendChild(manual);
              var crearBoton = crear('button', 'Crear');
              crearBoton.onclick = function () {
                var mal = fichaElegida(manual, 'nuevo');
                if (mal === null) {
                  manual.value = '';
                  manual.placeholder = 'Ese ID o enlace no es válido';
                  return;
                }
                enviar('hidden/restore', marcados, caja, false, 'nuevo', { nombre: nombre.value, mal: mal });
              };
              var cancelar = crear('button', 'Cancelar');
              cancelar.onclick = function () { caja.textContent = ''; };
              [nombre, menu, crearBoton, cancelar].forEach(function (n) { caja.appendChild(n); });
              caja.scrollIntoView();
            }
            document.getElementById('restaurar').onclick = function () {
              var marcados = elegidos();
              if (!marcados.length) {
                caja.textContent = 'Marca al menos uno';
                return;
              }
              var grupos = new Set(marcados.map(function (c) { return c.dataset.grupo; }));
              if (grupos.size > 1) {
                caja.textContent = 'Restaura por separado los episodios de cada división y el resto';
                return;
              }
              if (!marcados[0].dataset.grupo) {
                enviar('hidden/restore', marcados, caja);
                return;
              }
              caja.textContent = '';
              caja.appendChild(crear('h3', 'Restaurar en:'));
              Array.from(marcados[0].parentNode.nextElementSibling.nextElementSibling.children).forEach(function (d) {
                var boton = crear('button', d.textContent);
                boton.onclick = function () {
                  if (d.dataset.valor === 'nuevo') formularioNuevo(marcados, d.textContent.replace('Nuevo: ', ''));
                  else enviar('hidden/restore', marcados, caja, false, d.dataset.valor);
                };
                caja.appendChild(boton);
              });
              var cancelar = crear('button', 'Cancelar');
              cancelar.onclick = function () { caja.textContent = ''; };
              caja.appendChild(cancelar);
              caja.scrollIntoView();
            };
            document.getElementById('eliminar').onclick = function () {
              var marcados = elegidos();
              var avisos = marcados.map(function (c) { return c.parentNode.nextElementSibling; });
              if (!marcados.length || avisos.some(function (d) { return !d.children.length; })) {
                caja.textContent = 'Solo los enlaces se pueden borrar: un anime de dentro o un episodio se restaura';
                return;
              }
              var lineas = [];
              avisos.forEach(function (d) {
                Array.from(d.children).forEach(function (p) { lineas.push(p.textContent); });
              });
              confirmar(caja, lineas, 'hidden/delete', marcados, 'Conservar lo que armé');
            };
            </script>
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

    // Una parte del menú desplegado: "posición/info" o "posición/links", con "/nuevo" para no usar la caché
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
    private fun render(page: Page?, body: (String, List<Link>) -> String): Pair<String, String> {
        if (page == null) return "Enlaces" to "<p>Vuelve a abrir la página desde el anime.</p>"
        val title = escape(page.title)
        return title to body(title, page.links())
    }

    private fun linkList(title: String, links: List<Link>): String = "<h3>$title</h3>" + links.joinToString("") {
        "<p><a href=\"${escape(it.url)}\">${escape(it.name)}</a></p>"
    }

    // Búsqueda de MyAnimeList, común a las páginas de editar y añadir
    private val malHelpers = """
            <script>
            // Lo escrito a mano manda sobre la ficha marcada
            function malElegido() {
              return fichaElegida(document.getElementById('manual'), 'mal');
            }
            function fichaElegida(campo, grupo) {
              var manual = campo.value.trim();
              if (manual) {
                var id = manual.match(/anime\/(\d+)/) || manual.match(/^(\d+)${'$'}/);
                return id ? id[1] : null;
              }
              var marcada = document.querySelector('input[name=' + grupo + ']:checked');
              return marcada ? marcada.value : '';
            }
            function agregarFicha(caja, valor, texto, portada, grupo) {
              var fila = document.createElement('label');
              fila.className = 'ficha';
              var radio = document.createElement('input');
              radio.type = 'radio';
              radio.name = grupo;
              radio.value = valor;
              fila.appendChild(radio);
              if (portada) {
                var imagen = document.createElement('img');
                imagen.src = portada;
                fila.appendChild(imagen);
              }
              fila.appendChild(document.createTextNode(texto));
              caja.appendChild(fila);
            }
            // AniList no pide clave y entrega el ID de MyAnimeList (idMal)
            function buscar() {
              buscarFicha(document.getElementById('nombre').value, document.getElementById('resultados'), 'mal');
            }
            function buscarFicha(nombre, caja, grupo) {
              caja.textContent = 'Buscando...';
              var consulta = 'query (${'$'}q: String) { Page(perPage: 8) { media(search: ${'$'}q, type: ANIME) ' +
                '{ idMal title { romaji } format episodes seasonYear coverImage { medium } } } }';
              fetch('https://graphql.anilist.co', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
                body: JSON.stringify({ query: consulta, variables: { q: nombre.trim() } })
              }).then(function (r) {
                if (!r.ok) throw new Error('HTTP ' + r.status);
                return r.json();
              }).then(function (json) {
                var lista = json.data.Page.media.filter(function (m) { return m.idMal; });
                caja.textContent = lista.length ? '' : 'Sin coincidencias';
                lista.forEach(function (m) {
                  var datos = [m.seasonYear, m.format, m.episodes ? m.episodes + ' eps' : null].filter(Boolean).join(' · ');
                  agregarFicha(caja, m.idMal, m.title.romaji + ' (' + datos + ')', m.coverImage.medium, grupo);
                });
                if (lista.length) agregarFicha(caja, '', 'Sin cambios', null, grupo);
              }).catch(function (e) {
                caja.textContent = 'No se pudo buscar: ' + e.message;
              });
            }
            </script>
    """

    private fun statusSection(status: String): String {
        val options = listOf("c" to "Completado", "e" to "En emisión", "u" to "Desconocido").joinToString("") { (code, label) ->
            "<option value=\"$code\"${if (code == status) " selected" else ""}>$label</option>"
        }
        val auto = status.isEmpty()
        return """
            <label><input type="checkbox" id="usarEstado" ${checked(auto)}
              onchange="document.getElementById('estadoManual').hidden = this.checked"> Usar la información de MyAnimeList</label>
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
              <button onclick="buscar()">Buscar con el nombre de arriba</button>
              <div id="resultados"></div>
              <input id="manual" class="texto" placeholder="O pega el ID o enlace de MyAnimeList">
              ${statusSection(tools.status)}
            </details>
            $separate
            $split
            $rows
            <button onclick="aplicar()">Aplicar</button>
            <button onclick="copiar()">Copiar enlaces</button>
            <p id="estado"></p>
            <textarea id="salida"></textarea>
            $malHelpers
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
              var nombre = document.getElementById('nombre');
              if (nombre.value !== nombre.defaultValue) datos.append('nombre', nombre.value);
              var mal = malElegido();
              if (mal === null) {
                avisar('El ID o enlace de MyAnimeList no es válido');
                return;
              }
              if (mal) datos.append('mal', mal);
              var usar = document.getElementById('usarEstado');
              datos.append('estado', usar.checked ? '' : document.getElementById('estadoManual').value);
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
        <script>
        (function () {
          var previas = [];
          var ocultos = [];
          var boton = document.getElementById('modoSeparar');
          var panel = document.getElementById('panelSeparar');
          var caja = document.getElementById('confirmaSeparar');
          var aviso = document.getElementById('avisoSeparar');
          function episodios() {
            return Array.from(document.querySelectorAll('.ep'));
          }
          // Las casillas de enlace y los botones de guardar no aplican en este modo
          function resto(oculto) {
            document.querySelectorAll('.enlace, button[onclick="aplicar()"], button[onclick="copiar()"], #salida, #modoDividir')
              .forEach(function (n) { n.style.display = oculto ? 'none' : ''; });
          }
          function salir() {
            episodios().forEach(function (c, i) { c.checked = previas[i]; });
            ocultos.forEach(function (n) { n.hidden = true; });
            resto(false);
            caja.textContent = '';
            panel.hidden = true;
            boton.hidden = false;
          }
          boton.onclick = function () {
            previas = episodios().map(function (c) { return c.checked; });
            episodios().forEach(function (c) { c.checked = false; });
            ocultos = Array.from(document.querySelectorAll('.fila label[hidden]'));
            ocultos.forEach(function (n) { n.hidden = false; });
            document.querySelectorAll('.fila details').forEach(function (d) { d.open = true; });
            resto(true);
            aviso.textContent = '';
            panel.hidden = false;
            boton.hidden = true;
          };
          document.getElementById('cancelarSeparar').onclick = salir;
          document.getElementById('confirmarSeparar').onclick = function () {
            var marcados = episodios().filter(function (c) { return c.checked; });
            caja.textContent = '';
            if (!marcados.length || marcados.length === episodios().length) {
              caja.textContent = 'Marca al menos uno y deja al menos otro sin marcar';
              return;
            }
            var lista = document.createElement('p');
            lista.textContent = 'Se separarán: ' + marcados.map(function (c) { return c.parentNode.textContent.trim(); }).join(', ');
            var seguir = document.createElement('button');
            seguir.textContent = 'Continuar';
            seguir.onclick = function () {
              seguir.disabled = true;
              var datos = new URLSearchParams({ separar: marcados.map(function (c) { return c.value; }).join(',') });
              fetch(location.href, { method: 'POST', body: datos })
                .then(function (r) {
                  return r.text().then(function (t) {
                    if (!r.ok) throw new Error(t);
                    salir();
                    marcados.forEach(function (c) { c.parentNode.remove(); });
                    boton.hidden = true;
                    aviso.textContent = t;
                  });
                })
                .catch(function (e) {
                  seguir.disabled = false;
                  lista.textContent = e.message;
                });
            };
            caja.appendChild(lista);
            caja.appendChild(seguir);
          };
        })();
        </script>
    """

    private fun joinSection(): String = """
        <button id="quitar">Quitar división</button>
        <p id="avisoQuitar">Este anime es una parte de una división. Al quitarla vuelve a ser uno solo.</p>
        <script>
        (function () {
          var boton = document.getElementById('quitar');
          var aviso = document.getElementById('avisoQuitar');
          var seguro = false;
          boton.onclick = function () {
            if (!seguro) {
              seguro = true;
              boton.textContent = 'Toca otra vez para confirmar';
              return;
            }
            boton.disabled = true;
            fetch(location.href, { method: 'POST', body: new URLSearchParams({ quitar: '1' }) })
              .then(function (r) { return r.text(); })
              .then(function (t) { aviso.textContent = t; })
              .catch(function () { aviso.textContent = 'Sin respuesta: vuelve a abrir la página'; });
          };
        })();
        </script>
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
        <script>
        (function () {
          var colores = ['#4da3ff', '#ff9f43', '#2ecc71', '#e056fd', '#ff5e57', '#f9ca24'];
          var actual = 0;
          var ancla = -1;
          var activo = false;
          var previas = [];
          var ocultos = [];
          var boton = document.getElementById('modoDividir');
          var panel = document.getElementById('panelDividir');
          var cuantas = document.getElementById('cuantas');
          var partes = document.getElementById('partes');
          var caja = document.getElementById('confirmaDividir');
          function episodios() {
            return Array.from(document.querySelectorAll('.ep'));
          }
          function nodo(etiqueta, texto, clase) {
            var n = document.createElement(etiqueta);
            n.textContent = texto;
            if (clase) n.className = clase;
            return n;
          }
          function pintar(casilla, parte) {
            if (parte === null) delete casilla.dataset.parte;
            else casilla.dataset.parte = parte;
            casilla.checked = parte !== null;
            casilla.style.accentColor = parte === null ? '' : colores[parte];
            casilla.parentNode.style.borderLeft = parte === null ? '' : '6px solid ' + colores[parte];
            var marca = casilla.parentNode.querySelector('.marca');
            if (!marca) marca = casilla.parentNode.appendChild(nodo('small', '', 'marca'));
            marca.textContent = parte === null ? '' : ' · Parte ' + (parte + 1);
          }
          function contar() {
            partes.querySelectorAll('.parteBoton').forEach(function (b, i) {
              var total = episodios().filter(function (c) { return c.dataset.parte === String(i); }).length;
              b.textContent = (i === actual ? '▶ ' : '') + 'Parte ' + (i + 1) + ' (' + total + ')';
            });
          }
          function armar() {
            actual = 0;
            ancla = -1;
            partes.textContent = '';
            caja.textContent = '';
            episodios().forEach(function (c) { pintar(c, null); });
            var titulo = document.getElementById('nombre').defaultValue;
            for (var i = 0; i < Number(cuantas.value); i++) {
              partes.appendChild(seccion(i, titulo));
            }
            contar();
          }
          function seccion(i, titulo) {
            var bloque = document.createElement('div');
            bloque.style.margin = '16px 0';
            var elegir = nodo('button', '', 'parteBoton');
            elegir.style.background = colores[i];
            elegir.style.color = '#111';
            elegir.onclick = function () {
              actual = i;
              ancla = -1;
              contar();
            };
            var nombre = nodo('input', '', 'texto nombreParte');
            nombre.value = i ? titulo + ' ' + (i + 1) : titulo;
            var menu = nodo('details', '', 'mal');
            menu.appendChild(nodo('summary', '🔍 MyAnimeList'));
            var buscarBoton = nodo('button', 'Buscar con el nombre de esta parte');
            var resultados = document.createElement('div');
            buscarBoton.onclick = function () { buscarFicha(nombre.value, resultados, 'mal' + i); };
            var manual = nodo('input', '', 'texto manualParte');
            manual.placeholder = 'O pega el ID o enlace de MyAnimeList';
            menu.appendChild(buscarBoton);
            menu.appendChild(resultados);
            menu.appendChild(manual);
            bloque.appendChild(elegir);
            bloque.appendChild(nombre);
            bloque.appendChild(menu);
            return bloque;
          }
          document.addEventListener('click', function (e) {
            if (!activo || !e.target.classList.contains('ep')) return;
            var todos = episodios();
            var indice = todos.indexOf(e.target);
            var seguidos = document.getElementById('seguidos').checked;
            if (seguidos && ancla >= 0) {
              todos.slice(Math.min(ancla, indice), Math.max(ancla, indice) + 1)
                .forEach(function (c) { pintar(c, actual); });
              ancla = -1;
            } else {
              var quitar = !seguidos && e.target.dataset.parte === String(actual);
              pintar(e.target, quitar ? null : actual);
              ancla = seguidos ? indice : -1;
            }
            // El navegador ya cambió la casilla: se deja como corresponde a su parte
            var elegida = e.target;
            setTimeout(function () { elegida.checked = elegida.dataset.parte !== undefined; contar(); }, 0);
          });
          function resto(oculto) {
            document.querySelectorAll('.enlace, button[onclick="aplicar()"], button[onclick="copiar()"], #salida, #modoSeparar')
              .forEach(function (n) { n.style.display = oculto ? 'none' : ''; });
          }
          function salir() {
            activo = false;
            episodios().forEach(function (c, i) {
              pintar(c, null);
              c.checked = previas[i];
            });
            ocultos.forEach(function (n) { n.hidden = true; });
            resto(false);
            panel.hidden = true;
            boton.hidden = false;
          }
          boton.onclick = function () {
            previas = episodios().map(function (c) { return c.checked; });
            ocultos = Array.from(document.querySelectorAll('.fila label[hidden]'));
            ocultos.forEach(function (n) { n.hidden = false; });
            document.querySelectorAll('.fila details').forEach(function (d) { d.open = true; });
            activo = true;
            resto(true);
            panel.hidden = false;
            boton.hidden = true;
            armar();
          };
          cuantas.onchange = armar;
          document.getElementById('cancelarDividir').onclick = salir;
          document.getElementById('confirmarDividir').onclick = function () {
            caja.textContent = '';
            var datos = new URLSearchParams({ partes: cuantas.value });
            var resumen = [];
            var faltan = episodios().filter(function (c) { return c.dataset.parte === undefined; });
            var nombres = partes.querySelectorAll('.nombreParte');
            var manuales = partes.querySelectorAll('.manualParte');
            for (var i = 0; i < nombres.length; i++) {
              var claves = episodios().filter(function (c) { return c.dataset.parte === String(i); })
                .map(function (c) { return c.value; });
              var mal = fichaElegida(manuales[i], 'mal' + i);
              if (!claves.length || mal === null) {
                caja.textContent = !claves.length ? 'La parte ' + (i + 1) + ' no tiene episodios' : 'Revisa la ficha de la parte ' + (i + 1);
                return;
              }
              datos.append('nombre' + i, nombres[i].value);
              datos.append('claves' + i, claves.join(','));
              datos.append('mal' + i, mal);
              resumen.push(nombres[i].value + ': ' + claves.length + ' episodios');
            }
            resumen.forEach(function (linea) { caja.appendChild(nodo('p', linea)); });
            if (faltan.length) {
              var cuales = faltan.map(function (c) { return c.parentNode.textContent.trim(); }).join(', ');
              caja.appendChild(nodo('p', 'Dejas ' + faltan.length + ' sin asignar: ' + cuales +
                '. Se ocultarán y se enviarán a la papelera; puedes restaurarlos desde allí.'));
              var volver = nodo('button', 'Volver a revisar');
              volver.onclick = function () { caja.textContent = ''; };
              caja.appendChild(volver);
            }
            var seguir = nodo('button', 'Continuar');
            seguir.onclick = function () {
              seguir.disabled = true;
              fetch(location.href, { method: 'POST', body: datos })
                .then(function (r) {
                  return r.text().then(function (t) {
                    if (!r.ok) throw new Error(t);
                    salir();
                    boton.hidden = true;
                    resto(true);
                    document.getElementById('avisoDividir').textContent = t;
                  });
                })
                .catch(function (e) {
                  seguir.disabled = false;
                  caja.appendChild(nodo('p', e.message));
                });
            };
            caja.appendChild(seguir);
          };
        })();
        </script>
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
            .boton{display:block;padding:16px;margin:12px 0;background:#222;border:1px solid #555;text-align:center;text-decoration:none}
            .guardado{border-bottom:1px solid #333;padding:12px 0}.fila>.sel{margin-top:14px}.enlaces{margin:12px 0}.familia{border-bottom:1px solid #333;padding:12px 0}.guardado .guardado,.familia .guardado{margin-left:16px}
            .mal{margin:20px 0}.mal summary{padding:8px 0}
            .ficha{display:flex;align-items:center;gap:10px}.ficha img{width:48px}
            input[type=radio]{width:20px;height:20px;margin:0}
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
