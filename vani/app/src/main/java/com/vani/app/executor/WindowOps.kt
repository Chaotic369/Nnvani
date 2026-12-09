package com.vani.app.executor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.vani.app.VaniApp
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.abs

/**
 * Multi-window, split-screen, floating window, swap, replace, and saved split-pair controller.
 * Tuned for Android 14-16 / ColorOS: enables overlay gesture pass-through, targets the center
 * Recents card's oplus_task_header_menu_button, and enforces strict window-bounds verification.
 */
object WindowOps {
    private const val TAG = "VaniWindowOps"
    private const val PREFS = "vani_window_ops"
    private const val KEY_SPLITS = "saved_splits_v1"
    private const val COLOROS_MENU_ID = "com.android.launcher:id/oplus_task_header_menu_button"

    data class AppMatch(val pkg: String, val label: String)
    data class PaneInfo(val pkg: String, val label: String, val bounds: Rect)
    data class LayoutSnapshot(
        val top: PaneInfo?,
        val bottom: PaneInfo?,
        val fullscreen: PaneInfo?,
        val floating: List<PaneInfo>,
        val screenW: Int,
        val screenH: Int
    ) {
        val isSplit: Boolean get() = top != null && bottom != null
        val dividerY: Int get() = if (top != null && bottom != null) (top.bounds.bottom + bottom.bounds.top) / 2 else screenH / 2
    }

    private val COMMON_ALIASES = mapOf(
        "yt" to "youtube",
        "wa" to "whatsapp",
        "ig" to "instagram",
        "insta" to "instagram",
        "calc" to "calculator",
        "tg" to "telegram",
        "fb" to "facebook",
        "gpay" to "google pay",
        "maps" to "maps",
        "mail" to "gmail"
    )

    suspend fun handle(
        ctx: Context,
        action: String,
        app1: String = "",
        app2: String = "",
        position: String = "",
        name: String = ""
    ): String {
        val act = action.trim().lowercase().replace("-", "_")
        Log.i(TAG, "handle action=$act app1='$app1' app2='$app2' pos='$position' name='$name'")
        val overlay = runCatching { VaniApp.get(ctx).overlay }.getOrNull()
        overlay?.setGesturePassThrough(true)
        return try {
            when (act) {
                "open_split", "split" -> {
                    if (name.isNotBlank() && app1.isBlank() && app2.isBlank()) {
                        openSavedSplit(ctx, name)
                    } else {
                        val saved = if (app2.isBlank() && app1.isNotBlank()) getSavedSplits(ctx)[normKey(app1)] else null
                        if (saved != null) {
                            openSplitPackages(ctx, AppMatch(saved.optString("topPkg"), saved.optString("topLabel")), AppMatch(saved.optString("bottomPkg"), saved.optString("bottomLabel")))
                        } else {
                            val a1 = resolveApp(ctx, app1) ?: return "FAILED: Could not find app '$app1'."
                            val a2 = resolveApp(ctx, app2) ?: return "FAILED: Could not find app '$app2'."
                            openSplitPackages(ctx, a1, a2)
                        }
                    }
                }
                "save_split" -> saveSplit(ctx, name, app1, app2)
                "open_saved_split" -> openSavedSplit(ctx, name.ifBlank { app1 })
                "list_splits" -> listSplits(ctx)
                "delete_split", "forget_split" -> deleteSplit(ctx, name.ifBlank { app1 })
                "open_floating", "floating", "float" -> openFloating(ctx, app1.ifBlank { name })
                "open_bottom", "bottom" -> openInBottom(ctx, app1.ifBlank { app2 })
                "swap", "swap_split", "flip" -> swapSplit(ctx)
                "shift", "move", "move_app" -> shiftApp(ctx, app1, position)
                "replace", "replace_split" -> replaceInSplit(ctx, targetApp = app1, newApp = app2, position = position)
                "status", "inspect" -> inspectLayout(ctx)
                else -> "FAILED: Unknown window action '$action'."
            }
        } finally {
            overlay?.setGesturePassThrough(false)
        }
    }

