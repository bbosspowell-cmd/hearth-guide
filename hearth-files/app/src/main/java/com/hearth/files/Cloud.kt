package com.hearth.files

import org.json.JSONObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.xml.parsers.DocumentBuilderFactory

/** Online storage. A file only appears there once its upload has finished, so no temporary names are needed. */
interface CloudNode : Node {
    /** Sends exactly [size] bytes, replacing any file with this name. */
    fun upload(src: InputStream, size: Long, sent: (Long) -> Unit)
    override fun output(): OutputStream = throw IOException("Make this on the ${Dev.name} first, then copy it to online storage")
}

internal object Http {
    class Bad(val code: Int, msg: String) : IOException(msg)
    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    fun open(url: String, method: String, headers: Map<String, String>, body: InputStream? = null, size: Long = 0, sent: (Long) -> Unit = {}): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 15_000; c.readTimeout = 60_000; c.instanceFollowRedirects = false; c.useCaches = false
        c.setRequestProperty("Accept-Encoding", "identity"); headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        try {
            if (body != null) {
                // Without this Java labels every upload as a web form.
                if (headers.keys.none { it.equals("Content-Type", true) }) c.setRequestProperty("Content-Type", "application/octet-stream")
                c.doOutput = true; c.setFixedLengthStreamingMode(size)
                val b = ByteArray(1 shl 16); var left = size; val o = c.outputStream
                while (left > 0) { val k = body.read(b, 0, minOf(left, b.size.toLong()).toInt()); if (k < 0) throw IOException("the file ended early"); o.write(b, 0, k); left -= k; sent(k.toLong()) }
                o.close()
            }
            c.responseCode
        } catch (e: java.net.UnknownHostException) { c.disconnect(); throw IOException("Can't reach the internet", e) } catch (e: Throwable) { c.disconnect(); throw e }
        return c
    }
    fun error(c: HttpURLConnection) = runCatching { c.errorStream?.use { it.readBytes().decodeToString() } }.getOrNull().orEmpty()
    fun text(c: HttpURLConnection) = c.inputStream.use { it.readBytes().decodeToString() }
    /** Closing the stream early (when seeking or cancelling) drops the connection instead of downloading the rest. */
    fun stream(c: HttpURLConnection): InputStream = object : FilterInputStream(c.inputStream) { override fun close() { c.disconnect(); runCatching { super.close() } } }
}

// ---- Amazon S3 and Google Cloud Storage (which accepts the same kind of requests) ----

class S3(val key: String, private val secret: String, private val region: String, val base: String, private val now: () -> Date = { Date() }) {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun hmac(k: ByteArray, s: String) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(s.toByteArray()) }
    private fun sha(s: String) = hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))
    fun encKey(k: String) = k.split('/').joinToString("/") { Http.enc(it) }

    /** Signs with AWS Signature Version 4. The secret itself is never sent. */
    fun sign(method: String, path: String, query: String, extra: Map<String, String>): Map<String, String> {
        val f = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now()); val day = f.substring(0, 8)
        val u = URL(base); val host = u.host + if (u.port > 0) ":${u.port}" else ""
        val h = (extra.filterKeys { it.startsWith("x-amz-") } + mapOf("host" to host, "x-amz-content-sha256" to "UNSIGNED-PAYLOAD", "x-amz-date" to f)).toSortedMap()
        val names = h.keys.joinToString(";"); val scope = "$day/$region/s3/aws4_request"
        val req = "$method\n$path\n$query\n${h.entries.joinToString("") { "${it.key}:${it.value}\n" }}\n$names\nUNSIGNED-PAYLOAD"
        val k = hmac(hmac(hmac(hmac("AWS4$secret".toByteArray(), day), region), "s3"), "aws4_request")
        val sig = hex(hmac(k, "AWS4-HMAC-SHA256\n$f\n$scope\n${sha(req)}"))
        return (h - "host") + extra + ("Authorization" to "AWS4-HMAC-SHA256 Credential=$key/$scope, SignedHeaders=$names, Signature=$sig")
    }

    fun call(method: String, objKey: String, q: Map<String, String> = emptyMap(), extra: Map<String, String> = emptyMap(), body: InputStream? = null, size: Long = 0, sent: (Long) -> Unit = {}, missingOk: Boolean = false): HttpURLConnection {
        val path = URL(base).path.trimEnd('/') + "/" + encKey(objKey)
        val query = q.toSortedMap().entries.joinToString("&") { "${Http.enc(it.key)}=${Http.enc(it.value)}" }
        val root = URL(base).let { "${it.protocol}://${it.authority}" }
        val c = Http.open(root + path + if (query.isEmpty()) "" else "?$query", method, sign(method, path, query, extra), body, size, sent)
        val code = c.responseCode
        if (code < 300 || (missingOk && code == 404)) return c
        val t = Http.error(c); val name = Regex("<Code>(.*?)</Code>").find(t)?.groupValues?.get(1).orEmpty(); c.disconnect()
        throw Http.Bad(code, when {
            name == "InvalidAccessKeyId" || name == "SignatureDoesNotMatch" -> "The access key or secret key isn't right"
            name == "NoSuchBucket" -> "There's no bucket with that name"
            name == "RequestTimeTooSkewed" -> "The ${Dev.name}'s clock is wrong. Fix the date and time in Settings"
            code == 301 || code == 307 || name == "AuthorizationHeaderMalformed" -> "The bucket is in a different region"
            code == 403 -> "This key isn't allowed to do that"; code == 404 -> "The file isn't there any more"
            else -> "The storage service said no ($code $name)"
        })
    }
    companion object {
        fun amazon(key: String, secret: String, bucket: String, region: String) = S3(key, secret, region, "https://s3.$region.amazonaws.com/$bucket")
        fun google(key: String, secret: String, bucket: String) = S3(key, secret, "auto", "https://storage.googleapis.com/$bucket")
        const val PART = 16 * 1024 * 1024
    }
}

