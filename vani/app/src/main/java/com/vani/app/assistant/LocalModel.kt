package com.vani.app.assistant

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Model files for Local live mode (Silero VAD + sherpa-onnx NeMo Parakeet TDT-CTC 110M): silero_vad.onnx, model.onnx, tokens.txt.
 * They live in files/sherpa/. They can be imported from Settings (file picker) or bundled in app/src/main/assets/sherpa/.
 */
object LocalModel {
    val NAMES = listOf("silero_vad.onnx", "model.onnx", "tokens.txt")

    fun dir(c: Context) = File(c.filesDir, "sherpa").apply { mkdirs() }

    /** Copies bundled files from assets/sherpa into files/sherpa for any file not imported yet. */
    fun ensure(c: Context) {
        val have = dir(c)
        val bundled = runCatching { c.assets.list("sherpa")?.toList() }.getOrNull().orEmpty()
        for (n in bundled) {
            val canon = canonical(n) ?: continue
            val out = File(have, canon)
            if (out.exists() && out.length() > 0) continue
            runCatching { c.assets.open("sherpa/$n").use { i -> out.outputStream().use { o -> i.copyTo(o) } } }
        }
    }

    /** Maps any downloaded file name (e.g. silero_vad.onnx, model.int8.onnx, "tokens (1).txt") to its fixed name. */
        fun canonical(name: String): String? {
            val n = name.lowercase()
            return when {
                n.endsWith(".onnx") && n.contains("vad") -> "silero_vad.onnx"
                n.endsWith(".onnx") && (n.contains("model") || n.contains("parakeet") || n.contains("nemo")) -> "model.onnx"
                n.endsWith(".txt") && n.contains("tokens") -> "tokens.txt"
                else -> null
            }
        }

    fun file(c: Context, canon: String) = File(dir(c), canon)
    /** One imported speech model. kind: ctc (NeMo), transducer (Zipformer / NeMo), whisper, paraformer. [streaming] = online transducer. */
    class Profile(val id: String, val name: String, val kind: String, val streaming: Boolean, val dir: File) {
        fun file(n: String) = File(dir, n)
        fun names(): List<String> = when (kind) {
            "transducer" -> listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")
            "whisper" -> listOf("encoder.onnx", "decoder.onnx", "tokens.txt")
            else -> listOf("model.onnx", "tokens.txt")
        }
    }

    private fun sp(c: Context) = c.getSharedPreferences("vani_local", Context.MODE_PRIVATE)
    fun modelsDir(c: Context) = File(dir(c), "models").apply { mkdirs() }
    fun importStreaming(c: Context): Boolean = sp(c).getBoolean("streaming", false)
    fun setImportStreaming(c: Context, v: Boolean) { sp(c).edit().putBoolean("streaming", v).apply() }
    fun setActive(c: Context, id: String) { sp(c).edit().putString("active", id).apply() }

