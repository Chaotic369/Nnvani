package com.vani.app

import com.vani.app.executor.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** A node with the few properties the chat checks read. */
class TNode(
    override val viewId: String? = null, override val text: String? = null, override val contentDesc: String? = null,
    override val bounds: Bounds = Bounds(0, 0, 100, 100), override val editable: Boolean = false,
    override val children: List<UiNode> = emptyList(), override val showingHint: Boolean = false,
    private val onClick: (() -> Boolean)? = null, private val onSetText: ((String) -> Boolean)? = null,
    private val onPaste: ((String) -> Boolean)? = null,
    override val focused: Boolean = false, override val clickable: Boolean = false,
) : UiNode {
    override val password = false
    override val scrollable = false
    override fun click() = onClick?.invoke() ?: false
    override fun longClick() = false
    override fun setText(value: String) = onSetText?.invoke(value) ?: false
    override fun pasteText(value: String) = onPaste?.invoke(value) ?: false
    override fun scroll(forward: Boolean) = false
}

/** A fake chat screen. [mode] decides what the Send button really does. */
class FakeChat(var title: String, val mode: Mode = Mode.WORKS, existing: List<String> = emptyList()) : ScreenDriver {
    enum class Mode { WORKS, NOOP, SILENT_CLEAR, TAP_DEAD_CLICK_WORKS, SLOW }
    var box = ""; var clock = 0L; var typeAccepted = true; var pasteAccepted = true
    val bubbles = existing.toMutableList()
    private var pendingBubble: Pair<String, Long>? = null
    private val sendBounds = Bounds(900, 1800, 1000, 1900)

    private fun doSend() {
        when (mode) {
            Mode.WORKS, Mode.TAP_DEAD_CLICK_WORKS -> { bubbles += box; box = "" }
            Mode.SLOW -> { pendingBubble = box to (clock + 800); box = "" }
            Mode.SILENT_CLEAR -> box = ""
            Mode.NOOP -> {}
        }
    }
    private fun tick() { pendingBubble?.let { (t, at) -> if (clock >= at) { bubbles += t; pendingBubble = null } } }

    override suspend fun root(): UiNode? {
        tick()
        val kids = mutableListOf<UiNode>(TNode(text = title, bounds = Bounds(100, 100, 800, 200)))
        bubbles.forEachIndexed { i, b -> kids += TNode(text = b, bounds = Bounds(300, 400 + i * 120, 900, 480 + i * 120)) }
        kids += TNode(
            viewId = "com.whatsapp:id/entry", editable = true, text = if (box.isEmpty()) "Message" else box, showingHint = box.isEmpty(),
            bounds = Bounds(50, 1800, 850, 1900),
            onSetText = { if (typeAccepted) { box = it; true } else false },
            onPaste = { if (pasteAccepted) { box = it; true } else false })
        if (box.isNotEmpty()) kids += TNode(viewId = "com.whatsapp:id/send", contentDesc = "Send", bounds = sendBounds,
            onClick = { if (mode == Mode.NOOP) false else { doSend(); true } })
        return TNode(children = kids)
    }
    override suspend fun currentPackage() = "com.whatsapp"
    override suspend fun screenSize() = 1000 to 2000
    override suspend fun tapAt(x: Int, y: Int): Boolean {
        val onSend = x in sendBounds.l..sendBounds.r && y in sendBounds.t..sendBounds.b && box.isNotEmpty()
        if (onSend && mode != Mode.TAP_DEAD_CLICK_WORKS) doSend()
        return true   // the system accepted the gesture; whether it did anything is what the verifier must find out
    }
    override suspend fun longPressAt(x: Int, y: Int) = false
    override suspend fun swipe(direction: String, gentle: Boolean) = false
    override suspend fun back() = false
    override suspend fun launch(packageName: String) = true
    override suspend fun pause(ms: Long) { clock += ms }
}

