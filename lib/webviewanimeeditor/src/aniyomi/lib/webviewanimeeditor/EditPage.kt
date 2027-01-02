package aniyomi.lib.webviewanimeeditor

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

internal fun editForm(title: String, links: List<WebAnimeEditor.Link>, tools: WebAnimeEditor.Tools): String {
    val several = links.sumOf { it.episodes.size } > 1
    val separate = if (tools.extract != null && several) separateSection() else ""
    val split = when {
        tools.join != null -> joinSection(tools.joinInfo)
        tools.split != null && several -> splitSection()
        else -> ""
    }
    val rows = links.joinToString("", transform = ::linkRow)
    val trash = if (tools.trash != null) trashSection() else ""
    val hide = if (tools.hide != null) hideSection() else ""
    return """
        <h3>Editar anime</h3>
        <input id="nombre" class="texto" value="$title" placeholder="Vacío: vuelve al nombre original">
        <small>Si tiene ficha de MyAnimeList, la app muestra el título de la ficha.</small>
        <details class="mal">
          <summary>MyAnimeList</summary>
          ${statusSection(tools.status)}
        </details>
        ${organizeSection(separate + split)}
        <div id="barraPartes" class="barra" hidden></div>
        $rows
        <button id="aplicar">Aplicar</button>
        <button id="copiar">Copiar enlaces</button>
        <p id="estado"></p>
        <textarea id="salida" class="auxiliar" hidden></textarea>
        $hide
        $trash
    """
}

private fun organizeSection(content: String): String = if (content.isEmpty()) {
    ""
} else {
    """<details class="mal"><summary>Organizar episodios</summary>$content</details>"""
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

private fun joinSection(info: String): String = """
    <button id="quitar">Quitar división</button>
    <p id="avisoQuitar">${escape(info)}</p>
"""

private fun trashSection(): String = """
    <button id="papelera">Enviar a la papelera</button>
    <p id="avisoPapelera">No se borra nada: puedes restaurarlo desde la papelera.</p>
"""

private fun hideSection(): String = """
    <button id="ocultar">Ocultar</button>
    <p id="avisoOcultar">No reaparece nada en su lugar: puedes restaurarlo desde la papelera.</p>
"""

// Cada parte tiene su color y su número; las casillas toman el de la parte elegida
private fun splitSection(): String = """
    <button id="modoDividir">Dividir en partes</button>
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
private fun linkRow(link: WebAnimeEditor.Link): String {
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
