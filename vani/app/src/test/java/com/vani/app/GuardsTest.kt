package com.vani.app

import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.vani.app.data.Target
import com.vani.app.executor.*
import com.vani.app.executor.Guards.IndexCheck
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** A driver over one fixed screen; records where it was tapped. */
class StaticScreen(var rootNode: UiNode) : ScreenDriver {
    val taps = mutableListOf<Pair<Int, Int>>(); var clock = 0L
    override suspend fun root(): UiNode? = rootNode
    override suspend fun currentPackage() = "com.test"
    override suspend fun screenSize() = 1000 to 2000
    override suspend fun tapAt(x: Int, y: Int): Boolean { taps += x to y; return true }
    override suspend fun longPressAt(x: Int, y: Int) = false
    override suspend fun swipe(direction: String, gentle: Boolean) = false
    override suspend fun back() = false
    override suspend fun launch(packageName: String) = true
    override suspend fun pause(ms: Long) { clock += ms }
}

class GuardsTest {
    private fun row(text: String, y: Int) = TNode(text = text, bounds = Bounds(0, y, 900, y + 100), clickable = true)
    private val size = 1000 to 2000
    private fun entry(label: String, y: Int, id: String? = null, editable: Boolean = false) =
        IndexedNode(7, Target(viewId = id, text = label.ifEmpty { null }, relX = .45f, relY = (y + 50) / 2000f), 450, y + 50, label, editable)

    // ---- stale element numbers ----
    @Test fun sameElementIsTappedWhereItWas() {
        val root = TNode(children = listOf(row("Raja", 500), row("Mom", 700)))
        assertTrue(Guards.IndexGuard.check(entry("Raja", 500), root, size) is IndexCheck.Same)
    }
    @Test fun elementThatMovedIsTappedAtItsNewPlace() {
        val root = TNode(children = listOf(row("Mom", 500), row("Raja", 700)))   // list reordered since the read
        val c = Guards.IndexGuard.check(entry("Raja", 500), root, size)
        assertTrue(c is IndexCheck.Moved); assertEquals(750, (c as IndexCheck.Moved).cy)
    }
    @Test fun elementThatIsGoneIsNeverTapped() {
        val root = TNode(children = listOf(row("Settings", 500)))   // a different screen now
        assertTrue(Guards.IndexGuard.check(entry("Raja", 500), root, size) is IndexCheck.Gone)
    }
    @Test fun lookAlikesAreNotGuessed() {
        val root = TNode(children = listOf(row("Mom", 500), row("Raja", 700), row("Raja", 900)))
        assertTrue(Guards.IndexGuard.check(entry("Raja", 500), root, size) is IndexCheck.Gone)
    }
    @Test fun unlabelledIconIsCheckedByIdAndEditableByKind() {
        val icon = TNode(viewId = "com.a:id/play", bounds = Bounds(0, 500, 900, 600), clickable = true)
        assertTrue(Guards.IndexGuard.check(entry("", 500, "com.a:id/play"), TNode(children = listOf(icon)), size) is IndexCheck.Same)
        assertTrue(Guards.IndexGuard.check(entry("", 500, "com.a:id/play"), TNode(children = listOf(row("x", 500))), size) is IndexCheck.Gone)
        val field = TNode(editable = true, text = "typed meanwhile", bounds = Bounds(0, 500, 900, 600))
        assertTrue(Guards.IndexGuard.check(entry("Search", 500, editable = true), TNode(children = listOf(field)), size) is IndexCheck.Same)
    }

