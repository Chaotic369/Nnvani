package com.vani.app.assistant

import android.content.Context
import com.vani.app.VaniApp
import com.vani.app.data.*
import com.vani.app.executor.ScreenDriver
import com.vani.app.executor.StepEvent
import com.vani.app.executor.StepExecutor
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Run statistics for a skill Live mode has learned. The steps themselves live in the normal `actions` table. */
@Serializable
data class SkillMeta(
    val actionId: Long, val name: String, val learnedAt: Long, val version: Int = 1,
    val runs: Int = 0, val ok: Int = 0, val lastRun: Long = 0, val avgMs: Long = 0, val lastError: String = "",
)

object SkillStore {
    private val lock = Any()
    private fun file(c: Context) = java.io.File(c.filesDir, "live_skills.json")
    fun load(c: Context): List<SkillMeta> = synchronized(lock) { runCatching { AppJson.decodeFromString<List<SkillMeta>>(file(c).readText()) }.getOrDefault(emptyList()) }
    private fun write(c: Context, l: List<SkillMeta>) { runCatching { file(c).writeText(AppJson.encodeToString(l)) } }
    fun learned(c: Context, id: Long, name: String) = synchronized(lock) {
        val all = load(c); val old = all.firstOrNull { it.actionId == id }
        write(c, all.filter { it.actionId != id } + (old?.copy(name = name, version = old.version + 1, lastError = "") ?: SkillMeta(id, name, System.currentTimeMillis())))
    }
    fun ran(c: Context, id: Long, ok: Boolean, ms: Long, err: String) = synchronized(lock) {
        val all = load(c); val m = all.firstOrNull { it.actionId == id } ?: return@synchronized
        val runs = m.runs + 1
        write(c, all.filter { it.actionId != id } + m.copy(runs = runs, ok = m.ok + if (ok) 1 else 0, lastRun = System.currentTimeMillis(),
            avgMs = if (ok) (m.avgMs * (m.ok) + ms) / (m.ok + 1) else m.avgMs, lastError = if (ok) "" else err.take(160)))
    }
    fun forget(c: Context, id: Long) = synchronized(lock) { write(c, load(c).filter { it.actionId != id }) }
}

/** How often the model solved each sentence (kept on disk so "twice" also counts across sessions). */
object RepeatStore {
    private val lock = Any()
    private fun file(c: Context) = java.io.File(c.filesDir, "live_repeats.json")
    fun bump(c: Context, key: String): Int = synchronized(lock) {
        val counter = RepeatCounter(runCatching { AppJson.decodeFromString<Map<String, Int>>(file(c).readText()) }.getOrDefault(emptyMap()))
        val n = counter.bump(key)
        runCatching { file(c).writeText(AppJson.encodeToString(counter.snapshot())) }
        n
    }
}

object SkillCompiler {
    private val launcherLike = Regex("launcher|systemui|home", RegexOption.IGNORE_CASE)
    private val metaTalk = Regex("\\b(okay|ok|save|skill|listen|teach|remember)\\b", RegexOption.IGNORE_CASE)
    private val dynamicExpect = Regex("(\\u20B9|rs\\.?\\s*\\d|\\d{1,2}:\\d{2}|\\d{1,2}[/-]\\d{1,2}|safevalue|confirmation\\.)", RegexOption.IGNORE_CASE)
    private val tapTypes = setOf(StepType.TAP, StepType.LONG_PRESS)
    private val idleTypes = setOf(StepType.SCROLL, StepType.SWIPE, StepType.WAIT, StepType.WAIT_UNTIL)
    private fun isBack(s: Step) = s.type == StepType.BACK || (s.type == StepType.GLOBAL && s.value.equals("back", true))

