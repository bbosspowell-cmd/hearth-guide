package com.hearth.files

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.content.FileProvider
import androidx.media3.common.C as M3
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.math.abs

/** Calls [side] with 1 or -1 for a sideways swipe, and [tap] for a tap. */
private class Swipes(a: Activity, side: (Int) -> Unit, tap: () -> Unit = {}) {
    private val d = GestureDetector(a, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean { tap(); return true }
        override fun onFling(from: MotionEvent?, to: MotionEvent, vx: Float, vy: Float): Boolean {
            if (abs(vx) < abs(vy) * 1.5f) return false
            side(if (vx < 0) 1 else -1); return true
        }
    })
    fun see(e: MotionEvent) = d.onTouchEvent(e)
}

object Viewer {
    var items: List<Node> = emptyList(); var start = 0

    fun mime(name: String) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(Kind.ext(name)) ?: when (Kind.of(name)) {
        Kind.VIDEO -> "video/*"; Kind.AUDIO -> "audio/*"; Kind.IMAGE -> "image/*"; else -> if (Kind.isText(name)) "text/plain" else "application/octet-stream"
    }

    /** Opens in a built-in viewer. Returns false if there isn't one for this type. */
    fun open(a: Activity, n: Node, siblings: List<Node>): Boolean {
        val k = Kind.of(n.name)
        val cls = when {
            k == Kind.VIDEO || k == Kind.AUDIO -> PlayerActivity::class.java
            k == Kind.IMAGE -> ImageActivity::class.java
            Kind.isText(n.name) || Kind.ext(n.name) == "pdf" -> ReaderActivity::class.java
            else -> return false
        }
        items = siblings.filter { !it.isDir && Kind.of(it.name) == k }.ifEmpty { listOf(n) }
        start = items.indexOfFirst { it.path == n.path }.coerceAtLeast(0)
        a.startActivity(Intent(a, cls)); return true
    }

    /** Network files are fetched first, because other apps and Android itself need a real file. */
    fun localCopy(n: Node, p: Progress = Progress()): File {
        if (n is LocalNode) return n.file
        val d = File(App.ctx.cacheDir, "open").apply { deleteRecursively(); mkdirs() }
        val r = Ops.transfer(listOf(n), LocalNode(d), Conflict.REPLACE, false, p)
        if (r.errors.isNotEmpty()) throw IOException(r.errors.first())
        return File(d, n.name)
    }

