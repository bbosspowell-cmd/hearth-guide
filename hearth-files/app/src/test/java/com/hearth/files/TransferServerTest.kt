package com.hearth.files

import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.net.URLEncoder

class TransferServerTest {
    @get:Rule val tmp = TemporaryFolder()
    lateinit var root: File; lateinit var s: TransferServer
    @Before fun up() { root = tmp.newFolder("root"); File(tmp.root, "secret.txt").writeText("no"); s = TransferServer("<html>", { listOf("TV" to root) }) {}; s.start() }
    @After fun down() = s.stop()
    private fun e(x: String) = URLEncoder.encode(x, "UTF-8")
    private fun req(m: String, p: String, auth: Boolean = true, body: ByteArray? = null, vararg h: Pair<String, String>): Pair<Int, String> {
        val c = URL("http://127.0.0.1:${s.port}$p").openConnection() as HttpURLConnection
        c.requestMethod = m; c.instanceFollowRedirects = false; if (auth) c.setRequestProperty("Cookie", "hf=${s.token}")
        h.forEach { c.setRequestProperty(it.first, it.second) }
        if (body != null) { c.doOutput = true; c.setFixedLengthStreamingMode(body.size); c.outputStream.use { it.write(body) } }
        val code = c.responseCode
        return code to ((if (code < 400) c.inputStream else c.errorStream)?.readBytes()?.toString(Charsets.UTF_8) ?: "")
    }
    @Test fun needsAuth() {
        assertEquals(200, req("GET", "/", false).first); assertEquals(401, req("GET", "/list", false).first)
        assertEquals(401, req("GET", "/get?f=${e(root.path)}", false).first); assertEquals(303, req("GET", "/?k=${s.token}", false).first)
        assertEquals(200, req("POST", "/login", false, ByteArray(0), "X-Pin" to s.pin).first)
        repeat(10) { assertEquals(403, req("POST", "/login", false, ByteArray(0), "X-Pin" to "x").first) }
        assertEquals(429, req("POST", "/login", false, ByteArray(0), "X-Pin" to s.pin).first)
    }
    @Test fun uploadDownload() {
        val data = ByteArray(700_000) { (it % 251).toByte() }; val q = "/put?dir=${e(root.path)}&name=${e("Ünï #1 & \"x.bin".replace("\"", ""))}"
        assertEquals(404, req("PUT", q, true, data).first)
        repeat(2) { assertEquals(200, req("PUT", q, true, data, "X-Hearth" to "1").first) }
        val f = File(root, "Ünï #1 & x.bin"); assertArrayEquals(data, f.readBytes()); assertTrue(File(root, "Ünï #1 & x (2).bin").exists())
        assertTrue(req("GET", "/list?dir=${e(root.path)}").second.contains("Ünï #1"))
        File(root, "t.txt").writeText("0123456789")
        assertEquals(206 to "345", req("GET", "/get?f=${e(File(root, "t.txt").path)}", true, null, "Range" to "bytes=3-5"))
    }
    @Test fun staysInsideDrives() {
        for (p in listOf("${root.path}/../secret.txt", "/etc/passwd", "${root.path}x")) assertEquals(p, 403, req("GET", "/get?f=${e(p)}").first)
        assertEquals(400, req("PUT", "/put?dir=${e(root.path)}&name=${e("../x")}", true, ByteArray(1), "X-Hearth" to "1").first)
        assertEquals(403, req("PUT", "/put?dir=${e(tmp.root.path)}&name=x", true, ByteArray(1), "X-Hearth" to "1").first)
    }
    @Test fun brokenUploadLeavesNothing() {
        Socket("127.0.0.1", s.port).use { it.getOutputStream().write("PUT /put?dir=${e(root.path)}&name=a HTTP/1.1\r\nCookie: hf=${s.token}\r\nX-Hearth: 1\r\nContent-Length: 100\r\n\r\nabc".toByteArray()); it.shutdownOutput(); it.getInputStream().readBytes() }
        assertEquals(0, root.listFiles()!!.size)
    }
}
