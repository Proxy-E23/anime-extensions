package eu.kanade.tachiyomi.animeextension.all.mediafire

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.SAnime

class UrlFilter : AnimeFilter.Text("URL de carpeta o archivo MediaFire", "")

class GroupFilter : AnimeFilter.CheckBox("Agrupar enlaces", false)

class NameFilter : AnimeFilter.Text("Nombre (editable)", "")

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

class FansubFilter : AnimeFilter.Text("Fansub (opcional)", "")
