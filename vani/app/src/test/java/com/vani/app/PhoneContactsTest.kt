package com.vani.app

import com.vani.app.assistant.ContactMatch
import com.vani.app.assistant.DeviceContact
import com.vani.app.assistant.IntentMatcher
import com.vani.app.assistant.LocalIntent
import com.vani.app.data.AppDef
import com.vani.app.data.ContactAlias
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "call <name>" resolved from the phone's own contacts, from memory, with no AI. */
class PhoneContactsTest {
    private val people = listOf(
        DeviceContact("Mom ❤️", "+91 98765-43210"),
        DeviceContact("Raj", "98111 11111"),
        DeviceContact("Raj Kumar", "98222 22222"),
        DeviceContact("Rahul Sharma", "98333 33333"),
        DeviceContact("Rahul Verma", "98444 44444"),
        DeviceContact("Priyanka", "(022) 2345 6789"),
        DeviceContact("Broken", "12"),
    )
    private val m = IntentMatcher(listOf(AppDef("com.whatsapp", "WhatsApp")), emptyList(), listOf(ContactAlias("dad", "Father", "+911234567890"))) { people }

    private fun call(s: String) = m.match(s) as? LocalIntent.CallContact

    @Test fun numbersAreCleaned() {
        assertEquals("+919876543210", ContactMatch.cleanNumber("+91 98765-43210"))
        assertEquals("02223456789", ContactMatch.cleanNumber("(022) 2345 6789"))
    }

    @Test fun namesWithEmojiMatch() {
        val c = call("call mom")!!
        assertEquals("Mom ❤️", c.alias.contactName)
        assertEquals("+919876543210", c.alias.number)
    }

    @Test fun phrasingVariants() {
        for (s in listOf("Vani, call priyanka", "please phone priyanka", "dial priyanka", "ring priyanka now", "make a call to priyanka", "call my priyanka", "call to priyanka"))
            assertEquals(s, "02223456789", call(s)?.alias?.number)
    }

    @Test fun savedShortcutStillWins() {
        val c = call("call dad")!!
        assertEquals("+911234567890", c.alias.number)
        assertTrue(c.safeEarly)
    }

    @Test fun oneWordMatchOfLongerNameIsAllowedButNotEarly() {
        val c = call("call priya")!!
        assertEquals("Priyanka", c.alias.contactName)
        assertFalse(c.safeEarly)
    }

    @Test fun fullUniqueNameMayFireEarly() = assertTrue(call("call priyanka")!!.safeEarly)

    @Test fun nameThatStartsALongerNameDoesNotFireEarly() {
        val c = call("call raj")!!
        assertEquals("Raj", c.alias.contactName)   // exact name wins ...
        assertFalse(c.safeEarly)                   // ... but "Raj Kumar" may still be coming
        assertTrue(call("call raj kumar")!!.safeEarly)
    }

    @Test fun twoPeopleWithTheSameFirstNameIsAmbiguous() {
        assertNull(ContactMatch.find("rahul", people))
        assertFalse(m.match("call rahul") is LocalIntent.CallContact)   // never guesses between two people
    }

    @Test fun oneLetterSlipInALongName() {
        val c = call("call prianka")!!
        assertEquals("Priyanka", c.alias.contactName)
        assertFalse(c.safeEarly)   // a guess never fires before the end of the sentence
    }

    @Test fun tooShortNumbersAreIgnored() = assertNull(ContactMatch.find("broken", people))

    @Test fun otherAppsAndVideoAreLeftToTheAi() {
        assertFalse(m.match("call mom on whatsapp") is LocalIntent.CallContact)
        assertFalse(m.match("video call mom") is LocalIntent.CallContact)
    }

    @Test fun dialingANumberIsNotAContactLookup() {
        val r = m.match("call 9876543210")
        assertFalse(r is LocalIntent.CallContact)
        assertTrue(r is LocalIntent.Control)
    }

    @Test fun unknownNameFallsThrough() = assertFalse(m.match("call zebra") is LocalIntent.CallContact)

    @Test fun emptyPhoneBookKeepsOldBehaviour() {
        val plain = IntentMatcher(emptyList(), emptyList(), listOf(ContactAlias("mom", "Mother", "+911234")))
        assertTrue(plain.match("call mom") is LocalIntent.CallContact)
        assertFalse(plain.match("call priyanka") is LocalIntent.CallContact)
    }
}