/** [key] has no slash at the end; the top folder is "". */
class S3Node(private val s: S3, private val key: String, override val isDir: Boolean, private val top: String, private val known: Pair<Long, Long>? = null) : CloudNode {
    override val name get() = if (key.isEmpty()) top else key.substringAfterLast('/')
    override val path get() = "s3://${s.key}/$top" + if (key.isEmpty()) "" else "/$key"
    private val head: Pair<Long, Long>? by lazy {
        known ?: s.call("HEAD", key, missingOk = true).let { c -> if (c.responseCode == 404) null else (c.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L) to c.lastModified }
    }
    override val size get() = if (isDir) 0L else head?.first ?: 0L
    override val modified get() = if (isDir) 0L else head?.second ?: 0L
    private fun page(prefix: String, token: String?, max: Int) = Http.text(s.call("GET", "", buildMap { put("list-type", "2"); put("prefix", prefix); put("delimiter", "/"); put("max-keys", "$max"); token?.let { put("continuation-token", it) } }))
        .let { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it.byteInputStream()).documentElement }
    private fun org.w3c.dom.Element.all(t: String) = getElementsByTagName(t).let { l -> (0 until l.length).map { l.item(it) as org.w3c.dom.Element } }
    private fun org.w3c.dom.Element.one(t: String) = all(t).firstOrNull()?.textContent
    override fun exists(): Boolean = key.isEmpty() || (!isDir && head != null) || page("$key/", null, 1).let { it.all("Contents").isNotEmpty() || it.all("CommonPrefixes").isNotEmpty() }
    override fun list(): List<Node> {
        val pre = if (key.isEmpty()) "" else "$key/"; val out = ArrayList<Node>(); var token: String? = null
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        do {
            val d = page(pre, token, 1000)
            d.all("CommonPrefixes").forEach { val k = it.one("Prefix")!!.removeSuffix("/"); if (k.length > pre.length) out += S3Node(s, k, true, top) }
            d.all("Contents").forEach { val k = it.one("Key")!!; if (k != pre) out += S3Node(s, k, false, top, it.one("Size")!!.toLong() to (runCatching { f.parse(it.one("LastModified")!!)!!.time }.getOrDefault(0L))) }
            token = if (d.one("IsTruncated") == "true") d.one("NextContinuationToken") else null
        } while (token != null)
        return out
    }
    override fun child(name: String, dir: Boolean) = S3Node(s, if (key.isEmpty()) name else "$key/$name", dir, top)
    override fun parent(): Node? = if (key.isEmpty()) null else S3Node(s, key.substringBeforeLast('/', ""), true, top)
    override fun input(offset: Long) = if (offset > 0 && offset >= size) ByteArray(0).inputStream() else Http.stream(s.call("GET", key, extra = if (offset > 0) mapOf("Range" to "bytes=$offset-") else emptyMap()))
    override fun mkdir() { s.call("PUT", "$key/", body = ByteArray(0).inputStream()) }
    override fun delete() { s.call("DELETE", if (isDir) "$key/" else key, missingOk = true) }
    override fun renameTo(target: Node): Boolean {
        if (target !is S3Node || target.s !== s) return false
        if (isDir) throw IOException("Folders in this storage can't be renamed. Make a new folder and move the files into it")
        if (target.exists()) throw IOException("\"${target.name}\" already exists")
        // The service can only copy up to 5 GB in one step.
        if (size > 5_000_000_000L) return false
        val r = Http.text(s.call("PUT", target.key, extra = mapOf("x-amz-copy-source" to URL(s.base).path + "/" + s.encKey(key)), body = ByteArray(0).inputStream()))
        if ("<Error>" in r || S3Node(s, target.key, false, top).size != size) throw IOException("The storage service couldn't copy the file")
        delete(); return true
    }
    override fun upload(src: InputStream, size: Long, sent: (Long) -> Unit) {
        if (size <= S3.PART) { s.call("PUT", key, body = src, size = size, sent = sent); return }
        if (size > S3.PART * 10_000L) throw IOException("too big: online storage takes files up to 156 GB from this app")
        val id = Regex("<UploadId>(.*?)</UploadId>").find(Http.text(s.call("POST", key, mapOf("uploads" to ""), body = ByteArray(0).inputStream())))?.groupValues?.get(1) ?: throw IOException("The upload couldn't start")
        try {
            val tags = ArrayList<String>(); val buf = ByteArray(S3.PART); var left = size
            while (left > 0) {
                val want = minOf(left, buf.size.toLong()).toInt(); var n = 0
                while (n < want) { val k = src.read(buf, n, want - n); if (k < 0) throw IOException("the file ended early"); n += k; sent(0) }
                val q = mapOf("partNumber" to "${tags.size + 1}", "uploadId" to id); var tries = 0; var c: HttpURLConnection
                while (true) {
                    var part = 0L
                    try { c = s.call("PUT", key, q, body = buf.inputStream(0, want), size = want.toLong(), sent = { part += it; sent(it) }); break }
                    catch (e: Cancelled) { throw e } catch (e: IOException) { if ((e is Http.Bad && e.code < 500) || ++tries > 3) throw e; sent(-part); Thread.sleep(1500L * tries) }
                }
                tags += c.getHeaderField("ETag") ?: throw IOException("The upload was interrupted"); left -= want
            }
            val done = "<CompleteMultipartUpload>${tags.withIndex().joinToString("") { (i, t) -> "<Part><PartNumber>${i + 1}</PartNumber><ETag>$t</ETag></Part>" }}</CompleteMultipartUpload>".toByteArray()
            if ("<Error>" in Http.text(s.call("POST", key, mapOf("uploadId" to id), body = done.inputStream(), size = done.size.toLong()))) throw IOException("The upload couldn't be finished")
        } catch (e: Throwable) {
            // Otherwise the half-sent pieces stay in the bucket and cost money.
            runCatching { s.call("DELETE", key, mapOf("uploadId" to id)) }; throw e
        }
    }
}

