package aniyomi.lib.malclient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MalMatcherTest {
    private fun anime(id: Int, title: String, vararg alt: String) = MalAnime(id = id, title = title, altTitles = alt.toList())

    @Test
    fun cleanQueryRemovesBracketTags() {
        assertEquals("Serie de Prueba", cleanMalQuery("[Grupo]  Serie de Prueba "))
    }

    @Test
    fun cleanQueryRemovesQualityTags() {
        assertEquals("mi serie", cleanMalQuery("mi serie 1080p"))
        assertEquals("Serie de Prueba", cleanMalQuery("Serie.de.Prueba.1080p.BluRay.x265"))
        assertEquals("Mi anime", cleanMalQuery("Mi anime (2023) 1080p WEB-DL HEVC"))
        assertEquals("Mi anime", cleanMalQuery("[Otro-Grupo] Mi anime [1080p][HEVC]"))
        assertEquals("Mi anime", cleanMalQuery("Mi anime - 720p BD Dual Audio 10bit"))
    }

    @Test
    fun cleanQueryKeepsRealTitles() {
        assertEquals("Dr. Ejemplo", cleanMalQuery("Dr. Ejemplo"))
        assertEquals("Serie Con Puntos", cleanMalQuery("Serie.Con.Puntos"))
        assertEquals("Serie de Prueba", cleanMalQuery("Serie de Prueba"))
    }

    @Test
    fun extractsSeasonInAllForms() {
        assertEquals("Mi anime" to 2, extractSeason("Mi anime S2"))
        assertEquals("Mi anime" to 2, extractSeason("Mi anime Season 2"))
        assertEquals("Mi anime" to 3, extractSeason("Mi anime 3rd Season"))
        assertEquals("Mi anime" to null, extractSeason("Mi anime"))
    }

    @Test
    fun ordinalHandlesTeens() {
        assertEquals("2nd", ordinal(2))
        assertEquals("3rd", ordinal(3))
        assertEquals("11th", ordinal(11))
        assertEquals("21st", ordinal(21))
    }

    @Test
    fun queriesTryOrdinalSeasonFirst() {
        assertEquals(listOf("Mi anime 2nd Season", "Mi anime"), malQueriesFor("Mi anime S2"))
        assertEquals(listOf("Mi anime"), malQueriesFor("Mi anime"))
        assertEquals(listOf("Mi anime"), malQueriesFor("Mi anime S1"))
    }

    @Test
    fun clearMatchIsPicked() {
        val results = listOf(anime(1, "Serie de Prueba", "Serie de Prueba: Otro Titulo"), anime(2, "Other Show"))
        val match = pickMalMatch(results, "Serie de Prueba", 8)
        assertEquals(1, match.best?.id)
    }

    @Test
    fun ambiguousResultsGiveNoBest() {
        val results = listOf(anime(1, "Mi anime"), anime(2, "Mi anime Movie"))
        val match = pickMalMatch(results, "Mi anime", 8)
        // "Mi anime" coincide exacto con uno solo, así que gana ese
        assertEquals(1, match.best?.id)
        val vague = pickMalMatch(listOf(anime(1, "Mi anime Part 1"), anime(2, "Mi anime Part 2")), "Mi anime", 8)
        assertNull(vague.best)
        assertEquals(2, vague.candidates.size)
    }

    @Test
    fun seasonMustMatch() {
        val results = listOf(anime(1, "Show"), anime(2, "Show 2nd Season"))
        assertEquals(2, pickMalMatch(results, "Show S2", 8).best?.id)
        assertNull(pickMalMatch(listOf(anime(1, "Show")), "Show S2", 8).best)
    }

    @Test
    fun noMatchReturnsCandidatesFromResults() {
        val results = listOf(anime(1, "Completely Different"))
        val match = pickMalMatch(results, "Mi anime", 8)
        assertNull(match.best)
        assertNotNull(match.candidates)
        assertEquals(1, match.candidates.size)
    }

    @Test
    fun emptyTokensNeverMatch() {
        val match = pickMalMatch(listOf(anime(1, "Show")), "!!!", 8)
        assertNull(match.best)
        assertEquals(0, match.candidates.size)
    }

    @Test
    fun limitIsApplied() {
        val results = (1..20).map { anime(it, "Other $it") }
        assertEquals(8, pickMalMatch(results, "Nothing", 8).candidates.size)
    }
}
