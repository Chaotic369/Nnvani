package com.vani.app

import com.vani.app.assistant.DeepLinks
import com.vani.app.assistant.DeviceContact
import com.vani.app.assistant.EarlyFire
import com.vani.app.assistant.IntentMatcher
import com.vani.app.assistant.LocalControls
import com.vani.app.assistant.LocalIntent
import com.vani.app.assistant.RepeatCounter
import com.vani.app.assistant.RepeatPolicy
import com.vani.app.assistant.ScreenNeed
import com.vani.app.assistant.Segmenter
import com.vani.app.data.ActionDef
import com.vani.app.data.AppDef
import com.vani.app.data.ContactAlias
import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.vani.app.gemini.Thinking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Round 18: fewer model round trips. */
class ThinkingTest {
    private fun cfg(m: String) = Thinking.options(m).map { o -> o?.get("thinkingConfig")?.jsonObject }
    private fun lvl(m: String) = cfg(m).map { it?.get("thinkingLevel")?.jsonPrimitive?.content }

    @Test fun flashLiteStartsAtMinimal() = assertEquals(listOf("minimal", "low", null), lvl("gemini-3.5-flash-lite"))
    @Test fun proStartsAtLow() = assertEquals(listOf("low", null), lvl("models/gemini-3.1-pro-preview"))
    @Test fun newerFlashHasNoMinimal() { assertEquals(listOf("low", null), lvl("gemini-3.8-flash")); assertEquals(listOf("low", null), lvl("gemini-4-argon")) }
    @Test fun olderFlashTriesMinimalFirst() = assertEquals(listOf("minimal", "low", null), lvl("gemini-3-flash-preview"))

    @Test fun gemini25UsesABudgetNeverALevel() {
        val flash = cfg("gemini-2.5-flash")
        assertEquals("0", flash[0]!!["thinkingBudget"]!!.jsonPrimitive.content)
        assertNull(flash[0]!!["thinkingLevel"])
        assertEquals("128", cfg("gemini-2.5-pro")[0]!!["thinkingBudget"]!!.jsonPrimitive.content)   // Pro cannot be switched off
    }

    @Test fun voiceAndUnknownModelsGetNothing() {
        for (m in listOf("gemini-4-live", "gemini-2.5-flash-native-audio-preview-12-2025", "gemini-3.8-live-extended-thinking", "something-else", "gemini-1.5-flash"))
            assertEquals(m, listOf<Any?>(null), Thinking.options(m))
    }

    @Test fun levelAndBudgetAreNeverSentTogetherAndTheLastOptionSendsNothing() {
        for (m in listOf("gemini-3.5-flash-lite", "gemini-3-pro-preview", "gemini-2.5-flash", "gemini-2.5-pro", "gemini-3.8-flash")) {
            val o = Thinking.options(m)
            assertNull(m, o.last())
            o.filterNotNull().forEach { c -> val t = c["thinkingConfig"]!!.jsonObject; assertFalse(t.containsKey("thinkingLevel") && t.containsKey("thinkingBudget")) }
        }
    }

    @Test fun onlyThinkingErrorsStepDown() {
        assertTrue(Thinking.isThinkingError("Thinking level \"minimal\" is not supported for this model."))
        assertFalse(Thinking.isThinkingError("Invalid JSON payload received."))
        assertFalse(Thinking.isThinkingError(null))
    }
}

class EarlyFireTest {
    private val apps = listOf(AppDef("com.android.chrome", "Chrome"), AppDef("com.google.android.youtube", "YouTube"))
    private val book = listOf(DeviceContact("Raj Kumar", "98222 22222"), DeviceContact("Raj", "98111 11111"))
    private val saved = ActionDef(1, "com.google.android.youtube", "open my playlist", listOf(Step(StepType.LAUNCH, value = "com.google.android.youtube"), Step(StepType.TAP)))
    private val m = IntentMatcher(apps, listOf(saved), listOf(ContactAlias("dad", "Father", "+911234567890"))) { book }
    private fun seg(hold: Long = 550) = Segmenter(hold)
    private fun feed(s: Segmenter, vararg parts: String) = parts.map { p -> s.onSegment(p) { m.match(it) } }

    @Test fun holdFollowsTheSilenceSetting() {
        assertEquals(0L, EarlyFire.holdMs(0f))
        assertEquals(550L, EarlyFire.holdMs(0.8f))     // default: 0.25 s of VAD + 0.55 s hold = the old 0.8 s
        assertEquals(500L, EarlyFire.holdMs(0.3f))     // never below 0.5 s
        assertEquals(4000L, EarlyFire.holdMs(10f))
    }

    @Test fun completeControlsRunAtOnce() {
        val out = feed(seg(), "flashlight on")[0]
        assertEquals(Segmenter.Out.Fire("flashlight on"), out)
        assertEquals(Segmenter.Out.Fire("go home"), feed(seg(), "go home")[0])
    }

