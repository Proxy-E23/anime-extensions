package aniyomi.lib.malclient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MalSuffixTest {
    private val url = "https://mega.nz/folder/abc123#key"

    @Test
    fun withoutSuffixesKeepsText() {
        val result = parseLineSuffixes(url)
        assertEquals(url, result.body)
        assertNull(result.mal)
        assertNull(result.statusCode)
    }

    @Test
    fun autoSuffix() {
        val result = parseLineSuffixes("$url::mal")
        assertEquals(url, result.body)
        assertEquals(MalRef.Auto, result.mal)
    }

    @Test
    fun idSuffix() {
        val result = parseLineSuffixes("$url::mal=12345")
        assertEquals(url, result.body)
        assertEquals(MalRef.Id(12345), result.mal)
    }

    @Test
    fun toleratesSpacesAndCase() {
        val result = parseLineSuffixes("$url  :: MAL = 12345  ")
        assertEquals(url, result.body)
        assertEquals(MalRef.Id(12345), result.mal)
    }

    @Test
    fun acceptsMalUrl() {
        val result = parseLineSuffixes("$url::mal=https://myanimelist.net/anime/12345/Serie_de_Prueba")
        assertEquals(url, result.body)
        assertEquals(MalRef.Id(12345), result.mal)
    }

    @Test
    fun statusOnlyStillWorks() {
        val result = parseLineSuffixes("$url::c")
        assertEquals(url, result.body)
        assertNull(result.mal)
        assertEquals('c', result.statusCode)
    }

    @Test
    fun anyOrderOfMalAndStatus() {
        val first = parseLineSuffixes("$url::e::mal=7")
        val second = parseLineSuffixes("$url::mal=7::e")
        for (result in listOf(first, second)) {
            assertEquals(url, result.body)
            assertEquals(MalRef.Id(7), result.mal)
            assertEquals('e', result.statusCode)
        }
    }

    @Test
    fun invalidIdIsNotASuffix() {
        val result = parseLineSuffixes("$url::mal=abc")
        assertEquals("$url::mal=abc", result.body)
        assertNull(result.mal)
    }

    @Test
    fun toSuffixRoundTrip() {
        assertEquals("::mal", MalRef.Auto.toSuffix())
        assertEquals("::mal=12", MalRef.Id(12).toSuffix())
        assertEquals(MalRef.Id(12), parseLineSuffixes("x${MalRef.Id(12).toSuffix()}").mal)
    }
}