// ---- Google Drive ----

class Drive(private val id: String, private val secret: String, private val refresh: String, private val api: String = "https://www.googleapis.com", private val auth: String = "https://oauth2.googleapis.com") {
    private var token = ""; private var until = 0L
    @Synchronized private fun token(): String {
        if (System.currentTimeMillis() > until) {
            val j = try { form("$auth/token", mapOf("client_id" to id, "client_secret" to secret, "refresh_token" to refresh, "grant_type" to "refresh_token")) }
                catch (e: Http.Bad) { throw IOException("Google signed this ${Dev.name} out. Remove Google Drive and connect it again", e) }
            token = j.getString("access_token"); until = System.currentTimeMillis() + (j.optLong("expires_in", 3600) - 120) * 1000
        }
        return token
    }
    fun call(method: String, url: String, headers: Map<String, String> = emptyMap(), body: InputStream? = null, size: Long = 0, sent: (Long) -> Unit = {}): HttpURLConnection {
        // Java can't send PATCH, so use Google's documented stand-in header.
        val m = if (method == "PATCH") "POST" else method
        val c = Http.open(if (url.startsWith("http")) url else api + url, m, headers + ("Authorization" to "Bearer ${token()}") + if (m != method) mapOf("X-HTTP-Method-Override" to method) else emptyMap(), body, size, sent)
        if (c.responseCode < 300) return c
        val t = Http.error(c); val code = c.responseCode; c.disconnect(); if (code == 401) until = 0
        throw Http.Bad(code, when { "storageQuotaExceeded" in t -> "Your Google Drive is full"; "accessNotConfigured" in t || "SERVICE_DISABLED" in t -> "Turn on the Google Drive API in your Google Cloud project first"; code == 404 -> "The file isn't there any more"; else -> "Google Drive said no ($code)" })
    }
    fun json(method: String, url: String, body: JSONObject? = null): JSONObject { val b = body?.toString()?.toByteArray(); return JSONObject(Http.text(call(method, url, if (b != null) mapOf("Content-Type" to "application/json; charset=UTF-8") else emptyMap(), b?.inputStream(), b?.size?.toLong() ?: 0))) }

