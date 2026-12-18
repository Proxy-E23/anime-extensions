package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

import eu.kanade.tachiyomi.animesource.model.SAnime
import java.net.URLEncoder

// Modos de agrupación del sintético group (ver la explicación junto a GroupRequest en NyaaTorrent.kt).
internal const val GROUP_MODE_ALL = 0
internal const val GROUP_MODE_LATEST = 1
internal const val GROUP_MODE_ORIGINAL = 2

internal fun malIdFromUrl(url: String): Int? = url.substringAfter("&mal=", "").substringBefore("&").toIntOrNull()

// ---- Piezas comunes de los sintéticos con MAL (group, dbatch y torrent personalizado) ----

// MyAnimeList manda sobre el estado manual (::e / ::c), que queda solo de respaldo.
internal fun resolveStatus(mal: MalAnime?, manualStatus: Int): Int {
    val malStatus = mal?.let { malStatusToSAnime(it.status) } ?: SAnime.UNKNOWN
    return if (malStatus != SAnime.UNKNOWN) malStatus else manualStatus
}

// Parámetros que viajan en la URL del sintético. Solo aparecen cuando tienen valor, así las URLs
// ya guardadas siguen idénticas. OJO: el orden importa, porque la URL identifica al anime.
internal fun malUrlParam(mal: MalAnime?): String = if (mal != null) "&mal=${mal.id}" else ""

internal fun statusUrlParam(status: Int): String = if (status != SAnime.UNKNOWN) "&gstatus=$status" else ""

private fun nameUrlParam(name: String?): String = name?.let { "&name=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()

// dbatch y torrent personalizado comparten el orden: mal, estado, nombre (group usa estado y luego mal).
internal fun syntheticUrlParams(mal: MalAnime?, manualStatus: Int, name: String?): String = malUrlParam(mal) + statusUrlParam(manualStatus) + nameUrlParam(name)

// Receta con la que se creó el sintético: se muestra en los detalles y sirve para rehacerlo.
internal fun syntheticRecipe(base: String, customName: String?, malId: Int?, manualStatus: Int): String = buildString {
    append(base)
    if (customName != null) append(" ::N=$customName")
    if (malId != null) append(" ::mal=$malId")
    append(groupStatusSuffix(manualStatus))
}

// Enlace a la ficha de MAL y sinopsis arriba; la receta va al final como código en línea.
internal fun malDescription(mal: MalAnime, recipe: String): String = listOfNotNull(
    "[MyAnimeList](https://myanimelist.net/anime/${mal.id})",
    cleanMalSynopsis(mal.synopsis),
    "`$recipe`",
).joinToString("\n\n")

// Suma a los detalles el género, el estudio y la portada de MAL.
internal fun applyMalMetadata(anime: SAnime, mal: MalAnime) {
    anime.genre = listOfNotNull(anime.genre, mal.seasonTag, mal.genres.joinToString(", ").ifEmpty { null })
        .joinToString(", ")
        .ifEmpty { null }
    mal.studios.joinToString(", ").ifEmpty { null }?.let { anime.author = it }
    mal.picture?.let { anime.thumbnail_url = it }
}

// Títulos de las coincidencias de MAL. El año solo se añade si dos candidatos se llaman igual.
internal fun repeatedTitles(matches: List<MalAnime?>): Map<String, Int> = matches.filterNotNull().groupingBy { it.title }.eachCount()

internal fun matchTitle(mal: MalAnime, repeated: Map<String, Int>): String = if ((repeated[mal.title] ?: 0) > 1) "${mal.title} (${mal.year ?: "?"})" else mal.title

// ::N=... manda sobre cualquier título; sin MAL se usa el título limpio del torrent.
internal fun syntheticTitles(matches: List<MalAnime?>, customName: String?, fallbackTitle: String): List<String> {
    val repeated = repeatedTitles(matches)
    return matches.map { mal ->
        when {
            customName != null -> customName
            mal == null -> fallbackTitle
            else -> matchTitle(mal, repeated)
        }
    }
}

internal fun groupModeFromUrl(url: String): Int = url.substringAfter("gmode=", "").substringBefore("&").toIntOrNull()
    ?.takeIf { it in GROUP_MODE_LATEST..GROUP_MODE_ORIGINAL }
    ?: GROUP_MODE_ALL

internal fun groupStatusFromUrl(url: String): Int = url.substringAfter("gstatus=", "").substringBefore("&").toIntOrNull()
    ?.takeIf { it in SAnime.ONGOING..SAnime.COMPLETED }
    ?: SAnime.UNKNOWN

private fun groupStatusLabel(status: Int): String? = when (status) {
    SAnime.ONGOING -> "Estado: en emisión."
    SAnime.COMPLETED -> "Estado: completado."
    else -> null
}

private fun groupStatusSuffix(status: Int): String = when (status) {
    SAnime.ONGOING -> " ::e"
    SAnime.COMPLETED -> " ::c"
    else -> ""
}

// Bloque de texto con el modo y el estado, listo para añadir a una descripción.
internal fun groupExtraLabels(mode: Int, status: Int): String = listOfNotNull(groupModeLabel(mode), groupStatusLabel(status))
    .joinToString("\n")
    .let { if (it.isEmpty()) "" else "\n\n$it" }

private fun groupModeLabel(mode: Int): String? = when (mode) {
    GROUP_MODE_LATEST -> "Modo: priorizar la versión más alta de cada capítulo (v2 sobre v1)."
    GROUP_MODE_ORIGINAL -> "Modo: ignorar nuevas versiones de cada capítulo (se queda la original)."
    else -> null
}

internal fun urlParam(url: String, key: String): String? = url.substringAfter("?", "")
    .split("&")
    .firstOrNull { it.startsWith("$key=") }
    ?.substringAfter("=")
    ?.takeIf { it.isNotEmpty() }

internal fun torrentIdFromUrl(url: String): String = url
    .substringAfter("/view/")
    .substringBefore("/")
    .substringBefore("#")
    .substringBefore("?")
