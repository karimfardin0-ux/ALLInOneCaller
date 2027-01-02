package app.peacemode

import org.junit.Assert.*
import org.junit.Test

class SearchAndSimTest {
    @Test fun pasteAcceptsOneFormattedNumberAndDialCodes() {
        assertEquals("+911234567890", pastedDialNumber(" tel:+91 (12345) 67890 "))
        assertEquals("+44123456", pastedDialNumber("＋４４\u00a0１２３‑４５６"))
        assertEquals("01800", pastedDialNumber("01.800"))
        assertEquals("*123#", pastedDialNumber("*123#"))
        assertEquals("012", pastedDialNumber("٠١٢"))
    }

    @Test fun neverSilentlyJoinMultipleNumbersOrTruncate() {
        for (input in listOf(null, " ", "+", "##", "ABC123", "12+3", "++91", "123;456",
            "123\n456", "123,456", "https://example.org/123", "9".repeat(41))) {
            assertNull(input, pastedDialNumber(input))
        }
        assertEquals("9".repeat(40), pastedDialNumber("9".repeat(40)))
    }

    private val alice = Conversation("1234", "1234", "Alice", "Yesterday · Lunch?")
    private val bank = Conversation("TX-BANK", "sender:TX-BANK", null, "Transfer complete")
    private val bob = Conversation("5678", "5678", "Bob", "New message", existing = false)
    private val index = ConversationIndex(listOf(alice, bank), listOf(bob))

    @Test fun clearingReturnsFullThreadListWithoutSuggestions() {
        assertSame(index.rows, index.search("  ") { it })
        assertEquals(listOf(alice), index.search("lunch") { it })
        assertEquals(listOf(bank), index.search("bank") { it })
        assertEquals(listOf(bob), index.search("BoB") { it })
        assertEquals(listOf(alice), index.search("1 234") { it })
        assertEquals(listOf(bob), index.search("5678") { it })
        val new = index.search("9999") { it }.single()
        assertFalse(new.existing)
        assertEquals("9999", new.number)
    }

    @Test fun fullHistoryKeepsOlderMessagesAndPairsEachSentCopyOnlyOnce() {
        val inbox = (1..85).map { SmsMessage("Incoming $it", it.toLong(), false) }
        val local = ChatMessage(1, "123", "123", "Hello", 90L, SmsReplyStatus.SENT, null)
        val sent = SmsMessage("Hello", 90L, true, deviceId = 88)
        val merged = mergeSmsHistory(inbox + sent + sent.copy(deviceId = 89), listOf(local))
        assertEquals(87, merged.size)
        assertEquals("Incoming 1", merged.first().body)
        assertEquals(88L, merged.single { it.localId == 1L }.deviceId)
    }

    @Test fun senderIdsDoNotMergeWithPhoneNumbers() {
        assertEquals("sender:TX-123", smsHistoryKey("TX-123") { "123" })
        assertEquals("123", smsHistoryKey("1 23") { it })
        assertEquals("", smsHistoryKey(" ") { it })
    }

    @Test fun explicitSecondSimDoesNotFallBackToFirstOrUseRawSlots() {
        val sims = listOf(SmsAccount(17, "SIM 1", 0), SmsAccount(48, "SIM 2", 1))
        assertEquals(17, chatSimId(sims, null, 17))
        assertEquals(48, chatSimId(sims.reversed(), 48, 48))
        assertNull(chatSimId(sims, 48, 17))
        assertNull(chatSimId(sims.take(1), 48, 48))
        assertNull(chatSimId(sims, 1, 1))
        assertFalse(mayRetrySmsRoute(CHAT_SIM_PREFIX + "attempt", 100L, 200L))
        assertTrue(mayRetrySmsRoute("ordinary", 100L, 200L))
    }
}
