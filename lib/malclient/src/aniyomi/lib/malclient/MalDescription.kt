package aniyomi.lib.malclient

import eu.kanade.tachiyomi.animesource.model.SAnime

/**
 * Enlace a la ficha de MAL y sinopsis; al final, solo el ID de la entrada (`ID=a3f9c2b1`), que sirve para
 * editarla o eliminarla desde Ajustes (con ☁️ antes si es una carpeta de la nube). Cómo se hace eso se
 * explica en Ajustes, no aquí.
 */
fun malDescription(mal: MalAnime, entryId: String, cloud: Boolean): String = listOfNotNull(
    "[MyAnimeList](https://myanimelist.net/anime/${mal.id})",
    cleanMalSynopsis(mal.synopsis),
    entryIdLine(entryId, cloud),
).joinToString("\n\n")

// Una línea lista para copiar en Ajustes: "ID=a3f9c2b1::mal=12345" → título del anime (año).
private fun candidateLines(entryId: String, list: List<MalCandidate>): String = list.joinToString("\n") { candidate ->
    "• `ID=$entryId::mal=${candidate.id}` → ${candidate.title}${candidate.year?.let { " ($it)" }.orEmpty()}"
}

/**
 * Descripción de una entrada con `::mal` según el resultado: ficha de MAL si hubo coincidencia, o un
 * aviso que explica qué revisar. [entryName] es solo para mostrarlo en los avisos y [entryId] es la clave
 * con la que se edita la entrada. El título y el estado los decide cada extensión. [deletable] es true en
 * los enlaces guardados y false en las carpetas de la nube, que no se eliminan desde Ajustes.
 */
fun malResolutionDescription(resolution: MalResolution, ref: MalRef, entryName: String, entryId: String, deletable: Boolean): String {
    val warning = when (resolution) {
        is MalResolution.Matched -> return malDescription(resolution.mal, entryId, cloud = !deletable)

        MalResolution.NotFound ->
            "⚠️ No se encontró una coincidencia en MyAnimeList para \"$entryName\".\n" +
                "Agrega en Ajustes → $MAL_INFO_SETTING la línea `ID=$entryId::mal=` seguida del número del anime en MyAnimeList."

        is MalResolution.Candidates ->
            "⚠️ Hay varias coincidencias posibles en MyAnimeList para \"$entryName\".\n" +
                "Copia una de estas líneas en Ajustes → $MAL_INFO_SETTING:\n\n${candidateLines(entryId, resolution.list)}"

        is MalResolution.Unavailable -> when (val problem = resolution.problem) {
            MalProblem.MissingClientId -> "⚠️ Falta el Client ID de MyAnimeList. Agrégalo en Ajustes de la extensión."

            is MalProblem.Http -> when {
                problem.code == 404 && ref is MalRef.Id -> "⚠️ MyAnimeList no tiene un anime con el número ${ref.id}. Corrige la línea `ID=$entryId::mal=${ref.id}` en Ajustes → $MAL_INFO_SETTING."
                problem.code in 400..403 -> "⚠️ MyAnimeList rechazó la petición (${problem.code}). Revisa tu Client ID en Ajustes."
                else -> "⚠️ MyAnimeList respondió ${problem.code}. Intenta de nuevo más tarde."
            }

            MalProblem.Network -> "⚠️ No se pudo consultar MyAnimeList. Revisa tu conexión e intenta de nuevo."
        }
    }
    return listOfNotNull(warning, if (deletable) deleteHint(entryId) else null).joinToString("\n\n")
}

/**
 * Pone en los detalles el género (con la temporada), el estudio y la portada de MAL. El género reemplaza al
 * anterior: sumarlo lo duplicaría en cada actualización, porque la app devuelve lo que ya tenía guardado.
 */
fun applyMalMetadata(anime: SAnime, mal: MalAnime) {
    anime.genre = listOfNotNull(mal.seasonTag, mal.genres.joinToString(", ").ifEmpty { null })
        .joinToString(", ")
        .ifEmpty { null }
    mal.studios.joinToString(", ").ifEmpty { null }?.let { anime.author = it }
    mal.picture?.let { anime.thumbnail_url = it }
}