    /** Removes wrong turns, noisy expects, duplicate taps, and meta-talk searches so Local replay is crisp and deterministic. */
    fun compact(raw: List<Step>, startPkg: String?): List<Step> {
        val out = ArrayList<Step>()
        for (s in raw) {
            if (s.type == StepType.WEB_SEARCH && metaTalk.containsMatchIn(s.value.orEmpty())) continue
            if (isBack(s)) {
                var i = out.lastIndex
                while (i >= 0 && out[i].type in idleTypes) i--
                if (i >= 0 && out[i].type in tapTypes) { while (out.lastIndex >= i) out.removeAt(out.lastIndex); continue }
            }
            val cleanedExpect = s.expect?.trim()?.takeIf { it.isNotEmpty() && it.length <= 36 && !dynamicExpect.containsMatchIn(it) }
            val normalizedTimeout = when (s.type) {
                StepType.OPEN_URL, StepType.LAUNCH -> maxOf(s.timeoutMs, 8000L)
                StepType.TAP, StepType.SET_TEXT -> maxOf(s.timeoutMs, 4500L)
                else -> s.timeoutMs
            }
            val cleanStep = if (s.type == StepType.TAP && s.target != null) {
                val lbl = (s.target.text ?: s.target.contentDesc).orEmpty().lowercase()
                if (lbl.contains("safevalue") || lbl.startsWith("confirmation")) {
                    s.copy(
                        target = s.target.copy(viewId = null, text = "English", contentDesc = null, relX = null, relY = null, nth = null),
                        expect = null,
                        timeoutMs = normalizedTimeout,
                    )
                } else s.copy(expect = cleanedExpect, timeoutMs = normalizedTimeout)
            } else s.copy(expect = cleanedExpect, timeoutMs = normalizedTimeout)

            val last = out.lastOrNull()
            if (cleanStep.type == StepType.LAUNCH && last?.type == StepType.LAUNCH && last.value == cleanStep.value) continue
            if ((cleanStep.type == StepType.OPEN_URL || cleanStep.type == StepType.WEB_SEARCH) && last?.type == cleanStep.type && last.value == cleanStep.value) continue
            if (cleanStep.type == StepType.TAP && last?.type == StepType.TAP && last.target == cleanStep.target) continue
            if (cleanStep.type == StepType.SET_TEXT && last?.type == StepType.SET_TEXT && last.target == cleanStep.target && !cleanStep.mode.equals("append", true)) {
                out[out.lastIndex] = cleanStep; continue
            }
            out += cleanStep
        }
        while (out.size > 1 && out.last().type == StepType.GLOBAL && out.last().value?.lowercase() in setOf("home", "recents")) {
            out.removeAt(out.lastIndex)
        }
        if (out.firstOrNull()?.type != StepType.LAUNCH && !startPkg.isNullOrBlank() && !launcherLike.containsMatchIn(startPkg))
            out.add(0, Step(StepType.LAUNCH, value = startPkg, timeoutMs = 8000, retries = 0))
        return out
    }

    /** Replaces the literal values used in this run by {name} placeholders, so the skill works for other inputs. */
    fun templatize(steps: List<Step>, vars: Map<String, String>): List<Step> {
        val pairs = vars.filter { it.key.isNotBlank() && it.value.isNotBlank() }.entries.sortedByDescending { it.value.length }
        fun sub(s: String?): String? {
            var t = s ?: return null
            for ((k, v) in pairs) {
                val name = "{${k.trim()}}"
                t = if (v.length < 3) { if (t.equals(v, ignoreCase = true)) name else t }
                else Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(v) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE).replace(t) { name }
            }
            return t
        }
        return steps.map { st ->
            st.copy(value = if (st.type == StepType.LAUNCH) st.value else sub(st.value), expect = sub(st.expect),
                target = st.target?.let { t ->
                    val text = sub(t.text); val desc = sub(t.contentDesc)
                    // once the label is an input, the place number counted for this run's label no longer means anything
                    t.copy(text = text, contentDesc = desc, nth = if (text != t.text || desc != t.contentDesc) null else t.nth)
                })
        }
    }
}

class SkillRun(val ok: Boolean, val note: String, val failedStep: Int = -1, val ms: Long = 0)

