package aniyomi.lib.webviewanimeeditor

internal fun addPage(): String = """
    $BACK_LINK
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
    <textarea id="salida" class="auxiliar" readonly hidden></textarea>
"""
