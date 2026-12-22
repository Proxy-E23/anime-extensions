package eu.kanade.tachiyomi.animeextension.all.meganz

/** Qué parte del catálogo mostrar: todo, solo lo de tu Cloud Drive o solo los enlaces públicos guardados. */
enum class CatalogScope {
    ALL,
    CLOUD,
    PUBLIC,
    ;

    fun accepts(isCloud: () -> Boolean): Boolean = when (this) {
        ALL -> true
        CLOUD -> isCloud()
        PUBLIC -> !isCloud()
    }
}

/**
 * Palabras que, escritas solas en la lupa, eligen qué mostrar en lugar de buscar un nombre: "nube" lista lo
 * de tu Cloud Drive y "publico" (con o sin tilde, en singular o plural) los enlaces públicos guardados.
 */
fun scopeKeyword(query: String): CatalogScope? = when (query.trim().lowercase()) {
    "nube" -> CatalogScope.CLOUD
    "publico", "público", "publicos", "públicos" -> CatalogScope.PUBLIC
    else -> null
}
