package com.vani.app

import com.vani.app.assistant.IntentMatcher
import com.vani.app.assistant.LocalIntent
import com.vani.app.assistant.Phonetics
import com.vani.app.data.AppDef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneticsTest {
    private fun same(a: String, b: String) = assertEquals("$a vs $b", Phonetics.key(a), Phonetics.key(b))

    @Test fun indianSpellingsOfAppNamesShareAKey() {
        same("whatsapp", "vatsapp"); same("whatsapp", "bhatsapp"); same("youtube", "yutub"); same("gmail", "jimail")
        same("zomato", "jomato"); same("flipkart", "flipcart"); same("paytm", "paitm"); same("telegram", "dilegram"); same("chrome", "crome")
    }
    @Test fun unrelatedNamesDoNot() {
        assertTrue(Phonetics.key("camera") != Phonetics.key("calendar"))
        assertTrue(Phonetics.key("maps") != Phonetics.key("music"))
        assertEquals(0.0, Phonetics.score("pn", "pn"), 0.0)   // keys under 3 letters never count
    }
    @Test fun verbsAreRepaired() {
        assertEquals("open", Phonetics.fixVerb("opan")); assertEquals("start", Phonetics.fixVerb("istart")); assertEquals("call", Phonetics.fixVerb("kol"))
        assertNull(Phonetics.fixVerb("open")); assertNull(Phonetics.fixVerb("street")); assertNull(Phonetics.fixVerb("lunch"))
        assertEquals("hey vani open crome", Phonetics.fixLeading("hey vani opan crome"))
        assertEquals("youtube", Phonetics.fixLeading("youtube"))   // "you" is a filler word only on a word boundary
    }
}

class IndianAccentMatchTest {
    private val apps = listOf(AppDef("com.whatsapp", "WhatsApp"), AppDef("com.google.android.youtube", "YouTube"), AppDef("com.google.android.gm", "Gmail"), AppDef("com.application.zomato", "Zomato"))
    private fun open(s: String) = (IntentMatcher(apps, emptyList(), emptyList()).match(s) as? LocalIntent.OpenApp)?.app?.label

    @Test fun opensAppsFromAccentedSpellings() {
        assertEquals("WhatsApp", open("open vatsapp")); assertEquals("YouTube", open("open yutub")); assertEquals("Gmail", open("open jimail"))
        assertEquals("Zomato", open("opan jomato")); assertEquals("WhatsApp", open("hey vani opn watsap"))
    }
    @Test fun doesNotInventMatches() { assertNull(open("open banana")); assertNull(open("lunch near me")) }
}
