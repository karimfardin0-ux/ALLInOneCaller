package app.peacemode

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt

class DialPadTest {
    @Test fun controlsFitAndStayTogetherAcrossWindowSizesAndDensities() {
        for (density in listOf(1f, 1.5f, 2f, 2.625f, 2.75f, 3f, 3.5f)) {
            fun dp(value: Int) = (value * density).roundToInt()
            for (height in 180..1050) {
                val available = dp(height)
                val size = dialPadSize(dp(360), available, ::dp)
                assertTrue(size.height < available)
                assertTrue(size.key > 0 && size.control > 0)
                if (height >= 365) {
                    assertTrue(size.control >= dp(48))
                    assertTrue(size.key >= dp(48))
                }
                assertEquals(size.grip + 4 * size.key + size.control + size.footer, size.height)
                val upper = available - size.height
                val readout = dialReadoutHeight(upper, ::dp)
                assertTrue(readout > 0 && readout < upper)
                if (height >= 365) {
                    assertTrue(readout >= dp(48))
                    assertTrue(upper - readout >= dp(48))
                }
            }
        }
    }

    @Test fun portraitMatchesTheRealmeReferenceWithRoomForTabs() {
        val size = dialPadSize(932, 1950) { (it * 2.59f).roundToInt() }
        assertEquals(1038, 2048 - size.height)
        assertEquals(151, size.key)
        assertEquals(1189, 1038 + size.grip + size.key / 2)
        assertTrue(1038 + size.grip + size.key * 4 + size.control / 2 in 1778..1782)
        assertTrue(size.footer >= 200)
        assertEquals(size, dialPadSize(932, 1850) { (it * 2.59f).roundToInt() })
    }

    @Test fun shorterWindowsPreserveUsableControlsAndReadout() {
        val short = dialPadSize(360, 480) { it }
        assertTrue(480 - short.height >= 96)
        assertTrue(short.key >= 48)
        val landscape = dialPadSize(800, 320) { it }
        assertEquals(0, landscape.footer)
        assertTrue(landscape.height < 320)
        assertTrue(landscape.key >= 40)
    }

    @Test fun tapRemovesOneAndHoldClearsEvenAtTheInputLimit() {
        for (value in listOf("", "+", "9", "+1 (202) 555-0146", "*123#", "7".repeat(40))) {
            assertEquals(value.dropLast(1), value.take(dialDeleteFrom(value.length, false)))
            assertEquals("", value.take(dialDeleteFrom(value.length, true)))
        }
    }

    @Test fun typingAndDeletingReturnsAtMostFourMatchesInContactOrder() {
        val contacts = listOf(
            PhoneContact("Ada", listOf("700-100", "700-200")),
            PhoneContact("Bea", listOf("700-123")),
            PhoneContact("Chris", listOf("700-333")),
            PhoneContact("Dev", listOf("700-444")),
            PhoneContact("Eli", listOf("700-555"))
        )
        val queries = listOf("", "7", "7001", "70012", "700129", "70012", "700", "")
        assertEquals(listOf(0, 4, 2, 1, 0, 1, 4, 0), queries.map { dialPadMatches(contacts, it).size })
        assertEquals(listOf("Ada", "Bea", "Chris", "Dev"), dialPadMatches(contacts, "700").map { it.first })
        assertEquals("Ada" to "700-200", dialPadMatches(contacts, "7002").single())
        assertTrue(dialPadMatches(emptyList(), "7").isEmpty())
    }

    @Test fun prefilledFormattedNumbersAndT9KeepOriginalContactValues() {
        val contacts = listOf(PhoneContact("Émile", listOf("+1 (202) 555-0146")))
        val hit = listOf("Émile" to "+1 (202) 555-0146")
        assertEquals(hit, dialPadMatches(contacts, "+12025550146"))
        assertEquals(hit, dialPadMatches(contacts, "36453"))
        assertEquals(hit, dialPadMatches(contacts, "０１４６"))
        for (query in listOf(" ", "+", "*", "#", "9".repeat(40))) {
            assertTrue(dialPadMatches(contacts, query).isEmpty())
        }
    }
}
