package aniyomi.lib.malclient

import kotlinx.serialization.Serializable

/** Por qué no se pudo consultar MAL. Cada extensión decide cómo mostrarlo (ver [malResolutionDescription]). */
sealed interface MalProblem {
    data object MissingClientId : MalProblem

    data class Http(val code: Int) : MalProblem

    data object Network : MalProblem
}

/** Anime candidato cuando la búsqueda automática no tiene una coincidencia clara. */
@Serializable
class MalCandidate(val id: Int, val title: String, val year: String? = null)

sealed interface MalResolution {
    data class Matched(val mal: MalAnime) : MalResolution

    data class Candidates(val list: List<MalCandidate>) : MalResolution

    data object NotFound : MalResolution

    data class Unavailable(val problem: MalProblem) : MalResolution
}