class ChatVerifierTest {
    @Test fun realSendIsVerified() = runTest {
        val d = FakeChat("Raja"); d.box = "hi"
        val o = ChatSender(d).sendAndVerify("hi")
        assertEquals(SendState.SENT, o.state); assertEquals(listOf("hi"), d.bubbles)
    }
    @Test fun slowBubbleStillCountsAsSent() = runTest {
        val d = FakeChat("Raja", FakeChat.Mode.SLOW); d.box = "hi"
        assertEquals(SendState.SENT, ChatSender(d).sendAndVerify("hi").state)
    }
    @Test fun tapThatDoesNothingIsNeverReportedAsSent() = runTest {
        val d = FakeChat("Raja", FakeChat.Mode.NOOP); d.box = "hi"
        val o = ChatSender(d).sendAndVerify("hi")
        assertEquals(SendState.NOT_SENT, o.state); assertTrue(d.bubbles.isEmpty()); assertEquals("hi", d.box)
    }
    @Test fun deadGestureFallsBackToNodeClick() = runTest {
        val d = FakeChat("Raja", FakeChat.Mode.TAP_DEAD_CLICK_WORKS); d.box = "hi"
        assertEquals(SendState.SENT, ChatSender(d).sendAndVerify("hi").state)
        assertEquals(1, d.bubbles.size)   // exactly one message, never two
    }
    @Test fun boxClearedWithoutBubbleIsUnknownNotSent() = runTest {
        val d = FakeChat("Raja", FakeChat.Mode.SILENT_CLEAR); d.box = "hi"
        assertEquals(SendState.UNKNOWN, ChatSender(d).sendAndVerify("hi").state)
    }
    @Test fun sameTextSentTwiceIsCountedByNewBubble() = runTest {
        val d = FakeChat("Raja", existing = listOf("hi")); d.box = "hi"
        assertEquals(SendState.SENT, ChatSender(d).sendAndVerify("hi").state); assertEquals(2, d.bubbles.size)
    }
    @Test fun sameTextAlreadyOnScreenDoesNotFakeASend() = runTest {
        val d = FakeChat("Raja", FakeChat.Mode.NOOP, existing = listOf("hi")); d.box = "hi"
        assertEquals(SendState.NOT_SENT, ChatSender(d).sendAndVerify("hi").state)
    }
    @Test fun refusesToTapWhenBoxHasOtherText() = runTest {
        val d = FakeChat("Raja"); d.box = "something else"
        val o = ChatSender(d).sendAndVerify("hi")
        assertEquals(SendState.NOT_SENT, o.state); assertTrue(d.bubbles.isEmpty())
    }
    @Test fun noSendButtonMeansNotSent() = runTest {
        val d = FakeChat("Raja")   // empty box: no Send button
        assertEquals(SendState.NOT_SENT, ChatSender(d).sendAndVerify("hi").state)
    }

    @Test fun wrongChatIsRejected() = runTest {
        val p = ChatSender(FakeChat("Random group")).awaitChat("Raja", timeoutMs = 600)
        assertFalse(p.ok); assertTrue(p.evidence.contains("Random group"))
    }
    @Test fun similarNameIsNotTheSamePerson() = runTest {
        assertFalse(ChatSender(FakeChat("Rajan")).awaitChat("Raja", timeoutMs = 400).ok)
        assertTrue(ChatSender(FakeChat("Raja Anna")).awaitChat("Raja", timeoutMs = 400).ok)
    }
    @Test fun numberInTitleIdentifiesAnUnsavedContact() = runTest {
        assertTrue(ChatSender(FakeChat("+91 98765 43210")).awaitChat("Raja", "919876543210", timeoutMs = 400).ok)
        assertFalse(ChatSender(FakeChat("+91 11111 22222")).awaitChat("Raja", "919876543210", timeoutMs = 400).ok)
    }

    @Test fun typingIsReadBackFromTheBox() = runTest {
        val d = FakeChat("Raja")
        assertTrue(ChatSender(d).ensureComposerText("hello there").ok); assertEquals("hello there", d.box)
    }
    @Test fun fieldThatRejectsTextIsReported() = runTest {
        val d = FakeChat("Raja"); d.typeAccepted = false; d.pasteAccepted = false
        assertFalse(ChatSender(d).ensureComposerText("hello").ok)
    }
    @Test fun pasteIsTheFallbackWhenSetTextIsIgnored() = runTest {
        val d = FakeChat("Raja"); d.typeAccepted = false
        assertTrue(ChatSender(d).ensureComposerText("hello").ok); assertEquals("hello", d.box)
    }
    @Test fun headerBandIgnoresMessageBubbles() {
        val root = TNode(children = listOf(
            TNode(text = "Raja", bounds = Bounds(0, 100, 500, 200)),
            TNode(text = "Raja said hi", bounds = Bounds(0, 900, 500, 1000))))
        assertEquals(listOf("Raja"), ChatVerifier.headerTexts(root, 2000))
    }
}
