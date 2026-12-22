package aniyomi.lib.malclient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryIdTest {
    private val url = "https://mega.nz/folder/abc123#key"

    @Test
    fun idIsEightHexCharsAndStable() {
        val id = savedEntryId(url)
        assertEquals(8, id.length)
        assertTrue(id.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(id, savedEntryId(url))
        assertEquals(id, savedEntryId("  $url  "))
    }

    @Test
    fun differentSourcesGiveDifferentIds() {
        assertNotEquals(savedEntryId(url), savedEntryId("$url/file/xyz"))
        assertNotEquals(savedEntryId("handleA"), savedEntryId("handleB"))
    }

    @Test
    fun idTextRoundTrips() {
        val text = savedEntryIdText(url)
        assertEquals("id=${savedEntryId(url)}", text)
        assertEquals(savedEntryId(url), parseEntryId(text))
    }

    @Test
    fun parseAcceptsSpacesAndCase() {
        assertEquals("a3f9c2b1", parseEntryId("  ID = A3F9C2B1  "))
    }

    @Test
    fun parseRejectsNamesAndUrls() {
        assertNull(parseEntryId("Mi anime"))
        assertNull(parseEntryId(url))
        assertNull(parseEntryId("id=zzzzzzzz"))
        assertNull(parseEntryId("id=a3f9c2"))
        assertNull(parseEntryId("id=a3f9c2b1ff"))
    }

    @Test
    fun idLineIsCopyableAndParses() {
        val line = entryIdLine(savedEntryId(url))
        assertEquals("`ID=${savedEntryId(url)}`", line)
        assertEquals(savedEntryId(url), parseEntryId(line.trim('`')))
    }

    @Test
    fun cloudIdLineHasTheEmojiOutsideTheCode() {
        assertEquals("☁️ `ID=a3f9c2b1`", entryIdLine("a3f9c2b1", cloud = true))
        assertEquals("`ID=a3f9c2b1`", entryIdLine("a3f9c2b1"))
    }

    @Test
    fun keyIsCanonical() {
        assertEquals("id=a3f9c2b1", entryIdKey("A3F9C2B1"))
        assertEquals(entryIdKey(savedEntryId(url)), infoKey("ID = ${savedEntryId(url).uppercase()}"))
    }

    @Test
    fun hintShowsOnlyTheId() {
        val hint = savedEntryHint(url)
        assertTrue(hint.contains("Ajustes → Eliminar anime guardado"))
        assertTrue(hint.contains("🗑️ `id=${savedEntryId(url)}`"))
        assertTrue(!hint.contains(url))
        assertEquals(hint, deleteHint(savedEntryId(url)))
    }
}
