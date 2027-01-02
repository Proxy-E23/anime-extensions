package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

// Valores del ajuste "Filtros visibles".
internal const val FILTERS_MODE_ALL = "all"
internal const val FILTERS_MODE_BASIC = "basic"
internal const val FILTERS_MODE_GROUP = "group"

// Posición de la opción "Automático (MyAnimeList)" en el filtro "Estado de emisión".
internal const val PANEL_STATUS_MAL = 0

// Posiciones del filtro "Tipo de sintético" (la 0 es la búsqueda normal).
internal const val SYNTH_GROUP = 1
internal const val SYNTH_DBATCH = 2
internal const val SYNTH_SINGLE = 3

internal data class SortOption(val name: String, val id: String)

internal class SortList(availableSorts: Array<String>) : AnimeFilter.Sort("Ordenar", availableSorts, Selection(0, false))

internal val availableSorts = arrayOf(
    SortOption("Fecha", "id"),
    SortOption("Seeders", "seeders"),
    SortOption("Leechers", "leechers"),
    SortOption("Descargas", "downloads"),
)

internal data class FilterOption(val name: String, val id: String) {
    override fun toString() = name
}

internal class FilterList(availableFilters: Array<String>) : AnimeFilter.Select<String>("Filtro", availableFilters)

internal val availableFilters = arrayOf(
    FilterOption("Sin filtro", "0"),
    FilterOption("Sin remakes", "1"),
    FilterOption("Solo confiables", "2"),
)

internal data class CategoryOption(val name: String, val id: String) {
    override fun toString() = name
}

internal class CategoriesList(availableCategories: Array<String>) : AnimeFilter.Select<String>("Categoría", availableCategories)

internal fun categoryOptions(isSukebei: Boolean): List<CategoryOption> = if (!isSukebei) {
    listOf(
        CategoryOption("Todas", "1_0"),
        CategoryOption("Video musical de anime", "1_1"),
        CategoryOption("Traducido al inglés", "1_2"),
        CategoryOption("No traducido al inglés", "1_3"),
        CategoryOption("Raw", "1_4"),
    )
} else {
    listOf(
        CategoryOption("Anime", "1_1"),
        CategoryOption("Real Life", "2_2"),
    )
}

// Reemplaza a la casilla "Agrupar resultados": solo se agrupa o se divide un batch cuando se elige a propósito.
// El orden de las opciones coincide con SYNTH_NORMAL (0), SYNTH_GROUP (1), SYNTH_DBATCH (2) y SYNTH_SINGLE (3).
internal class SyntheticTypeFilter :
    AnimeFilter.Select<String>(
        "Tipo de sintético",
        arrayOf("Búsqueda normal", "Agrupar episodios", "Dividir batch (dbatch)", "Personalizar torrent"),
    )

// Texto del sintético (ver resolveSearchQuery): con "Agrupar" es la búsqueda; con "dbatch", el ID o enlace
// del torrent con el rango opcional ("2170358::1-12--5").
internal class GroupQueryFilter : AnimeFilter.Text("Búsqueda o ID::rango") {
    // Texto puesto automáticamente desde la barra: mientras no se edite, manda la barra.
    private var autoText = ""

    val typedText: String get() = state.trim().takeIf { it != autoText }.orEmpty()

    fun fill(bar: String) {
        if (typedText.isEmpty()) {
            state = bar
            autoText = bar
        }
    }
}

// El menú empieza por "Priorizar nuevas versiones" (la opción por defecto). Por eso la posición del menú
// NO coincide con GROUP_MODE_*: se traduce con groupModeFromPanel.
internal class GroupModeFilter :
    AnimeFilter.Select<String>(
        "Modo de agrupación",
        arrayOf(
            "Priorizar nuevas versiones de un episodio",
            "Agrupar todos los episodios",
            "Ignorar las nuevas versiones de un episodio",
        ),
    )

internal fun groupModeFromPanel(position: Int): Int = when (position) {
    0 -> GROUP_MODE_LATEST
    2 -> GROUP_MODE_ORIGINAL
    else -> GROUP_MODE_ALL
}

// La primera opción (0) no es un estado: equivale a escribir "::mal" y es la opción por defecto.
// Las otras tres son estados manuales: índice 1 = UNKNOWN, 2 = ONGOING, 3 = COMPLETED (índice - 1).
internal class GroupStatusFilter :
    AnimeFilter.Select<String>(
        "Estado de emisión",
        arrayOf("Automático (MyAnimeList)", "Desconocido", "En emisión", "Completado"),
    )

// Una casilla por cada línea del ajuste "Búsquedas guardadas".
internal class SavedTermFilter(term: String) : AnimeFilter.CheckBox(term)

internal class SavedSearchesFilter(terms: List<String>) : AnimeFilter.Group<SavedTermFilter>("Búsquedas guardadas", terms.map { SavedTermFilter(it) })

// Texto de las casillas marcadas, en el orden de la lista.
internal fun selectedTerms(filters: AnimeFilterList): String = filters.filterIsInstance<SavedSearchesFilter>()
    .flatMap { group -> group.state.filter { it.state } }
    .joinToString(" ") { it.name }

// Las palabras guardadas van antes del nombre: así cleanGroupQuery reconoce el grupo inicial.
internal fun withTerms(terms: String, query: String): String = "$terms $query".trim()

// Qué filtros se muestran depende del ajuste "Filtros visibles" ([mode]). El código lee los filtros por tipo y
// usa valores por defecto si falta alguno, así que ocultarlos es seguro. Sin los de sintéticos,
// "group:" solo usa MyAnimeList si se escribe "::mal".
internal fun buildFilterList(mode: String, categories: List<CategoryOption>, savedTerms: List<String>): AnimeFilterList {
    val basic = listOf<AnimeFilter<*>>(
        SortList(availableSorts.map { it.name }.toTypedArray()),
        FilterList(availableFilters.map { it.name }.toTypedArray()),
        CategoriesList(categories.map { it.name }.toTypedArray()),
    )
    val grouping = listOf<AnimeFilter<*>>(
        SyntheticTypeFilter(),
        GroupStatusFilter(),
        GroupModeFilter(),
    )
    val visible = when (mode) {
        FILTERS_MODE_BASIC -> basic
        FILTERS_MODE_GROUP -> grouping
        else -> basic + grouping
    }
    val saved = if (savedTerms.isEmpty()) emptyList() else listOf<AnimeFilter<*>>(SavedSearchesFilter(savedTerms))
    // El campo de texto va arriba para que el teclado no lo tape.
    val queryField = if (mode == FILTERS_MODE_BASIC) emptyList() else listOf<AnimeFilter<*>>(GroupQueryFilter())
    return AnimeFilterList(*(saved + queryField + visible).toTypedArray())
}
