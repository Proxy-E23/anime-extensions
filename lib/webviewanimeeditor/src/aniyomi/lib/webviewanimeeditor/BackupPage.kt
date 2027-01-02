package aniyomi.lib.webviewanimeeditor

internal fun backupPage(export: String): String = """
    $BACK_LINK
    <h3>Exportar</h3>
    <p>Copia este texto y guárdalo en una nota o un archivo.</p>
    <textarea id="salida" readonly>${escape(export)}</textarea>
    <button id="copiar">Copiar</button>
    <h3>Importar</h3>
    <p>Pega una copia. Reemplaza todo lo guardado en esta extensión.</p>
    <textarea id="entrada"></textarea>
    <button id="restaurar">Restaurar copia</button>
    <p id="estado"></p>
"""
