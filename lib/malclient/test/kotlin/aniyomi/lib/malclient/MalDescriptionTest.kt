package aniyomi.lib.malclient

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MalDescriptionTest {
    private val name = "Mi anime"
    private val id = "a3f9c2b1"
    private val mal = MalAnime(id = 12345, title = "Serie de Prueba", synopsis = "Una elfa viaja.\n\n(Source: X)")

    private fun contains(text: String, part: String) = assertTrue("falta «$part» en:\n$text", text.contains(part))

    @Test
    fun matchedShowsLinkSynopsisAndOnlyTheId() {
        val text = malResolutionDescription(MalResolution.Matched(mal), MalRef.Auto, name, id, deletable = true)
        contains(text, "[MyAnimeList](https://myanimelist.net/anime/12345)")
        contains(text, "Una elfa viaja.")
        assertFalse(text.contains("Source"))
        contains(text, "`ID=a3f9c2b1`")
        assertFalse(text.contains("☁️"))
        assertFalse(text.contains("Ajustes"))
        assertFalse(text.contains("🗑️"))
    }

    @Test
    fun cloudEntryAlsoShowsTheIdButNoDeleteLine() {
        val text = malResolutionDescription(MalResolution.Matched(mal), MalRef.Auto, name, id, deletable = false)
        contains(text, "[MyAnimeList](https://myanimelist.net/anime/12345)")
        contains(text, "☁️ `ID=a3f9c2b1`")
        assertFalse(text.contains("Ajustes"))
        assertFalse(text.contains("🗑️"))
    }

    @Test
    fun notFoundExplainsWhatToDo() {
        val text = malResolutionDescription(MalResolution.NotFound, MalRef.Auto, name, id, deletable = true)
        contains(text, "No se encontró una coincidencia")
        contains(text, "Ajustes → Editar info de animes")
        contains(text, "`ID=a3f9c2b1::mal=`")
        contains(text, "`id=a3f9c2b1`")
    }

    @Test
    fun candidatesAreCopyableLinesWithTheId() {
        val list = listOf(MalCandidate(1, "Show", "2020"), MalCandidate(2, "Show Movie", null))
        val text = malResolutionDescription(MalResolution.Candidates(list), MalRef.Auto, name, id, deletable = true)
        contains(text, "• `ID=a3f9c2b1::mal=1` → Show (2020)")
        contains(text, "• `ID=a3f9c2b1::mal=2` → Show Movie")
        contains(text, "Ajustes → Editar info de animes")
    }

    @Test
    fun problemsAreExplained() {
        val missing = malResolutionDescription(MalResolution.Unavailable(MalProblem.MissingClientId), MalRef.Auto, name, id, deletable = true)
        contains(missing, "Falta el Client ID")
        val badId = malResolutionDescription(MalResolution.Unavailable(MalProblem.Http(404)), MalRef.Id(99), name, id, deletable = true)
        contains(badId, "no tiene un anime con el número 99")
        contains(badId, "`ID=a3f9c2b1::mal=99`")
        val rejected = malResolutionDescription(MalResolution.Unavailable(MalProblem.Http(403)), MalRef.Auto, name, id, deletable = true)
        contains(rejected, "Revisa tu Client ID")
        val later = malResolutionDescription(MalResolution.Unavailable(MalProblem.Http(503)), MalRef.Auto, name, id, deletable = true)
        contains(later, "más tarde")
        val offline = malResolutionDescription(MalResolution.Unavailable(MalProblem.Network), MalRef.Auto, name, id, deletable = false)
        contains(offline, "conexión")
        assertFalse(offline.contains("🗑️"))
    }
}
