package com.vani.app.executor

/**
 * Evidence-based sending for chat apps (WhatsApp, Telegram, ...).
 *
 * Rule: a message is only reported as sent when the screen proves it. Every check reads the real accessibility
 * tree; nothing here returns a canned "Sent" string. Three outcomes exist on purpose:
 *  - SENT      the text box emptied AND a new bubble with the text appeared (safe to tell the user "sent").
 *  - NOT_SENT  the text is still in the box / no Send button / wrong chat (nothing left the phone; retrying is safe).
 *  - UNKNOWN   something changed but the bubble was not seen (it may have been sent: NEVER resend automatically).
 *
 * Works from the generic tree (header text near the top, lowest editable field = composer, a button called Send)
 * so it does not depend on obfuscated view ids; known ids are only used as an extra hint.
 */
enum class SendState { SENT, NOT_SENT, UNKNOWN }
data class SendOutcome(val state: SendState, val evidence: String)
data class Proof(val ok: Boolean, val evidence: String)

object ChatVerifier {
    private val WS = Regex("\\s+")
    fun norm(s: String?): String = s.orEmpty().lowercase().replace(WS, " ").trim()
    fun digits(s: String?): String = s.orEmpty().filter(Char::isDigit)

    /** Non-editable texts and descriptions in the top band of the screen (the chat title / toolbar). */
    fun headerTexts(root: UiNode, screenH: Int): List<String> =
        root.walk().filter { !it.editable && it.bounds.area > 0 && it.bounds.cy < screenH * 0.22 }
            .flatMap { sequenceOf(it.text, it.contentDesc) }
            .filterNotNull().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()

    /** True when the header names [name] as a whole word (or phrase), or shows the number [wantDigits]. */
    fun headerMatches(header: List<String>, name: String, wantDigits: String = ""): Boolean {
        val n = norm(name)
        if (n.isNotEmpty()) {
            val rx = Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(n) + "(?![\\p{L}\\p{N}])")
            if (header.any { rx.containsMatchIn(norm(it)) }) return true
        }
        val want = wantDigits.filter(Char::isDigit)
        if (want.length >= 8) {
            val tail = want.takeLast(10)
            if (header.any { digits(it).contains(tail) }) return true
        }
        return false
    }

    /** The message box: the lowest visible, non-password editable field. */
    fun composer(root: UiNode): UiNode? =
        root.walk().filter { it.editable && !it.password && it.visible && it.bounds.area > 0 }.maxByOrNull { it.bounds.cy }

    fun composerText(n: UiNode?): String = if (n == null || n.showingHint) "" else n.text.orEmpty()

    data class Bubbles(val count: Int, val lowestCy: Int)

    /** Visible, non-editable nodes above the composer whose text or description contains [text]. */
    fun bubbles(root: UiNode, text: String, screenH: Int): Bubbles {
        val want = norm(text)
        if (want.isEmpty()) return Bubbles(0, -1)
        val top = composer(root)?.bounds?.t ?: Int.MAX_VALUE
        val hits = root.walk().filter { n ->
            !n.editable && n.bounds.area > 0 && n.bounds.cy < top && n.bounds.cy >= screenH * 0.08 &&
                (norm(n.text).contains(want) || norm(n.contentDesc).contains(want))
        }.toList()
        // A bubble and its inner text view are two nodes for one message: count each distinct vertical position once.
        val rows = hits.map { it.bounds.cy / 8 }.distinct()
        return Bubbles(rows.size, hits.maxOfOrNull { it.bounds.cy } ?: -1)
    }

    /** A real, tappable Send button (known id > exact "Send" > safe "Send..." description). Prefers the lowest one in the winning tier. */
    fun sendButton(root: UiNode): UiNode? {
        val live = root.walk().filter { it.visible && it.enabled && it.bounds.area > 0 }.toList()
        val byId = live.filter { (it.viewId ?: "").endsWith(":id/send") || (it.viewId ?: "").endsWith(":id/send_btn") }
        val exact = live.filter { norm(it.contentDesc) == "send" || norm(it.text) == "send" }
        val blocked = listOf("voice", "audio", "money", "pay", "feedback", "to ", "location", "contact")
        val loose = live.filter {
            val d = norm(it.contentDesc)
            d.startsWith("send") && blocked.none { w -> d.contains(w) }
        }
        return byId.ifEmpty { exact }.ifEmpty { loose }.maxByOrNull { it.bounds.cy }
    }

    /** Anything that can be said about the state of a send, for evidence strings. */
    fun describeHeader(header: List<String>): String =
        if (header.isEmpty()) "no title visible" else header.take(3).joinToString(" | ") { "\"" + it.take(40) + "\"" }
}

class ChatSender(private val drv: ScreenDriver) {

    private suspend fun size() = drv.screenSize()

    /** Waits until a chat screen for [name] (or number [wantDigits]) is open: a message box AND a matching title. */
    suspend fun awaitChat(name: String, wantDigits: String = "", timeoutMs: Long = 8000, pollMs: Long = 200): Proof {
        var elapsed = 0L
        var lastHeader = "no screen"
        var sawComposer = false
        while (true) {
            val root = drv.root()
            if (root != null) {
                val h = size().second
                val header = ChatVerifier.headerTexts(root, h)
                val comp = ChatVerifier.composer(root)
                lastHeader = ChatVerifier.describeHeader(header)
                if (comp != null) sawComposer = true
                if (comp != null && ChatVerifier.headerMatches(header, name, wantDigits))
                    return Proof(true, "chat with $name is open (title: $lastHeader)")
            }
            if (elapsed >= timeoutMs) break
            drv.pause(pollMs); elapsed += pollMs
        }
        return Proof(false, if (sawComposer) "a chat is open but its title is $lastHeader, not $name" else "no chat with a message box opened (title area: $lastHeader)")
    }

