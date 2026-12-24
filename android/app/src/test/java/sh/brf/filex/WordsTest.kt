package sh.brf.filex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WordsTest {
    @Test
    fun aPacksTextNamesWhatTheEnglishOneDoes() {
        val english = "Syncing %1\$s"
        assertTrue(Words.fits("{folder} wird synchronisiert", english, listOf("folder")))
        assertFalse(Words.fits("Alles in Ordnung", english, listOf("folder")))
        assertTrue(Words.fits("Alles in Ordnung", english, emptyList()))
    }

    @Test
    fun aPacksTextIsNotFarLongerThanTheEnglishOne() {
        val most = "Cancel".length * 4 + 100
        assertTrue(Words.fits("x".repeat(most), "Cancel", emptyList()))
        assertFalse(Words.fits("x".repeat(most + 1), "Cancel", emptyList()))
    }

    @Test
    fun aNameThatReadsTheOtherWayStaysInOnePiece() {
        assertEquals("Opening a.txt", Words.fill("Opening {name}", arrayOf("name" to "a.txt")))
        assertEquals("Opening \u2068\u05D0.txt\u2069", Words.fill("Opening {name}", arrayOf("name" to "\u05D0.txt")))
        assertEquals("Opening \u2068atxt.exe\u2069", Words.fill("Opening {name}", arrayOf("name" to "a\u202Etxt.\u2069exe")))
        assertEquals("\u05E9 \u2068a.txt\u2069 3", Words.fill("\u05E9 {name} {n}", arrayOf("name" to "a.txt", "n" to 3)))
    }
}