    /** Hands files to another app, such as Google Drive, email or Quick Share. */
    fun share(a: Activity, files: List<File>) {
        val uris = ArrayList(files.map { FileProvider.getUriForFile(a, "com.hearth.files.share", it) })
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).setType(mime(files[0].name)).putExtra(Intent.EXTRA_STREAM, uris[0]) else Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        i.clipData = android.content.ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
        a.startActivity(Intent.createChooser(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    fun external(a: Activity, f: File, install: Boolean = false) {
        val uri = FileProvider.getUriForFile(a, "com.hearth.files.share", f)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, if (install) "application/vnd.android.package-archive" else mime(f.name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { a.startActivity(if (install) i else Intent.createChooser(i, "Open with")) } catch (e: ActivityNotFoundException) { Sheets.message(a, "No app for this", "Nothing on this ${Dev.name} can open ${f.name}.") }
    }
}

/** Lets the player read from any Node, including network files. */
@OptIn(UnstableApi::class)
class NodeSource(private val find: (Uri) -> Node) : BaseDataSource(false) {
    private var s: InputStream? = null; private var u: Uri? = null; private var left = 0L; private var opened = false
    override fun open(spec: DataSpec): Long {
        u = spec.uri; transferInitializing(spec)
        val n = find(spec.uri)
        s = n.input(spec.position).buffered(1 shl 18)
        left = if (spec.length != M3.LENGTH_UNSET.toLong()) spec.length else n.size - spec.position
        opened = true; transferStarted(spec); return left
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0; if (left <= 0) return M3.RESULT_END_OF_INPUT
        val k = s!!.read(b, off, minOf(len.toLong(), left).toInt()); if (k < 0) return M3.RESULT_END_OF_INPUT
        left -= k; bytesTransferred(k); return k
    }
    override fun getUri() = u
    override fun close() { u = null; try { s?.close() } finally { s = null; if (opened) { opened = false; transferEnded() } } }
}

@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    private var player: ExoPlayer? = null
    private lateinit var view: PlayerView
    private val items = Viewer.items
    private val subs = HashMap<String, Node>()
    private val prefs by lazy { getSharedPreferences("resume", Context.MODE_PRIVATE) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (items.isEmpty()) return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = PlayerView(this).apply { setBackgroundColor(Color.BLACK); setShowSubtitleButton(true); setShowNextButton(items.size > 1); setShowPreviousButton(items.size > 1); controllerShowTimeoutMs = 4000 }
        setContentView(view)
        val p = ExoPlayer.Builder(this, DefaultRenderersFactory(this).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(DataSource.Factory { NodeSource { u -> if (u.scheme == "sub") subs.getValue(u.schemeSpecificPart) else items[u.schemeSpecificPart.toInt()] } }))
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(30_000).setHandleAudioBecomingNoisy(true).build()
        p.setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, true)
        player = p; view.player = p
        p.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                val n = items[p.currentMediaItemIndex]
                Sheets.actions(this@PlayerActivity, "Can't play this file", "${n.name}\n\nThis TV may not support its format. VLC, which is free, plays almost anything.", listOf(
                    Action(R.drawable.ic_open, "Open with another app") { Bg.run({ Viewer.localCopy(n) }) { r -> r.onSuccess { Viewer.external(this@PlayerActivity, it) } } },
                    Action(R.drawable.ic_close, "Close") { finish() }))
            }
            override fun onMediaItemTransition(m: MediaItem?, reason: Int) { if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) resume(p) }
        })
        val first = Viewer.start
        // Look for subtitle files that sit next to the video, like "Film.srt" or "Film.en.srt".
        Bg.run({ if (Kind.of(items[first].name) == Kind.VIDEO) items[first].parent()?.list().orEmpty().filter { Kind.ext(it.name) in setOf("srt", "vtt", "ass", "ssa") } else emptyList() }) { r ->
            if (player == null) return@run
            p.setMediaItems(items.mapIndexed { i, n ->
                val base = n.name.substringBeforeLast('.')
                MediaItem.Builder().setUri(Uri.fromParts("node", "$i", null)).setMimeType(null).setMediaMetadata(MediaMetadata.Builder().setTitle(base).build())
                    .setSubtitleConfigurations(r.getOrDefault(emptyList()).filter { it.name.startsWith("$base.") }.map { s ->
                        subs[s.path] = s
                        MediaItem.SubtitleConfiguration.Builder(Uri.fromParts("sub", s.path, null)).setLabel(s.name.removePrefix("$base.")).setSelectionFlags(M3.SELECTION_FLAG_DEFAULT)
                            .setMimeType(when (Kind.ext(s.name)) { "srt" -> "application/x-subrip"; "vtt" -> "text/vtt"; else -> "text/x-ssa" }).build()
                    }).build()
            }, first, 0)
            resume(p); p.prepare(); p.play()
        }
    }
    private fun key(i: Int) = items[i].path
    private fun resume(p: Player) { val i = p.currentMediaItemIndex; if (Kind.of(items[i].name) == Kind.VIDEO) prefs.getLong(key(i), 0).let { if (it > 0) p.seekTo(it) } }
    private fun remember() {
        val p = player ?: return; if (p.mediaItemCount == 0) return
        val i = p.currentMediaItemIndex; val at = p.currentPosition
        if (Kind.of(items[i].name) != Kind.VIDEO || p.duration <= 0) return
        prefs.edit().apply { if (at > 30_000 && at < p.duration * 95 / 100) putLong(key(i), at) else remove(key(i)) }.apply()
    }
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val p = player
        if (p != null && !view.isControllerFullyVisible && e.action == KeyEvent.ACTION_DOWN) when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { p.seekBack(); view.showController(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { p.seekForward(); view.showController(); return true }
        }
        if (e.keyCode == KeyEvent.KEYCODE_BACK && p != null && view.isControllerFullyVisible && Kind.of(items[p.currentMediaItemIndex].name) == Kind.VIDEO) { if (e.action == KeyEvent.ACTION_UP) view.hideController(); return true }
        return view.dispatchKeyEvent(e) || super.dispatchKeyEvent(e)
    }
    override fun onStop() { super.onStop(); remember(); player?.pause() }
    override fun onDestroy() { super.onDestroy(); player?.release(); player = null }
}