    private fun readProfile(d: File): Profile? {
        val meta = File(d, "meta.txt"); if (!meta.exists()) return null
        val m = meta.readLines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }.toMap()
        val kind = m["kind"] ?: return null
        return Profile(d.name, m["name"] ?: d.name, kind, m["streaming"] == "true", d)
    }

    /** The bundled / old-style model (model.onnx + tokens.txt in files/sherpa) plus every model imported into files/sherpa/models/<id>/. */
    fun profiles(c: Context): List<Profile> {
        ensure(c)
        val out = ArrayList<Profile>()
        if (file(c, "model.onnx").length() > 0 && file(c, "tokens.txt").length() > 0) out += Profile("default", "Parakeet CTC (bundled / first import)", "ctc", false, dir(c))
        modelsDir(c).listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { d -> readProfile(d)?.let { out += it } }
        return out
    }

    /** The model chosen in Settings, else the first one found. */
    fun active(c: Context): Profile? {
        val all = profiles(c); val id = sp(c).getString("active", null)
        return all.firstOrNull { it.id == id } ?: all.firstOrNull()
    }

    fun present(c: Context): Map<String, Long> {
        val m = LinkedHashMap<String, Long>()
        m["silero_vad.onnx"] = file(c, "silero_vad.onnx").let { if (it.exists()) it.length() else -1L }
        val p = active(c)
        if (p == null) { m["model.onnx"] = -1L; m["tokens.txt"] = -1L }
        else p.names().forEach { n -> m[n] = p.file(n).let { f -> if (f.exists()) f.length() else -1L } }
        return m
    }
    fun ready(c: Context): Boolean { ensure(c); return present(c).values.all { it > 0 } }
    fun missing(c: Context): List<String> { ensure(c); return present(c).filterValues { it <= 0 }.keys.toList() }

    /** Which slot a picked file fills. Names only need to contain vad / encoder / decoder / joiner / tokens; any other .onnx is the single-file model. */
    private fun role(name: String): String? {
        val n = name.lowercase()
        return when {
            n.endsWith(".txt") && n.contains("tokens") -> "tokens.txt"
            !n.endsWith(".onnx") -> null
            n.contains("vad") -> "silero_vad.onnx"
            n.contains("encoder") -> "encoder.onnx"
            n.contains("decoder") -> "decoder.onnx"
            n.contains("joiner") -> "joiner.onnx"
            else -> "model.onnx"
        }
    }

    fun remove(c: Context, id: String) {
        if (id == "default") { file(c, "model.onnx").delete(); file(c, "tokens.txt").delete() }
        else File(modelsDir(c), id.filter { it.isLetterOrDigit() }).deleteRecursively()
    }

    /** Copies the picked files in as ONE new model (the files you pick together belong together). Returns a short message for the toast. */
    suspend fun import(c: Context, uris: List<Uri>): String = withContext(Dispatchers.IO) {
        val streaming = importStreaming(c)
        val id = "m" + System.currentTimeMillis()
        val d = File(modelsDir(c), id).apply { mkdirs() }
        val got = LinkedHashMap<String, Long>(); val skipped = mutableListOf<String>(); val shownAll = mutableListOf<String>(); var vad = false
        for (u in uris) {
            val shown = runCatching {
                c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: u.lastPathSegment.orEmpty()
            shownAll += shown
            val r = role(shown)
            if (r == null) { skipped += shown; continue }
            val dstDir = if (r == "silero_vad.onnx") dir(c) else d
            val tmp = File(dstDir, "$r.part")
            runCatching {
                c.contentResolver.openInputStream(u)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                val dst = File(dstDir, r); dst.delete(); check(tmp.renameTo(dst))
                if (r == "silero_vad.onnx") vad = true else got[r] = dst.length()
            }.onFailure { tmp.delete(); skipped += shown }
        }
        val hint = shownAll.joinToString(" ").lowercase()
        val kind = when {
            "encoder.onnx" in got && "joiner.onnx" in got -> "transducer"
            "encoder.onnx" in got && "decoder.onnx" in got -> "whisper"
            "model.onnx" in got && hint.contains("paraformer") -> "paraformer"
            "model.onnx" in got -> "ctc"
            else -> null
        }
        val vadNote = if (file(c, "silero_vad.onnx").length() > 0) "" else " Still missing silero_vad.onnx."
        val skipNote = if (skipped.isEmpty()) "" else " Skipped: ${skipped.joinToString()}."
        if (kind == null || "tokens.txt" !in got) {
            d.deleteRecursively()
            (if (vad) "Silero VAD saved." else "") +
                (if (got.isEmpty()) "" else " No model added: pick tokens.txt together with encoder + decoder + joiner (Zipformer), encoder + decoder (Whisper) or model.onnx.") + vadNote + skipNote
        } else {
            val isStream = streaming && kind == "transducer"
            val mb = Math.max(1L, got.filterKeys { it != "tokens.txt" }.values.sum() / 1048576L)
            val label = (when (kind) { "transducer" -> "Zipformer"; "whisper" -> "Whisper"; "paraformer" -> "Paraformer"; else -> "CTC" }) + " " + mb + " MB" + if (isStream) " streaming" else ""
            File(d, "meta.txt").writeText("kind=$kind\nstreaming=$isStream\nname=$label\n")
            setActive(c, id)
            "Added $label and selected it." + (if (streaming && !isStream) " Streaming works only with Zipformer (encoder + decoder + joiner), so it was added as non-streaming." else "") + vadNote + skipNote
        }
    }

    fun clear(c: Context) { dir(c).listFiles()?.forEach { it.deleteRecursively() } }
}
