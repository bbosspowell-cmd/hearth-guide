package com.hearth.files

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import android.widget.ImageView
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

object Pictures {
    fun decode(n: Node, w: Int, h: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        n.input().buffered(1 shl 16).use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) return null
        var s = 1; while (o.outWidth / (s * 2) >= w || o.outHeight / (s * 2) >= h) s *= 2
        while (o.outWidth.toLong() / s * (o.outHeight / s) > 12_000_000L || maxOf(o.outWidth, o.outHeight) / s > 4096) s *= 2
        val b = n.input().buffered(1 shl 16).use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) } ?: return null
        val deg = if (Kind.ext(n.name) in setOf("jpg", "jpeg", "heic", "heif", "webp")) runCatching {
            n.input().buffered().use { when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) { 3 -> 180; 6 -> 90; 8 -> 270; else -> 0 } }
        }.getOrDefault(0) else 0
        return if (deg == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
    }
}

/** Loads small previews. Newest requests go first so scrolling stays quick. */
object Thumbs {
    private val none = Any()
    private val cache = object : LruCache<String, Any>(24 * 1024) { override fun sizeOf(k: String, v: Any) = if (v is BitmapDrawable) v.bitmap.byteCount / 1024 + 1 else 1 }
    private val queue = object : LinkedBlockingDeque<Runnable>() { override fun offer(e: Runnable) = offerFirst(e) }
    private val pool = ThreadPoolExecutor(2, 2, 1, TimeUnit.MINUTES, queue)

    fun hasPreview(n: Node) = !n.isDir && n !is CloudNode && when (Kind.of(n.name)) { Kind.IMAGE -> true; Kind.VIDEO, Kind.AUDIO, Kind.APK -> n is LocalNode; else -> false }

    fun into(v: ImageView, n: Node, px: Int, ready: (Drawable) -> Unit) {
        val key = "${n.path}|${n.modified}|$px"
        v.setTag(R.drawable.ic_image, key)
        when (val c = cache.get(key)) { is Drawable -> return ready(c); null -> {} else -> return }
        pool.execute {
            if (v.getTag(R.drawable.ic_image) != key) return@execute
            val d = try { load(n, px) } catch (e: Throwable) { null }
            cache.put(key, d ?: none)
            if (d != null) Bg.main.post { if (v.getTag(R.drawable.ic_image) == key) ready(d) }
        }
    }
    fun clear(v: ImageView) { v.setTag(R.drawable.ic_image, null) }

    private fun load(n: Node, px: Int): Drawable? {
        val res = App.ctx.resources
        if (Kind.of(n.name) == Kind.IMAGE) return Pictures.decode(n, px, px)?.let { BitmapDrawable(res, it) }
        val f = (n as LocalNode).file
        if (Kind.of(n.name) == Kind.APK) return App.ctx.packageManager.getPackageArchiveInfo(f.path, 0)?.applicationInfo?.let { it.sourceDir = f.path; it.publicSourceDir = f.path; it.loadIcon(App.ctx.packageManager) }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(f.path)
            if (Kind.of(n.name) == Kind.AUDIO) return r.embeddedPicture?.let { val o = BitmapFactory.Options().apply { inSampleSize = if (it.size > 200_000) 4 else 1 }; BitmapFactory.decodeByteArray(it, 0, it.size, o) }?.let { BitmapDrawable(res, it) }
            val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val at = (ms / 10).coerceAtMost(60_000) * 1000
            val b = if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(at, 0, px, px) else r.getFrameAtTime(at, 0)
            return b?.let { BitmapDrawable(res, it) }
        } finally { r.release() }
    }
}
