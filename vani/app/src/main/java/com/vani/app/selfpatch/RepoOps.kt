
package com.vani.app.selfpatch

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** GitHub calls behind the Repositories panel. The token stays on the native side and is never handed to the page. */
class RepoOps(private val updater: GitHubUpdater) {

    companion object {
        private val NAME_RE = Regex("[A-Za-z0-9._-]{1,100}")
        private val FULL_RE = Regex("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")

        fun checkName(name: String): String {
            if (!NAME_RE.matches(name) || name == "." || name == "..") throw RuntimeException("Use only letters, digits, . _ - in the name.")
            return name
        }

        fun checkRepo(full: String): String {
            if (!FULL_RE.matches(full) || full.contains("..")) throw RuntimeException("Invalid repository: $full")
            return full
        }

        /** Branch names go into URLs, so refuse anything that could change the request. */
        fun checkBranch(branch: String): String {
            val bad = branch.isBlank() || branch.contains("..") || branch.startsWith("/") || branch.endsWith("/") ||
                branch.any { it.isWhitespace() || it in "~^:?*[\\#%&" }
            if (bad) throw RuntimeException("Invalid branch name.")
            return branch
        }
    }

    private fun call(method: String, path: String, body: JSONObject? = null): String {
        val conn = (URL("https://api.github.com$path").openConnection() as HttpURLConnection).apply {
            // HttpURLConnection on Android accepts PATCH and DELETE directly.
            requestMethod = method
            connectTimeout = 20000
            readTimeout = 60000
            setRequestProperty("Authorization", "Bearer ${updater.token}")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "SelfPatchAPK")
        }
        try {
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = try { JSONObject(text).optString("message") } catch (e: Exception) { text.take(160) }
                throw RuntimeException("HTTP $code: $msg")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun obj(method: String, path: String, body: JSONObject? = null) = JSONObject(call(method, path, body))

    private fun repoJson(r: JSONObject) = JSONObject()
        .put("full", r.getString("full_name"))
        .put("name", r.getString("name"))
        .put("private", r.optBoolean("private"))
        .put("branch", r.optString("default_branch", "main"))

    fun listRepos(): JSONArray {
        val out = JSONArray()
        for (page in 1..5) {
            val arr = JSONArray(call("GET", "/user/repos?per_page=100&sort=updated&page=$page"))
            for (i in 0 until arr.length()) out.put(repoJson(arr.getJSONObject(i)))
            if (arr.length() < 100) break
        }
        return out
    }

    fun repoInfo(full: String): JSONObject = repoJson(obj("GET", "/repos/${checkRepo(full)}"))

    fun createRepo(name: String, isPrivate: Boolean): JSONObject = repoJson(
        obj("POST", "/user/repos", JSONObject().put("name", checkName(name)).put("private", isPrivate).put("auto_init", true))
    )

    fun renameRepo(full: String, name: String): JSONObject =
        repoJson(obj("PATCH", "/repos/${checkRepo(full)}", JSONObject().put("name", checkName(name))))

    fun setPrivate(full: String, isPrivate: Boolean): JSONObject =
        repoJson(obj("PATCH", "/repos/${checkRepo(full)}", JSONObject().put("private", isPrivate)))

    fun deleteRepo(full: String) {
        call("DELETE", "/repos/${checkRepo(full)}")
    }

    private fun headSha(full: String, branch: String): String =
        obj("GET", "/repos/${checkRepo(full)}/git/ref/heads/${checkBranch(branch)}").getJSONObject("object").getString("sha")

    fun branches(full: String): JSONArray {
        val arr = JSONArray(call("GET", "/repos/${checkRepo(full)}/branches?per_page=100"))
        val out = JSONArray()
        for (i in 0 until arr.length()) out.put(arr.getJSONObject(i).getString("name"))
        return out
    }

    fun createBranch(full: String, from: String, name: String) {
        val sha = headSha(full, from)
        call("POST", "/repos/$full/git/refs", JSONObject().put("ref", "refs/heads/${checkBranch(name)}").put("sha", sha))
    }

    fun deleteBranch(full: String, name: String) {
        call("DELETE", "/repos/${checkRepo(full)}/git/refs/heads/${checkBranch(name)}")
    }

    fun paths(full: String, branch: String): Set<String> {
        val tree = obj("GET", "/repos/${checkRepo(full)}/git/trees/${headSha(full, branch)}?recursive=1").getJSONArray("tree")
        val out = HashSet<String>()
        for (i in 0 until tree.length()) out.add(tree.getJSONObject(i).getString("path"))
        return out
    }

    /** One commit for all files. A null value deletes that path. */
    fun commit(full: String, branch: String, files: Map<String, ByteArray?>, message: String): String {
        val base = "/repos/${checkRepo(full)}/git"
        val head = headSha(full, branch)
        val baseTree = obj("GET", "$base/commits/$head").getJSONObject("tree").getString("sha")
        val tree = JSONArray()
        files.forEach { (path, bytes) ->
            val entry = JSONObject().put("path", path).put("mode", "100644").put("type", "blob")
            if (bytes == null) {
                entry.put("sha", JSONObject.NULL)
            } else {
                val blob = obj("POST", "$base/blobs", JSONObject()
                    .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    .put("encoding", "base64"))
                entry.put("sha", blob.getString("sha"))
            }
            tree.put(entry)
        }
        val newTree = obj("POST", "$base/trees", JSONObject().put("base_tree", baseTree).put("tree", tree))
        val newCommit = obj("POST", "$base/commits", JSONObject()
            .put("message", message)
            .put("tree", newTree.getString("sha"))
            .put("parents", JSONArray().put(head)))
        val sha = newCommit.getString("sha")
        call("PATCH", "$base/refs/heads/$branch", JSONObject().put("sha", sha))
        return sha
    }

    fun workflows(full: String): JSONObject {
        val wf = obj("GET", "/repos/${checkRepo(full)}/actions/workflows?per_page=50").getJSONArray("workflows")
        val runs = obj("GET", "/repos/$full/actions/runs?per_page=8").getJSONArray("workflow_runs")
        val w = JSONArray()
        for (i in 0 until wf.length()) {
            val x = wf.getJSONObject(i)
            w.put(JSONObject().put("id", x.getLong("id")).put("name", x.optString("name")))
        }
        val r = JSONArray()
        for (i in 0 until runs.length()) {
            val x = runs.getJSONObject(i)
            val done = x.optString("status") == "completed"
            r.put(JSONObject()
                .put("name", x.optString("name"))
                .put("state", if (done) x.optString("conclusion") else x.optString("status"))
                .put("url", x.optString("html_url")))
        }
        return JSONObject().put("workflows", w).put("runs", r)
    }

    fun runWorkflow(full: String, id: Long, branch: String) {
        call("POST", "/repos/${checkRepo(full)}/actions/workflows/$id/dispatches", JSONObject().put("ref", checkBranch(branch)))
    }

    /** GitHub Pages address of the repo (throws HTTP 404 when Pages is not enabled). */
    fun pagesUrl(full: String): String = obj("GET", "/repos/${checkRepo(full)}/pages").getString("html_url")

    fun enablePages(full: String, branch: String) {
        val source = JSONObject().put("branch", checkBranch(branch)).put("path", "/")
        call("POST", "/repos/${checkRepo(full)}/pages", JSONObject().put("source", source))
    }
}
