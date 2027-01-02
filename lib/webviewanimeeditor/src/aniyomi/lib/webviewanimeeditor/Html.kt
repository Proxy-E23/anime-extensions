package aniyomi.lib.webviewanimeeditor

import android.text.TextUtils

internal const val BACK_LINK = """<p><a href="./">‹ Inicio</a></p>"""

internal fun homeMenu(): String = """
    <a class="boton" href="add">Añadir</a>
    <a class="boton" href="saved">Enlaces guardados</a>
    <a class="boton" href="hidden">Papelera</a>
    <a class="boton" href="backup">Exportar e importar</a>
"""

internal fun linkList(title: String, links: List<WebAnimeEditor.Link>): String = "<h3>$title</h3>" + links.joinToString("") {
    "<p><a href=\"${escape(it.url)}\">${escape(it.name)}</a></p>"
}

internal fun checked(value: Boolean): String = if (value) "checked" else ""

internal fun escape(text: String): String = TextUtils.htmlEncode(text)

internal fun pageHtml(
    name: String,
    title: String,
    content: String,
    service: String,
    icon: String?,
    css: String,
    js: String,
): String {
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