    @Test fun openAppAndSavedActionRunAtOnce() {
        assertTrue(feed(seg(), "open chrome")[0] is Segmenter.Out.Fire)
        assertTrue(feed(seg(), "open my playlist")[0] is Segmenter.Out.Fire)
    }

    @Test fun aMisheardAppNameWaits() {
        // "open crome": the fuzzy match is Chrome, but the word "crome" is not Chrome's name, so nothing fires early
        val o = feed(seg(), "open crome")[0]
        assertTrue(o is Segmenter.Out.Hold)
    }

    @Test fun callsFireOnlyForAFullSavedNameOrOneUnambiguousContact() {
        assertTrue(feed(seg(), "call dad")[0] is Segmenter.Out.Fire)
        // "Raj" is a whole contact AND the start of "Raj Kumar": the contact matcher says it is not safe to run early
        val o = feed(seg(), "call raj")[0]
        assertTrue(o is Segmenter.Out.Hold)
    }

    @Test fun otherTextIsHeldThenReleased() {
        val s = seg()
        val o = feed(s, "what is the weather today")[0] as Segmenter.Out.Hold
        assertEquals(550L, o.ms)
        assertTrue(s.holding())
        assertEquals("what is the weather today", s.expire())
        assertNull(s.expire())            // taken once
    }

    @Test fun aSentenceSplitByAShortPauseIsMerged() {
        val s = seg()
        val r = feed(s, "open", "chrome")
        assertTrue(r[0] is Segmenter.Out.Hold)
        assertEquals(Segmenter.Out.Fire("open chrome"), r[1])
        assertFalse(s.holding())
    }

    @Test fun aNumberStillComingIsWaitedFor() {
        val s = seg()
        val first = feed(s, "volume to")[0]
        assertTrue(first is Segmenter.Out.Hold)
        val second = feed(s, "five")[0] as Segmenter.Out.Hold   // ends in a number: held 0.5 s in case "0" or "5 0" follows
        assertEquals("volume to five", second.text)
        assertEquals(500L, second.ms)
    }

    @Test fun oneWordCommandsPeopleContinueAreHeld() {
        val o = feed(seg(), "play")[0] as Segmenter.Out.Hold
        assertEquals(500L, o.ms)
        // a deep link ends with the app's name, but links are still held briefly (they open another app, so a double run would be noticed)
        assertTrue(feed(seg(), "play despacito on spotify")[0] is Segmenter.Out.Hold)
    }

    @Test fun instantModeHoldsNothing() {
        val o = feed(seg(0), "tell me a joke")[0] as Segmenter.Out.Hold
        assertEquals(0L, o.ms)
    }

    @Test fun blankSegmentsAreIgnoredAndCancelDropsTheHeldText() {
        val s = seg()
        assertNull(s.onSegment("  ") { m.match(it) })
        feed(s, "what time is it in tokyo")
        s.cancel()
        assertNull(s.expire())
    }

    @Test fun fastCommandsBeepAndAnswersAreSpoken() {
        fun c(t: String) = m.match(t) as LocalIntent.Control
        assertTrue(EarlyFire.beepOnly("flashlight on", c("flashlight on"), true, "Flashlight on"))
        assertTrue(EarlyFire.beepOnly("volume to 5", c("volume to 5"), true, "Music volume 5"))
        assertFalse(EarlyFire.beepOnly("battery", c("battery"), true, "Battery is 80%"))      // the answer IS the reply
        assertFalse(EarlyFire.beepOnly("what time is it", c("what time is it"), true, "It is 3:50"))
        assertFalse(EarlyFire.beepOnly("flashlight on", c("flashlight on"), false, "FAILED: no flash"))   // failures are spoken
        assertFalse(EarlyFire.beepOnly("flashlight on", c("flashlight on"), true, "UNCONFIRMED: could not check"))
        assertFalse(EarlyFire.beepOnly("remind me to call at 5 pm", c("remind me to call at 5 pm"), true, "VERIFIED: reminder set"))   // the time that was set is read back
    }
}

class ScreenNeedTest {
    @Test fun pointingAtTheScreenReadsIt() {
        for (t in listOf("tap this", "what is here", "scroll down", "read this", "summarise this", "click the first one", "swipe left", "what is on screen", "translate it", "press the blue button"))
            assertTrue(t, ScreenNeed.wanted(t))
    }

    @Test fun everythingElseSkipsTheRead() {
        for (t in listOf("what's the weather", "open youtube and search cats", "tell me a joke", "send hi to raj", "set an alarm for seven", "who won the match", "play despacito"))
            assertFalse(t, ScreenNeed.wanted(t))
    }
}

class DeepLinkTest {
    private fun link(s: String) = DeepLinks.match(s)?.url

