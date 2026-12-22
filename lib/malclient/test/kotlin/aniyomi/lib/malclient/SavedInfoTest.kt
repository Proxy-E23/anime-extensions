package aniyomi.lib.malclient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedInfoTest {
    @Test
    fun parsesMalAutoIdAndStatus() {
        val map = parseInfoList("Mi anime::mal=12345\nOtro anime::mal\nOtro::c")
        assertEquals(MalRef.Id(12345), map.forName("Mi anime")?.mal)
        assertEquals(MalRef.Auto, map.forName("otro anime")?.mal)
        assertNull(map.forName("Otro")?.mal)
        assertEquals('c', map.forName("Otro")?.statusCode)
    }

    @Test
    fun ignoresCommentsBlankAndUselessLines() {
        val map = parseInfoList("# → Serie de Prueba\n\nSolo un nombre\n   # otro comentario\nMi anime::mal=1")
        assertEquals(1, map.size)
        assertNotNull(map.forName("Mi anime"))
    }

    @Test
    fun matchesNamesIgnoringCaseAndSpaces() {
        val map = parseInfoList("  mi serie 1080p  ::mal=5")
        assertEquals(MalRef.Id(5), map.forName("MI SERIE 1080P")?.mal)
    }

    @Test
    fun lastDuplicateWins() {
        val map = parseInfoList("Mi anime::mal=1\nmi anime::mal=2")
        assertEquals(MalRef.Id(2), map.forName("Mi anime")?.mal)
    }

    @Test
    fun manualStatusTurnsMalOff() {
        val map = parseInfoList("Mi anime::c\nOtra serie::mal=5\nOtro::mal::c")
        assertNull(map.forName("Mi anime").resolveMal(MalRef.Auto))
        assertEquals(MalRef.Id(5), map.forName("Otra serie").resolveMal(MalRef.Auto))
        assertEquals(MalRef.Auto, map.forName("Otro").resolveMal(MalRef.Id(1)))
        assertEquals(MalRef.Auto, map.forName("Sin linea").resolveMal(MalRef.Auto))
        assertNull(map.forName("Sin linea").resolveMal(null))
    }

    @Test
    fun editsKeepOrderAndSkipComments() {
        val edits = parseInfoEdits("B::mal=2\n# comentario\nA::c\nB::mal=3")
        assertEquals(listOf("B", "A", "B"), edits.map { it.name })
    }

    @Test
    fun formatRoundTrips() {
        val text = "Mi anime::mal=12345\nOtra serie::c\nOtro::e::mal"
        val edits = parseInfoEdits(text)
        assertEquals("Mi anime::mal=12345\nOtra serie::c\nOtro::e::mal", formatInfoEdits(edits))
        val again = parseInfoEdits(formatInfoEdits(edits))
        assertEquals(MalRef.Auto, again[2].override.mal)
        assertEquals('e', again[2].override.statusCode)
    }

    @Test
    fun mergeReplacesTheSameNameIgnoringCase() {
        val store = parseInfoEdits("Mi anime::mal=1\nOtra serie::c")
        val merged = mergeInfoEdit(store, parseInfoEdits("mi anime::mal=2").single())
        assertEquals("Otra serie::c\nmi anime::mal=2", formatInfoEdits(merged))
    }

    @Test
    fun resetRemovesFromStoreAndIsNotStored() {
        val store = parseInfoEdits("Mi anime::mal=1\nOtra serie::c")
        val merged = mergeInfoEdit(store, parseInfoEdits("MI ANIME::d").single())
        assertEquals("Otra serie::c", formatInfoEdits(merged))
        assertEquals("", formatInfoEdits(mergeInfoEdit(emptyList(), parseInfoEdits("Nuevo::u").single())))
    }

    @Test
    fun onlyDAndUWithoutMalAreResets() {
        assertTrue(parseInfoEdits("A::d").single().override.isReset)
        assertTrue(parseInfoEdits("A::u").single().override.isReset)
        assertFalse(parseInfoEdits("A::c").single().override.isReset)
        assertFalse(parseInfoEdits("A::e").single().override.isReset)
        assertFalse(parseInfoEdits("A::mal").single().override.isReset)
        assertFalse(parseInfoEdits("A::d::mal=3").single().override.isReset)
    }

    @Test
    fun linesCanUseTheEntryIdAsKey() {
        val map = parseInfoList("ID=A3F9C2B1::mal=12345\nid = 11112222 ::c")
        assertEquals(MalRef.Id(12345), map.forName("id=a3f9c2b1")?.mal)
        assertEquals('c', map.forName("ID=11112222")?.statusCode)
    }

    @Test
    fun entryLookupPrefersTheIdOverTheName() {
        val map = parseInfoList("Mi anime::mal=1\nID=a3f9c2b1::mal=2")
        assertEquals(MalRef.Id(2), map.forEntry("Mi anime", "a3f9c2b1")?.mal)
        assertEquals(MalRef.Id(1), map.forEntry("Mi anime", "ffffffff")?.mal)
        assertNull(map.forEntry("Otro", "ffffffff"))
    }

    @Test
    fun mergeAndRemoveWorkWithIds() {
        val store = parseInfoEdits("ID=a3f9c2b1::mal=1\nOtra serie::c")
        val merged = mergeInfoEdit(store, parseInfoEdits("id = A3F9C2B1::mal=2").single())
        assertEquals("Otra serie::c\nid = A3F9C2B1::mal=2", formatInfoEdits(merged))
        assertEquals("Otra serie::c", formatInfoEdits(removeInfoEdit(store, "ID=A3F9C2B1")))
    }

    @Test
    fun removeByNameIgnoresCase() {
        val store = parseInfoEdits("Mi anime::mal=1\nOtra serie::c")
        assertEquals("Otra serie::c", formatInfoEdits(removeInfoEdit(store, " mi anime ")))
    }
}
