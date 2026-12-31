package com.hearth.files

import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CloudTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun exercise(top: Node, folderRename: Boolean) {
        val a = File(tmp.root, "a/x").apply { mkdirs() }; val big = ByteArray(20_000_000) { (it * 7).toByte() }; val odd = "50% & é+'s #2.txt"
        File(a, "big.bin").writeBytes(big); File(a, odd).writeText("new"); File(a, "empty").writeText("")
        fun go(s: Node, d: Node, c: Conflict, m: Boolean) = assertEquals(emptyList<String>(), Ops.transfer(listOf(s), d, c, m, Progress()).errors)
        go(LocalNode(a.parentFile!!), top, Conflict.SKIP, false)
        val x = top.child("a", true).child("x", true); assertEquals(setOf("big.bin", odd, "empty"), x.list().map { it.name }.toSet())
        assertArrayEquals(big.copyOfRange(19_000_000, 20_000_000), x.child("big.bin").input(19_000_000).use { it.readBytes() })
        File(a, odd).writeText("newer"); go(LocalNode(File(a, odd)), x, Conflict.REPLACE, false); assertEquals("newer", x.child(odd).input().use { it.readBytes().decodeToString() }); assertEquals(3, x.list().size)
        go(LocalNode(File(a, odd)), x, Conflict.KEEP_BOTH, false); assertEquals(4, x.list().size)
        Ops.rename(x.child(odd), "c.txt"); try { Ops.rename(x.child("c.txt"), "big.bin"); fail() } catch (_: IOException) {}
        if (folderRename) Ops.rename(x, "y") else go(x, top, Conflict.SKIP, true)
        val y = if (folderRename) top.child("a", true).child("y", true) else top.child("x", true)
        // A cancelled upload must leave the old file alone and nothing half-sent.
        val p = Progress(); val stop = object : Node by LocalNode(File(a, "big.bin")) { override fun input(offset: Long) = LocalNode(File(a, "big.bin")).input().also { p.cancelled = true } }
        try { Ops.transfer(listOf(stop), y, Conflict.REPLACE, false, p); fail() } catch (_: Cancelled) {}
        val back = LocalNode(tmp.newFolder("back")); go(y, back, Conflict.SKIP, true); assertArrayEquals(big, File(back.file, y.name + "/big.bin").readBytes()); assertFalse(y.exists())
        Ops.deleteTree(top.child("a", true), Progress()); assertTrue(top.list().isEmpty())
    }

    /** Needs a test S3 server: set HEARTH_S3 to its address, with an empty bucket called "bucket". */
    @Test fun s3() { val h = System.getenv("HEARTH_S3"); assumeTrue(h != null); exercise(S3Node(S3("test", "test", "us-east-1", "$h/bucket"), "", true, "bucket"), false) }

    /** Checks our signature against a published AWS example's method, computed by Amazon's own library. */
    @Test fun signature() {
        val s = S3("AKIAEXAMPLE", "secret/KEY", "eu-west-2", "https://s3.eu-west-2.amazonaws.com/bkt", { java.util.Date(1_700_000_000_000) })
        assertEquals(SIG, s.sign("GET", "/bkt/a%20b/%C3%A9%2B.txt", "list-type=2&prefix=a%2F", emptyMap())["Authorization"]!!.substringAfter("Signature="))
    }

    private class Exchange(val c: java.net.Socket) {
        val i = c.getInputStream().buffered()
        val lines = buildString { while (!endsWith("\r\n\r\n")) append(i.read().also { if (it < 0) throw IOException() }.toChar()) }.trim().split("\r\n")
        val method = lines[0].split(' ')[0]; val uri = URI(lines[0].split(' ')[1]); var location: String? = null
        fun head(n: String) = lines.drop(1).firstOrNull { it.startsWith("$n:", true) }?.substringAfter(':')?.trim()
        // A dropped connection throws here, so a half-sent file is never stored, as with the real service.
        val body = (head("Content-Length")?.toInt() ?: 0).let { n -> i.readNBytes(n).also { if (it.size < n) throw IOException() } }
        fun reply(code: Int, b: ByteArray) { c.getOutputStream().apply { write("HTTP/1.1 $code X\r\nContent-Length: ${b.size}\r\nConnection: close\r\n${location?.let { "Location: $it\r\n" } ?: ""}\r\n".toByteArray()); write(b); flush() } }
    }

    /** A small imitation of the parts of Google Drive this app uses. */
    @Test fun drive() {
        class F(val id: String, var name: String, var parent: String, val dir: Boolean, var data: ByteArray = ByteArray(0), var gone: Boolean = false)
        val all = java.util.Collections.synchronizedList(ArrayList<F>()); val s = ServerSocket(0); val base = "http://127.0.0.1:${s.localPort}"; var n = 0
        fun handle(x: Exchange) {
            fun out(c: Int, b: ByteArray) = x.reply(c, b)
            fun js(f: F) = JSONObject().put("id", f.id).put("name", f.name).put("mimeType", if (f.dir) Drive.FOLDER else "x/y").put("modifiedTime", "2026-01-02T03:04:05.000Z").apply { if (!f.dir) put("size", "${f.data.size}") }
            try {
                val q = x.uri.rawQuery.orEmpty().split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }; val p = x.uri.path
                val m = x.head("X-HTTP-Method-Override") ?: x.method; val body = x.body; val id = p.substringAfterLast('/')
                if (p == "/token") return out(200, """{"access_token":"T","expires_in":3600}""".toByteArray())
                if (x.head("Authorization") != "Bearer T") return out(401, ByteArray(0))
                when {
                    m == "GET" && p == "/drive/v3/files" -> { val g = Regex("'(.*?)' in parents and trashed=false(?: and name='(.*)')?").matchEntire(q["q"]!!)!!; val nm = g.groups[2]?.value?.replace("\\'", "'")
                        out(200, JSONObject().put("files", JSONArray(all.filter { !it.gone && it.parent == g.groupValues[1] && (nm == null || it.name == nm) }.map { js(it) })).toString().toByteArray()) }
                    m == "GET" -> { val f = all.first { it.id == id }; val r = x.head("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt(); out(if (r == null) 200 else 206, f.data.copyOfRange(r ?: 0, f.data.size)) }
                    p == "/session" -> { if (body.size.toString() != q["size"]) return; val f = all.firstOrNull { it.id == q["id"] } ?: F(q["id"]!!, q["name"]!!, q["parent"]!!, false).also { all += it }; f.data = body; out(200, js(f).toString().toByteArray()) }
                    p.startsWith("/upload") -> { val j = JSONObject(body.decodeToString()); x.location = ("$base/session?size=${x.head("X-Upload-Content-Length")}&id=${if (m == "POST") "i${n++}" else id}&name=${Http.enc(j.optString("name"))}&parent=${j.optJSONArray("parents")?.getString(0)}"); out(200, ByteArray(0)) }
                    m == "POST" -> { val j = JSONObject(body.decodeToString()); val f = F("i${n++}", j.getString("name"), j.getJSONArray("parents").getString(0), true); all += f; out(200, js(f).toString().toByteArray()) }
                    m == "PATCH" -> { val j = JSONObject(body.decodeToString()); val f = all.first { it.id == id }; if (j.optBoolean("trashed")) f.gone = true; if (j.has("name")) f.name = j.getString("name"); q["addParents"]?.let { f.parent = it }; out(200, js(f).toString().toByteArray()) }
                    else -> out(400, ByteArray(0))
                }
            } catch (e: Throwable) { runCatching { out(500, e.toString().toByteArray()) } }
        }
        Thread { while (!s.isClosed) { val c = try { s.accept() } catch (e: IOException) { break }; Thread { runCatching { c.use { handle(Exchange(it)) } } }.start() } }.start()
        try { exercise(DriveNode(Drive("i", "s", "r", base, base), "Google Drive", null, true), true) } finally { s.close() }
    }
    private val SIG = "7674494494248378a3e05df081f1ec86b240734d71bdb0bb82f5c6833c0b35bd"
}