    // ---- ambiguous names ----
    @Test fun severalPartialMatchesAreRefused() {
        val root = TNode(children = listOf(row("Raja's family", 300), row("Raja Anna", 500), row("Mom", 700)))
        val c = Guards.AmbiguityGuard.partialCandidates(root, Target(text = "Raja", contentDesc = "Raja"), size)
        assertEquals(2, c?.size)
        assertTrue(Guards.AmbiguityGuard.message("Raja", c!!).startsWith("AMBIGUOUS"))
    }
    @Test fun exactMatchWinsAndSinglePartialIsFine() {
        val root = TNode(children = listOf(row("Raja", 300), row("Raja's family", 500)))
        assertNull(Guards.AmbiguityGuard.partialCandidates(root, Target(text = "Raja"), size))
        assertNull(Guards.AmbiguityGuard.partialCandidates(TNode(children = listOf(row("Raja Anna", 300), row("Mom", 500))), Target(text = "Raja"), size))
    }
    @Test fun nestedNodesOfOneRowCountOnce() {
        val card = TNode(text = "Raja Anna", bounds = Bounds(0, 300, 900, 400), children = listOf(TNode(text = "Raja Anna", bounds = Bounds(20, 320, 400, 380))))
        assertNull(Guards.AmbiguityGuard.partialCandidates(TNode(children = listOf(card)), Target(text = "Raja"), size))
    }
    @Test fun strictExecutorRefusesToGuessAndLooseOneStillTaps() = runTest {
        val root = TNode(children = listOf(row("Raja's family", 300), row("Raja Anna", 500)))
        val strictD = StaticScreen(root)
        val msg = try { StepExecutor(strictD, failOnNoEffect = false, strict = true).runStep(Step(StepType.TAP, Target(text = "Raja"), timeoutMs = 300, retries = 0)); "" } catch (e: StepFailure) { e.message ?: "" }
        assertTrue(msg.startsWith("AMBIGUOUS")); assertTrue(strictD.taps.isEmpty())
        val looseD = StaticScreen(root)
        StepExecutor(looseD, failOnNoEffect = false).runStep(Step(StepType.TAP, Target(text = "Raja"), timeoutMs = 300, retries = 0))
        assertEquals(1, looseD.taps.size)   // saved skills keep their old behaviour
    }

    // ---- typing without a named field ----
    @Test fun fieldPickerAsksWhenSeveralFieldsAndNoneFocused() {
        fun f(y: Int, focused: Boolean = false, hint: String) = TNode(editable = true, text = hint, showingHint = true, focused = focused, bounds = Bounds(0, y, 900, y + 100))
        assertTrue(Guards.FieldPicker.pick(TNode(children = listOf(f(100, hint = "Search"), f(1800, hint = "Message")))) is Guards.FieldPicker.Choice.Many)
        assertTrue(Guards.FieldPicker.pick(TNode(children = listOf(f(100, hint = "Search"), f(1800, true, "Message")))) is Guards.FieldPicker.Choice.One)
        assertTrue(Guards.FieldPicker.pick(TNode(children = listOf(f(1800, hint = "Message")))) is Guards.FieldPicker.Choice.One)
        assertTrue(Guards.FieldPicker.pick(TNode(children = listOf(row("x", 100)))) is Guards.FieldPicker.Choice.None)
    }
    @Test fun strictTypingIntoTwoUnfocusedFieldsTypesNothing() = runTest {
        var typed: String? = null
        fun f(y: Int, hint: String) = TNode(editable = true, text = hint, showingHint = true, bounds = Bounds(0, y, 900, y + 100), onSetText = { typed = it; true })
        val d = StaticScreen(TNode(children = listOf(f(100, "Search"), f(1800, "Message"))))
        val msg = try { StepExecutor(d, strict = true).runStep(Step(StepType.SET_TEXT, null, value = "hi", timeoutMs = 300, retries = 0)); "" } catch (e: StepFailure) { e.message ?: "" }
        assertTrue(msg.startsWith("AMBIGUOUS")); assertNull(typed)
    }

    // ---- wording of results ----
    @Test fun resultsAreFrontLoadedAndOnlyCleanOnesAreOk() {
        assertEquals(true to "Tap on \"Send\" via text", Guards.Honesty.finalize("Tap on \"Send\" via text"))
        val (ok, text) = Guards.Honesty.finalize("Tap via text (screen did not visibly change - NOT confirmed: do not tell the user it worked)")
        assertFalse(ok); assertTrue(text.startsWith("UNCONFIRMED:"))
        assertFalse(Guards.Honesty.finalize("FAILED: x").first); assertFalse(Guards.Honesty.finalize("UNCONFIRMED: x").first)
        assertEquals("FAILED: boom", Guards.Honesty.failure("boom")); assertEquals("AMBIGUOUS: a", Guards.Honesty.failure("AMBIGUOUS: a"))
        assertEquals("FAILED: the step failed", Guards.Honesty.failure(null))
    }
}
