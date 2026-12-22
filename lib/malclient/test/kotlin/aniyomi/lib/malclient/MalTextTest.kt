package aniyomi.lib.malclient

import eu.kanade.tachiyomi.animesource.model.SAnime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MalTextTest {
    private fun anime(status: String?, startDate: String? = null, season: String? = null, year: Int? = null) = MalAnime(
        id = 1,
        title = "Show",
        status = status,
        startDate = startDate,
        seasonName = season,
        seasonYear = year,
    )

    @Test
    fun malStatusMapsToSAnime() {
        assertEquals(SAnime.ONGOING, malStatusToSAnime("currently_airing"))
        assertEquals(SAnime.COMPLETED, malStatusToSAnime("finished_airing"))
        assertEquals(SAnime.UNKNOWN, malStatusToSAnime("not_yet_aired"))
        assertEquals(SAnime.UNKNOWN, malStatusToSAnime(null))
    }

    @Test
    fun malStatusWinsOverManual() {
        assertEquals(SAnime.COMPLETED, resolveStatus(anime("finished_airing"), SAnime.ONGOING))
    }

    @Test
    fun manualStatusIsFallback() {
        assertEquals(SAnime.ONGOING, resolveStatus(anime("not_yet_aired"), SAnime.ONGOING))
        assertEquals(SAnime.ONGOING, resolveStatus(null, SAnime.ONGOING))
    }

    @Test
    fun synopsisTailIsRemoved() {
        assertEquals("Texto.", cleanMalSynopsis("Texto.\n\n(Source: Crunchyroll)\n[Written by MAL Rewrite]"))
        assertNull(cleanMalSynopsis("(Source: X)"))
        assertNull(cleanMalSynopsis(null))
    }

    @Test
    fun seasonTagUsesMalSeasonOrDeducesFromDate() {
        assertEquals("Otoño 2026", anime(null, season = "fall", year = 2026).seasonTag)
        assertEquals("Primavera 2023", anime(null, startDate = "2023-04-01").seasonTag)
        assertEquals("2023", anime(null, startDate = "2023").seasonTag)
        assertNull(anime(null).seasonTag)
    }
}