class ImageActivity : Activity() {
    private val items = Viewer.items; private var i = Viewer.start; private var show = false; private var turn = 0f
    private lateinit var img: ImageView; private lateinit var cap: TextView
    private val next = Runnable { go(1) }
    private val hide = Runnable { cap.animate().alpha(0f) }
    override fun onCreate(b: Bundle?) {
        super.onCreate(b); if (items.isEmpty()) return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        img = ImageView(this); cap = text("", 14f).apply { background = round(0xCC14171C.toInt()); setPadding(dp(14), dp(8), dp(14), dp(8)) }
        setContentView(FrameLayout(this).apply { setBackgroundColor(Color.BLACK); addView(img, MATCH, MATCH); addView(cap, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(28) }) })
        load()
    }
    private val swipes by lazy { Swipes(this, { go(it) }) { show = !show; load() } }
    override fun onTouchEvent(e: MotionEvent) = swipes.see(e)
    private fun go(d: Int) { i = (i + d + items.size) % items.size; turn = 0f; load() }
    private fun caption(s: String) { cap.text = s; cap.animate().cancel(); cap.alpha = 1f; Bg.main.removeCallbacks(hide); Bg.main.postDelayed(hide, 4000) }
    private fun load() {
        Bg.main.removeCallbacks(next); val at = i
        caption("${items[at].name}   ${at + 1} of ${items.size}   " + if (show) if (Dev.isTv) "Slideshow on. OK stops it" else "Slideshow on. Tap to stop" else if (Dev.isTv) "OK: slideshow   Up: rotate" else "Swipe for more. Tap: slideshow")
        Bg.run({ Pictures.decode(items[at], 1920, 1080) }) { r ->
            if (isDestroyed || at != i) return@run
            val bm = r.getOrNull(); img.rotation = 0f; img.scaleX = 1f; img.scaleY = 1f; img.setImageBitmap(bm)
            if (bm == null) caption("Couldn't open ${items[at].name}")
            if (show) Bg.main.postDelayed(next, 6000)
        }
    }
    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        when {
            k == KeyEvent.KEYCODE_DPAD_RIGHT -> go(1); k == KeyEvent.KEYCODE_DPAD_LEFT -> go(-1)
            k == KeyEvent.KEYCODE_DPAD_UP -> { turn = (turn + 90) % 360; val d = img.drawable; img.rotation = turn
                val s = if (turn % 180 == 0f || d == null) 1f else { val f = minOf(img.width / d.intrinsicWidth.toFloat(), img.height / d.intrinsicHeight.toFloat()); minOf(img.width / (d.intrinsicHeight * f), img.height / (d.intrinsicWidth * f)) }
                img.scaleX = s; img.scaleY = s }
            isOk(k) -> { show = !show; load() }
            else -> return super.onKeyDown(k, e)
        }
        return true
    }
    override fun onStop() { super.onStop(); show = false; Bg.main.removeCallbacks(next); Bg.main.removeCallbacks(hide) }
}

class ReaderActivity : Activity() {
    private var pdf: PdfRenderer? = null; private var page = 0
    private lateinit var scroll: ScrollView
    private lateinit var img: ImageView; private lateinit var label: TextView
    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b); val n = Viewer.items.getOrNull(Viewer.start) ?: return finish()
        val body = text("Opening…", 16f).apply { setPadding(dp(if (Dev.isTv) 48 else 18), dp(27), dp(if (Dev.isTv) 48 else 18), dp(48)) }
        scroll = ScrollView(this).apply { setBackgroundColor(C.bg); addView(body, MATCH, WRAP) }
        setContentView(scroll); scroll.requestFocus()
        if (Kind.ext(n.name) != "pdf") return Bg.run({
            val max = 512 * 1024; val buf = ByteArray(max); var k = 0
            n.input().use { while (k < max) { val r = it.read(buf, k, max - k); if (r < 0) break; k += r } }
            String(buf, 0, k) + if (n.size > max) "\n\n(Only the start of this large file is shown.)" else ""
        }) { r -> body.text = r.getOrElse { "Couldn't open ${n.name}: ${it.message}" }.ifEmpty { "This file is empty." } }
        img = ImageView(this).apply { adjustViewBounds = true }; label = text("", 14f).apply { background = round(0xE614171C.toInt()); setPadding(dp(14), dp(8), dp(14), dp(8)) }
        Bg.run({ PdfRenderer(ParcelFileDescriptor.open(Viewer.localCopy(n), ParcelFileDescriptor.MODE_READ_ONLY)) }) { r ->
            if (isDestroyed) { r.getOrNull()?.close(); return@run }
            pdf = r.getOrElse { body.text = "Couldn't open ${n.name}. It may be damaged or need a password."; return@run }
            scroll.removeAllViews(); scroll.addView(img, FrameLayout.LayoutParams(MATCH, WRAP))
            addContentView(label, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(36), dp(24)) }); draw()
        }
    }
    private fun turn(by: Int) { val d = pdf ?: return; if (page + by in 0 until d.pageCount) { page += by; draw() } }
    private val swipes by lazy { Swipes(this, { turn(it) }) }
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { swipes.see(e); return super.dispatchTouchEvent(e) }
    override fun onConfigurationChanged(c: android.content.res.Configuration) { super.onConfigurationChanged(c); draw() }
    private fun draw() {
        val d = pdf ?: return
        d.openPage(page).use { p ->
            val w = resources.displayMetrics.widthPixels.let { if (Dev.isTv) it * 3 / 4 else it }; val bm = Bitmap.createBitmap(w, (w.toLong() * p.height / p.width).toInt().coerceIn(1, 6000), Bitmap.Config.ARGB_8888)
            bm.eraseColor(Color.WHITE); p.render(bm, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY); img.setImageBitmap(bm); if (Dev.isTv) img.setPadding(w / 6, 0, w / 6, 0)
        }
        label.text = "Page ${page + 1} of ${d.pageCount}   ${if (Dev.isTv) "◀ ▶ turn" else "Swipe to turn"} the page"; scroll.scrollTo(0, 0)
    }
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN) when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> { scroll.smoothScrollBy(0, dp(180)); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { scroll.smoothScrollBy(0, -dp(180)); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { pdf?.let { if (page < it.pageCount - 1) { page++; draw() } }; return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (pdf != null && page > 0) { page--; draw() }; return true }
        }
        return super.dispatchKeyEvent(e)
    }
    override fun onDestroy() { super.onDestroy(); pdf?.close(); pdf = null }
}