    /** Makes the message box contain exactly [text] and proves it by reading the box back. */
    suspend fun ensureComposerText(text: String, pollMs: Long = 150): Proof {
        val want = ChatVerifier.norm(text)
        suspend fun current(): String { val r = drv.root() ?: return ""; return ChatVerifier.norm(ChatVerifier.composerText(ChatVerifier.composer(r))) }
        if (current() == want) return Proof(true, "the message is already in the box")
        val root = drv.root() ?: return Proof(false, "the screen could not be read")
        val comp = ChatVerifier.composer(root) ?: return Proof(false, "there is no message box on screen")
        if (!comp.focused && comp.bounds.area > 0) {
            val (w, h) = size(); val c = comp.bounds.clip(w, h)
            runCatching { drv.tapAt(c.cx, c.cy) }; drv.settle(150)
        }
        for (attempt in 0 until 2) {
            val node = drv.root()?.let { ChatVerifier.composer(it) } ?: comp
            val ok = if (attempt == 0) node.setText(text) else node.pasteText(text)
            if (ok) { drv.settle(250); drv.pause(pollMs); if (current() == want) return Proof(true, "typed the message and read it back from the box") }
        }
        return Proof(false, "the message box did not accept the text (it shows \"${current().take(40)}\")")
    }

    /** Taps Send and watches the chat: SENT only with the box emptied and a new bubble; see [SendState]. */
    suspend fun sendAndVerify(text: String, waitMs: Long = 5000, pollMs: Long = 200): SendOutcome {
        val want = ChatVerifier.norm(text)
        val h = size().second
        val r0 = drv.root() ?: return SendOutcome(SendState.NOT_SENT, "the screen could not be read before sending")
        val before = ChatVerifier.bubbles(r0, text, h)
        if (ChatVerifier.norm(ChatVerifier.composerText(ChatVerifier.composer(r0))) != want)
            return SendOutcome(SendState.NOT_SENT, "the box does not contain the message, so nothing was tapped")
        val btn = ChatVerifier.sendButton(r0) ?: return SendOutcome(SendState.NOT_SENT, "no Send button is visible")
        val (w, sh) = size()
        val c = btn.bounds.clip(w, sh)
        val tapped = drv.tapAt(c.cx, c.cy) || btn.click()
        if (!tapped) return SendOutcome(SendState.NOT_SENT, "the system rejected the tap on Send")

        var elapsed = 0L
        var escalated = false
        var lastBoxEmpty = false
        while (elapsed <= waitMs) {
            drv.pause(pollMs); elapsed += pollMs
            val r = drv.root() ?: continue
            val comp = ChatVerifier.composer(r)
            val boxNow = ChatVerifier.norm(ChatVerifier.composerText(comp))
            lastBoxEmpty = boxNow.isEmpty() || boxNow != want
            val after = ChatVerifier.bubbles(r, text, h)
            val newBubble = after.count > before.count || (after.count > 0 && after.lowestCy > before.lowestCy)
            if (lastBoxEmpty && newBubble)
                return SendOutcome(SendState.SENT, "the box emptied and the message now appears in the chat")
            // One escalation, only while the box still holds the text and nothing new is on screen: re-find live Send button and click.
            if (!escalated && elapsed >= 1500 && !lastBoxEmpty && !newBubble) {
                escalated = true
                (ChatVerifier.sendButton(r) ?: btn).click()
            }
        }
        val rEnd = drv.root()
        val boxEnd = ChatVerifier.norm(ChatVerifier.composerText(rEnd?.let { ChatVerifier.composer(it) }))
        val still = boxEnd == want
        return if (still) SendOutcome(SendState.NOT_SENT, "the text is still in the box, so Send did not go through")
        else SendOutcome(SendState.UNKNOWN, "the box changed but I could not see the message appear in the chat")
    }

    /** Photo / file share preview: waits for its Send button (known id only, or "Send"). */
    suspend fun awaitSendButton(timeoutMs: Long = 8000, pollMs: Long = 250): Boolean {
        var e = 0L
        while (e <= timeoutMs) {
            if (drv.root()?.let { ChatVerifier.sendButton(it) } != null) return true
            drv.pause(pollMs); e += pollMs
        }
        return false
    }

    suspend fun tapSend(): Boolean {
        val btn = drv.root()?.let { ChatVerifier.sendButton(it) } ?: return false
        val (w, h) = size(); val c = btn.bounds.clip(w, h)
        return drv.tapAt(c.cx, c.cy) || btn.click()
    }

    /** After tapping Send on a share preview: the preview must close and the chat with [name] must be showing. */
    suspend fun confirmPreviewClosed(name: String, wantDigits: String = "", waitMs: Long = 8000, pollMs: Long = 250): SendOutcome {
        var e = 0L
        var goneStreak = 0
        while (e <= waitMs) {
            drv.pause(pollMs); e += pollMs
            val r = drv.root() ?: continue
            val h = size().second
            val gone = ChatVerifier.sendButton(r) == null
            goneStreak = if (gone) goneStreak + 1 else 0
            if (goneStreak >= 2) {
                val header = ChatVerifier.headerTexts(r, h)
                if (ChatVerifier.headerMatches(header, name, wantDigits))
                    return SendOutcome(SendState.SENT, "the preview closed and the chat with $name is showing (the media bubble itself was not read)")
            }
        }
        val still = drv.root()?.let { ChatVerifier.sendButton(it) } != null
        return if (still) SendOutcome(SendState.NOT_SENT, "the share preview is still open with its Send button")
        else SendOutcome(SendState.UNKNOWN, "the preview closed but the chat with $name was not confirmed on screen")
    }
}
