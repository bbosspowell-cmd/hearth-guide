package com.hearth.files

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File

/** One line in any list. Every screen is made of these. */
class Row(val key: String, val icon: Int, val title: String, val sub: String = "", val right: String = "", val node: Node? = null,
          val bar: Float = -1f, val picture: Drawable? = null, val menu: (() -> Unit)? = null, val click: () -> Unit)

sealed class Place(val railKey: String) {
    /** [trail] runs from the drive's top folder to the open one. */
    class Folder(key: String, val rootName: String, val trail: List<Node>, val server: Boolean = false) : Place(key)
    class Library(val kind: Kind) : Place("lib${kind.name}")
    class Search(val q: String) : Place("search")
    object Space : Place("space"); object Bin : Place("bin"); object Net : Place("net"); object Cloud : Place("cloud"); object Apps : Place("apps"); object Send : Place("send"); object Gate : Place("")
}

class MainActivity : ComponentActivity() {
    private lateinit var rail: LinearLayout
    private lateinit var railScroll: ScrollView
    private lateinit var title: TextView
    private lateinit var info: TextView
    private lateinit var tools: LinearLayout
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var custom: FrameLayout
    private lateinit var preview: LinearLayout
    private lateinit var pvImage: ImageView
    private lateinit var pvName: TextView
    private lateinit var pvInfo: TextView
    private lateinit var hint: TextView
    private lateinit var toast: TextView
    private lateinit var jobPill: LinearLayout
    private val prefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }

    private var place: Place = Place.Gate
    private val adapter = Rows()
    private var rows = emptyList<Row>()
    private var token = 0
    private var picking = false
    private val picked = LinkedHashMap<String, Node>()
    private var clip: List<Node> = emptyList()
    private var clipMove = false
    private var server: TransferServer? = null
    private var asked = false

    private val media = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            Index.invalidate(); buildRail()
            val f = (place as? Place.Folder)?.trail?.last() as? LocalNode ?: return
            // The open drive was pulled out: go somewhere that still exists.
            if (Drives.rootOf(f.file) == null || !f.file.exists()) openDrive(Drives.all().first(), true)
        }
    }

    // ---- Layout ----

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        rail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(24), dp(12), dp(12)) }
        railScroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(36)); isFocusable = false; addView(rail) }
        jobPill = pill(R.drawable.ic_refresh, "Working", " ", C.raised) { jobMenu() }.apply { visibility = View.GONE }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.rail); addView(railScroll, lp(MATCH, 0, 1f)); addView(jobPill, lp(MATCH, WRAP, l = dp(12), r = dp(12), b = dp(20))) }

        title = text("", 24f, bold = true, lines = 1).apply { ellipsize = android.text.TextUtils.TruncateAt.START }
        info = text("", 13f, C.dim, lines = 1)
        tools = LinearLayout(this)
        list = RecyclerView(this).apply {
            itemAnimator = null; adapter = this@MainActivity.adapter; isFocusable = false; clipToPadding = false
            setPadding(0, 0, 0, dp(40)); setHasFixedSize(true); setItemViewCacheSize(12)
        }
        empty = text("", 16f, C.dim).apply { setPadding(dp(12), dp(24), dp(40), 0) }
        custom = FrameLayout(this)
        hint = text("", 12f, C.dim, lines = 1)
        val middle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(12), 0)
            addView(title, lp(MATCH, WRAP, l = dp(12))); addView(info, lp(MATCH, WRAP, l = dp(12), b = dp(8)))
            addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; addView(tools) }, lp(MATCH, WRAP, b = dp(6)))
            addView(FrameLayout(context).apply { addView(list, MATCH, MATCH); addView(empty, MATCH, WRAP); addView(custom, MATCH, MATCH) }, lp(MATCH, 0, 1f))
            addView(hint, lp(MATCH, WRAP, l = dp(12), t = dp(6), b = dp(18)))
        }
        pvImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; background = round(C.rail, 10); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        pvName = text("", 15f, bold = true, lines = 4); pvInfo = text("", 13f, C.dim).apply { setLineSpacing(dp(3).toFloat(), 1f) }
        preview = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(104), dp(36), dp(24))
            addView(pvImage, lp(MATCH, dp(120), b = dp(14))); addView(pvName, lp(MATCH, WRAP, b = dp(6))); addView(pvInfo)
        }
        toast = text("", 15f, C.onFocus, bold = true, lines = 2).apply { background = round(C.ember, 10); setPadding(dp(18), dp(10), dp(18), dp(10)); visibility = View.GONE }
        setContentView(FrameLayout(this).apply {
            addView(LinearLayout(context).apply { addView(left, lp(dp(212), MATCH)); addView(middle, lp(0, MATCH, 1f)); addView(preview, lp(dp(232), MATCH)) }, MATCH, MATCH)
            addView(toast, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(36), dp(28)) })
        })

        onBackPressedDispatcher.addCallback(this) { back() }
        val f = IntentFilter().apply { listOf(Intent.ACTION_MEDIA_MOUNTED, Intent.ACTION_MEDIA_UNMOUNTED, Intent.ACTION_MEDIA_EJECT, Intent.ACTION_MEDIA_REMOVED, Intent.ACTION_MEDIA_BAD_REMOVAL).forEach { addAction(it) }; addDataScheme("file") }
        registerReceiver(media, f)
        buildRail(); show(Place.Gate, true)
    }

    override fun onStart() {
        super.onStart()
        Jobs.onFinished = { msg, lines, ok ->
            if (ok) toast(msg) else Sheets.message(this, msg, lines.take(8).joinToString("\n") + if (lines.size > 8) "\n…and ${lines.size - 8} more" else "")
            tickJobs(); buildRail(); if (place !is Place.Send) reload()
        }
        tickJobs()
        if (place is Place.Send) reload()
    }
    override fun onResume() {
        super.onResume()
        val ok = allowed()
        if (ok && place is Place.Gate) { Index.invalidate(); buildRail(); openDrive(Drives.all().first(), true) }
        else if (!ok && place !is Place.Gate) show(Place.Gate, true)
        else if (ok && place is Place.Apps) reload()
    }
    override fun onStop() { super.onStop(); Jobs.onFinished = null; stopServer() }
    override fun onDestroy() { super.onDestroy(); unregisterReceiver(media) }

    // ---- Permission ----

    private fun allowed() = (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED && (Build.VERSION.SDK_INT < 29 || Environment.isExternalStorageLegacy())) ||
        (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager())

    private fun askPermission() {
        if (!asked) { asked = true; return requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1) }
        // Turned down before, so Android may not ask again. Offer the settings pages instead; not every TV has them all.
        val tries = listOfNotNull(if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")) else null,
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")), Intent(Settings.ACTION_SETTINGS))
        if (tries.none { runCatching { startActivity(it) }.isSuccess }) Sheets.message(this, "Open Settings yourself", "Go to Settings, Apps, Hearth Files, Permissions, then allow Files.")
    }
    @Deprecated("Still the simplest way to hear the answer")
    override fun onRequestPermissionsResult(code: Int, names: Array<String>, results: IntArray) { super.onRequestPermissionsResult(code, names, results); if (!allowed()) show(Place.Gate, true) }

    // ---- Side menu ----

    private fun buildRail() {
        val had = rail.focusedChild?.tag
        rail.removeAllViews()
        fun head(s: String) = rail.addView(text(s, 12f, C.dim, bold = true), lp(MATCH, WRAP, l = dp(12), t = dp(if (rail.childCount == 0) 0 else 14), b = dp(4)))
        fun item(key: String, ic: Int, label: String, sub: String? = null, go: () -> Unit) = rail.addView(pill(ic, label, sub) { if (allowed()) { picking = false; picked.clear(); go() } }.apply { tag = key }, lp(MATCH, WRAP))
        head("Drives")
        Drives.all().forEach { v -> item(v.root.path, if (v.removable) R.drawable.ic_usb else R.drawable.ic_tv, v.name, "${Format.size(v.free)} free") { openDrive(v, true) } }
        item("net", R.drawable.ic_net, "Network") { show(Place.Net, true) }
        item("cloud", R.drawable.ic_cloud, "Online storage") { show(Place.Cloud, true) }
        head("Library")
        item("search", R.drawable.ic_search, "Search") { askSearch() }
        listOf(Kind.VIDEO, Kind.IMAGE, Kind.AUDIO, Kind.DOC, Kind.APK).forEach { k -> item("lib${k.name}", k.icon, k.label) { show(Place.Library(k), true) } }
        head("Tools")
        item("send", R.drawable.ic_send, "Send files") { show(Place.Send, true) }
        item("space", R.drawable.ic_space, "Free up space") { show(Place.Space, true) }
        item("apps", R.drawable.ic_apps, "Apps") { show(Place.Apps, true) }
        item("bin", R.drawable.ic_trash, "Recycle bin") { show(Place.Bin, true) }
        markRail()
        if (had != null) rail.findViewWithTag<View>(had)?.requestFocus()
    }
    private fun markRail() { for (i in 0 until rail.childCount) rail.getChildAt(i).let { v -> if (v.tag != null) v.background = focusBg(if (v.tag == place.railKey) C.raised else 0) } }
    private fun focusRail(): Boolean = (rail.findViewWithTag<View>(place.railKey) ?: rail.getChildAt(1))?.requestFocus() == true

    // ---- Screens ----

    private fun openDrive(v: Volume, focus: Boolean) = show(Place.Folder(v.root.path, v.name, listOf(LocalNode(v.root))), focus)

    private fun show(p: Place, focus: Boolean, focusKey: String? = null) {
        if (place is Place.Send && p !is Place.Send) stopServer()
        place = p; markRail(); load(focus, focusKey, true)
    }
    private fun reload() = load(list.hasFocus() || tools.hasFocus() || custom.hasFocus() || currentFocus == null, focusedRow()?.key, false)

    private fun load(focus: Boolean, focusKey: String?, fresh: Boolean) {
        val t = ++token; val p = place; val oldPos = focusedPos()
        custom.removeAllViews()
        title.text = when (p) {
            is Place.Folder -> (listOf(p.rootName) + p.trail.drop(1).map { it.name }).joinToString("  ›  ")
            is Place.Library -> p.kind.label; is Place.Search -> "Results for \"${p.q}\""
            Place.Space -> "Free up space"; Place.Bin -> "Recycle bin"; Place.Net -> "Network"; Place.Cloud -> "Online storage"; Place.Apps -> "Apps"; Place.Send -> "Send files"; Place.Gate -> "Welcome to Hearth Files"
        }
        if (fresh) { info.text = " "; setRows(emptyList()); empty.text = "" }
        buildTools(); setPreview(null)
        if (p is Place.Gate) return gate()
        if (p is Place.Send) return sendScreen()
        // Only mention loading if it takes long enough to notice.
        val slow = Runnable { if (t == token && rows.isEmpty()) empty.text = "Loading…" }
        Bg.main.postDelayed(slow, 400)
        if (fresh && focus) tools.getChildAt(0)?.requestFocus() ?: focusRail()
        Bg.run({ fetch(p) }) { r ->
            Bg.main.removeCallbacks(slow)
            if (t != token || isDestroyed) return@run
            val (sub, rs) = r.getOrElse { " " to emptyList() }
            info.text = sub
            empty.text = when { r.isFailure -> "Couldn't open this. ${r.exceptionOrNull()?.message ?: ""}"; rs.isNotEmpty() -> ""; else -> emptyText(p) }
            val keys = rs.mapTo(HashSet()) { it.key }; picked.keys.retainAll(keys)
            setRows(rs); buildTools()
            val inContent = tools.hasFocus() || list.hasFocus() || currentFocus == null || !rail.hasFocus() || (fresh && rail.focusedChild?.tag == p.railKey)
            if (focus && inContent) {
                val at = rs.indexOfFirst { it.key == focusKey }.let { if (it >= 0) it else if (fresh) 0 else oldPos.coerceIn(0, maxOf(rs.lastIndex, 0)) }
                if (rs.isEmpty()) tools.getChildAt(0)?.requestFocus() ?: focusRail() else focusRow(at)
            }
        }
    }

    private fun emptyText(p: Place) = when (p) {
        is Place.Folder -> "This folder is empty."
        is Place.Library -> "No ${p.kind.label.lowercase()} found on this TV or its drives."
        is Place.Search -> "Nothing found with that name."
        Place.Cloud -> "Choose Connect to add Google Drive, Google Cloud Storage or Amazon S3."
        Place.Bin -> "The recycle bin is empty. Files you delete wait here until you empty it."
        else -> ""
    }

    private fun sortOf(p: Place) = runCatching { Sort.valueOf(prefs.getString(if (p is Place.Library) "sort${p.kind}" else "sort", null) ?: if (p is Place.Library && p.kind == Kind.IMAGE) "NEWEST" else "NAME") }.getOrDefault(Sort.NAME)
    private fun gridOn() = (place as? Place.Library)?.kind.let { it == Kind.VIDEO || it == Kind.IMAGE } || (place is Place.Folder && prefs.getBoolean("grid", false))

    private fun nodeRow(n: Node, where: Boolean = false) = Row(n.path, if (n.isDir) R.drawable.ic_folder else Kind.of(n.name).icon, n.name,
        if (where) (n.parent()?.path ?: "").let { p -> Drives.all().firstOrNull { p.startsWith(it.root.path) }?.let { it.name + p.removePrefix(it.root.path).replace("/", " › ") } ?: p } else Format.date(n.modified),
        if (n.isDir) "" else Format.size(n.size), n, menu = { nodeMenu(listOf(n)) }) { open(n) }

    /** Runs in the background: works out what a screen shows. */
    private fun fetch(p: Place): Pair<String, List<Row>> = when (p) {
        is Place.Folder -> {
            val all = p.trail.last().list().filter { (prefs.getBoolean("hidden", false) || !it.name.startsWith(".")) && it.name != Trash.DIR }
            val s = sortOf(p).apply(all); val d = s.count { it.isDir }
            listOfNotNull(if (d > 0) Format.count(d, "folder") else null, if (s.size > d) Format.count(s.size - d, "file") else null).joinToString(", ").ifEmpty { " " } to s.map { nodeRow(it) }
        }
        is Place.Library -> { val l = sortOf(p).apply(Index.files().filter { Kind.of(it.name) == p.kind }); "${Format.count(l.size, "file")}, ${Format.size(l.sumOf { it.size })}" to l.map { nodeRow(it, true) } }
        is Place.Search -> { val words = p.q.lowercase().split(' ').filter { it.isNotEmpty() }
            val l = Sort.NAME.apply(Index.files().filter { n -> val m = n.name.lowercase(); words.all { it in m } }); Format.count(l.size, "file") to l.map { nodeRow(it, true) } }
        Place.Space -> space()
        Place.Bin -> { val l = Trash.list(Drives.all().map { it.root }); "${Format.count(l.size, "item")}. Emptying the bin frees the space they use." to l.map { e ->
            Row(e.item.path, if (e.item.isDir) R.drawable.ic_folder else Kind.of(e.item.name).icon, e.item.name, "From ${e.original.substringBeforeLast('/', "the top folder")}, deleted ${Format.date(e.deletedAt)}", if (e.item.isDir) "" else Format.size(e.item.size), e.item) { binMenu(e) } } }
        Place.Net -> network()
        Place.Cloud -> Accounts.all().let { l -> (if (l.isEmpty()) "Nothing connected yet" else "Copy files here to back them up") to l.map { a -> Row(a.key, R.drawable.ic_cloud, a.name, when (a.type) { "drive" -> "Google Drive"; "gcs" -> "Google Cloud Storage"; else -> "Amazon S3" }, menu = { forget(a) }) { openCloud(a) } } }
        Place.Apps -> apps()
        else -> "" to emptyList()
    }

    private fun space(): Pair<String, List<Row>> {
        val files = Index.files(); val out = mutableListOf<Row>()
        Drives.all().forEach { v -> out += Row("d${v.root}", if (v.removable) R.drawable.ic_usb else R.drawable.ic_tv, v.name, "${Format.size(v.free)} free of ${Format.size(v.total)}", "", bar = if (v.total > 0) 1f - v.free.toFloat() / v.total else 0f) { openDrive(v, true) } }
        val bin = Trash.list(Drives.all().map { it.root })
        if (bin.isNotEmpty()) out += Row("bin", R.drawable.ic_trash, "Recycle bin", "Empty it to free space", runCatching { Format.size(Ops.measure(bin.map { it.item }, Progress())) }.getOrDefault("")) { show(Place.Bin, true) }
        files.filter { it.size >= 1024 * 1024 }.sortedByDescending { it.size }.take(100).forEach { out += Row(it.path, Kind.of(it.name).icon, it.name, nodeRow(it, true).sub, Format.size(it.size), it, menu = { nodeMenu(listOf(it)) }) { nodeMenu(listOf(it)) } }
        return "Your biggest files, largest first" to out
    }

    private fun network(): Pair<String, List<Row>> {
        val saved = Servers.all()
        val found = Servers.discover().filter { h -> saved.none { it.host == h } }
        return (if (found.isEmpty() && saved.isEmpty()) "No computers sharing files were found. Turn on file sharing, or add one by address." else "Computers and drives that share files on your Wi-Fi") to
            saved.map { s -> Row("s${s.host}", R.drawable.ic_net, s.name, s.host, menu = { serverMenu(s) }) { openServer(s) } } +
            found.map { h -> Row("f$h", R.drawable.ic_net, h, "Found on your network. OK to sign in") { addServer(h) } }
    }
    private fun openServer(s: Server) = show(Place.Folder("net", s.name, listOf(SmbNode.open(s)), true), true)
    private fun serverMenu(s: Server) = Sheets.actions(this, s.name, s.host, listOf(Action(R.drawable.ic_rename, "Change sign-in") { addServer(s.host, s) }, Action(R.drawable.ic_trash, "Forget this computer") { Bg.run({ Servers.remove(s) }) { reload() } }))
    private fun addServer(host: String = "", old: Server? = null) {
        Sheets.form(this, if (old == null) "Connect to a computer" else "Change sign-in", "Use the same user name and password you use on that computer. Leave them empty if it allows guests.", "Connect",
            listOf(Sheets.Field("Address, such as 192.168.1.20", host), Sheets.Field("User name", old?.user ?: "", optional = true), Sheets.Field("Password", password = true, optional = true), Sheets.Field("Name to show", old?.name ?: "", optional = true))) { v ->
            val h = v[0].removePrefix("smb://").removePrefix("\\\\").trim('/', '\\')
            if (h.isEmpty() || h.any { it.isWhitespace() || it in "/\\@:?#" }) return@form "Type the computer's address, such as 192.168.1.20"
            val s = Server(h, v[3].ifEmpty { h }, v[1], v[2])
            toast("Connecting…")
            Bg.run({ SmbNode.open(s).list(); Servers.put(s) }) { r -> if (isDestroyed) return@run; r.onSuccess { openServer(s) }.onFailure { Sheets.message(this, "Couldn't connect to $h", it.message ?: "Something went wrong") } }
            null
        }
    }

    // ---- Online storage ----

    private fun openCloud(a: Account) = show(Place.Folder("cloud", a.name, listOf(a.open())), true)
    private fun forget(a: Account) = Sheets.actions(this, "Remove ${a.name}?", "This TV forgets the sign-in. Your files stay online.", listOf(Action(R.drawable.ic_restore, "Keep") {}, Action(R.drawable.ic_close, "Remove") { Accounts.remove(a); reload() }))
    private fun connect() = Sheets.actions(this, "Connect online storage", "Each one needs a short one-time setup, explained in the app's guide.", listOf(
        Action(R.drawable.ic_cloud, "Google Drive", "Backs up files from this TV") { googleStart() },
        Action(R.drawable.ic_cloud, "Amazon S3", "Paid storage from Amazon Web Services") { bucket("s3") },
        Action(R.drawable.ic_cloud, "Google Cloud Storage", "Paid storage buckets, not Google Drive") { bucket("gcs") })).let { }
    private fun bucket(type: String) {
        val amazon = type == "s3"
        Sheets.form(this, if (amazon) "Amazon S3" else "Google Cloud Storage", if (amazon) "Use an access key that can only reach this one bucket." else "Use an HMAC key from Cloud Storage, Settings, Interoperability.", "Connect",
            listOf(Sheets.Field("Bucket name"), Sheets.Field("Access key"), Sheets.Field("Secret key", password = true)) + if (amazon) listOf(Sheets.Field("Region", "us-east-1")) else emptyList()) { v ->
            if (v.take(3).any { it.isEmpty() }) return@form "Fill in every box"
            if (!v[0].matches(Regex("[a-z0-9._-]+"))) return@form "Bucket names use only small letters, numbers, dots and dashes"
            if (amazon && !v[3].matches(Regex("[a-z0-9-]+"))) return@form "Type a region, such as us-east-1"
            val j = org.json.JSONObject().put("bucket", v[0]).put("key", v[1]).put("secret", v[2].trim()).put("region", v.getOrElse(3) { "" })
            toast("Connecting…"); check(Account(type, v[0], j)); null
        }
    }
    private fun check(a: Account) = Bg.run({ a.open().list(); Accounts.put(a) }) { r -> if (!isDestroyed) r.onSuccess { openCloud(a) }.onFailure { Sheets.message(this, "Couldn't connect", it.message ?: "Something went wrong") } }
    private fun googleStart() { toast("Looking for your Google sign-in file…"); Bg.run({ Accounts.googleFile()?.let { it to Drive.begin(it.first) } }) { r ->
        if (isDestroyed) return@run
        val (id, j) = r.getOrElse { return@run Sheets.message(this, "Google didn't accept the sign-in file", "Check that its type is \"TVs and Limited Input devices\", and that the TV is online.").let { } } ?: return@run Sheets.message(this, "One step first", "Create a free Google sign-in file by following the app's guide. Its name starts with client_secret. Put it on this TV with Send files, then come back here.").let { }
        var open = true
        val d = Sheets.actions(this, "Enter this code:  ${j.getString("user_code")}", "On your phone or computer, go to\n${j.optString("verification_url", "google.com/device")}\nand type the code above. This screen moves on by itself.", listOf(Action(R.drawable.ic_close, "Cancel") {}))
        d.setOnDismissListener { open = false }
        var wait = j.optLong("interval", 5); val end = System.currentTimeMillis() + j.optLong("expires_in", 1800) * 1000
        fun again() { Bg.main.postDelayed({ if (open && !isDestroyed) Bg.run({ Drive.poll(id.first, id.second, j.getString("device_code")) }) { p ->
            if (!open || isDestroyed) return@run
            val e = p.exceptionOrNull()
            when {
                e == null -> { d.dismiss(); toast("Connected to Google Drive"); check(Account("drive", "Google Drive", org.json.JSONObject().put("id", id.first).put("secret", id.second).put("refresh", p.getOrThrow().getString("refresh_token")))) }
                System.currentTimeMillis() > end || (e is Http.Bad && e.message !in setOf("authorization_pending", "slow_down")) -> { d.dismiss(); Sheets.message(this, "Google Drive wasn't connected", "The code expired or was turned down. Try again.") }
                else -> { if (e.message == "slow_down") wait += 5; again() }
            } } }, wait * 1000) }
        again()
    } }

    private fun apps(): Pair<String, List<Row>> {
        val pm = packageManager
        val l = pm.getInstalledApplications(0).mapNotNull { a ->
            val go = pm.getLeanbackLaunchIntentForPackage(a.packageName) ?: pm.getLaunchIntentForPackage(a.packageName)
            val system = a.flags and ApplicationInfo.FLAG_SYSTEM != 0
            if (go == null && system) null else Triple(a, go, system)
        }
        return Format.count(l.size, "app") to l.map { (a, go, system) ->
            val name = a.loadLabel(pm).toString()
            Row(a.packageName, R.drawable.ic_apk, name, if (system) "Came with the TV" else a.packageName, Format.size(File(a.sourceDir).length()), picture = runCatching { a.loadIcon(pm) }.getOrNull()) {
                Sheets.actions(this, name, null, listOfNotNull(
                    go?.let { Action(R.drawable.ic_play, "Open") { startActivity(it) } },
                    if (system || a.packageName == packageName) null else Action(R.drawable.ic_trash, "Uninstall") { startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${a.packageName}"))) },
                    // Apps made of several parts can't be reinstalled from one file.
                    if (a.splitSourceDirs.isNullOrEmpty()) Action(R.drawable.ic_download, "Save a copy", "Puts the installer in Download") { saveApp(name, a) } else null,
                    Action(R.drawable.ic_info, "App settings") { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}"))) }))
            }
        }.sortedWith { x, y -> Natural.compare(x.title, y.title) }
    }
    private fun saveApp(name: String, a: ApplicationInfo) = Jobs.add(Job("Saving $name", "Saved $name to Download") { p ->
        val dir = LocalNode(downloads()); val clean = name.map { if (it in "/\\:*?\"<>|") '_' else it }.joinToString("")
        val tmp = LocalNode(File(cacheDir, "app").apply { deleteRecursively(); mkdirs() })
        Ops.transfer(listOf(LocalNode(File(a.sourceDir))), tmp, Conflict.REPLACE, false, p)
        val f = tmp.list().single(); Ops.rename(f, "$clean.apk"); Ops.transfer(tmp.list(), dir, Conflict.KEEP_BOTH, true, p)
    }).also { tickJobs() }
    private fun downloads() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }

    private fun gate() {
        info.text = "One quick step first"; hint.text = ""
        val button = pill(R.drawable.ic_check, if (asked) "Open settings" else "Allow access", normal = C.raised) { askPermission() }
        custom.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(20), dp(40), 0)
            addView(text(if (asked) "The app still can't see your files. In the next screen, choose Permissions, allow Files, then press Back until you return here." else "To show and manage your files, this app needs permission. Choose Allow on the message that pops up.", 17f), lp(MATCH, WRAP, b = dp(10)))
            addView(text("Hearth Files has no ads and no account, and only sends files where you tell it to.", 14f, C.dim), lp(MATCH, WRAP, b = dp(20)))
            addView(button, lp(WRAP, WRAP))
        })
        button.requestFocus()
    }

    // ---- Send files over Wi-Fi ----

    private fun stopServer() { server?.stop(); server = null; window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    private fun sendScreen() {
        stopServer(); info.text = "Move files between this TV and a phone or computer"
        val ip = Servers.myAddress()?.hostAddress
        if (ip == null) { empty.text = "This TV isn't connected to a network. Connect to Wi-Fi, then open Send files again."; focusRail(); return }
        val s = TransferServer(assets.open("send.html").use { it.readBytes().decodeToString() }, { Drives.all().map { it.name to it.root } }) { f -> Index.invalidate(); Bg.main.post { toast("Received ${f.name}") } }
        Bg.run({ s.start(); qr("http://$ip:${s.port}/?k=${s.token}", dp(190)) }) { r ->
            if (place !is Place.Send || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) { s.stop(); return@run }
            val bm = r.getOrElse { s.stop(); empty.text = "Couldn't start. ${it.message}"; return@run }
            stopServer(); server = s; window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            custom.removeAllViews()
            custom.addView(LinearLayout(this).apply {
                setPadding(dp(12), dp(14), 0, 0)
                addView(ImageView(context).apply { setImageBitmap(bm); setPadding(dp(8), dp(8), dp(8), dp(8)); background = round(-1, 10); contentDescription = "QR code" }, lp(dp(206), dp(206), r = dp(28)))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text("On a phone", 13f, C.ember, bold = true)); addView(text("Scan this code with the camera.", 17f), lp(MATCH, WRAP, b = dp(16)))
                    addView(text("On a computer", 13f, C.ember, bold = true)); addView(text("Open this address in a browser:", 17f)); addView(text("http://$ip:${s.port}", 22f, bold = true), lp(MATCH, WRAP, b = dp(6)))
                    addView(text("Then enter PIN  ${s.pin}", 22f, bold = true), lp(MATCH, WRAP, b = dp(16)))
                    addView(text("Both need to be on the same Wi-Fi as this TV. Use this on your home network, not public Wi-Fi. It turns off when you leave this screen.", 13f, C.dim))
                }, lp(0, WRAP, 1f))
            })
        }
        focusRail()
    }
    private fun qr(s: String, px: Int): Bitmap {
        val m = QRCodeWriter().encode(s, BarcodeFormat.QR_CODE, px, px, mapOf(EncodeHintType.MARGIN to 1))
        return Bitmap.createBitmap(IntArray(m.width * m.height) { if (m[it % m.width, it / m.width]) 0xFF000000.toInt() else -1 }, m.width, m.height, Bitmap.Config.ARGB_8888)
    }

    // ---- Toolbar ----

    private fun buildTools() {
        val at = tools.focusedChild?.let { tools.indexOfChild(it) } ?: -1
        tools.removeAllViews()
        fun add(ic: Int, s: String, hot: Boolean = false, go: () -> Unit) = tools.addView(pill(ic, s, normal = if (hot) C.raised else 0, click = go), lp(WRAP, WRAP, r = dp(4)))
        val p = place; val f = p as? Place.Folder
        val canWrite = f != null && !(f.server && f.trail.size == 1)
        when {
            picking -> { add(R.drawable.ic_dots, if (picked.isEmpty()) "Pick some files" else "Do something with ${picked.size}", true) { if (picked.isNotEmpty()) nodeMenu(picked.values.toList()) }
                add(R.drawable.ic_check, "Pick all") { rows.forEach { r -> r.node?.let { picked[r.key] = it } }; refreshPicks() }; add(R.drawable.ic_close, "Done") { stopPicking() } }
            clip.isNotEmpty() && p !is Place.Gate && p !is Place.Send -> {
                if (canWrite) add(R.drawable.ic_paste, "${if (clipMove) "Move" else "Copy"} ${Format.count(clip.size, "item")} here", true) { paste() }
                add(R.drawable.ic_close, "Cancel ${if (clipMove) "move" else "copy"}") { clip = emptyList(); buildTools(); tools.getChildAt(0)?.requestFocus() }
                if (canWrite) add(R.drawable.ic_plus, "New folder") { newFolder() } }
            p is Place.Folder || p is Place.Library || p is Place.Search -> {
                if (canWrite) add(R.drawable.ic_plus, "New folder") { newFolder() }
                if (p !is Place.Search && !(f?.server == true && f.trail.size == 1)) add(R.drawable.ic_sort, if (f != null) "View" else "Sort") { viewMenu() }
                if (rows.isNotEmpty() && (f == null || canWrite)) add(R.drawable.ic_check, "Pick several") { picking = true; refreshPicks(); focusRow(0) } }
            p is Place.Net -> { add(R.drawable.ic_plus, "Add a computer") { addServer() }; add(R.drawable.ic_refresh, "Look again") { show(Place.Net, true) } }
            p is Place.Cloud -> add(R.drawable.ic_plus, "Connect") { connect() }
            p is Place.Bin && rows.isNotEmpty() -> add(R.drawable.ic_trash, "Empty the bin") { emptyBin() }
        }
        (tools.parent as View).visibility = if (tools.childCount == 0) View.GONE else View.VISIBLE
        if (at >= 0) tools.getChildAt(at.coerceAtMost(tools.childCount - 1))?.requestFocus()
        hint.text = when { p is Place.Gate || p is Place.Send -> ""; picking -> "OK picks or unpicks.  Up to the buttons when you're ready."; p is Place.Folder || p is Place.Library || p is Place.Search -> "Hold OK for copy, move, delete and more"; p is Place.Net -> "Hold OK on a saved computer to change it"; p is Place.Cloud -> "Hold OK on an account to remove it"; else -> "" }
    }
    @SuppressLint("NotifyDataSetChanged")
    private fun refreshPicks() { buildTools(); for (i in 0 until list.childCount) (list.getChildViewHolder(list.getChildAt(i)) as Holder).mark() }
    private fun stopPicking() { picking = false; picked.clear(); refreshPicks(); focusRow(0) }

    private fun viewMenu() {
        val p = place; val now = sortOf(p); val key = if (p is Place.Library) "sort${p.kind}" else "sort"
        val sorts = Sort.entries.map { s -> Action(if (s == now) R.drawable.ic_check else R.drawable.ic_uncheck, s.label) { prefs.edit().putString(key, s.name).apply(); reload() } }
        val more = if (p !is Place.Folder) emptyList() else { val g = prefs.getBoolean("grid", false); val h = prefs.getBoolean("hidden", false); listOf(
            Action(if (g) R.drawable.ic_list else R.drawable.ic_grid, if (g) "Show as a list" else "Show as pictures") { prefs.edit().putBoolean("grid", !g).apply(); reload() },
            Action(R.drawable.ic_eye, if (h) "Hide hidden files" else "Show hidden files") { prefs.edit().putBoolean("hidden", !h).apply(); reload() }) }
        Sheets.actions(this, "Sort by", null, sorts + more)
    }

    // ---- Things you can do with files ----

    private fun open(n: Node) {
        if (n.isDir) { val f = place as? Place.Folder ?: return; return show(Place.Folder(f.railKey, f.rootName, f.trail + n, f.server), true) }
        val sib = rows.mapNotNull { it.node }
        if (Viewer.open(this, n, sib)) return
        when (Kind.of(n.name)) { Kind.APK -> install(n); Kind.ZIP -> nodeMenu(listOf(n)); else -> openWith(n) }
    }
    private fun withLocal(n: Node, go: (File) -> Unit) {
        if (n is LocalNode) return go(n.file)
        toast("Fetching ${n.name}…")
        Bg.run({ Viewer.localCopy(n) }) { r -> if (!isDestroyed) r.onSuccess(go).onFailure { Sheets.message(this, "Couldn't fetch the file", it.message ?: "") } }
    }
    private fun openWith(n: Node) = withLocal(n) { Viewer.external(this, it) }
    private fun install(n: Node) = withLocal(n) { Viewer.external(this, it, true) }

    private fun nodeMenu(ns: List<Node>) {
        val one = ns.singleOrNull(); val local = ns.all { it is LocalNode }; val here = (place as? Place.Folder)?.trail?.last()
        // The shared folders at the top of a server can only be opened.
        if ((place as? Place.Folder)?.let { it.server && it.trail.size == 1 } == true) return
        fun take(move: Boolean) { clip = ns; clipMove = move; picking = false; picked.clear(); refreshPicks(); toast("Now open the folder you want, then choose ${if (move) "Move" else "Copy"} here"); focusRow(0) }
        Sheets.actions(this, one?.name ?: Format.count(ns.size, "item"), null, listOfNotNull(
            if (one != null && one.isDir.not() && Kind.of(one.name) == Kind.APK) Action(R.drawable.ic_apk, "Install") { install(one) } else null,
            if (one != null && Kind.ext(one.name) == "zip" && here != null && here !is CloudNode) Action(R.drawable.ic_zip, "Extract here") { job("Extracting ${one.name}", "Extracted ${one.name}") { p -> Ops.unzip(one, here, p); Ops.Result() } } else null,
            Action(R.drawable.ic_copy, "Copy") { take(false) },
            Action(R.drawable.ic_move, "Move") { take(true) },
            one?.let { Action(R.drawable.ic_rename, "Rename") { rename(it) } },
            Action(R.drawable.ic_trash, "Delete") { delete(ns, local) },
            if (one != null && !one.isDir) Action(R.drawable.ic_open, "Open with another app") { openWith(one) } else null,
            if (here != null && here !is CloudNode) Action(R.drawable.ic_zip, "Make a zip file") { zip(ns, here) } else null,
            if (one != null && !one.isDir && place !is Place.Folder && one is LocalNode) Action(R.drawable.ic_folder, "Show in its folder") { reveal(one) } else null,
            if (!picking && one != null && place !is Place.Space) Action(R.drawable.ic_check, "Pick several") { picking = true; picked[one.path] = one; refreshPicks(); focusRow(rows.indexOfFirst { it.key == one.path }) } else null,
            Action(R.drawable.ic_info, "Details") { details(ns) }))
    }
    private fun reveal(n: LocalNode) {
        val v = Drives.all().firstOrNull { it.root == Drives.rootOf(n.file) } ?: return
        val trail = generateSequence(n.file.parentFile) { it.parentFile }.takeWhile { it != v.root }.toList().reversed().map { LocalNode(it) }
        show(Place.Folder(v.root.path, v.name, listOf(LocalNode(v.root)) + trail), true, n.path)
    }
    private fun job(title: String, done: String, work: (Progress) -> Ops.Result) { Jobs.add(Job(title, done, work)); tickJobs() }

    private fun newFolder() {
        val dir = (place as Place.Folder).trail.last()
        Sheets.form(this, "New folder", null, "Create", listOf(Sheets.Field("Name"))) { v ->
            Ops.nameProblem(v[0])?.let { return@form it }
            quick({ val c = dir.child(v[0], true); if (c.exists()) throw java.io.IOException("\"${v[0]}\" already exists"); c.mkdir(); c.path.trimEnd('/') }) { load(true, it, false) }; null
        }
    }
    private fun rename(n: Node) = Sheets.form(this, "Rename", null, "Rename", listOf(Sheets.Field("Name", n.name))) { v ->
        Ops.nameProblem(v[0])?.let { return@form it }
        if (v[0] != n.name) quick({ Ops.rename(n, v[0]); n.parent()!!.child(v[0], n.isDir).path }) { load(true, it, false) }; null
    }
    private fun <T> quick(work: () -> T, ok: (T) -> Unit) = Bg.run(work) { r -> Index.invalidate(); if (!isDestroyed) r.onSuccess(ok).onFailure { Sheets.message(this, "That didn't work", (it as? java.io.IOException)?.let { e -> Ops.explain(e) } ?: "Something went wrong") } }

    private fun delete(ns: List<Node>, local: Boolean) {
        val what = ns.singleOrNull()?.name ?: Format.count(ns.size, "item")
        val forever = Action(R.drawable.ic_close, "Delete forever", "Can't be undone") { endPick(); job("Deleting $what", "Deleted $what") { p -> each(ns) { Ops.deleteTree(it, p) } } }
        if (ns.all { it is DriveNode }) return run { Sheets.actions(this, "Delete $what?", "It moves to Google Drive's own trash, which keeps things for 30 days.", listOf(Action(R.drawable.ic_restore, "Keep") {}, Action(R.drawable.ic_trash, "Delete") { endPick(); job("Deleting $what", "Deleted $what") { p -> each(ns) { Ops.deleteTree(it, p) } } })) }
        if (!local) return run { Sheets.actions(this, "Delete $what?", "Files that aren't on this TV don't go to the recycle bin.", listOf(Action(R.drawable.ic_restore, "Keep") {}, forever)) }
        Sheets.actions(this, "Delete $what?", null, listOf(
            Action(R.drawable.ic_trash, "Move to recycle bin", "You can get it back later") { endPick(); job("Deleting $what", "Moved $what to the recycle bin") { each(ns) { n -> val f = (n as LocalNode); Trash.put(f, Drives.rootOf(f.file) ?: throw java.io.IOException("That drive is gone")) } } }, forever))
    }
    private fun endPick() { if (picking) stopPicking() }
    private fun each(ns: List<Node>, go: (Node) -> Unit) = Ops.Result().also { r -> ns.forEach { n -> try { go(n); r.completed++ } catch (e: Cancelled) { throw e } catch (e: java.io.IOException) { r.errors += "${n.name}: ${Ops.explain(e)}" } } }

    private fun paste() {
        val dest = (place as Place.Folder).trail.last(); val src = clip; val move = clipMove; val n = Format.count(src.size, "item")
        fun go(c: Conflict) { clip = emptyList(); buildTools(); focusRow(0); job("${if (move) "Moving" else "Copying"} $n", "${if (move) "Moved" else "Copied"} $n") { p -> Ops.transfer(src, dest, c, move, p) } }
        Bg.run({ src.filter { it.parent()?.path?.trimEnd('/') != dest.path.trimEnd('/') && dest.child(it.name, it.isDir).exists() } }) { r ->
            if (isDestroyed) return@run
            val clash = r.getOrDefault(emptyList())
            if (clash.isEmpty()) go(Conflict.KEEP_BOTH) else Sheets.actions(this, if (clash.size == 1) "\"${clash[0].name}\" is already here" else "${clash.size} of these are already here", null, listOf(
                Action(R.drawable.ic_copy, "Keep both", "The new one gets a number") { go(Conflict.KEEP_BOTH) }, Action(R.drawable.ic_close, "Skip these", "Leave the ones already here") { go(Conflict.SKIP) },
                Action(R.drawable.ic_paste, "Replace", "Folders are combined, and files with the same name are overwritten") { go(Conflict.REPLACE) }))
        }
    }
    private fun zip(ns: List<Node>, here: Node) {
        val base = ns.singleOrNull()?.let { if (it.isDir) it.name else it.name.substringBeforeLast('.') } ?: "Files"
        Sheets.form(this, "Make a zip file", null, "Create", listOf(Sheets.Field("Name", "$base.zip"))) { v ->
            Ops.nameProblem(v[0])?.let { return@form it }; endPick(); val name = if (v[0].endsWith(".zip", true)) v[0] else v[0] + ".zip"
            job("Making $name", "Made $name") { p -> Ops.zip(ns, here, name, p); Ops.Result() }; null
        }
    }
    private fun details(ns: List<Node>) = Bg.run({ var f = 0; fun c(n: Node) { if (n.isDir && !n.isLink) n.list().forEach { c(it) } else f++ }; ns.forEach { c(it) }; Ops.measure(ns, Progress()) to f }) { r ->
        if (isDestroyed) return@run
        val one = ns.singleOrNull()
        Sheets.message(this, one?.name ?: Format.count(ns.size, "item"), listOfNotNull(r.getOrNull()?.let { Format.size(it.first) }, r.getOrNull()?.takeIf { one == null || one.isDir }?.let { Format.count(it.second, "file") + " inside" }, one?.let { "Changed ${Format.date(it.modified)}" }, one?.path).joinToString("\n"))
    }
    private fun binMenu(e: Trash.Entry) = Sheets.actions(this, e.item.name, "From ${e.original}", listOf(
        Action(R.drawable.ic_restore, "Put it back") { quick({ Trash.restore(e) }) { toast("Put back ${it.name}"); reload() } },
        Action(R.drawable.ic_close, "Delete forever", "Can't be undone") { job("Deleting ${e.item.name}", "Deleted ${e.item.name}") { p -> Trash.destroy(e, p); Ops.Result() } })).let { }
    private fun emptyBin() = Sheets.actions(this, "Empty the recycle bin?", "Everything in it will be gone for good.", listOf(Action(R.drawable.ic_restore, "Keep") {},
        Action(R.drawable.ic_trash, "Empty the bin") { job("Emptying the bin", "The recycle bin is empty") { p -> Ops.Result().also { r -> Trash.list(Drives.all().map { it.root }).forEach { e -> try { Trash.destroy(e, p) } catch (x: Cancelled) { throw x } catch (x: java.io.IOException) { r.errors += "${e.item.name}: ${Ops.explain(x)}" } } } } }))
    private fun askSearch() = Sheets.form(this, "Search", "Looks through the TV and every plugged-in drive.", "Search", listOf(Sheets.Field("Part of the file's name"))) { v -> if (v[0].isEmpty()) "Type something to look for" else { show(Place.Search(v[0]), true); null } }

    // ---- Progress and messages ----

    private val tick = Runnable { tickJobs() }
    private fun tickJobs() {
        Bg.main.removeCallbacks(tick)
        val j = Jobs.current
        if (j == null) { if (jobPill.hasFocus()) focusRail(); jobPill.visibility = View.GONE; return }
        jobPill.visibility = View.VISIBLE
        jobPill.findViewWithTag<TextView>("label").text = j.title
        jobPill.findViewWithTag<TextView>("sub").text = (if (j.progress.total > 0) "${j.progress.percent}%  ${j.progress.current}" else "Getting ready…") + if (Jobs.waiting > 0) "\n${Jobs.waiting} more waiting" else ""
        Bg.main.postDelayed(tick, 500)
    }
    private fun jobMenu() { val j = Jobs.current ?: return; Sheets.actions(this, j.title, "This keeps going if you leave the app.", listOf(Action(R.drawable.ic_play, "Keep going") {}, Action(R.drawable.ic_close, "Stop", "Files already finished stay where they are") { Jobs.cancelAll() })) }
    private val untoast = Runnable { toast.visibility = View.GONE }
    private fun toast(s: String) { toast.text = s; toast.visibility = View.VISIBLE; toast.announceForAccessibility(s); Bg.main.removeCallbacks(untoast); Bg.main.postDelayed(untoast, 4000) }

    private fun setPreview(n: Node?) {
        val on = !gridOn() && (place is Place.Folder || place is Place.Library || place is Place.Search || place is Place.Space || place is Place.Bin)
        preview.visibility = if (on) View.VISIBLE else View.GONE
        Thumbs.clear(pvImage)
        pvImage.visibility = if (n == null) View.INVISIBLE else View.VISIBLE
        pvName.text = n?.name ?: ""; pvInfo.text = ""
        if (!on || n == null) return
        pvImage.setPadding(dp(38), dp(38), dp(38), dp(38)); pvImage.setImageResource(if (n.isDir) R.drawable.ic_folder else Kind.of(n.name).icon); pvImage.imageTintList = tint(C.ember, C.ember)
        pvInfo.text = listOf(if (n.isDir) "Folder" else Format.size(n.size), Format.date(n.modified)).filter { it.isNotEmpty() }.joinToString("\n")
        if (Thumbs.hasPreview(n)) Thumbs.into(pvImage, n, 320) { pvImage.imageTintList = null; pvImage.setPadding(dp(4), dp(4), dp(4), dp(4)); pvImage.setImageDrawable(it) }
    }

    // ---- Moving around with the remote ----

    private fun back() {
        val f = place as? Place.Folder
        when {
            picking -> stopPicking()
            f != null && f.trail.size > 1 -> show(Place.Folder(f.railKey, f.rootName, f.trail.dropLast(1), f.server), true, f.trail.last().path)
            f != null && f.server -> show(Place.Net, true)
            f != null && f.railKey == "cloud" -> show(Place.Cloud, true)
            !railScroll.hasFocus() && place !is Place.Gate -> focusRail()
            else -> finish()
        }
    }
    private fun focusedPos(): Int = list.focusedChild?.let { list.getChildAdapterPosition(it) } ?: -1
    private fun focusedRow(): Row? = rows.getOrNull(focusedPos())
    private fun focusRow(i: Int, tries: Int = 4) {
        if (rows.isEmpty()) { tools.getChildAt(0)?.requestFocus() ?: focusRail(); return }
        val at = i.coerceIn(0, rows.lastIndex)
        list.findViewHolderForAdapterPosition(at)?.let { if (it.itemView.requestFocus()) return }
        list.scrollToPosition(at)
        if (tries > 0) list.post { focusRow(at, tries - 1) }
    }
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN) {
            val pos = focusedPos(); val cols = (list.layoutManager as? GridLayoutManager)?.spanCount ?: 1
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (railScroll.hasFocus() || jobPill.hasFocus()) { if (custom.childCount > 0) custom.requestFocus() else focusRow(maxOf(0, lastPos)); return true }
                    if (pos >= 0 && (pos % cols == cols - 1 || pos == rows.lastIndex)) return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> if ((pos >= 0 && pos % cols == 0) || tools.getChildAt(0)?.hasFocus() == true) return focusRail()
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (tools.hasFocus()) { focusRow(maxOf(0, (list.layoutManager as LinearLayoutManager).findFirstCompletelyVisibleItemPosition())); return true }
                    if (pos >= 0 && pos + cols > rows.lastIndex) { if (pos / cols < rows.lastIndex / cols) focusRow(rows.lastIndex); return true }
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (tools.hasFocus()) return true
                    if (pos in 0 until cols) { tools.getChildAt(0)?.requestFocus(); return true }
                }
                KeyEvent.KEYCODE_MENU -> { focusedRow()?.menu?.invoke(); return true }
            }
        }
        return super.dispatchKeyEvent(e)
    }
    private var lastPos = 0

    // ---- List ----

    @SuppressLint("NotifyDataSetChanged")
    private fun setRows(r: List<Row>) {
        val grid = gridOn()
        if ((list.layoutManager is GridLayoutManager) != grid || list.layoutManager == null) list.layoutManager = if (grid) GridLayoutManager(this, 4) else LinearLayoutManager(this)
        rows = r; lastPos = 0; adapter.grid = grid; adapter.notifyDataSetChanged()
        if (r.isEmpty()) list.scrollToPosition(0)
    }

    private inner class Rows : RecyclerView.Adapter<Holder>() {
        var grid = false
        override fun getItemCount() = rows.size
        override fun getItemViewType(i: Int) = if (grid) 1 else 0
        override fun onCreateViewHolder(p: ViewGroup, t: Int) = Holder(t == 1)
        override fun onBindViewHolder(h: Holder, i: Int) = h.bind(rows[i])
    }

    private inner class Holder(val card: Boolean) : RecyclerView.ViewHolder(LinearLayout(this@MainActivity)) {
        private val box = itemView as LinearLayout
        private val pic = ImageView(box.context).apply { isDuplicateParentStateEnabled = true }
        private val name = text("", if (card) 13f else 16f, lines = 1).apply { setTextColor(tint(C.ink, C.onFocus)); isDuplicateParentStateEnabled = true }
        private val sub = text("", 12f, lines = 1).apply { setTextColor(tint(C.dim, C.onFocusDim)); isDuplicateParentStateEnabled = true }
        private val right = text("", 13f, lines = 1).apply { setTextColor(tint(C.dim, C.onFocusDim)); isDuplicateParentStateEnabled = true }
        private val bar = android.widget.ProgressBar(box.context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; progressTintList = tint(C.ember, C.ember) }
        private val tick = ImageView(box.context).apply { isDuplicateParentStateEnabled = true; imageTintList = tint(C.ember, C.emberDark) }
        private var row: Row? = null

        init {
            box.isFocusable = true; box.isClickable = true; box.isLongClickable = true; box.background = focusBg()
            if (card) {
                box.orientation = LinearLayout.VERTICAL; box.setPadding(dp(6), dp(6), dp(6), dp(8))
                box.addView(FrameLayout(box.context).apply { isDuplicateParentStateEnabled = true; addView(pic, MATCH, MATCH); addView(tick, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.END or Gravity.TOP)) }, lp(MATCH, dp(94), b = dp(6)))
                box.addView(name); box.addView(right)
                box.layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
            } else {
                box.gravity = Gravity.CENTER_VERTICAL; box.setPadding(dp(12), dp(7), dp(16), dp(7)); box.minimumHeight = dp(52)
                box.addView(tick, lp(dp(24), dp(24), r = dp(12))); box.addView(pic, lp(dp(28), dp(28), r = dp(14)))
                box.addView(LinearLayout(box.context).apply { orientation = LinearLayout.VERTICAL; isDuplicateParentStateEnabled = true; addView(name); addView(sub); addView(bar, lp(MATCH, dp(6), t = dp(5), b = dp(2))) }, lp(0, WRAP, 1f, r = dp(12)))
                box.addView(right); box.layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
            }
            box.setOnClickListener { val r = row ?: return@setOnClickListener; val n = r.node
                if (picking && n != null) { if (picked.remove(r.key) == null) picked[r.key] = n; refreshPicks() } else r.click() }
            box.setOnLongClickListener { val r = row; if (picking) { if (picked.isNotEmpty()) nodeMenu(picked.values.toList()) } else r?.menu?.invoke(); true }
            box.setOnFocusChangeListener { _, on -> if (on) { lastPos = bindingAdapterPosition; setPreview(row?.node) } }
        }
        fun bind(r: Row) {
            row = r; name.text = r.title; sub.text = r.sub; sub.visibility = if (r.sub.isEmpty()) View.GONE else View.VISIBLE; right.text = r.right
            bar.visibility = if (r.bar < 0) View.GONE else View.VISIBLE; bar.progress = (r.bar * 1000).toInt()
            Thumbs.clear(pic)
            pic.scaleType = ImageView.ScaleType.FIT_CENTER
            pic.imageTintList = if (r.picture != null) null else tint(C.ember, C.emberDark)
            val pad = if (card) dp(24) else 0; pic.setPadding(pad, pad, pad, pad)
            if (r.picture != null) pic.setImageDrawable(r.picture) else pic.setImageResource(r.icon)
            if (card && r.node != null && Thumbs.hasPreview(r.node)) Thumbs.into(pic, r.node, 320) { pic.imageTintList = null; pic.setPadding(0, 0, 0, 0); pic.scaleType = ImageView.ScaleType.CENTER_CROP; pic.setImageDrawable(it) }
            mark()
        }
        fun mark() { val r = row ?: return; val on = r.key in picked; tick.visibility = if (picking && r.node != null) View.VISIBLE else View.GONE; tick.setImageResource(if (on) R.drawable.ic_check else R.drawable.ic_uncheck); box.isSelected = on; box.contentDescription = r.title + if (picking) if (on) ", picked" else ", not picked" else "" }
    }
}