/** Saves what Live mode just did as a reusable action, finds it again by name or phrase, and replays it locally. */
class SkillEngine(private val app: VaniApp) {
    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}{} ]"), " ").replace(Regex("\\s+"), " ").trim()

    @Volatile private var lastSavedId = 0L

    private fun draftName(r: TaskRecord): String {
        val time = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()).format(java.util.Date(r.startedAt.takeIf { it > 0 } ?: System.currentTimeMillis()))
        val base = r.goal.trim().take(32).ifBlank { r.pkg?.substringAfterLast('.')?.replaceFirstChar { it.uppercase() }?.let { "$it task" } ?: "Task" }
        return "$base ($time)"
    }

    /** Saves the task right away. An empty name saves a draft; the model then asks the user for a name and calls rename(). */
    suspend fun save(name: String, phrases: List<String>, vars: Map<String, String>, trace: SkillTrace): String {
        val rec = trace.recall() ?: return "Nothing to save: no successful screen actions have been recorded yet."
        val draft = name.isBlank()
        val clean = if (draft) draftName(rec) else name.trim()
        val steps = SkillCompiler.templatize(SkillCompiler.compact(rec.steps, rec.pkg), vars)
        if (steps.isEmpty()) return "Nothing to save: no successful screen actions were recorded for this task."
        if (steps.all { it.type == StepType.LAUNCH || it.type == StepType.WEB_SEARCH }) return "Nothing to save: no real taps or inputs were recorded yet. Perform the steps on screen first, then save."
        val pkg = steps.firstOrNull { it.type == StepType.LAUNCH }?.value ?: rec.pkg ?: "android"
        val (apps, actions, _) = app.repo.snapshot()
        if (apps.none { it.packageName == pkg } && app.repo.isInstalled(pkg))
            app.repo.addApp(pkg, app.repo.installedApps().firstOrNull { it.packageName == pkg }?.label ?: pkg, false)
        val existing = actions.firstOrNull { norm(it.name) == norm(clean) }
        val ph = (phrases + if (draft) emptyList() else listOf(clean)).map { it.trim() }.filter { it.isNotEmpty() }
        val id = app.repo.saveAction(ActionDef(id = existing?.id ?: 0, packageName = existing?.packageName ?: pkg, name = clean, steps = steps,
            phrases = ((existing?.phrases.orEmpty()) + ph).distinctBy { norm(it) }))
        SkillStore.learned(app, id, clean)
        lastSavedId = id
        app.live.refreshCatalog()
        val contact = rec.contact.ifBlank { vars.entries.firstOrNull { k -> listOf("contact", "name", "person", "to").any { k.key.contains(it, true) } }?.value.orEmpty() }
        trace.markSaved(rec, clean, id, contact)
        trace.clear()
        val vs = InputTemplate.variablesIn(steps)
        val info = "${steps.size} steps" + (if (vs.isNotEmpty()) "; inputs: ${vs.joinToString()}" else "")
        return if (draft) "Saved right away as \"$clean\" ($info). Now ask the user out loud what to call this action, then call rename_skill with the name they say."
        else (if (existing != null) "Updated" else "Saved") + " skill \"$clean\" ($info). Next time call run_skill and it runs instantly without looking at the screen."
    }

    /**
     * Local mode, after the model solved [sentence]: the second time the same sentence works with real screen steps it is saved as a skill
     * named and phrased exactly like the sentence, so the next time the matcher replays it with no model call (and no screen read).
     * Returns a line for the log when something was saved.
     */
    suspend fun learnRepeat(sentence: String, trace: SkillTrace): String? {
        val rec = trace.current() ?: return null
        val steps = SkillCompiler.compact(rec.steps, rec.pkg)
        if (!RepeatPolicy.eligible(sentence, steps)) return null
        val n = RepeatStore.bump(app, RepeatPolicy.key(sentence))
        if (n < RepeatPolicy.AFTER) return null
        val r = save(sentence.trim(), listOf(sentence.trim()), emptyMap(), trace)
        if (!(r.startsWith("Saved") || r.startsWith("Updated"))) return null
        return "Learned \"${sentence.trim().take(60)}\": it now runs with no model call."
    }

    /** Gives a saved action (empty name = the one saved last) the name the user just said. */
    suspend fun rename(oldName: String, newName: String): String {
        val n = newName.trim()
        if (n.isEmpty()) return "rename_skill needs the new name."
        val (_, actions, _) = app.repo.snapshot()
        val target = (if (oldName.isBlank()) {
            val id = lastSavedId.takeIf { it != 0L } ?: TaskJournal.load(app).filter { it.actionId != 0L }.maxByOrNull { maxOf(it.endedAt, it.startedAt) }?.actionId
            actions.firstOrNull { it.id == id }
        } else find(oldName)) ?: return "No saved action to rename. Save one first."
        if (actions.any { it.id != target.id && norm(it.name) == norm(n) }) return "An action named \"$n\" already exists. Ask for a different name."
        val phrases = (target.phrases.filter { norm(it) != norm(target.name) } + n).distinctBy { norm(it) }
        app.repo.saveAction(target.copy(name = n, phrases = phrases))
        SkillStore.learned(app, target.id, n)
        TaskJournal.rename(app, target.id, n)
        lastSavedId = target.id
        app.live.refreshCatalog()
        return "Saved as \"$n\". You can now say \"$n\" any time."
    }

    /** A task from the journal (newest, or the one matching [q]) that has not been turned into an action. */
    fun recentTask(q: String): TaskRecord? = if (q.isBlank()) TaskJournal.load(app).firstOrNull { it.steps.isNotEmpty() } else TaskJournal.find(app, q)

    suspend fun catalog(): String {
        val (_, actions, _) = app.repo.snapshot()
        val meta = SkillStore.load(app).associateBy { it.actionId }
        val usable = actions.filter { it.isDefined }.sortedByDescending { meta[it.id]?.lastRun ?: 0 }.take(60)
        if (usable.isEmpty()) return ""
        return usable.joinToString("\n") { a ->
            val m = meta[a.id]
            "- ${a.name}" + (if (a.inputs.isNotEmpty()) " (inputs: ${a.inputs.joinToString()})" else "") +
                (a.phrases.filter { norm(it) != norm(a.name) }.take(3).takeIf { it.isNotEmpty() }?.let { " | also: " + it.joinToString(" / ") } ?: "") +
                (if (a.risky) " [asks confirmation]" else "") + (m?.takeIf { it.runs > 0 }?.let { " [${it.ok}/${it.runs} ok]" } ?: "")
        }
    }

    suspend fun find(q: String): ActionDef? {
        val (apps, actions, aliases) = app.repo.snapshot()
        val n = norm(q)
        actions.firstOrNull { norm(it.name) == n }?.let { return it }
        actions.firstOrNull { a -> a.phrases.any { norm(it) == n } }?.let { return it }
        (IntentMatcher(apps, actions, aliases).match(q) as? LocalIntent.RunAction)?.let { return it.action }
        return actions.firstOrNull { norm(it.name).contains(n) || n.contains(norm(it.name)) && norm(it.name).length > 3 }
    }

    suspend fun run(a: ActionDef, inputs: Map<String, String>, driver: ScreenDriver, onStep: (String) -> Unit): SkillRun {
        val t0 = System.currentTimeMillis()
        var failed = -1
        val boundSteps = com.vani.app.executor.IntentBypass.bind(app, a.steps, a.packageName)
        val total = boundSteps.size
        val healedTargets = java.util.concurrent.ConcurrentHashMap<Int, com.vani.app.data.Target>()
        val ex = StepExecutor(
            driver = driver,
            pollMs = 60,
            settleStableMs = 180,
            failOnNoEffect = true,
            secretProvider = { app.settings.savedPassword() },
            softExpect = true,
            onHealed = { stepIdx, healed -> healedTargets[stepIdx] = healed },
        )
        val err = ex.run(boundSteps, inputs) { e ->
            when (e) {
                is StepEvent.Started -> onStep("\u25B6 ${a.name} ${e.index + 1}/$total")
                is StepEvent.Failed -> failed = e.index
                else -> {}
            }
        }
        val ms = System.currentTimeMillis() - t0
        if (err == null && healedTargets.isNotEmpty() && boundSteps.size == a.steps.size) {
            runCatching {
                val updatedSteps = a.steps.mapIndexed { i, st ->
                    val h = healedTargets[i]
                    val hasTemplate = (st.target?.text?.contains('{') == true) || (st.target?.contentDesc?.contains('{') == true)
                    if (h != null && !hasTemplate) st.copy(target = h) else st
                }
                if (updatedSteps != a.steps) app.repo.saveAction(a.copy(steps = updatedSteps))
            }
        }
        SkillStore.ran(app, a.id, err == null, ms, err ?: "")
        return if (err == null) SkillRun(true, "Skill \"${a.name}\" finished in ${ms} ms.", ms = ms) else SkillRun(false, err, failed, ms)
    }
}