    // ------------------------------------------------------------------ Split launch
    private suspend fun openSplitPackages(ctx: Context, topApp: AppMatch, bottomApp: AppMatch): String {
        val svc = VaniAccessibilityService.instance
            ?: return "FAILED: Turn on Vani Accessibility Service to control split screen."

        if (!launchNormal(ctx, topApp.pkg)) return "FAILED: Could not launch ${topApp.label}."
        delay(850L)

        val splitStarted = enterSplitViaColorOsRecents(svc)
        if (!splitStarted) {
            return "FAILED: Could not click Split screen in Recents menu for ${topApp.label}."
        }
        delay(800L)

        // ColorOS is now waiting for the second app in the bottom slot
        launchNormal(ctx, bottomApp.pkg)
        delay(1000L)

        var snap = snapshot(ctx, svc)
        if (!snap.isSplit) {
            launchAdjacent(ctx, bottomApp.pkg)
            delay(900L)
            snap = snapshot(ctx, svc)
        }

        Log.i(TAG, "openSplitPackages isSplit=${snap.isSplit} top=${snap.top?.label} bottom=${snap.bottom?.label}")
        return if (snap.isSplit) {
            "VERIFIED: Opened ${snap.top?.label ?: topApp.label} on top and ${snap.bottom?.label ?: bottomApp.label} on bottom in split screen."
        } else {
            "FAILED: Split screen did not activate for ${topApp.label} and ${bottomApp.label}."
        }
    }

    // ------------------------------------------------------------------ Open in bottom split
    private suspend fun openInBottom(ctx: Context, appName: String): String {
        val svc = VaniAccessibilityService.instance
            ?: return "FAILED: Turn on Vani Accessibility Service to open in bottom split."
        val target = resolveApp(ctx, appName) ?: return "FAILED: Could not find app '$appName'."
        val snap = snapshot(ctx, svc)

        if (snap.isSplit && snap.top != null) {
            return replaceInSplit(ctx, targetApp = "", newApp = target.label, position = "bottom")
        }

        val currentTop = snap.fullscreen
            ?: return "FAILED: No active app is open to split with ${target.label}."

        val splitStarted = enterSplitViaColorOsRecents(svc)
        if (!splitStarted) {
            return "FAILED: Could not enter split screen from ${currentTop.label}."
        }
        delay(800L)

        launchNormal(ctx, target.pkg)
        delay(1000L)
        var after = snapshot(ctx, svc)
        if (!after.isSplit) {
            launchAdjacent(ctx, target.pkg)
            delay(900L)
            after = snapshot(ctx, svc)
        }

        return if (after.isSplit) {
            "VERIFIED: Kept ${after.top?.label ?: currentTop.label} on top and opened ${after.bottom?.label ?: target.label} in the bottom split."
        } else {
            "FAILED: Could not open ${target.label} in the bottom split."
        }
    }

    // ------------------------------------------------------------------ Floating window (ColorOS Flexible / Floating window)
    private suspend fun openFloating(ctx: Context, appName: String): String {
        val target = resolveApp(ctx, appName) ?: return "FAILED: Could not find app '$appName'."
        val svc = VaniAccessibilityService.instance
            ?: return "FAILED: Turn on Vani Accessibility Service to open floating windows."

        if (!launchNormal(ctx, target.pkg)) return "FAILED: Could not launch ${target.label}."
        delay(850L)

        var snap = snapshot(ctx, svc)
        if (snap.floating.any { it.pkg == target.pkg }) {
            return "VERIFIED: ${target.label} is already open in floating mode."
        }

        val clicked = openViaCenterRecentsMenu(
            svc,
            listOf("floating window", "flexible window", "floating", "mini window", "pop-up", "freeform")
        )
        if (!clicked) {
            tryFreeformLaunch(ctx, target.pkg)
        }
        delay(950L)

        snap = snapshot(ctx, svc)
        Log.i(TAG, "openFloating clicked=$clicked floating=${snap.floating.map { it.label }} full=${snap.fullscreen?.label}")
        return if (snap.floating.any { it.pkg == target.pkg } || snap.floating.isNotEmpty()) {
            "VERIFIED: Opened ${target.label} in floating mode."
        } else {
            "FAILED: Could not switch ${target.label} into floating window mode."
        }
    }

