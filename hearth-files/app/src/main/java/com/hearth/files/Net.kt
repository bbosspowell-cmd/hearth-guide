package com.hearth.files

import android.content.Context
import android.net.ConnectivityManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbException
import jcifs.smb.SmbFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Server(val host: String, val name: String, val user: String, val pass: String)

/** A file or folder on a computer or NAS (Windows sharing, also called SMB). */
class SmbNode(val f: SmbFile, dir: Boolean? = null, private val label: String? = null) : Node {
    override val name: String get() = label ?: f.name.trimEnd('/')
    override val path: String get() = f.canonicalPath
    override val isDir: Boolean by lazy { dir ?: io { f.isDirectory } }
    override val size: Long by lazy { if (isDir) 0L else io { f.length() } }
    override val modified: Long by lazy { runCatching { f.lastModified() }.getOrDefault(0) }
    override fun exists() = io { f.exists() }
    override fun list() = io { f.listFiles().filter { !it.name.trimEnd('/').endsWith("$") }.map { SmbNode(it, it.isDirectory) } }
    override fun child(name: String, dir: Boolean) = SmbNode(SmbFile(f, if (dir) "$name/" else name))
    override fun parent(): Node? = f.parent?.takeIf { it.count { c -> c == '/' } > 3 }?.let { SmbNode(SmbFile(it, f.context), true) }
    override fun input(offset: Long): InputStream = io { val s = f.inputStream; if (offset > 0) s.skip(offset); s }
    override fun output(): OutputStream = io { f.outputStream }
    override fun mkdir() = io { f.mkdir() }
    override fun delete() = io { f.delete() }
    override fun renameTo(target: Node): Boolean {
        if (target !is SmbNode || target.f.server != f.server || target.f.share != f.share) return false
        if (target.exists() && !target.name.equals(name, true)) throw IOException("\"${target.name}\" already exists")
        io { f.renameTo(target.f) }; return true
    }
    override fun touch(time: Long) { if (time > 0) runCatching { f.lastModified = time } }
    override fun freeSpace() = runCatching { f.diskFreeSpace }.getOrDefault(-1L)

    private fun <T> io(b: () -> T): T = try { b() } catch (e: SmbException) { throw friendly(e) }

    companion object {
        fun friendly(e: SmbException): IOException {
            var c: Throwable? = e
            while (c != null) { if (c is java.net.ConnectException || c is java.net.SocketTimeoutException || c is java.net.UnknownHostException) return IOException("Can't reach that computer. Is it on, and sharing files?", e); c = c.cause }
            return if (e is SmbAuthException) IOException("The user name or password wasn't accepted", e) else IOException(e.message ?: "Network problem", e)
        }
        private val base: BaseContext by lazy {
            BaseContext(PropertyConfiguration(Properties().apply {
                // SMB1 is old and insecure, so only SMB 2 and 3 are allowed.
                put("jcifs.smb.client.minVersion", "SMB202"); put("jcifs.smb.client.maxVersion", "SMB311")
                put("jcifs.smb.client.responseTimeout", "20000"); put("jcifs.smb.client.connTimeout", "6000"); put("jcifs.smb.client.soTimeout", "60000")
                put("jcifs.smb.client.dfs.disabled", "true"); put("jcifs.resolveOrder", "DNS")
            }))
        }
        fun open(s: Server): SmbNode {
            val c: CIFSContext = if (s.user.isBlank()) base.withGuestCrendentials() else {
                val dom = s.user.substringBefore('\\', ""); base.withCredentials(NtlmPasswordAuthenticator(dom, s.user.substringAfter('\\'), s.pass))
            }
            return SmbNode(SmbFile("smb://${s.host}/", c), true, s.name)
        }
    }
}

object Servers {
    private val prefs get() = App.ctx.getSharedPreferences("servers", Context.MODE_PRIVATE)
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("servers", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("servers", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        }.generateKey()
    }
    internal fun enc(s: String): String { val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key()); return Base64.encodeToString(c.iv + c.doFinal(s.toByteArray()), Base64.NO_WRAP) }
    internal fun dec(s: String): String = runCatching { val b = Base64.decode(s, 0); val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)); String(c.doFinal(b, 12, b.size - 12)) }.getOrDefault("")

    fun all(): List<Server> { val a = JSONArray(prefs.getString("list", "[]")); return (0 until a.length()).map { val o = a.getJSONObject(it); Server(o.getString("h"), o.getString("n"), o.getString("u"), dec(o.getString("p"))) } }
    private fun save(l: List<Server>) = prefs.edit().putString("list", JSONArray(l.map { JSONObject().put("h", it.host).put("n", it.name).put("u", it.user).put("p", enc(it.pass)) }).toString()).apply()
    fun put(s: Server) = save(all().filter { it.host != s.host } + s)
    fun remove(s: Server) = save(all().filter { it.host != s.host })

    fun myAddress(): Inet4Address? {
        val cm = App.ctx.getSystemService(ConnectivityManager::class.java)
        return cm.getLinkProperties(cm.activeNetwork ?: return null)?.linkAddresses?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLoopbackAddress }
    }

    /** Looks for computers that share files, on this home network only. */
    fun discover(): List<String> {
        val me = myAddress()?.takeIf { it.isSiteLocalAddress } ?: return emptyList()
        val base = me.hostAddress!!.substringBeforeLast('.')
        val pool = Executors.newFixedThreadPool(48)
        try {
            return pool.invokeAll((1..254).map { "$base.$it" }.filter { it != me.hostAddress }.map { h -> Callable { runCatching { Socket().use { s -> s.connect(InetSocketAddress(h, 445), 500) }; h }.getOrNull() } }).mapNotNull { it.get() }
        } finally { pool.shutdown() }
    }
}