    companion object {
        const val FIELDS = "id,name,mimeType,size,modifiedTime"; const val FOLDER = "application/vnd.google-apps.folder"
        fun form(url: String, f: Map<String, String>): JSONObject {
            val b = f.entries.joinToString("&") { "${it.key}=${Http.enc(it.value)}" }.toByteArray()
            val c = Http.open(url, "POST", mapOf("Content-Type" to "application/x-www-form-urlencoded"), b.inputStream(), b.size.toLong())
            if (c.responseCode < 300) return JSONObject(Http.text(c))
            val e = runCatching { JSONObject(Http.error(c)).optString("error") }.getOrDefault(""); throw Http.Bad(c.responseCode, e)
        }
        /** Asks only for files this app makes, never the rest of the person's Drive. */
        fun begin(id: String) = form("https://oauth2.googleapis.com/device/code", mapOf("client_id" to id, "scope" to "https://www.googleapis.com/auth/drive.file"))
        fun poll(id: String, secret: String, device: String) = form("https://oauth2.googleapis.com/token", mapOf("client_id" to id, "client_secret" to secret, "device_code" to device, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"))
    }
}

class DriveNode(private val d: Drive, override val name: String, private val up: DriveNode?, private val asDir: Boolean, private var meta: JSONObject? = null) : CloudNode {
    private var looked = meta != null
    override val path: String get() = if (up == null) "gdrive:/" else up.path.trimEnd('/') + "/" + name
    private fun id(): String = if (up == null) "root" else find()?.getString("id") ?: throw IOException("\"$name\" isn't in Google Drive any more")
    private fun query(q: String): List<JSONObject> { val out = ArrayList<JSONObject>(); var t = ""
        do { val j = d.json("GET", "/drive/v3/files?pageSize=1000&spaces=drive&q=${Http.enc(q)}&fields=${Http.enc("nextPageToken,files(${Drive.FIELDS})")}" + if (t.isEmpty()) "" else "&pageToken=${Http.enc(t)}")
            val a = j.getJSONArray("files"); for (i in 0 until a.length()) out += a.getJSONObject(i); t = j.optString("nextPageToken") } while (t.isNotEmpty())
        return out }
    private fun find(): JSONObject? { if (!looked) { val n = name.replace("\\", "\\\\").replace("'", "\\'"); val l = if (up!!.exists()) query("'${up.id()}' in parents and trashed=false and name='$n'") else emptyList()
        meta = l.firstOrNull { it.isDir() == asDir } ?: l.firstOrNull(); looked = true }; return meta }
    private fun JSONObject.isDir() = optString("mimeType") == Drive.FOLDER
    override val isDir get() = up == null || meta?.isDir() ?: asDir
    override val size get() = if (isDir) 0L else find()?.optString("size")?.toLongOrNull() ?: 0L
    override val modified get() = if (up == null) 0L else runCatching { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(meta!!.getString("modifiedTime"))!!.time }.getOrDefault(0L)
    override fun exists() = up == null || find() != null
    // Drive allows "/" in names; swap it so such a file can still be copied to the TV.
    override fun list(): List<Node> = query("'${id()}' in parents and trashed=false").map { DriveNode(d, it.getString("name").replace('/', '_'), this, it.isDir(), it) }
    override fun child(name: String, dir: Boolean) = DriveNode(d, name, this, dir)
    override fun parent() = up
    override fun input(offset: Long) = if (offset > 0 && offset >= size) ByteArray(0).inputStream() else Http.stream(d.call("GET", "/drive/v3/files/${id()}?alt=media", if (offset > 0) mapOf("Range" to "bytes=$offset-") else emptyMap()))
    override fun mkdir() { meta = d.json("POST", "/drive/v3/files?fields=${Http.enc(Drive.FIELDS)}", JSONObject().put("name", name).put("mimeType", Drive.FOLDER).put("parents", org.json.JSONArray().put(up!!.id()))); looked = true }
    /** Goes to Google Drive's own trash, where it stays for 30 days. */
    override fun delete() { d.json("PATCH", "/drive/v3/files/${id()}?fields=id", JSONObject().put("trashed", true)); meta = null }
    override fun renameTo(target: Node): Boolean {
        if (target !is DriveNode || target.d !== d) return false
        if (target.exists()) throw IOException("\"${target.name}\" already exists")
        val from = up!!.id(); val to = target.up!!.id()
        d.json("PATCH", "/drive/v3/files/${id()}?fields=id" + if (from != to) "&addParents=${Http.enc(to)}&removeParents=${Http.enc(from)}" else "", JSONObject().put("name", target.name)); return true
    }
    override fun upload(src: InputStream, size: Long, sent: (Long) -> Unit) {
        val old = find()?.getString("id"); val f = "uploadType=resumable&fields=${Http.enc(Drive.FIELDS)}"
        val b = JSONObject().apply { if (old == null) put("name", name).put("parents", org.json.JSONArray().put(up!!.id())) }.toString().toByteArray()
        val c = d.call(if (old == null) "POST" else "PATCH", if (old == null) "/upload/drive/v3/files?$f" else "/upload/drive/v3/files/$old?$f", mapOf("Content-Type" to "application/json; charset=UTF-8", "X-Upload-Content-Length" to "$size"), b.inputStream(), b.size.toLong())
        val to = c.getHeaderField("Location") ?: throw IOException("The upload couldn't start"); Http.text(c)
        meta = JSONObject(Http.text(d.call("PUT", to, emptyMap(), src, size, sent))); looked = true
    }
}

// ---- Saved accounts ----

class Account(val type: String, val name: String, val v: JSONObject) {
    val key get() = "$type:$name"
    fun open(): Node = when (type) {
        "drive" -> DriveNode(Drive(v.getString("id"), v.getString("secret"), v.getString("refresh")), "Google Drive", null, true)
        "gcs" -> S3Node(S3.google(v.getString("key"), v.getString("secret"), v.getString("bucket")), "", true, name)
        else -> S3Node(S3.amazon(v.getString("key"), v.getString("secret"), v.getString("bucket"), v.getString("region")), "", true, name)
    }
}
object Accounts {
    private val prefs get() = App.ctx.getSharedPreferences("cloud", android.content.Context.MODE_PRIVATE)
    fun all(): List<Account> = prefs.all.keys.sorted().mapNotNull { k -> runCatching { Account(k.substringBefore(':'), k.substringAfter(':'), JSONObject(Servers.dec(prefs.getString(k, "")!!))) }.getOrNull() }
    fun put(a: Account) = prefs.edit().putString(a.key, Servers.enc(a.v.toString())).apply()
    fun remove(a: Account) = prefs.edit().remove(a.key).apply()

    private val setup get() = App.ctx.getSharedPreferences("google", android.content.Context.MODE_PRIVATE)
    fun parseGoogle(t: String): Pair<String, String>? = runCatching { JSONObject(t).let { it.optJSONObject("installed") ?: it }.let { it.getString("client_id") to it.getString("client_secret") } }.getOrNull()
    fun saveGoogle(t: String): Boolean { if (parseGoogle(t) == null) return false; setup.edit().putString("file", Servers.enc(t)).apply(); return true }

    /** The sign-in file Google gives you to download: one that was picked, or any found on the drives. Nobody has to type it. */
    fun googleFile(): Pair<String, String>? = setup.getString("file", null)?.let { parseGoogle(Servers.dec(it)) }
        ?: Index.files().filter { it.name.startsWith("client_secret") && it.name.endsWith(".json") && it.size < 10_000 }.sortedByDescending { it.modified }.firstNotNullOfOrNull { f -> runCatching { f.file.readText() }.getOrNull()?.let { parseGoogle(it) } }
}
