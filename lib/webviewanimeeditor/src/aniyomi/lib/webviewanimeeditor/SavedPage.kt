package aniyomi.lib.webviewanimeeditor

internal fun savedPage(items: List<WebAnimeEditor.Saved>): String {
    val children = items.withIndex().groupBy { it.value.parent }
    val rows = savedRows(children[null].orEmpty(), children)
    return """
        $BACK_LINK
        <h3>Enlaces guardados (${items.count { it.parent == null }}) <span id="lupa">🔍</span></h3>
        <input id="busqueda" class="texto" placeholder="Buscar por nombre" hidden>
        <div id="lista">$rows</div>
        <button id="borrar">Enviar a la papelera</button>
        <div id="confirma"></div>
    """
}

// Cada guardado lleva dentro lo que salió de él; las partes de una división van juntas
private fun savedRows(items: List<IndexedValue<WebAnimeEditor.Saved>>, children: Map<String?, List<IndexedValue<WebAnimeEditor.Saved>>>): String = items.groupBy { it.value.family ?: it.value.key }.values.joinToString("") { members ->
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