    @Test fun spotify() {
        assertEquals("https://open.spotify.com/search/despacito", link("play despacito on spotify"))
        assertEquals("https://open.spotify.com/search/arijit+singh+songs", link("search arijit singh songs on spotify"))
    }

    @Test fun otherApps() {
        assertEquals("https://music.youtube.com/search?q=lofi", link("play lofi on youtube music"))
        assertEquals("https://play.google.com/store/search?c=apps&q=telegram", link("download telegram on play store"))
        assertEquals("https://play.google.com/store/search?c=apps&q=telegram", link("install telegram app"))
        assertEquals("https://www.amazon.in/s?k=phone+cover", link("find phone cover on amazon"))
        assertEquals("https://www.flipkart.com/search?q=running+shoes", link("search for running shoes on flipkart"))
        assertEquals("https://en.wikipedia.org/w/index.php?search=taj+mahal", link("wikipedia taj mahal"))
        assertEquals("https://www.google.com/search?tbm=isch&q=tigers", link("show me images of tigers"))
    }

    @Test fun notALinkWhenNoAppIsNamed() {
        assertNull(link("play despacito")); assertNull(link("search for shoes")); assertNull(link("play on spotify"))
    }

    @Test fun routedThroughTheNormalControls() {
        val c = LocalControls.match("play despacito on spotify")!!
        assertEquals("open_url", c.tool)
        assertEquals("https://open.spotify.com/search/despacito", c.args["url"])
        // the old YouTube / Maps / Google paths still work and were not shadowed
        assertEquals("https://www.youtube.com/results?search_query=cats", LocalControls.match("search cats on youtube")!!.args["url"])
        assertEquals("web_search", LocalControls.match("search for pizza")!!.tool)
        assertEquals("media", LocalControls.match("play")!!.args["key"])   // plain "play" is still the media key, not a link
    }
}

class RepeatPolicyTest {
    private val two = listOf(Step(StepType.LAUNCH, value = "com.google.android.youtube"), Step(StepType.OPEN_URL, value = "https://www.youtube.com/results?search_query=cats"))

    @Test fun anOrdinaryTaskQualifies() {
        assertTrue(RepeatPolicy.eligible("open youtube and search cats", two))
        assertTrue(RepeatPolicy.eligible("Show me the cricket score", two))
    }

    @Test fun moneySecretsDeletionAndMessagesNeverDo() {
        for (s in listOf("pay rahul 500 rupees", "send hi to raj", "message mom good morning", "delete all photos", "enter my password", "order a pizza", "call mom", "mail the report", "recharge my phone"))
            assertFalse(s, RepeatPolicy.eligible(s, two))
    }

    @Test fun needsRealScreenStepsNotJustAnAppLaunch() {
        assertFalse(RepeatPolicy.eligible("open youtube and search cats", listOf(Step(StepType.LAUNCH, value = "x"))))
        assertFalse(RepeatPolicy.eligible("open youtube and search cats", listOf(Step(StepType.LAUNCH, value = "x"), Step(StepType.LAUNCH, value = "y"))))
        assertFalse(RepeatPolicy.eligible("hi", two))
    }

    @Test fun keyIgnoresCaseAndPunctuation() {
        assertEquals(RepeatPolicy.key("Open YouTube, and search cats!"), RepeatPolicy.key("open youtube and search   cats"))
    }

    @Test fun secondSuccessIsTheTrigger() {
        val c = RepeatCounter()
        val k = RepeatPolicy.key("open youtube and search cats")
        assertTrue(c.bump(k) < RepeatPolicy.AFTER)
        assertTrue(c.bump(k) >= RepeatPolicy.AFTER)
    }

    @Test fun counterIsBoundedAndRestorable() {
        val c = RepeatCounter(max = 3)
        listOf("a", "b", "c", "d").forEach { c.bump(it) }
        assertEquals(setOf("b", "c", "d"), c.snapshot().keys)      // oldest dropped
        val again = RepeatCounter(c.snapshot())
        assertEquals(2, again.bump("b"))
    }

    @Test fun aLearnedSentenceReplaysThroughTheMatcherWithNoModel() {
        // what SkillEngine.learnRepeat saves: name = phrase = the sentence
        val sentence = "open youtube and search cats"
        val a = ActionDef(7, "com.google.android.youtube", sentence, two, listOf(sentence))
        val m = IntentMatcher(listOf(AppDef("com.google.android.youtube", "YouTube")), listOf(a), emptyList())
        val hit = m.match("Open YouTube and search cats.")
        assertTrue(hit is LocalIntent.RunAction)
        assertNotNull((hit as LocalIntent.RunAction).action)
        assertTrue(EarlyFire.plan("open youtube and search cats", hit) == EarlyFire.Plan.Now)
    }
}
