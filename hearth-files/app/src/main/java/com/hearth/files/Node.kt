package com.hearth.files

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

/** What to call this device on screen: "TV", "phone" or "tablet". */
object Dev { @Volatile var name = "TV"; val isTv get() = name == "TV" }

/** A file or folder, wherever it lives. All calls may block; never use them on the main thread. */
interface Node {
    val name: String
    val path: String
    val isDir: Boolean
    val size: Long
    val modified: Long

    fun exists(): Boolean
    fun list(): List<Node>
    fun child(name: String, dir: Boolean = false): Node
    fun parent(): Node?
    fun input(offset: Long = 0): InputStream
    fun output(): OutputStream
    fun mkdir()

    /** Deletes this entry only. A folder must be empty. */
    fun delete()

    /** Fast rename inside one volume. False means "not possible, copy instead". Never overwrites. */
    fun renameTo(target: Node): Boolean
    fun touch(time: Long) {}

    /** Free bytes where this folder lives, or -1 if unknown. */
    fun freeSpace(): Long = -1
    val isLink: Boolean get() = false
}

class LocalNode(val file: File) : Node {
    override val name: String get() = file.name
    override val path: String get() = file.path
    override val isDir: Boolean by lazy { file.isDirectory }
    override val size: Long by lazy { if (isDir) 0L else file.length() }
    override val modified: Long by lazy { file.lastModified() }
    override val isLink: Boolean get() = Files.isSymbolicLink(file.toPath())

    override fun exists() = file.exists() || isLink
    override fun list(): List<Node> =
        (file.listFiles() ?: throw IOException("Android won't allow access to this folder")).map { LocalNode(it) }

    override fun child(name: String, dir: Boolean) = LocalNode(File(file, name))
    override fun parent() = file.parentFile?.let { LocalNode(it) }
    override fun input(offset: Long): InputStream {
        val s = FileInputStream(file)
        try {
            if (offset > 0) s.channel.position(offset)
        } catch (e: IOException) {
            s.close(); throw e
        }
        return s
    }

    /** Flushes to the device on close, so a USB stick pulled after "done" really has the data. */
    override fun output(): OutputStream = object : FileOutputStream(file) {
        private var closed = false
        override fun close() {
            if (!closed) {
                closed = true
                try { fd.sync() } finally { super.close() }
            }
        }
    }

    override fun mkdir() {
        if (!file.mkdir() && !file.isDirectory) throw IOException("Couldn't create the folder \"$name\"")
    }

    override fun delete() {
        if (!file.delete() && exists()) throw IOException("Couldn't delete \"$name\"")
    }

    override fun renameTo(target: Node): Boolean {
        if (target !is LocalNode) return false
        // Shared storage ignores case, so changing only capitals looks like a clash but isn't.
        val sameEntry = target.exists() && file.parent == target.file.parent &&
            name != target.name && name.equals(target.name, true) &&
            runCatching { Files.isSameFile(file.toPath(), target.file.toPath()) }.getOrDefault(false)
        if (target.exists() && !sameEntry) throw IOException("\"${target.name}\" already exists")
        return file.renameTo(target.file)
    }

    override fun touch(time: Long) { if (time > 0) file.setLastModified(time) }
    override fun freeSpace() = file.usableSpace
    override fun equals(other: Any?) = other is LocalNode && other.path == path
    override fun hashCode() = path.hashCode()
}
