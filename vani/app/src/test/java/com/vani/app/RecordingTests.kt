package com.vani.app

import com.vani.app.assistant.SkillCompiler
import com.vani.app.data.*
import com.vani.app.data.Target
import com.vani.app.executor.*
import com.vani.app.recorder.RecorderLogic
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Recording and learning: identical labels, rows and cards, wrong turns, and the "what should appear next" check. */
class RecordingTests {
    private val size = 1000 to 2000
    private fun reply(top: Int) = FakeNode(text = "Reply", bounds = Bounds(0, top, 500, top + 100))
    private fun threeReplies() = FakeNode(bounds = Bounds(0, 0, 1000, 2000), children = listOf(reply(100), reply(300), reply(500)))

    // ---- identical labels -------------------------------------------------------------------------------------

    @Test fun placeNumberCountsTopToBottom() {
        val root = threeReplies()
        val second = root.children[1]
        val p = Occurrence.placeOf(root, second, "Reply", size)
        assertEquals(2, p?.nth); assertEquals(3, p?.total)
    }

    @Test fun uniqueLabelNeedsNoPlaceNumber() {
        val root = FakeNode(bounds = Bounds(0, 0, 1000, 2000), children = listOf(reply(100), FakeNode(text = "Share", bounds = Bounds(0, 300, 500, 400))))
        assertNull(Occurrence.placeOf(root, root.children[0], "Reply", size))
    }

    @Test fun nestedNodesAtTheSamePlaceCountOnce() {
        val inner = FakeNode(text = "Open", bounds = Bounds(0, 100, 500, 200))
        val button = FakeNode(text = "Open", bounds = Bounds(0, 100, 500, 200), children = listOf(inner))
        val other = FakeNode(text = "Open", bounds = Bounds(0, 300, 500, 400))
        val root = FakeNode(bounds = Bounds(0, 0, 1000, 2000), children = listOf(button, other))
        assertEquals(2, Occurrence.places(root, "Open", size).size)
    }

    @Test fun finderUsesThePlaceNumber() {
        val m = NodeFinder.find(threeReplies(), Target(text = "Reply", nth = 2), size)
        assertEquals(300, m?.node?.bounds?.t)
    }

    @Test fun finderWithoutPlaceNumberTakesTheNearestToWhereItWasLearned() {
        val m = NodeFinder.find(threeReplies(), Target(text = "Reply", relX = .25f, relY = .27f), size)   // y = 540
        assertEquals(500, m?.node?.bounds?.t)
    }

    @Test fun placeNumberBeyondTheListFallsBackToNearest() {
        val m = NodeFinder.find(threeReplies(), Target(text = "Reply", nth = 9, relX = .25f, relY = .07f), size)   // y = 140
        assertEquals(100, m?.node?.bounds?.t)
    }

    @Test fun uniqueLabelStillFoundWithoutAnyHint() {
        val root = FakeNode(bounds = Bounds(0, 0, 1000, 2000), children = listOf(FakeNode(text = "Only", bounds = Bounds(0, 900, 500, 1000))))
        assertEquals(900, NodeFinder.find(root, Target(text = "Only"), size)?.node?.bounds?.t)
    }

    // ---- rows and cards ---------------------------------------------------------------------------------------

    private fun chatRow(top: Int, name: String) = FakeNode(viewId = "com.app:id/row", bounds = Bounds(0, top, 1000, top + 100), children = listOf(
        FakeNode(text = "10:45", bounds = Bounds(800, top + 10, 900, top + 40)),
        FakeNode(text = name, bounds = Bounds(100, top + 20, 500, top + 50)),
        FakeNode(text = "see you at 5", bounds = Bounds(100, top + 55, 700, top + 90)),
    ))

    @Test fun aRowIsNamedByTheTextInsideIt() {
        assertEquals("Rahul", Occurrence.labelFor(chatRow(300, "Rahul")))
    }

    @Test fun passwordAndTypedTextNeverBecomeLabels() {
        assertNull(Occurrence.labelFor(FakeNode(text = "secret", password = true)))
        assertNull(Occurrence.labelFor(FakeNode(text = "typed message", editable = true)))
    }

    @Test fun twoChatsWithTheSameNameKeepTheirPlace() {
        val rows = listOf(chatRow(100, "Rahul"), chatRow(300, "Mom"), chatRow(500, "Rahul"))
        val root = FakeNode(bounds = Bounds(0, 0, 1000, 2000), children = rows)
        val p = Occurrence.placeOf(root, rows[2], "Rahul", size)
        assertEquals(2, p?.nth)
        val t = Target(text = "Rahul", nth = p?.nth)
        assertEquals(520, NodeFinder.find(root, t, size)?.node?.bounds?.t)   // the name text sits 20 px below the row top
    }

    // ---- recorder clean-up --------------------------------------------------------------------------------------

    @Test fun cleanKeepsLabelAndPlaceNumberAndDropsTheRest() {
        val out = RecorderLogic.clean(listOf(Step(StepType.TAP, Target(viewId = "x:id/row", text = "Rahul", relX = .5f, relY = .3f, nth = 2))))
        val t = out.single().target!!
        assertEquals("Rahul", t.text); assertEquals(2, t.nth)
        assertNull(t.viewId); assertNull(t.relX); assertNull(t.relY)
    }

