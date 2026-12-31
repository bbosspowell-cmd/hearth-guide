package com.hearth.files

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.storage.StorageManager
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

class App : Application() {
    override fun onCreate() {
        super.onCreate(); ctx = this
        val tv = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION || packageManager.hasSystemFeature("android.software.leanback")
        Dev.name = if (tv) "TV" else if (resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone"
    }
    companion object { lateinit var ctx: Context private set }
}

/** Background work with results delivered on the main thread. */
object Bg {
    val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(4)
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        pool.execute { val r = runCatching(work); r.exceptionOrNull()?.let { Log.w("Hearth", it) }; main.post { done(r) } }
    }
}

class Volume(val name: String, val root: File, val removable: Boolean) {
    val total get() = root.totalSpace
    val free get() = root.usableSpace
}

object Drives {
    fun all(): List<Volume> {
        val sm = App.ctx.getSystemService(StorageManager::class.java)
        val out = LinkedHashMap<String, Volume>()
        out[Environment.getExternalStorageDirectory().path] = Volume("This ${Dev.name}", Environment.getExternalStorageDirectory(), false)
        if (Build.VERSION.SDK_INT >= 30) sm.storageVolumes.forEach { v ->
            val d = v.directory ?: return@forEach
            if (v.isRemovable && d.path !in out) out[d.path] = Volume(v.getDescription(App.ctx) ?: "USB drive", d, true)
        } else App.ctx.getExternalFilesDirs(null).filterNotNull().forEach { f ->
            val d = File(f.path.substringBefore("/Android/"))
            if (d.path !in out) out[d.path] = Volume(sm.getStorageVolume(d)?.getDescription(App.ctx) ?: "USB drive", d, true)
        }
        return out.values.toList()
    }
    fun rootOf(f: File): File? = all().map { it.root }.filter { f.path == it.path || f.path.startsWith(it.path + "/") }.maxByOrNull { it.path.length }
}

/** One list of every file on the drives, shared by the library, search and storage screens. */
object Index {
    @Volatile private var cache: List<LocalNode>? = null
    @Volatile private var generation = 0
    fun invalidate() { generation++; cache = null }
    @Synchronized fun files(): List<LocalNode> {
        cache?.let { return it }
        val g = generation
        val out = ArrayList<LocalNode>()
        for (v in Drives.all()) {
            val stack = ArrayDeque<File>().apply { add(v.root) }
            while (stack.isNotEmpty()) for (f in stack.removeLast().listFiles().orEmpty()) {
                if (f.name.startsWith(".")) continue
                val n = LocalNode(f)
                if (n.isDir) { if (!n.isLink) stack.add(f) } else { n.size; n.modified; out += n }
            }
        }
        if (g == generation) cache = out
        return out
    }
}

class Job(val title: String, val doneText: String, val work: (Progress) -> Ops.Result) { val progress = Progress() }

/** Runs file jobs one after another and keeps going if the user leaves the app. */
object Jobs {
    private val exec = Executors.newSingleThreadExecutor()
    private val queue = ArrayDeque<Job>()
    val current: Job? get() = synchronized(queue) { queue.firstOrNull() }
    val waiting: Int get() = synchronized(queue) { (queue.size - 1).coerceAtLeast(0) }
    /** Called on the main thread: message, detail lines, worked. */
    var onFinished: ((String, List<String>, Boolean) -> Unit)? = null

    fun add(job: Job) {
        synchronized(queue) { queue.addLast(job) }
        // If Android refuses the background service the job still runs while the app is open.
        runCatching { App.ctx.startForegroundService(Intent(App.ctx, JobService::class.java)) }
        exec.execute {
            var msg = job.doneText; var lines = emptyList<String>(); var ok = true
            try {
                job.progress.check()
                val r = job.work(job.progress)
                if (r.errors.isNotEmpty()) { ok = false; msg = "${Format.count(r.errors.size, "problem")} while ${job.title.replaceFirstChar { it.lowercase() }}"; lines = r.errors }
                else if (r.skipped > 0) msg += " (${r.skipped} skipped)"
            } catch (e: Cancelled) { msg = "Stopped: ${job.title.replaceFirstChar { it.lowercase() }}"
            } catch (e: Throwable) {
                Log.w("Hearth", e); ok = false; msg = "${job.title} didn't work"
                lines = listOf(if (e is IOException) Ops.explain(e) else e.message ?: "Something went wrong")
            }
            Index.invalidate()
            val empty = synchronized(queue) { queue.removeFirst(); queue.isEmpty() }
            Bg.main.post {
                if (empty && current == null) JobService.live?.finish()
                onFinished?.invoke(msg, lines, ok)
            }
        }
    }
    fun cancelAll() = synchronized(queue) { queue.forEach { it.progress.cancelled = true } }
}

class JobService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private val tick = object : Runnable {
        override fun run() {
            val j = Jobs.current ?: return finish()
            getSystemService(NotificationManager::class.java).notify(1, note(j))
            Bg.main.postDelayed(this, 1000)
        }
    }
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        live = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("jobs", "File progress", NotificationManager.IMPORTANCE_LOW))
        val n = note(Jobs.current)
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(1, n)
        if (wake == null) wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hearth:jobs").apply { acquire(6 * 3600_000L) }
        Bg.main.removeCallbacks(tick); Bg.main.post(tick)
        return START_NOT_STICKY
    }
    private fun note(j: Job?): Notification = Notification.Builder(this, "jobs").setSmallIcon(R.drawable.ic_folder)
        .setContentTitle(j?.title ?: "Working").setProgress(100, j?.progress?.percent ?: 0, j?.progress?.total == 0L).setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
    fun finish() { Bg.main.removeCallbacks(tick); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    override fun onDestroy() { Bg.main.removeCallbacks(tick); wake?.let { if (it.isHeld) it.release() }; wake = null; live = null }
    companion object { var live: JobService? = null }
}
