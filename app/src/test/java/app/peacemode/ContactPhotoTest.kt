package app.peacemode

import org.junit.Assert.*
import org.junit.Test

class ContactPhotoTest {
    private fun normalize(number: String) = number.filter(Char::isDigit).removePrefix("91")

    @Test fun photoSurvivesNameChangesAndFormattingAcrossMultipleNumbers() {
        val person = PhoneContact("Sample", listOf("+91 8200-555-010", "8200555010", "8200555011"),
            ContactReference(1, "stable-key"))
        val keys = photoKeys(person, ::normalize)
        assertEquals(listOf("contact:stable-key", "phone:8200555010", "phone:8200555011"), keys)
        assertEquals(keys, photoKeys(person.copy(name = "Renamed"), ::normalize))
        val caller = PhoneContact("Incoming", listOf("+91 8200 555 011"))
        assertTrue(keys.containsAll(photoKeys(caller, ::normalize)))
        assertFalse(keys.containsAll(photoKeys(person.copy(numbers = listOf("7000000000"), reference = null), ::normalize)))
    }

    @Test fun unknownAndServiceNumbersDoNotShareAnAvatarKey() {
        for (s in listOf("", "-1", "-2", "Hidden", "*123#", "+")) {
            assertTrue(photoKeys(PhoneContact("Unknown caller", listOf(s)), ::normalize).isEmpty())
        }
        assertEquals("MR", photoInitials("   Mary   Lou   Roy  "))
        assertEquals("É", photoInitials("Émile"))
        assertEquals("?", photoInitials("+91 1234567890"))
    }

    @Test fun croppedAreaAlwaysStaysInsidePortraitLandscapeAndSquareImages() {
        for ((width, height) in listOf(4032 to 3024, 300 to 900, 512 to 512, 1 to 50)) {
            for (zoom in listOf(.2f, 1f, 1.7f, 2.25f, 4f, 8f)) {
                for (point in listOf(-1000f, 0f, 277f, 10000f)) {
                    val frame = AvatarCrop.fit(width, height, point, point, zoom)
                    val half = frame.side / 2f
                    assertTrue(frame.x - half >= -.001f && frame.x + half <= width + .001f)
                    assertTrue(frame.y - half >= -.001f && frame.y + half <= height + .001f)
                    assertEquals(minOf(width, height) / zoom.coerceIn(1f, 4f), frame.side, .001f)
                }
            }
        }
    }

    @Test fun zoomAndPanUseTheSameSourceCoordinatesAsThePreview() {
        val center = AvatarCrop.fit(1200, 800, 600f, 400f, 1f)
        assertEquals(AvatarCrop(600f, 400f, 800f), center)
        assertEquals(AvatarCrop(1000f, 200f, 400f), AvatarCrop.fit(1200, 800, 1200f, 0f, 2f))
    }
}