    @Test fun cleanDropsChangingLabelsAndFallsBackToIdThenPosition() {
        val withId = RecorderLogic.clean(listOf(Step(StepType.TAP, Target(viewId = "x:id/send", text = "10:45", nth = 3)))).single().target!!
        assertNull(withId.text); assertNull(withId.nth); assertEquals("x:id/send", withId.viewId)
        val posOnly = RecorderLogic.clean(listOf(Step(StepType.TAP, Target(text = "3 new", relX = .4f, relY = .6f)))).single().target!!
        assertNull(posOnly.text); assertEquals(.4f, posOnly.relX)
    }

    @Test fun cleanTurnsTypedTextIntoInputs() {
        val out = RecorderLogic.clean(listOf(Step(StepType.SET_TEXT, Target(contentDesc = "Message"), value = "hello"), Step(StepType.SET_TEXT, Target(contentDesc = "To"), value = "Rahul")))
        assertEquals(listOf("{input_1}", "{input_2}"), out.map { it.value })
    }

    // ---- wrong turns ----------------------------------------------------------------------------------------------

    @Test fun tapThenBackIsAWrongTurn() {
        val out = SkillCompiler.compact(listOf(Step(StepType.TAP, Target(text = "Settings")), Step(StepType.BACK), Step(StepType.TAP, Target(text = "Wi-Fi"))), null)
        assertEquals(listOf("Wi-Fi"), out.map { it.target?.text })
    }

    @Test fun scrollingInsideAWrongTurnGoesToo() {
        val raw = listOf(Step(StepType.TAP, Target(text = "Settings")), Step(StepType.SCROLL, value = "down"), Step(StepType.GLOBAL, value = "back"), Step(StepType.TAP, Target(text = "Wi-Fi")))
        assertEquals(listOf("Wi-Fi"), SkillCompiler.compact(raw, null).map { it.target?.text })
    }

    @Test fun backOutOfTwoLevelsRemovesBothTaps() {
        val raw = listOf(Step(StepType.TAP, Target(text = "A")), Step(StepType.TAP, Target(text = "B")), Step(StepType.BACK), Step(StepType.BACK), Step(StepType.TAP, Target(text = "C")))
        assertEquals(listOf("C"), SkillCompiler.compact(raw, null).map { it.target?.text })
    }

    @Test fun backAfterTypingIsKept() {
        val raw = listOf(Step(StepType.TAP, Target(text = "Search")), Step(StepType.SET_TEXT, Target(text = "Search"), value = "x"), Step(StepType.BACK))
        assertEquals(3, SkillCompiler.compact(raw, null).size)
    }

    // ---- learning keeps the place number only while it means something ----------------------------------------

    @Test fun templatizeDropsThePlaceNumberOnceTheLabelIsAnInput() {
        val steps = listOf(Step(StepType.TAP, Target(text = "Rahul", nth = 2), expect = "Rahul"), Step(StepType.TAP, Target(text = "Reply", nth = 2)))
        val out = SkillCompiler.templatize(steps, mapOf("contact" to "Rahul"))
        assertEquals("{contact}", out[0].target?.text); assertNull(out[0].target?.nth); assertEquals("{contact}", out[0].expect)
        assertEquals(2, out[1].target?.nth)
    }

    @Test fun newFieldsSurviveJson() {
        val s = Step(StepType.TAP, Target(text = "Reply", nth = 3), expect = "Conversation")
        val back = AppJson.decodeFromString<Step>(AppJson.encodeToString(Step.serializer(), s))
        assertEquals(3, back.target?.nth); assertEquals("Conversation", back.expect)
        // old saved actions have neither field
        val old = AppJson.decodeFromString<Step>("""{"type":"TAP","target":{"text":"Mom"}}""")
        assertNull(old.target?.nth); assertNull(old.expect)
    }

    // ---- "what should appear next" ----------------------------------------------------------------------------

    private fun screenWith(vararg texts: String) = FakeNode(bounds = Bounds(0, 0, 1000, 2000),
        children = texts.mapIndexed { i, t -> FakeNode(text = t, bounds = Bounds(0, 100 + i * 100, 500, 180 + i * 100)) })

    @Test fun expectPicksANewStableText() {
        val before = Expect.texts(screenWith("Chats", "Rahul", "12:30"), size)
        val after = screenWith("Rahul", "online", "12:31", "Message")
        assertEquals("online", Expect.pick(before, after, size))
    }

    @Test fun expectIgnoresDigitsAndTextAlreadyThere() {
        val before = Expect.texts(screenWith("Chats", "Rahul"), size)
        assertNull(Expect.pick(before, screenWith("Chats", "Rahul", "12:31", "3 new"), size))
    }

    @Test fun expectHoldsOnlyWhenVisible() {
        assertTrue(Expect.holds(screenWith("Rahul", "Online now"), "online", size))
        assertFalse(Expect.holds(screenWith("Rahul"), "online", size))
        assertFalse(Expect.holds(null, "online", size))
    }

    @Test fun replayStopsWhenTheExpectedTextNeverAppears() = runTest {
        val d = FakeScreen(); d.screen = "list"
        val err = StepExecutor(d, failOnNoEffect = false).run(listOf(Step(StepType.TAP, Target(text = "Rahul"), expect = "Nowhere to be found", timeoutMs = 500, retries = 0)), emptyMap())
        assertNotNull(err); assertTrue(err!!.contains("should be on screen"))
    }

    @Test fun replayContinuesWhenTheExpectedTextAppears() = runTest {
        val d = FakeScreen(); d.screen = "list"
        val err = StepExecutor(d, failOnNoEffect = false).run(listOf(Step(StepType.TAP, Target(text = "Rahul"), expect = "Send", timeoutMs = 500, retries = 0)), emptyMap())
        assertNull(err)
    }
}
