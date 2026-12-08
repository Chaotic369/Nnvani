package com.vani.app.assistant

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone as P
import com.vani.app.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString

class InstalledApp(val packageName: String, val label: String, val icon: Drawable?)
data class DeviceContact(val name: String, val number: String)

class Repo(private val ctx: Context, private val dao: VaniDao) {
    val apps: Flow<List<AppDef>> = dao.apps().map { l -> l.map { AppDef(it.packageName, it.label, it.manual) } }
    val actions: Flow<List<ActionDef>> = dao.actions().map { l -> l.map { it.toDef() } }
    val aliases: Flow<List<ContactAlias>> = dao.aliases().map { l -> l.map { ContactAlias(it.alias, it.contactName, it.number) } }
    val runs = dao.runs()

    /** Every launchable app from PackageManager. Play flavor sees these via <queries>; personal flavor via QUERY_ALL_PACKAGES. */
    @Volatile private var appCache: List<InstalledApp>? = null
    private val pkgReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { appCache = null }   // an app was installed, removed or changed: rebuild on next use
    }
    init {
        runCatching {
            val f = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_CHANGED); addDataScheme("package")
            }
            ctx.applicationContext.registerReceiver(pkgReceiver, f)
        }
    }

    /** Cached: loading the label and icon of every launcher app costs hundreds of ms, so it is done once and refreshed only when packages change. */
    fun installedApps(): List<InstalledApp> {
        appCache?.let { return it }
        val pm = ctx.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val l = pm.queryIntentActivities(i, 0).map {
            InstalledApp(it.activityInfo.packageName, it.loadLabel(pm).toString(), null)   // icons are never read from this list (iconFor loads one on demand); loading all of them cost hundreds of ms on the first command
        }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
        appCache = l
        return l
    }

    /** Icon from PackageManager; falls back to the default activity icon. */
    fun iconFor(pkg: String): Drawable? = runCatching { ctx.packageManager.getApplicationIcon(pkg) }.getOrNull() ?: ctx.packageManager.defaultActivityIcon

    fun isInstalled(pkg: String) = runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)
    fun launchIntent(pkg: String): Intent? = ctx.packageManager.getLaunchIntentForPackage(pkg)

    suspend fun addApp(pkg: String, label: String, manual: Boolean) { dao.putApp(AppRow(pkg.trim(), label.trim().ifBlank { pkg.trim() }, manual)); invalidate() }
    suspend fun removeApp(pkg: String) { dao.delActionsOf(pkg); dao.delApp(pkg); invalidate() }
    suspend fun saveAction(a: ActionDef): Long { val id = dao.putAction(a.toRow()); invalidate(); return id }
    suspend fun deleteAction(id: Long) { dao.delAction(id); invalidate() }
    suspend fun saveAlias(a: ContactAlias) { dao.putAlias(AliasRow(a.alias.lowercase().trim(), a.contactName, a.number)); invalidate() }
    suspend fun deleteAlias(alias: String) { dao.delAlias(alias); invalidate() }
    suspend fun log(title: String, ok: Boolean, detail: String) = dao.putRun(RunRow(at = System.currentTimeMillis(), title = title, ok = ok, detail = detail))
    suspend fun clearRuns() = dao.clearRuns()

    // ---- everyone the phone knows, in memory: the user's saved book first, then the phone's own contacts ----
    @Volatile private var phoneRows: List<DeviceContact>? = null      // the phone's contacts (null = not loaded yet)
    @Volatile private var merged: List<DeviceContact> = emptyList()   // book + phone, what the matcher reads
    @Volatile private var mergedStamp = Long.MIN_VALUE                // book file stamp + phone version the merge was built from
    private val phoneVersion = java.util.concurrent.atomic.AtomicInteger()
    private val loadingPhone = java.util.concurrent.atomic.AtomicBoolean(false)
    private val hasContactsPerm get() = ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    private val bg = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "vani-contacts").apply { isDaemon = true } }

    init {
        // A contact was added or edited: reload the list in the background, the next command already sees it.
        runCatching {
            ctx.applicationContext.contentResolver.registerContentObserver(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, true,
                object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) { phoneVersion.incrementAndGet(); phoneRows = null; reloadPhoneAsync() }
                })
        }
    }

    /** Reads every contact with a number once (best number per contact: primary, then mobile). Off the main thread only. */
    private fun loadPhoneRows(): List<DeviceContact> {
        if (!hasContactsPerm) return emptyList()
        val best = LinkedHashMap<Long, Triple<Int, String, String>>()   // contact id -> (rank, name, number)
        runCatching {
            ctx.contentResolver.query(P.CONTENT_URI, arrayOf(P.CONTACT_ID, P.DISPLAY_NAME, P.NUMBER, P.TYPE, P.IS_SUPER_PRIMARY), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue; val num = c.getString(2) ?: continue
                    val rank = (if (c.getInt(4) != 0) 0 else 2) + (if (c.getInt(3) == P.TYPE_MOBILE) 0 else 1)
                    val id = c.getLong(0)
                    val old = best[id]
                    if (old == null || rank < old.first) best[id] = Triple(rank, name, num)
                }
            }
        }
        return best.values.map { DeviceContact(it.second, it.third) }
    }

    private fun reloadPhoneAsync() {
        if (!hasContactsPerm || !loadingPhone.compareAndSet(false, true)) return
        bg.execute {
            try { val v = phoneVersion.get(); val l = loadPhoneRows(); if (v == phoneVersion.get()) phoneRows = l }
            finally { loadingPhone.set(false) }
        }
    }

    /**
     * Everyone Vani can call by name, from memory (never blocks): the contacts the user taught Vani first, then the phone's own.
     * Right after install or after the permission is granted the phone part fills in a moment later (a background load starts here).
     */
    fun people(): List<DeviceContact> {
        val phone = phoneRows
        if (phone == null) reloadPhoneAsync()
        val stamp = ContactBook.stamp(ctx) * 31 + phoneVersion.get() * 7 + (if (phone == null) 0 else 1)
        if (stamp == mergedStamp) return merged
        val book = ContactBook.load(ctx).contacts.filter { it.number.isNotBlank() }.map { DeviceContact(it.name, it.number) }
        val have = book.map { ContactMatch.norm(it.name) }.toSet()
        merged = book + (phone ?: emptyList()).filter { ContactMatch.norm(it.name) !in have }
        mergedStamp = stamp
        return merged
    }

    /** Same list, loading it first when needed (for callers already on an IO thread). */
    suspend fun peopleNow(): List<DeviceContact> {
        if (phoneRows == null && hasContactsPerm) withContext(Dispatchers.IO) { if (phoneRows == null) { val v = phoneVersion.get(); val l = loadPhoneRows(); if (v == phoneVersion.get()) phoneRows = l } }
        return people()
    }

    // ---- in-memory copy of apps / actions / contact shortcuts, so a voice command never waits for the database ----
    private class Cached(val data: Triple<List<AppDef>, List<ActionDef>, List<ContactAlias>>, val matcher: IntentMatcher)
    @Volatile private var cached: Cached? = null
    private val version = java.util.concurrent.atomic.AtomicInteger()
    /** Called after every write (and safe to call from anywhere): the next command reloads from the database once. */
    fun invalidate() { version.incrementAndGet(); cached = null }

    private suspend fun cache(): Cached {
        cached?.let { return it }
        val v = version.get()
        val d = Triple(dao.appsNow().map { AppDef(it.packageName, it.label, it.manual) }, dao.actionsNow().map { it.toDef() }, dao.aliasesNow().map { ContactAlias(it.alias, it.contactName, it.number) })
        val c = Cached(d, IntentMatcher(d.first, d.second, d.third) { people() })
        if (version.get() == v) cached = c   // a write that happened while loading wins: do not keep the stale copy
        return c
    }

    suspend fun snapshot() = cache().data
    /** The matcher built from the cached snapshot (one object, reused until something is saved). */
    suspend fun matcher(): IntentMatcher = cache().matcher
    /** Same matcher without waiting: null until the first load has finished. */
    fun matcherNow(): IntentMatcher? = cached?.matcher
    /** The saved apps from memory, empty until the first load has finished. */
    fun appsNow(): List<AppDef> = cached?.data?.first ?: emptyList()
    /** The saved actions from memory, empty until the first load has finished. */
    fun actionsNow(): List<ActionDef> = cached?.data?.second ?: emptyList()
    /** Loads the cache ahead of the first command. */
    suspend fun warm() { runCatching { cache() }; runCatching { peopleNow() }; runCatching { withContext(Dispatchers.IO) { InstantControls.warmApps(ctx) } } }

    /** Live contact search. Needs READ_CONTACTS; returns empty if not granted. */
    fun searchContacts(q: String): List<DeviceContact> {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED || q.isBlank()) return emptyList()
        val out = mutableListOf<DeviceContact>()
        ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$q%"),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE LIMIT 20")?.use { c ->
            while (c.moveToNext()) out += DeviceContact(c.getString(0) ?: "", c.getString(1) ?: "")
        }
        return out.distinctBy { it.name to it.number.filter(Char::isDigit) }
    }

    /**
     * Finds [name] in the contacts and returns (display name, full international number digits) for wa.me links.
     * Prefers the number WhatsApp itself stored for the contact; falls back to a phone number saved with a "+" country code.
     */
    fun whatsappNumber(name: String): Pair<String, String>? {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED || name.isBlank()) return null
        ctx.contentResolver.query(ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.DISPLAY_NAME, ContactsContract.Data.DATA1),
            "${ContactsContract.Data.MIMETYPE}=? AND ${ContactsContract.Data.DISPLAY_NAME} LIKE ?",
            arrayOf("vnd.android.cursor.item/vnd.com.whatsapp.profile", "%$name%"), null)?.use { c ->
            while (c.moveToNext()) {
                val digits = (c.getString(1) ?: continue).substringBefore("@").filter(Char::isDigit)
                if (digits.length >= 8) return (c.getString(0) ?: name) to digits
            }
        }
        return searchContacts(name).firstOrNull { it.number.trim().startsWith("+") }?.let { it.name to it.number.filter(Char::isDigit) }
    }

    // ---- versioned JSON export / import ----
    suspend fun exportJson(): String {
        val (a, ac, al) = snapshot()
        val root = AppJson.parseToJsonElement(AppJson.encodeToString(ExportBundle(1, a, ac, al))) as kotlinx.serialization.json.JsonObject
        return kotlinx.serialization.json.JsonObject(root + ("contactBook" to AppJson.encodeToJsonElement(Book.serializer(), ContactBook.load(ctx)))).toString()
    }

    /** @return human summary; throws on unsupported version. */
    suspend fun importJson(text: String): String {
        val root = AppJson.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject
        root["contactBook"]?.let { cb -> runCatching { ContactBook.merge(ctx, AppJson.decodeFromJsonElement(Book.serializer(), cb)) } }
        val b = AppJson.decodeFromString<ExportBundle>(kotlinx.serialization.json.JsonObject(root - "contactBook").toString())
        require(b.version == 1) { "Unsupported export version ${b.version}" }
        b.apps.forEach { addApp(it.packageName, it.label, it.manual) }
        b.actions.forEach { saveAction(it.copy(id = 0)) }
        b.aliases.forEach { saveAlias(it) }
        return "Imported ${b.apps.size} apps, ${b.actions.size} actions, ${b.aliases.size} contact shortcuts"
    }
}
