package com.vani.app

import com.vani.app.assistant.IntentMatcher
import com.vani.app.assistant.LocalIntent
import com.vani.app.executor.NotifItem
import com.vani.app.executor.NotificationDigest
import com.vani.app.executor.WhenParser
import com.vani.app.executor.WhenSpeak
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class WhenParserTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private fun at(d: Int, h: Int, m: Int = 0, month: Int = Calendar.DECEMBER) =
        Calendar.getInstance(utc).apply { clear(); set(2026, month, d, h, m, 0) }.timeInMillis
    private val now = at(7, 10)   // Monday 7 Dec 2026, 10:00 UTC
    private fun p(s: String) = WhenParser.parse(s, now, utc)

    @Test fun relative() {
        assertEquals(now + 30 * 60_000L, p("in 30 minutes"))
        assertEquals(now + 3_600_000L, p("in an hour"))
        assertEquals(now + 2 * 3_600_000L, p("for 2 hours"))
    }

    @Test fun dayAndClock() {
        assertEquals(at(8, 17), p("tomorrow at 5 pm"))
        assertEquals(at(8, 9), p("tomorrow"))
        assertEquals(at(11, 18, 30), p("friday at 6:30 pm"))
        assertEquals(at(14, 9), p("monday"))   // today is Monday: the next one
        assertEquals(at(9, 9), p("day after tomorrow"))
    }

    @Test fun onlyAClockTimeMeansTheNextOne() {
        assertEquals(at(7, 17), p("at 5"))        // 5 am has passed, so 5 pm today
        assertEquals(at(8, 9), p("at 9 am"))      // 9 am has passed today
        assertEquals(at(7, 20), p("till 8"))      // 8 am has passed: 8 pm
        assertEquals(at(7, 23), p("until 11 pm"))
    }

    @Test fun tonight() {
        assertEquals(at(7, 20), p("tonight"))
        assertEquals(at(7, 21), p("tonight at 9"))
    }

    @Test fun nonsense() {
        assertNull(p("whenever")); assertNull(p("")); assertNull(p("at 99")); assertNull(p("13 pm"))
    }

    @Test fun speakWording() {
        assertTrue(WhenSpeak.describe(at(8, 15, 30), now, tz = utc).startsWith("tomorrow"))
        assertTrue(WhenSpeak.describe(at(7, 15), now, allDay = true, tz = utc).contains("all day"))
    }
}

class NotificationDigestTest {
    private val items = listOf(
        NotifItem("WhatsApp", "Mom", "Dinner at 8?", 300), NotifItem("WhatsApp", "Mom", "Dinner at 8?", 300),
        NotifItem("Gmail", "Invoice", "Your invoice is ready", 200), NotifItem("Slack", "", "", 500), NotifItem("Maps", "Trip", "Leave now", 100),
    )

    @Test fun newestFirstDeduplicatedAndBlankSkipped() {
        val s = NotificationDigest.summarize(items, 10)
        assertEquals("VERIFIED: WhatsApp: Mom: Dinner at 8?\nGmail: Invoice: Your invoice is ready\nMaps: Trip: Leave now", s)
    }

    @Test fun countAndRemainder() = assertTrue(NotificationDigest.summarize(items, 1).endsWith("(and 2 more)"))

    @Test fun appFilter() {
        assertTrue(NotificationDigest.summarize(items, 5, "gmail").contains("Invoice"))
        assertEquals("VERIFIED: no notifications from telegram.", NotificationDigest.summarize(items, 5, "telegram"))
    }

    @Test fun emptyList() = assertEquals("VERIFIED: no notifications.", NotificationDigest.summarize(emptyList(), 5))
}

class PlannerControlsTest {
    private val m = IntentMatcher(emptyList(), emptyList(), emptyList())
    private fun c(s: String) = m.match(s) as LocalIntent.Control

    @Test fun readNotifications() {
        assertEquals("read_notifications", c("read my notifications").tool)
        assertEquals("whatsapp", c("check notifications from whatsapp").args["app"])
        assertEquals("read_notifications", c("any new notifications").tool)
    }

    @Test fun showNotificationsStillOpensTheShade() = assertEquals("global_action", c("show notifications").tool)

    @Test fun calendar() {
        assertEquals("tomorrow", c("what is on my calendar tomorrow").args["day"])
        assertEquals("read_calendar", c("whats on my schedule").tool)
        assertEquals("today", c("do i have any meetings today").args["day"])
    }

    @Test fun timedDnd() {
        assertEquals("for 1 hour", c("do not disturb for 1 hour").args["phrase"])
        assertEquals("till 8", c("silent till 8").args["phrase"])
        assertEquals("dnd_for", c("dnd until 7 am").tool)
    }

    @Test fun remindKeepsTheCaseOfTheText() {
        val r = c("remind me to Call Mom at 5 pm")
        assertEquals("remind_me", r.tool); assertEquals("Call Mom", r.args["text"]); assertEquals("at 5 pm", r.args["when"])
        assertEquals("in 20 minutes", c("remind me to take the pills in 20 minutes").args["when"])
    }

    @Test fun addEvent() {
        val r = c("add event Team Sync tomorrow at 3 pm")
        assertEquals("add_event", r.tool); assertEquals("Team Sync", r.args["title"]); assertEquals("tomorrow at 3 pm", r.args["when"])
    }
}
