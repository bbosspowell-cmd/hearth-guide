package com.hearth.files

import android.Manifest
import android.graphics.*
import android.os.Environment
import android.view.KeyEvent.*
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.io.File

/** Sends a key the way Android's ViewRootImpl does: to the window first, then as a focus move if nobody took it. */
private fun sendKey(v: View, code: Int) {
    val t = android.os.SystemClock.uptimeMillis()
    if (!v.dispatchKeyEvent(android.view.KeyEvent(t, t, ACTION_DOWN, code, 0))) {
        val dir = when (code) { KEYCODE_DPAD_UP -> View.FOCUS_UP; KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN; KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT; KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT; else -> 0 }
        if (dir != 0) { val f = v.findFocus(); if (f == null) v.requestFocus(dir) else f.focusSearch(dir)?.takeIf { it !== f }?.requestFocus(dir) }
    }
    v.dispatchKeyEvent(android.view.KeyEvent(t, t, ACTION_UP, code, 0))
}

/** Uses the real screens the way a person does: with the remote's arrows, OK and Back. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [29], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class RemoteTest {
    private lateinit var root: File
    private lateinit var c: ActivityController<MainActivity>
    private val a get() = c.get()
    private fun f(p: String, b: ByteArray = p.toByteArray()) = File(root, p).apply { parentFile!!.mkdirs(); writeBytes(b) }
    private fun picture(p: String, color: Int) { val b = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888); Canvas(b).apply { drawColor(color); drawCircle(420f, 160f, 90f, Paint().apply { this.color = -1 }) }; File(root, p).apply { parentFile!!.mkdirs() }.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) } }

    @Before fun up() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE)
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false); org.robolectric.shadows.ShadowEnvironment.setIsExternalStorageLegacy(true); Index.invalidate(); root = Environment.getExternalStorageDirectory(); root.listFiles()?.forEach { it.deleteRecursively() }
        f("Download/Holiday packing list.txt", "Passport\nChargers\nSunscreen".toByteArray()); f("Download/Router manual.pdf", ByteArray(900_000)); f("Download/VLC.apk", ByteArray(4_000_000))
        f("Movies/Big Buck Bunny.mkv", ByteArray(9_000_000)); f("Movies/Episode 2.mp4", ByteArray(3_000_000)); f("Movies/Episode 10.mp4", ByteArray(5_000_000)); f("Music/Song.mp3", ByteArray(2_000_000))
        picture("Pictures/Beach.png", Color.rgb(40, 120, 160)); picture("Pictures/Garden.png", Color.rgb(70, 130, 70)); picture("Pictures/Sunset.png", Color.rgb(200, 100, 50))
        c = Robolectric.buildActivity(MainActivity::class.java).setup(); settle()
    }
    @After fun down() { c.pause().stop().destroy() }

    private fun settle() { repeat(12) { ShadowLooper.idleMainLooper(60, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(25) } }
    private fun press(vararg k: Int) = k.forEach { sendKey((sheet() ?: a.window.decorView), it); settle() }
    private fun texts(v: View): List<String> = if (v.visibility != View.VISIBLE) emptyList() else if (v is TextView) listOf(v.text.toString()) else if (v is ViewGroup) (0 until v.childCount).flatMap { texts(v.getChildAt(it)) } else emptyList()
    private fun sheet() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView
    private fun focused() = ((sheet() ?: a.window.decorView).findFocus())?.let { texts(it) }.orEmpty()
    private fun goTo(label: String, key: Int, max: Int = 30) { repeat(max) { if (focused().any { it.startsWith(label) }) return; press(key) }; fail("Never reached \"$label\"; focus is on ${focused()}") }
    private fun rail(label: String) { goToRail(); repeat(20) { press(KEYCODE_DPAD_UP) }; goTo(label, KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_CENTER) }
    private fun goToRail() { repeat(8) { val v = a.window.decorView.findFocus(); val at = IntArray(2); v?.getLocationInWindow(at); if (v != null && at[0] < 60) return; press(KEYCODE_DPAD_LEFT) }; fail("Couldn't get to the side menu from ${focused()}") }
    private fun menu(label: String) { press(KEYCODE_MENU); goTo(label, KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_CENTER) }
    private fun shot(name: String) { val dir = System.getProperty("shots") ?: return
        val b = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888); val cv = Canvas(b); a.window.decorView.draw(cv); sheet()?.let { cv.drawColor(0x99000000.toInt()); it.draw(cv) }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }

    @Test fun openFolderAndComeBack() {
        assertEquals("Hearth Files TV", a.getString(R.string.app_name)); assertEquals("Download", focused()[0]); press(KEYCODE_DPAD_DOWN); assertEquals("Movies", focused()[0]); shot("1-home")
        press(KEYCODE_DPAD_CENTER); goTo("Episode 2", KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_DOWN); assertEquals("Episode 10.mp4", focused()[0]); press(KEYCODE_DPAD_DOWN); assertEquals("Episode 10.mp4", focused()[0])
        press(KEYCODE_BACK); assertEquals("Movies", focused()[0])
        press(KEYCODE_BACK); assertTrue(focused().toString(), focused()[0] == "This TV"); press(KEYCODE_DPAD_RIGHT); assertEquals("Movies", focused()[0])
    }
    @Test fun copyThenDeleteThenRestore() {
        press(KEYCODE_DPAD_CENTER); goTo("Holiday", KEYCODE_DPAD_DOWN); press(KEYCODE_MENU); shot("2-menu"); press(KEYCODE_BACK); menu("Copy")
        press(KEYCODE_BACK); goTo("Music", KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_CENTER); press(KEYCODE_DPAD_UP); assertEquals("Copy 1 item here", focused()[0]); shot("3-paste"); press(KEYCODE_DPAD_CENTER); settle()
        val t = File(root, "Music/Holiday packing list.txt"); assertTrue(t.exists()); assertTrue(File(root, "Download/Holiday packing list.txt").exists())
        goTo("Holiday", KEYCODE_DPAD_UP); menu("Delete"); assertEquals("Move to recycle bin", focused()[0]); press(KEYCODE_DPAD_CENTER); settle(); assertFalse(t.exists())
        assertEquals("Song.mp3", focused()[0])
        rail("Recycle bin"); goTo("Holiday", KEYCODE_DPAD_DOWN); shot("4-bin"); press(KEYCODE_DPAD_CENTER); assertEquals("Put it back", focused()[0]); press(KEYCODE_DPAD_CENTER); settle(); assertTrue(t.exists())
    }
    @Test fun moveSeveral() {
        goTo("Movies", KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_CENTER); menu("Pick several"); press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER); shot("5-pick")
        press(KEYCODE_DPAD_UP, KEYCODE_DPAD_UP); assertEquals("Do something with 2", focused()[0]); press(KEYCODE_DPAD_CENTER); goTo("Move", KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_CENTER)
        press(KEYCODE_BACK); goTo("Pictures", KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_CENTER); press(KEYCODE_DPAD_UP, KEYCODE_DPAD_CENTER); settle()
        assertEquals(listOf("Episode 10.mp4"), File(root, "Movies").list()!!.toList()); assertTrue(File(root, "Pictures/Big Buck Bunny.mkv").exists())
    }
    @Test fun renameAndNewFolder() {
        press(KEYCODE_DPAD_UP); assertEquals("New folder", focused()[0]); press(KEYCODE_DPAD_CENTER)
        (sheet()!!.findFocus() as EditText).setText("Kids"); shot("6-new"); goTo("Create", KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_CENTER); assertTrue(File(root, "Kids").isDirectory); assertEquals("Kids", focused()[0])
        menu("Rename"); (sheet()!!.findFocus() as EditText).setText("Music"); goTo("Rename", KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_CENTER); assertTrue(texts(sheet()!!).any { "already exists" in it }); press(KEYCODE_DPAD_CENTER)
        menu("Rename"); (sheet()!!.findFocus() as EditText).setText("Family"); goTo("Rename", KEYCODE_DPAD_DOWN); press(KEYCODE_DPAD_CENTER); assertTrue(File(root, "Family").isDirectory); assertEquals("Family", focused()[0])
    }
    @Test fun library() {
        rail("Photos"); settle(); shot("7-photos"); goTo("Beach", KEYCODE_DPAD_RIGHT, 3)
        rail("Free up space"); settle(); goTo("Big Buck", KEYCODE_DPAD_DOWN); shot("8-space")
    }
    @Test fun otherScreens() { rail("Apps"); settle(); shot("9-apps"); rail("Send files"); settle(); shot("10-send"); rail("Network"); settle(); shot("11-net"); press(KEYCODE_DPAD_RIGHT); press(KEYCODE_DPAD_UP); goTo("Add a computer", KEYCODE_DPAD_LEFT, 2); press(KEYCODE_DPAD_CENTER); shot("12-add"); press(KEYCODE_BACK)
        rail("Online storage"); settle(); press(KEYCODE_DPAD_CENTER); goTo("Google Drive", KEYCODE_DPAD_DOWN, 3); press(KEYCODE_DPAD_CENTER); settle(); goTo("I've added the file", KEYCODE_DPAD_DOWN, 2); shot("13-google") }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class FirstRunTest {
    @Test fun asksForAccess() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false); org.robolectric.shadows.ShadowEnvironment.addExternalDir("tv")
        val app = RuntimeEnvironment.getApplication(); shadowOf(app.getSystemService(android.app.AppOpsManager::class.java)).setMode("android:manage_external_storage", android.os.Process.myUid(), app.packageName, android.app.AppOpsManager.MODE_ERRORED)
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); ShadowLooper.idleMainLooper()
        val b = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888); c.get().window.decorView.draw(Canvas(b)); System.getProperty("shots")?.let { d -> File(d, "0-welcome.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        sendKey(c.get().window.decorView, KEYCODE_DPAD_CENTER); ShadowLooper.idleMainLooper()
        assertEquals(listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), shadowOf(c.get()).lastRequestedPermission.requestedPermissions.toList())
    }
}

/** The same app on a phone held upright, used by touch. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xhdpi")
class PhoneTest {
    private lateinit var c: ActivityController<MainActivity>
    private fun settle() { repeat(12) { ShadowLooper.idleMainLooper(60, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(25) } }
    private fun sheet() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView
    private fun find(v: View, t: String): TextView? = if (!v.isShown) null else if (v is TextView) v.takeIf { it.text.toString() == t } else if (v is ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it), t) } else null
    private fun on(t: String) = find(sheet() ?: c.get().window.decorView, t)
    private fun row(t: String): View { var v: View = on(t) ?: throw AssertionError("\"$t\" isn't on screen"); while (!v.isClickable) v = v.parent as View; return v }
    private fun tap(t: String) { row(t).performClick(); settle() }
    private fun menu() { c.get().window.decorView.let { d -> ArrayList<View>().also { d.findViewsWithText(it, "Menu", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION) }.first { it.isShown }.performClick() }; settle() }
    private fun shot(name: String) { val dir = System.getProperty("shots") ?: return; val v = c.get().window.decorView; val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888); val cv = Canvas(b); v.draw(cv); sheet()?.let { cv.drawColor(0x99000000.toInt()); it.draw(cv) }; File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }

    @Test fun byTouch() {
        val app = RuntimeEnvironment.getApplication(); shadowOf(app).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE)
        org.robolectric.shadows.ShadowEnvironment.addExternalDir("p"); org.robolectric.shadows.ShadowEnvironment.setIsExternalStorageLegacy(true)
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true); Index.invalidate()
        val root = Environment.getExternalStorageDirectory(); File(root, "Download").mkdirs(); File(root, "Pictures").mkdirs(); File(root, "Download/A fairly long holiday packing list name.txt").writeText("x")
        c = Robolectric.buildActivity(MainActivity::class.java).setup(); settle()
        assertEquals("Hearth Files Phone", c.get().getString(R.string.app_name)); assertNotNull(on("This phone")); assertNull(on("Online storage")); shot("p1-home")
        tap("Download"); row("A fairly long holiday packing list name.txt").performLongClick(); settle(); shot("p2-menu"); tap("Share")
        assertEquals(android.content.Intent.ACTION_CHOOSER, shadowOf(c.get()).nextStartedActivity.action)
        c.get().onBackPressedDispatcher.onBackPressed(); settle(); assertNotNull(on("Pictures"))
        menu(); shot("p3-drawer"); tap("Online storage"); assertNull(on("Recycle bin")); tap("Connect"); tap("Google Drive"); shot("p4-google"); assertNotNull(on("1. Open the steps")); assertNotNull(on("2. Choose the file")); tap("Not now")
        menu(); tap("Send files"); shot("p5-send")
        c.get().onBackPressedDispatcher.onBackPressed(); settle(); assertNotNull(on("Pictures")); assertFalse(c.get().isFinishing)
        c.get().onBackPressedDispatcher.onBackPressed(); assertTrue(c.get().isFinishing)
    }
}
