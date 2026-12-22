package eu.clearrec.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class NamesTest {
    private val smile = "\uD83D\uDE00" // 2 chars, 4 UTF-8 bytes

    @Test
    fun defaultNameIsDateAndTime() {
        assertEquals("2026-12-20 14-32", defaultName(LocalDateTime.of(2026, 12, 20, 14, 32, 59)))
        assertEquals("2027-01-02 03-04", defaultName(LocalDateTime.of(2027, 1, 2, 3, 4)))
    }

    @Test
    fun replacesForbiddenCharacters() {
        assertEquals("a_b_c_", sanitizeName("  a/b:c?  "))
        assertEquals("a_________b", sanitizeName("a/\\:*?\"<>|b"))
        assertEquals("a_b_c", sanitizeName("a\u0000b\nc"))
        assertEquals("a", sanitizeName("\ta\n"))
    }

    @Test
    fun stripsOuterDotsAndSpaces() {
        assertEquals("hidden", sanitizeName(".hidden."))
        assertEquals("a.b", sanitizeName(" . a.b . . "))
    }

    @Test
    fun nothingRealLeftIsNull() {
        for (input in listOf("", "   ", "..", " . . ", "???", "/", "\u0001", ". : .")) {
            assertNull(input, sanitizeName(input))
        }
        assertEquals("_", sanitizeName("_"))
    }

    @Test
    fun aTypedEndingOfARecordingIsNotDoubled() {
        for (typed in listOf("Notiz.wav", "Notiz.WAV", " Notiz.Wav ", "Notiz.wav.wav", "Notiz.wav.", "Notiz .wav")) {
            assertEquals(typed, "Notiz", sanitizeName(typed, isRecording = true))
        }
        assertNull(sanitizeName(".wav", isRecording = true))
        assertEquals("Notizwav", sanitizeName("Notizwav", isRecording = true))
        assertEquals("a.wav.b", sanitizeName("a.wav.b", isRecording = true))
        assertEquals("Notiz.wav", sanitizeName("Notiz.wav"))
    }

    @Test
    fun onlyNamesThatWouldBeCutAreTooLong() {
        assertFalse(isNameTooLong("a".repeat(100)))
        assertFalse(isNameTooLong("  " + "a".repeat(100) + " ."))
        assertTrue(isNameTooLong("a".repeat(101)))
        assertFalse(isNameTooLong("€".repeat(80)))
        assertTrue(isNameTooLong("€".repeat(81)))
        assertTrue(isNameTooLong("a".repeat(99) + smile))
        assertFalse(isNameTooLong("a".repeat(100) + ".wav", isRecording = true))
        assertFalse(isNameTooLong(" ".repeat(150)))
    }

    @Test
    fun limitsCharsAndBytes() {
        assertEquals("a".repeat(100), sanitizeName("a".repeat(150)))
        // 3 bytes each: 80 of them fill 240 bytes.
        assertEquals("€".repeat(80), sanitizeName("€".repeat(150)))
        assertEquals("a".repeat(99), sanitizeName("a".repeat(99) + smile))
        assertEquals(smile.repeat(50), sanitizeName(smile.repeat(60)))
        assertEquals("a".repeat(99), sanitizeName("a".repeat(99) + " b"))
    }

    @Test
    fun countsUpUntilFree() {
        assertEquals("x", uniqueName("x", emptySet()))
        assertEquals("x (2)", uniqueName("x", setOf("x")))
        assertEquals("x (3)", uniqueName("x", setOf("x", "x (2)")))
    }

    @Test
    fun comparesWithoutCase() {
        assertEquals("Memo (3)", uniqueName("Memo", setOf("memo", "MEMO (2)")))
        assertEquals("Ärger (2)", uniqueName("Ärger", setOf("ärger")))
    }

    @Test
    fun suffixStaysWithinTheLimits() {
        val long = "a".repeat(100)
        assertEquals("a".repeat(96) + " (2)", uniqueName(long, setOf(long)))
        val euros = "€".repeat(80)
        assertEquals("€".repeat(78) + " (2)", uniqueName(euros, setOf(euros)))
        val emoji = "a" + smile.repeat(49) + "b"
        assertEquals("a" + smile.repeat(47) + " (2)", uniqueName(emoji, setOf(emoji)))
        assertEquals(long, uniqueName(long + "tail", emptySet()))
    }

    @Test
    fun aSuffixStaysWhole() {
        assertEquals("a (gekürzt)", suffixedName("a", " (gekürzt)"))
        assertEquals("x".repeat(90) + " (gekürzt)", suffixedName("x".repeat(100), " (gekürzt)"))
        val wide = suffixedName("ㄅ".repeat(100), " (gekürzt)")
        assertEquals("ㄅ".repeat(76) + " (gekürzt)", wide)
        assertEquals(wide, uniqueName(wide, emptySet()))
    }

    @Test
    fun temporaryNamesAreHiddenAndFit() {
        val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
        assertEquals(".a $id.tmp", temporaryName("a", id))
        for (name in listOf("x".repeat(100), "🎤".repeat(50), "ㄅ".repeat(80))) {
            val temporary = temporaryName(name, id)
            assertEquals(temporary, uniqueName(temporary, emptySet()))
        }
    }
}
