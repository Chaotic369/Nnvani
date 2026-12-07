package com.vani.app

import com.vani.app.assistant.Phonetics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneticsAccentTest {
    @Test fun garbledCommandAndNumberWordsAreRepaired() {
        assertEquals("volume to fifty", Phonetics.fixWords("volyum to fifti"))
        assertEquals("set brightness to seventy", Phonetics.fixWords("set brightnes to sevanty"))
        assertEquals("Take a screenshot", Phonetics.fixWords("Take a skreenshot"))
        assertEquals("volume to three", Phonetics.fixWords("volume to tree"))
    }
    @Test fun realWordsAndNamesAreUntouched() {
        assertEquals("send hi to Ramu", Phonetics.fixWords("send hi to Ramu"))
        assertEquals("climb the tree", Phonetics.fixWords("climb the tree"))
        assertEquals("open whatsapp", Phonetics.fixWords("open whatsapp"))
    }
    @Test fun leadingHAndYSoundsFold() {
        assertEquals(Phonetics.key("hospital"), Phonetics.key("ospital"))
        assertEquals(Phonetics.key("youtube"), Phonetics.key("jutub"))
        assertTrue(Phonetics.key("hospital") != Phonetics.key("camera"))
    }
}