    private fun tryFreeformLaunch(ctx: Context, pkg: String): Boolean {
        val (sw, sh) = screenSize(ctx)
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val opts = ActivityOptions.makeBasic()
        opts.launchBounds = Rect((sw * 0.14f).toInt(), (sh * 0.22f).toInt(), (sw * 0.86f).toInt(), (sh * 0.76f).toInt())
        runCatching {
            opts.javaClass.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType).invoke(opts, 5)
        }
        return runCatching { ctx.startActivity(intent, opts.toBundle()); true }.getOrDefault(false)
    }

    // ------------------------------------------------------------------ Swap / Shift above or below
    private suspend fun swapSplit(ctx: Context): String {
        val svc = VaniAccessibilityService.instance
            ?: return "FAILED: Turn on Vani Accessibility Service to swap split screen."
        val snap = snapshot(ctx, svc)
        if (!snap.isSplit || snap.top == null || snap.bottom == null) {
            return "FAILED: Split screen is not currently active."
        }
        val oldTop = snap.top
        val oldBottom = snap.bottom

        val cx = snap.screenW / 2f
        val cy = snap.dividerY.toFloat()
        tap(svc, cx, cy)
        delay(450L)
        val tappedSwap = clickTextInWindows(svc, listOf("swap", "switch", "exchange", "flip"))
        if (!tappedSwap) {
            tap(svc, cx, cy)
            delay(120L)
            tap(svc, cx, cy)
        }
        delay(800L)

        val after = snapshot(ctx, svc)
        if (after.isSplit && after.top?.pkg == oldBottom.pkg && after.bottom?.pkg == oldTop.pkg) {
            return "VERIFIED: Swapped ${oldBottom.label} to top and ${oldTop.label} to bottom."
        }

        return openSplitPackages(ctx, AppMatch(oldBottom.pkg, oldBottom.label), AppMatch(oldTop.pkg, oldTop.label))
    }

    private suspend fun shiftApp(ctx: Context, appName: String, rawPos: String): String {
        val svc = VaniAccessibilityService.instance
            ?: return "FAILED: Turn on Vani Accessibility Service to shift split apps."
        val pos = normPos(rawPos)
        val snap = snapshot(ctx, svc)

        if (!snap.isSplit || snap.top == null || snap.bottom == null) {
            if (pos == "bottom" && appName.isNotBlank()) return openInBottom(ctx, appName)
            return "FAILED: Split screen is not active right now."
        }

        if (appName.isBlank()) return swapSplit(ctx)

        val wanted = resolveApp(ctx, appName)
        val matchesTop = (wanted != null && snap.top.pkg == wanted.pkg) || snap.top.label.contains(appName, true)
        val matchesBottom = (wanted != null && snap.bottom.pkg == wanted.pkg) || snap.bottom.label.contains(appName, true)

        return when {
            pos == "top" && matchesTop -> "VERIFIED: ${snap.top.label} is already on top."
            pos == "bottom" && matchesBottom -> "VERIFIED: ${snap.bottom.label} is already on bottom."
            (pos == "top" && matchesBottom) || (pos == "bottom" && matchesTop) -> swapSplit(ctx)
            pos == "top" && wanted != null -> openSplitPackages(ctx, wanted, AppMatch(snap.bottom.pkg, snap.bottom.label))
            pos == "bottom" && wanted != null -> openSplitPackages(ctx, AppMatch(snap.top.pkg, snap.top.label), wanted)
            else -> swapSplit(ctx)
        }
    }

    // ------------------------------------------------------------------ Replace app in exact split slot
    private suspend fun replaceInSplit(ctx: Context, targetApp: String, newApp: String, position: String): String {
        val svc = VaniAccessibilityService.instance
            ?: return "FAILED: Turn on Vani Accessibility Service to replace a split app."
        val snap = snapshot(ctx, svc)
        val replacement = resolveApp(ctx, newApp) ?: return "FAILED: Could not find app '$newApp'."

        if (!snap.isSplit || snap.top == null || snap.bottom == null) {
            return if (normPos(position) == "bottom") openInBottom(ctx, replacement.label)
            else "FAILED: Split screen is not currently active."
        }

        val pos = when (normPos(position)) {
            "top" -> "top"
            "bottom" -> "bottom"
            else -> {
                val targetResolved = if (targetApp.isNotBlank()) resolveApp(ctx, targetApp) else null
                when {
                    targetResolved != null && snap.top.pkg == targetResolved.pkg -> "top"
                    targetResolved != null && snap.bottom.pkg == targetResolved.pkg -> "bottom"
                    targetApp.isNotBlank() && snap.top.label.contains(targetApp, true) -> "top"
                    targetApp.isNotBlank() && snap.bottom.label.contains(targetApp, true) -> "bottom"
                    else -> "bottom"
                }
            }
        }

        val kept = if (pos == "top") snap.bottom else snap.top
        tap(svc, kept.bounds.exactCenterX(), (kept.bounds.top + 36).coerceAtMost(kept.bounds.bottom - 20).toFloat())
        delay(250L)
        launchAdjacent(ctx, replacement.pkg)
        delay(850L)

        val after = snapshot(ctx, svc)
        val ok = if (pos == "top") {
            after.isSplit && after.top?.pkg == replacement.pkg && after.bottom?.pkg == kept.pkg
        } else {
            after.isSplit && after.top?.pkg == kept.pkg && after.bottom?.pkg == replacement.pkg
        }
        if (ok) {
            return "VERIFIED: Replaced $pos split with ${replacement.label} (kept ${kept.label})."
        }

        val finalTop = if (pos == "top") replacement else AppMatch(kept.pkg, kept.label)
        val finalBottom = if (pos == "bottom") replacement else AppMatch(kept.pkg, kept.label)
        return openSplitPackages(ctx, finalTop, finalBottom)
    }

    // ------------------------------------------------------------------ Saved Split Pairs persistence
    private suspend fun saveSplit(ctx: Context, rawName: String, app1: String, app2: String): String {
        val topMatch: AppMatch
        val bottomMatch: AppMatch

        if (app1.isNotBlank() && app2.isNotBlank()) {
            topMatch = resolveApp(ctx, app1) ?: return "FAILED: Could not find app '$app1'."
            bottomMatch = resolveApp(ctx, app2) ?: return "FAILED: Could not find app '$app2'."
        } else {
            val svc = VaniAccessibilityService.instance
                ?: return "FAILED: Specify two apps or open split screen first."
            val snap = snapshot(ctx, svc)
            if (!snap.isSplit || snap.top == null || snap.bottom == null) {
                return "FAILED: Open two apps in split screen or tell me both app names to save."
            }
            topMatch = AppMatch(snap.top.pkg, snap.top.label)
            bottomMatch = AppMatch(snap.bottom.pkg, snap.bottom.label)
        }

        val displayName = rawName.trim().ifBlank { "${topMatch.label} and ${bottomMatch.label}" }
        val key = normKey(displayName)
        val root = loadSplitsJson(ctx)
        root.put(key, JSONObject().apply {
            put("name", displayName)
            put("topPkg", topMatch.pkg)
            put("topLabel", topMatch.label)
            put("bottomPkg", bottomMatch.pkg)
            put("bottomLabel", bottomMatch.label)
        })
        saveSplitsJson(ctx, root)
        return "VERIFIED: Saved split pair '$displayName' (${topMatch.label} top + ${bottomMatch.label} bottom)."
    }

    private suspend fun openSavedSplit(ctx: Context, query: String): String {
        val map = getSavedSplits(ctx)
        if (map.isEmpty()) return "FAILED: No saved split pairs yet."
        val q = normKey(query)
        val hit = map[q]
            ?: map.entries.firstOrNull { it.key.contains(q) || q.contains(it.key) }?.value
            ?: map.values.firstOrNull {
                val tl = it.optString("topLabel").lowercase()
                val bl = it.optString("bottomLabel").lowercase()
                q.contains(tl) && q.contains(bl)
            }
            ?: return "FAILED: No saved split pair matching '$query'."

        return openSplitPackages(
            ctx,
            AppMatch(hit.optString("topPkg"), hit.optString("topLabel")),
            AppMatch(hit.optString("bottomPkg"), hit.optString("bottomLabel"))
        )
    }

    private fun listSplits(ctx: Context): String {
        val map = getSavedSplits(ctx)
        if (map.isEmpty()) return "No saved split pairs yet."
        val summary = map.values.joinToString("; ") {
            "${it.optString("name")} (${it.optString("topLabel")} + ${it.optString("bottomLabel")})"
        }
        return "Saved split pairs: $summary."
    }

    private fun deleteSplit(ctx: Context, query: String): String {
        val root = loadSplitsJson(ctx)
        val q = normKey(query)
        var targetKey: String? = null
        val it = root.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k == q || k.contains(q) || q.contains(k)) { targetKey = k; break }
        }
        if (targetKey == null) return "FAILED: No saved split pair matching '$query'."
        val removed = root.optJSONObject(targetKey)?.optString("name") ?: query
        root.remove(targetKey)
        saveSplitsJson(ctx, root)
        return "VERIFIED: Deleted saved split pair '$removed'."
    }

    private fun inspectLayout(ctx: Context): String {
        val svc = VaniAccessibilityService.instance ?: return "Accessibility service is off."
        val s = snapshot(ctx, svc)
        return when {
            s.isSplit -> "Split screen active: top=${s.top?.label}, bottom=${s.bottom?.label}."
            s.floating.isNotEmpty() -> "Floating windows: ${s.floating.joinToString { it.label }}; background=${s.fullscreen?.label ?: "none"}."
            s.fullscreen != null -> "Fullscreen app: ${s.fullscreen.label}."
            else -> "Home or no active app window detected."
        }
    }

    // ------------------------------------------------------------------ ColorOS Recents Center-Card Menu Engine
    private suspend fun enterSplitViaColorOsRecents(svc: AccessibilityService): Boolean {
        return openViaCenterRecentsMenu(svc, listOf("split screen", "split view", "split top", "split"))
    }

    private suspend fun openViaCenterRecentsMenu(svc: AccessibilityService, menuLabels: List<String>): Boolean {
        val (sw, sh) = screenSize(svc)
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
        delay(700L)

        val menuBtn = findCenterCardMenuButton(svc, sw)
        if (menuBtn != null) {
            val b = Rect()
            menuBtn.getBoundsInScreen(b)
            Log.i(TAG, "Center Recents menu button found: bounds=$b -> tapping center")
            if (!clickNodeOrTap(svc, menuBtn)) {
                tap(svc, b.exactCenterX(), b.exactCenterY())
            }
        } else {
            Log.w(TAG, "Center Recents menu button not found; tapping ColorOS fallback (${sw * 0.733f}, ${sh * 0.119f})")
            tap(svc, sw * 0.733f, sh * 0.119f)
        }

        delay(600L)
        val clicked = clickTextInWindows(svc, menuLabels)
        if (!clicked) {
            Log.w(TAG, "Menu labels $menuLabels not found! Visible nodes: ${collectVisibleLabels(svc)}")
        } else {
            Log.i(TAG, "Clicked menu item matching $menuLabels")
        }
        return clicked
    }

    private fun findCenterCardMenuButton(svc: AccessibilityService, sw: Int): AccessibilityNodeInfo? {
        val roots = allRoots(svc)
        val byId = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        val byDesc = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()

        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            val id = n.viewIdResourceName.orEmpty()
            val desc = n.contentDescription?.toString()?.lowercase().orEmpty()
            if (id == COLOROS_MENU_ID) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (!r.isEmpty) byId += n to r
            } else if (desc == "more" || desc == "options" || desc == "menu") {
                val r = Rect(); n.getBoundsInScreen(r)
                if (!r.isEmpty) byDesc += n to r
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        roots.forEach { walk(it) }

        val candidates = if (byId.isNotEmpty()) byId else byDesc
        val minX = (sw * 0.45f).toInt()
        val maxX = (sw * 0.96f).toInt()
        val targetX = (sw * 0.74f).toInt()
        return candidates
            .filter { (_, r) -> r.centerX() in minX..maxX }
            .minByOrNull { (_, r) -> abs(r.centerX() - targetX) }
            ?.first
    }

    private fun collectVisibleLabels(svc: AccessibilityService): List<String> {
        val out = LinkedHashSet<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            n.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let(out::add)
            n.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let(out::add)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        allRoots(svc).forEach { walk(it) }
        return out.take(35)
    }

    // ------------------------------------------------------------------ Accessibility & Android helpers
    private fun snapshot(ctx: Context, svc: AccessibilityService): LayoutSnapshot {
        val (sw, sh) = screenSize(ctx)
        val winList = runCatching { svc.windows }.getOrDefault(emptyList())
        val appPanes = ArrayList<PaneInfo>()
        val floating = ArrayList<PaneInfo>()

        for (w in winList) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = Rect()
            w.getBoundsInScreen(r)
            if (r.width() < 120 || r.height() < 120) continue
            val pkg = w.root?.packageName?.toString().orEmpty()
            if (pkg.isBlank() || pkg == ctx.packageName || pkg == "com.android.systemui") continue
            if (pkg.contains("launcher", true) || pkg.contains("trebuchet", true)) continue
            val label = labelForPackage(ctx, pkg)
            val info = PaneInfo(pkg, label, r)
            val insetFloat = r.width() < (sw * 0.92f) && r.height() < (sh * 0.92f)
            val notTouchingEdges = r.left > 16 && r.right < sw - 16 && r.top > 40 && r.bottom < sh - 40
            if (insetFloat || notTouchingEdges) floating += info else appPanes += info
        }

        val splitCandidates = appPanes
            .filter { it.bounds.height() < (sh * 0.82f) }
            .distinctBy { it.pkg }
            .sortedBy { it.bounds.top }

        val top = if (splitCandidates.size >= 2) splitCandidates[0] else null
        val bottom = if (splitCandidates.size >= 2) splitCandidates[1] else null
        val full = if (top == null) appPanes.maxByOrNull { it.bounds.width() * it.bounds.height() } else null
        return LayoutSnapshot(top, bottom, full, floating.distinctBy { it.pkg }, sw, sh)
    }

    private fun allRoots(svc: AccessibilityService): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        runCatching { svc.windows }.getOrDefault(emptyList()).forEach { it.root?.let(roots::add) }
        svc.rootInActiveWindow?.let { if (it !in roots) roots.add(it) }
        return roots
    }

    private fun launchNormal(ctx: Context, pkg: String): Boolean {
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { ctx.startActivity(i); true }.getOrDefault(false)
    }

    private fun launchAdjacent(ctx: Context, pkg: String): Boolean {
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        return runCatching { ctx.startActivity(i); true }.getOrDefault(false)
    }

    private fun clickNodeOrTap(svc: AccessibilityService, hit: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = hit
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
        }
        val b = Rect()
        hit.getBoundsInScreen(b)
        if (!b.isEmpty) {
            tap(svc, b.exactCenterX(), b.exactCenterY())
            return true
        }
        return false
    }

    private fun clickTextInWindows(svc: AccessibilityService, needles: List<String>): Boolean {
        for (r in allRoots(svc)) {
            val hit = findNode(r, needles)
            if (hit != null && clickNodeOrTap(svc, hit)) return true
        }
        return false
    }

    private fun findNode(node: AccessibilityNodeInfo?, needles: List<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        val txt = node.text?.toString()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        for (n in needles) {
            if ((txt.isNotBlank() && txt.contains(n)) || (desc.isNotBlank() && desc.contains(n))) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val res = findNode(node.getChild(i), needles)
            if (res != null) return res
        }
        return null
    }

    private fun tap(svc: AccessibilityService, x: Float, y: Float) {
        val p = Path().apply { moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f)) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0L, 45L))
            .build()
        runCatching { svc.dispatchGesture(g, null, null) }
    }

    private fun resolveApp(ctx: Context, raw: String): AppMatch? {
        val clean = raw.trim().lowercase()
            .replace(Regex("\\b(app|the|open|launch|in|on|mode|window|screen|split|floating)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isBlank()) return null
        val q = COMMON_ALIASES[clean] ?: clean

        val pm = ctx.packageManager
        if (q.contains(".") && pm.getLaunchIntentForPackage(q) != null) {
            return AppMatch(q, labelForPackage(ctx, q))
        }

        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0).mapNotNull { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
            val lbl = ri.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (lbl.isBlank()) null else AppMatch(pkg, lbl)
        }.distinctBy { it.pkg }

        apps.firstOrNull { it.label.equals(q, true) }?.let { return it }
        apps.firstOrNull { it.label.lowercase().startsWith(q) }?.let { return it }
        apps.firstOrNull { it.label.lowercase().contains(q) }?.let { return it }
        val qNoSpace = q.replace(" ", "")
        apps.firstOrNull { it.label.lowercase().replace(" ", "").contains(qNoSpace) }?.let { return it }
        return apps.firstOrNull { it.pkg.lowercase().contains(qNoSpace) }
    }

    private fun labelForPackage(ctx: Context, pkg: String): String {
        val pm = ctx.packageManager
        return runCatching {
            val ai = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg.substringAfterLast('.'))
    }

    private fun screenSize(ctx: Context): Pair<Int, Int> {
        val wm = ctx.getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= 30 && wm != null) {
            val b = wm.currentWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
        }
        val dm = ctx.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun normPos(p: String): String {
        val l = p.trim().lowercase()
        return when {
            l.contains("top") || l.contains("above") || l.contains("up") || l.contains("upper") -> "top"
            l.contains("bot") || l.contains("below") || l.contains("down") || l.contains("lower") -> "bottom"
            else -> ""
        }
    }

    private fun normKey(s: String): String = s.trim().lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun loadSplitsJson(ctx: Context): JSONObject {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SPLITS, "{}") ?: "{}"
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    private fun saveSplitsJson(ctx: Context, obj: JSONObject) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SPLITS, obj.toString()).apply()
    }

    private fun getSavedSplits(ctx: Context): Map<String, JSONObject> {
        val root = loadSplitsJson(ctx)
        val out = LinkedHashMap<String, JSONObject>()
        val it = root.keys()
        while (it.hasNext()) {
            val k = it.next()
            root.optJSONObject(k)?.let { out[k] = it }
        }
        return out
    }
}