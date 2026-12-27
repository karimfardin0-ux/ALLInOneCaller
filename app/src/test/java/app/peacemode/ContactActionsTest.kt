package app.peacemode

import org.junit.Assert.*
import org.junit.Test

class ContactActionsTest {
    private val ref = ContactReference(12, "lookup")
    private val writable = ContactSource(2, 8, "Example")
    private val linked = ContactSource(3, 7, "Linked")
    private val snapshot = ContactRemoval(ref, "Example", listOf("555 0100", "555 0101"),
        listOf(writable, linked), listOf(writable))

    private fun verify(current: ContactRemoval, number: String = "555-0100") =
        validateContactRemoval(ref, current, number) { it.filter(Char::isDigit) }

    @Test fun selectedContactAndLinkedReadOnlyEntriesAreDistinct() {
        assertTrue(verify(snapshot).hasReadOnly)
        assertEquals(listOf(writable), verify(snapshot, "5550101").writable)
        assertFalse(verify(snapshot.copy(sources = listOf(writable))).hasReadOnly)
    }

    @Test fun deletionRejectsWrongContactNumberAndChangedSource() {
        for (stale in listOf(
            snapshot.copy(reference = ref.copy(id = 42)),
            snapshot.copy(reference = ref.copy(lookupKey = "other")),
            snapshot.copy(numbers = listOf("555 0101")),
            snapshot.copy(writable = emptyList()),
            snapshot.copy(writable = listOf(writable.copy(version = 9)))
        )) assertThrows(ContactEditException::class.java) { verify(stale) }
        assertThrows(ContactEditException::class.java) { verify(snapshot, "") }
    }

    @Test fun unsavedNumberHasNoInventedName() {
        val card = SharedContact(null, "+1 555 0100")
        assertEquals("+1 555 0100", card.text)
        assertTrue(card.vCard().contains("FN:+1 555 0100\r\n"))
        assertEquals(card.text, SharedContact(card.text, card.text).text)
    }

    @Test fun shareOnlyOneNumberAndBlockInjectedFields() {
        val contact = SharedContact("A, B; C\\D\r\nNOTE:private", "555 0100")
        assertEquals("A, B; C\\D NOTE:private\n555 0100", contact.text)
        val card = contact.vCard()
        assertTrue(card.contains("FN:A\\, B\\; C\\\\D NOTE:private\r\n"))
        assertFalse(card.contains("\r\nNOTE:"))
        assertEquals(listOf("TEL:555 0100"), card.lines().filter { it.startsWith("TEL:") })
        assertTrue(card.endsWith("END:VCARD\r\n"))
    }

    @Test fun foldedUnicodeNamesRoundTrip() {
        val name = "Renée 🎧".repeat(20)
        val card = SharedContact(name, "555 0100").vCard()
        assertTrue(card.split("\r\n").all { it.toByteArray().size <= 75 })
        assertTrue(card.toByteArray().toString(Charsets.UTF_8).replace("\r\n ", "").contains("FN:$name\r\n"))
    }
}
