package eu.kanade.tachiyomi.animeextension.es.kitesubs

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

// Los filtros replican los de /proyectos del sitio. Los proyectos pausados y cancelados no
// tienen ficha disponible, por eso el filtro de estado solo ofrece Activos y Concluidos.
open class OptionFilter(
    name: String,
    labels: Array<String>,
    private val optionValues: Array<String?>,
) : AnimeFilter.Select<String>(name, labels) {
    // state=0 es "Todos" (sin filtrar); el resto corresponde 1:1 con optionValues.
    val selected: String? get() = optionValues[state]
}

class StatusFilter :
    OptionFilter(
        "Estado",
        arrayOf("Todos", "Activos", "Concluidos"),
        arrayOf(null, "activo", "concluido"),
    )

class WorkTypeFilter :
    OptionFilter(
        "Tipo de trabajo",
        arrayOf("Todos", "Serie", "Película", "OVA", "TVShort", "PV"),
        arrayOf(null, "Serie", "Película", "OVA", "TVShort", "PV"),
    )

class SubtitleTypeFilter :
    OptionFilter(
        "Subtítulo",
        arrayOf("Todos", "Original", "Colaboración", "Mixto", "Personal", "Script TL", "Legado"),
        arrayOf(null, "Original", "Colaboración", "Mixto", "Personal", "Script TL", "Legado"),
    )
