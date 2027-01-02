package aniyomi.lib.webviewanimeeditor

internal fun hiddenPage(items: List<WebAnimeEditor.Hidden>): String {
    val rows = items.mapIndexed { index, item ->
        val warning = item.warning.joinToString("") { "<p>${escape(it)}</p>" }
        val targets = item.targets.joinToString("") { "<span data-valor=\"${escape(it.id)}\">${escape(it.label)}</span>" }
        """
        <label><input type="checkbox" class="sel" value="$index" data-grupo="${escape(item.group)}"> ${escape(item.title)} <small>${escape(item.note)}</small></label>
        <div hidden>$warning</div>
        <div hidden>$targets</div>
        """
    }.joinToString("")
    return """
        $BACK_LINK
        <h3>Papelera (${items.size})</h3>
        $rows
        <button id="restaurar">Restaurar marcados</button>
        <button id="eliminar">Borrar definitivamente</button>
        <div id="confirma"></div>
    """
}
