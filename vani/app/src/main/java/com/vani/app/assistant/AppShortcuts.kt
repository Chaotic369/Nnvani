package com.vani.app.assistant

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.EditText
import android.widget.Toast
import com.vani.app.VaniApp
import com.vani.app.data.ActionDef
import com.vani.app.data.Step
import com.vani.app.data.StepType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import org.xmlpull.v1.XmlPullParser

object AppShortcuts {
    const val PREFIX = "shortcut:"
    private const val NS = "http://schemas.android.com/apk/res/android"

    fun list(ctx: Context, pkg: String): JsonArray {
        val pm = ctx.packageManager
        val pickers = runCatching { pm.queryIntentActivities(Intent(Intent.ACTION_CREATE_SHORTCUT).setPackage(pkg), 0) }
            .getOrDefault(emptyList())
            .filter { it.activityInfo.exported && it.activityInfo.permission == null }
        val fixed = staticShortcuts(ctx, pkg)
        return buildJsonArray {
            pickers.forEach { r -> addJsonObject { put("label", r.loadLabel(pm).toString()); put("cls", r.activityInfo.name); put("uri", "") } }
            fixed.forEach { s -> addJsonObject { put("label", s.first); put("cls", ""); put("uri", s.second) } }
        }
    }

    private fun staticShortcuts(ctx: Context, pkg: String): List<Pair<String, String>> {
        val pm = ctx.packageManager
        val out = LinkedHashMap<String, String>()
        runCatching {
            val res = pm.getResourcesForApplication(pkg)
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
            for (r in pm.queryIntentActivities(main, PackageManager.GET_META_DATA)) {
                val x = r.activityInfo.loadXmlMetaData(pm, "android.app.shortcuts") ?: continue
                try {
                    var label = ""
                    var on = false
                    var target: Intent? = null
                    var event = x.next()
                    while (event != XmlPullParser.END_DOCUMENT) {
                        if (event == XmlPullParser.START_TAG && x.name == "shortcut") {
                            val id = x.getAttributeResourceValue(NS, "shortcutShortLabel", 0)
                            label = if (id != 0) runCatching { res.getString(id) }.getOrDefault("") else ""
                            on = x.getAttributeBooleanValue(NS, "enabled", true)
                            target = null
                        } else if (event == XmlPullParser.START_TAG && x.name == "intent") {
                            target = Intent.parseIntent(res, x, x)
                        } else if (event == XmlPullParser.END_TAG && x.name == "shortcut") {
                            val i = target
                            if (on && label.isNotBlank() && i != null) {
                                if (i.component == null && i.`package` == null) i.setPackage(pkg)
                                val info = pm.resolveActivity(i, 0)?.activityInfo
                                if (info != null && info.exported && info.packageName != ctx.packageName) out[label] = i.toUri(Intent.URI_INTENT_SCHEME)
                            }
                        }
                        event = x.next()
                    }
                } finally {
                    x.close()
                }
            }
        }
        return out.map { it.key to it.value }
    }

    fun launch(ctx: Context, value: String): Boolean = runCatching {
        val i = Intent.parseUri(value.removePrefix(PREFIX), Intent.URI_INTENT_SCHEME)
        i.selector = null
        val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        i.flags = (i.flags and grants.inv()) or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        if (i.component?.packageName == ctx.packageName || i.`package` == ctx.packageName) false
        else {
            ctx.startActivity(i)
            true
        }
    }.getOrDefault(false)
}

class ShortcutPickActivity : Activity() {
    private var naming = false
    private val pkg: String get() = intent.getStringExtra("pkg").orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            if (savedInstanceState.getBoolean("naming")) finish()
            return
        }
        val cls = intent.getStringExtra("cls").orEmpty()
        if (cls.isEmpty()) {
            askName(intent.getStringExtra("label").orEmpty(), intent.getStringExtra("uri").orEmpty())
        } else {
            runCatching { startActivityForResult(Intent(Intent.ACTION_CREATE_SHORTCUT).setComponent(ComponentName(pkg, cls)), 7) }
                .onFailure { done("That app did not open its shortcut picker.") }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("naming", naming)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 7) return
        if (resultCode != RESULT_OK || data == null) {
            finish()
            return
        }
        @Suppress("DEPRECATION")
        val target = data.getParcelableExtra<Intent>(Intent.EXTRA_SHORTCUT_INTENT)
        if (target == null) {
            done("This app only gives that shortcut to the home screen launcher.")
            return
        }
        askName(data.getStringExtra(Intent.EXTRA_SHORTCUT_NAME).orEmpty(), target.toUri(Intent.URI_INTENT_SCHEME))
    }

    private fun askName(suggested: String, uri: String) {
        naming = true
        val b = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        val input = EditText(b.context).apply { setText(suggested); setSingleLine(); selectAll() }
        b.setTitle("Name this shortcut")
            .setMessage("Say this name, or \"open\" and the name, to run it.")
            .setView(input)
            .setPositiveButton("Save") { _, _ -> save(input.text.toString().trim().ifEmpty { suggested.ifBlank { "Shortcut" } }, uri) }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun save(name: String, uri: String) {
        val app = VaniApp.get(this)
        val p = pkg
        CoroutineScope(Dispatchers.Main).launch {
            val msg = runCatching {
                val (apps, actions, _) = app.repo.snapshot()
                if (apps.none { it.packageName == p }) app.repo.addApp(p, app.repo.installedApps().firstOrNull { it.packageName == p }?.label ?: p, false)
                val same = actions.firstOrNull { it.name.equals(name, true) }
                val old = same?.takeIf { it.steps.singleOrNull()?.value?.startsWith(AppShortcuts.PREFIX) == true }
                val finalName = if (same != null && old == null) "$name shortcut" else name
                app.repo.saveAction(
                    ActionDef(
                        id = old?.id ?: 0, packageName = p, name = finalName,
                        steps = listOf(Step(StepType.LAUNCH, value = AppShortcuts.PREFIX + uri, retries = 0)),
                        phrases = listOf(finalName, "open $finalName"),
                    )
                )
                app.live.refreshCatalog()
                "Saved \"$finalName\""
            }.getOrElse { "Could not save: ${it.message}" }
            done(msg)
        }
    }

    private fun done(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
