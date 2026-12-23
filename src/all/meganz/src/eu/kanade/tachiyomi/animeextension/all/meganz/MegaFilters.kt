package eu.kanade.tachiyomi.animeextension.all.meganz

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.SAnime

class UrlFilter : AnimeFilter.Text("URL de archivo o carpeta de MEGA", "")

class NameFilter : AnimeFilter.Text("Nombre (opcional)", "")

class SeparatorFilter : AnimeFilter.Separator()

class InfoFilter(info: String) : AnimeFilter.Header(info)

// "Automático" (índice 0, el valor por defecto) busca el anime en MyAnimeList y toma de ahí el estado.
class StatusFilter :
    AnimeFilter.Select<String>(
        "Estado de emisión",
        arrayOf("Automático (MyAnimeList)", "Desconocido", "En emisión", "Completado"),
    ) {

    val isAuto: Boolean get() = state == 0

    /** Estado manual de SAnime; con Automático queda UNKNOWN porque lo decide MyAnimeList. */
    val manualStatus: Int
        get() = when (state) {
            2 -> SAnime.ONGOING
            3 -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
}

// "Todo" (índice 0, el valor por defecto) no filtra nada. En la lupa, escribir "nube" o "publico" hace lo mismo.
class ShowFilter :
    AnimeFilter.Select<String>(
        "Mostrar",
        arrayOf("Todo", "Mi nube", "Públicos"),
    ) {

    val scope: CatalogScope
        get() = when (state) {
            1 -> CatalogScope.CLOUD
            2 -> CatalogScope.PUBLIC
            else -> CatalogScope.ALL
        }
}

class FansubFilter : AnimeFilter.Text("Fansub (opcional)", "")
