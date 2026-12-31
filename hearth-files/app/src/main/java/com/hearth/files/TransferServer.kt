package com.hearth.files

import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * A small web server so a phone or computer on the same Wi-Fi can send and fetch files.
 * It runs only while the Send files screen is open, and every visitor needs the PIN (or the QR code).
 */
class TransferServer(private val page: String, private val roots: () -> List<Pair<String, File>>, private val onReceived: (File) -> Unit) {
    private val rnd = SecureRandom()
    val pin: String = "%06d".format(rnd.nextInt(1_000_000))
    val token: String = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    @Volatile private var failures = 0
    private var socket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(6)
    private val open = java.util.Collections.synchronizedSet(HashSet<Socket>())
    val port: Int get() = socket?.localPort ?: 0

    fun start() {
        val s = runCatching { ServerSocket(8080) }.getOrElse { ServerSocket(0) }
        socket = s
        Thread({
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { break }
                open += c
                try { pool.execute { serve(c) } } catch (e: Exception) { open -= c; c.close() }
            }
        }, "transfer").start()
    }

    fun stop() {
        runCatching { socket?.close() }
        synchronized(open) { open.toList() }.forEach { runCatching { it.close() } }
        pool.shutdown()
    }

    private class Req(val method: String, val path: String, val q: Map<String, String>, val h: Map<String, String>, val body: InputStream)
    private class Http(val code: Int, msg: String) : IOException(msg)

    private fun serve(c: Socket) {
        try {
            c.use {
                it.soTimeout = 30_000
                val o = it.getOutputStream()
                try {
                    handle(parse(BufferedInputStream(it.getInputStream(), 1 shl 16), o), o)
                } catch (e: Http) {
                    reply(o, e.code, "text/plain; charset=utf-8", (e.message ?: "").toByteArray())
                }
                o.flush()
                // Let the client read our answer before the socket goes away.
                it.shutdownOutput(); it.soTimeout = 500
                runCatching { val b = ByteArray(8192); var n = 0; while (n < 2048 && it.getInputStream().read(b) >= 0) n++ }
            }
        } catch (_: Exception) {
        } finally { open -= c }
    }

    private fun parse(i: InputStream, o: OutputStream): Req {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = i.read(); if (b < 0) throw IOException("closed")
            head.append(b.toChar()); if (head.length > 16384) throw Http(431, "Request too large")
        }
        val lines = head.toString().trim().split("\r\n")
        val first = lines[0].split(' '); if (first.size < 3) throw Http(400, "Bad request")
        val h = lines.drop(1).associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        val q = first[1].substringAfter('?', "").split('&').filter { it.contains('=') }
            .associate { it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrElse { throw Http(400, "Bad request") } }
        if (h["expect"].equals("100-continue", true)) { o.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); o.flush() }
        return Req(first[0], first[1].substringBefore('?'), q, h, i)
    }

    private fun same(a: String?, b: String) = a != null && MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private fun handle(r: Req, o: OutputStream) {
        val cookie = "Set-Cookie: hf=$token; Path=/; HttpOnly; SameSite=Strict\r\n"
        if (r.path == "/" && same(r.q["k"], token)) return reply(o, 303, "text/plain", ByteArray(0), cookie + "Location: /\r\n")
        if (r.path == "/" && r.method == "GET") return reply(o, 200, "text/html; charset=utf-8", page.toByteArray())
        if (r.path == "/login" && r.method == "POST") {
            synchronized(this) {
                if (failures >= 10) throw Http(429, "Too many wrong PINs. Reopen Send files on the ${Dev.name}.")
                if (!same(r.h["x-pin"], pin)) { failures++; throw Http(403, "That PIN doesn't match") }
            }
            return reply(o, 200, "text/plain", "ok".toByteArray(), cookie)
        }
        val sent = r.h["cookie"]?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("hf=") }?.substring(3)
        if (!same(sent, token)) throw Http(401, "Enter the PIN shown on the ${Dev.name}")
        when {
            r.path == "/list" && r.method == "GET" -> list(r, o)
            r.path == "/get" && r.method == "GET" -> download(r, o)
            // Another website can't add this header, so it can't trigger uploads.
            r.path == "/put" && r.method == "PUT" && r.h["x-hearth"] == "1" -> upload(r, o)
            else -> throw Http(404, "Not found")
        }
    }

    /** Resolves a path and refuses anything outside the drives. */
    private fun safe(p: String?): File {
        val f = File(p ?: throw Http(400, "Missing path")).canonicalFile
        if (roots().none { (_, r) -> val c = r.canonicalPath; f.path == c || f.path.startsWith("$c/") }) throw Http(403, "Not allowed")
        if (!f.exists()) throw Http(404, "Not found")
        return f
    }

    private fun list(r: Req, o: OutputStream) {
        val p = r.q["dir"].orEmpty()
        val items = if (p.isEmpty()) roots().map { (n, f) -> json(n, f.canonicalPath, true, 0) } else {
            val d = safe(p)
            Sort.NAME.apply(d.listFiles().orEmpty().filter { !it.name.startsWith(".") }.map { LocalNode(it) })
                .map { json(it.name, it.path, it.isDir, it.size) }
        }
        reply(o, 200, "application/json; charset=utf-8", "[${items.joinToString(",")}]".toByteArray())
    }

    private fun json(n: String, p: String, d: Boolean, s: Long) = "{\"n\":${str(n)},\"p\":${str(p)},\"d\":$d,\"s\":${str(if (d) "" else Format.size(s))}}"
    private fun str(s: String) = buildString {
        append('"')
        for (c in s) if (c == '"' || c == '\\' || c.code < 32) append("\\u%04x".format(c.code)) else append(c)
        append('"')
    }

    private fun download(r: Req, o: OutputStream) {
        val f = safe(r.q["f"]); if (f.isDirectory) throw Http(400, "That's a folder")
        val name = URLEncoder.encode(f.name, "UTF-8").replace("+", "%20")
        val len = f.length()
        val m = Regex("bytes=(\\d+)-(\\d*)").matchEntire(r.h["range"].orEmpty())
        val from = m?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val to = (m?.groupValues?.get(2)?.toLongOrNull() ?: (len - 1)).coerceAtMost(len - 1)
        if (m != null && (from >= len || to < from)) throw Http(416, "Bad range")
        var left = to - from + 1
        LocalNode(f).input(from).use { i ->
            o.write(("HTTP/1.1 ${if (m != null) "206 Partial Content" else "200 OK"}\r\nContent-Type: application/octet-stream\r\nContent-Length: $left\r\n" +
                (if (m != null) "Content-Range: bytes $from-$to/$len\r\n" else "") +
                "Accept-Ranges: bytes\r\nContent-Disposition: attachment; filename*=UTF-8''$name\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").toByteArray())
            val b = ByteArray(1 shl 16)
            while (left > 0) { val k = i.read(b, 0, minOf(left, b.size.toLong()).toInt()); if (k < 0) break; o.write(b, 0, k); left -= k }
        }
    }

    private fun upload(r: Req, o: OutputStream) {
        val dir = safe(r.q["dir"]); if (!dir.isDirectory) throw Http(400, "That's not a folder")
        val name = r.q["name"].orEmpty()
        Ops.nameProblem(name)?.let { throw Http(400, it) }
        val len = r.h["content-length"]?.toLongOrNull()?.takeIf { it >= 0 } ?: throw Http(411, "Missing size")
        if (len > dir.usableSpace) throw Http(507, "Not enough space on the ${Dev.name}")
        val d = LocalNode(dir)
        val part = d.child(synchronized(this) { Ops.uniqueName(d, name + Ops.PART).also { File(dir, it).createNewFile() } })
        try {
            var left = len
            part.output().use { f ->
                val b = ByteArray(1 shl 16)
                while (left > 0) {
                    val k = r.body.read(b, 0, minOf(left, b.size.toLong()).toInt())
                    if (k < 0) throw IOException("The connection dropped")
                    f.write(b, 0, k); left -= k
                }
            }
            val t = synchronized(this) { d.child(Ops.uniqueName(d, name)).also { if (!part.renameTo(it)) throw IOException("Couldn't save the file") } }
            onReceived(t.file)
        } catch (e: Exception) {
            part.file.delete()
            throw Http(500, if (e is IOException) Ops.explain(e) else "Couldn't save the file")
        }
        reply(o, 200, "text/plain", "ok".toByteArray())
    }

    private fun reply(o: OutputStream, code: Int, type: String, body: ByteArray, extra: String = "") {
        o.write(("HTTP/1.1 $code ${if (code < 400) "OK" else "Error"}\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n$extra" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").toByteArray())
        o.write(body)
    }
}
