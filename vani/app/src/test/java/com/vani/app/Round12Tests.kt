package com.vani.app

import com.vani.app.assistant.IntentMatcher
import com.vani.app.assistant.DeviceContact
import com.vani.app.assistant.LocalIntent
import com.vani.app.executor.CardSpecs
import com.vani.app.executor.CardTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardSpecsTest {
    @Test fun silentToolsShowNothing() {
        assertNull(CardSpecs.forTool("read_screen", emptyMap(), true, ""))
        assertNull(CardSpecs.forTool("tap_element", emptyMap(), true, "VERIFIED"))
    }

    @Test fun failedSilentToolStillShowsTheFailure() {
        val c = CardSpecs.forTool("tap_element", emptyMap(), false, "FAILED: not found")!!
        assertEquals(CardTone.FAIL, c.tone); assertEquals("not found", c.subtitle)
    }

    @Test fun flashlightShowsState() {
        val c = CardSpecs.forTool("system_action", mapOf("key" to "flashlight", "value" to "on"), true, "Flashlight on")!!
        assertEquals("🔦", c.icon); assertEquals("On", c.subtitle)
    }

    @Test fun volumeShowsBar() {
        val c = CardSpecs.forTool("system_action", mapOf("key" to "volume", "value" to "7"), true, "Music volume 7/15")!!
        assertEquals(7f / 15f, c.progress!!, 0.001f); assertEquals("46%", c.subtitle)
    }

    @Test fun keyWithSpaceIsNormalised() = assertEquals("🌓", CardSpecs.forTool("system_action", mapOf("key" to "dark mode", "value" to "on"), true, "")!!.icon)

    @Test fun callCard() {
        val c = CardSpecs.forTool("call", mapOf("name" to "Mom", "number" to "123"), true, "Calling 123")!!
        assertEquals("Calling", c.title); assertEquals("Mom", c.subtitle)
    }

    @Test fun progressParsing() {
        assertEquals(0.6f, CardSpecs.progressOf("Brightness 60%")!!, 0.001f)
        assertNull(CardSpecs.progressOf("nothing here")); assertNull(CardSpecs.progressOf("16/15"))
    }
}

class CallAndTextControlsTest {
    private val m = IntentMatcher(emptyList(), emptyList(), emptyList())
    private fun tool(s: String) = (m.match(s) as? LocalIntent.Control)?.tool

    @Test fun callControls() {
        assertEquals("redial", tool("redial")); assertEquals("call_back", tool("call back"))
        assertEquals("answer_call", tool("answer the call")); assertEquals("answer_call", tool("pick up"))
        assertEquals("end_call", tool("hang up")); assertEquals("end_call", tool("reject call")); assertEquals("end_call", tool("end the call"))
    }

    @Test fun speaker() {
        assertEquals(mapOf("on" to "true"), (m.match("turn on speaker") as LocalIntent.Control).args)
        assertEquals(mapOf("on" to "false"), (m.match("speaker off") as LocalIntent.Control).args)
    }

    @Test fun callLogAndTexts() {
        assertEquals("missed", (m.match("show missed calls") as LocalIntent.Control).args["kind"])
        assertEquals("call_log", tool("call history"))
        val r = m.match("read my texts from mom") as LocalIntent.Control
        assertEquals("read_sms", r.tool); assertEquals("mom", r.args["from"])
        assertEquals("", (m.match("read my texts") as LocalIntent.Control).args["from"])
    }

    @Test fun sendSmsKeepsTheCaseOfTheMessage() {
        val r = m.match("send sms to Mom Hello There") as LocalIntent.Control
        assertEquals("send_sms", r.tool); assertEquals("Mom Hello There", r.args["rest"])
    }

    @Test fun plainTextStillMeansWhatsApp() = assertTrue(m.match("text Mom hello") is LocalIntent.Message)

    @Test fun callBackIsNotAContactNamedJack() {
        val withJack = IntentMatcher(emptyList(), emptyList(), emptyList()) { listOf(DeviceContact("Jack", "9811111111")) }
        assertEquals("call_back", (withJack.match("call back") as LocalIntent.Control).tool)
        assertNotNull(withJack.match("call jack") as? LocalIntent.CallContact)
    }
}
