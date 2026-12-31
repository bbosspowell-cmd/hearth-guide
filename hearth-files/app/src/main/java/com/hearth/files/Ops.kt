package com.hearth.files

import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class Conflict { KEEP_BOTH, REPLACE, SKIP }

class Cancelled : IOException("Cancelled")

class Progress {
    @Volatile var total = 0L
    @Volatile var done = 0L
    @Volatile var current = ""
    @Volatile var cancelled = false
    val percent: Int get() = if (total <= 0) 0 else (done * 100 / total).coerceIn(0, 100).toInt()
    fun check() { if (cancelled) throw Cancelled() }
}

/** Every operation that changes files. No Android classes here, so all of it is unit tested. */
object Ops {
    const val PART = ".hfpart"
    private const val FAT_LIMIT = 4L * 1024 * 1024 * 1024 - 1

    class Result {
        val errors = mutableListOf<String>()
        var skipped = 0
        var completed = 0
    }

    fun nameProblem(name: String): String? = when {
        name.isBlank() -> "Type a name first"
        name == "." || name == ".." -> "That name isn't allowed"
        name.any { it in "/\\:*?\"<>|" || it.code < 32 } -> "Names can't contain / \\ : * ? \" < > |"
        name.toByteArray().size > 240 -> "That name is too long"
        else -> null
    }

    fun uniqueName(dir: Node, name: String, isDir: Boolean = false): String {
        if (!dir.child(name).exists()) return name
        val dot = if (isDir) -1 else name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        while (dir.child("$base ($i)$ext").exists()) i++
        return "$base ($i)$ext"
    }

    fun measure(nodes: List<Node>, p: Progress): Long = nodes.sumOf { n ->
        p.check()
        if (n.isDir && !n.isLink) measure(n.list(), p) else n.size
    }

    private fun norm(path: String) = path.trimEnd('/')
    fun isInside(dir: Node, ancestor: Node): Boolean {
        val d = norm(dir.path); val a = norm(ancestor.path)
        return d.equals(a, true) || d.startsWith("$a/", true)
    }

    fun transfer(sources: List<Node>, dest: Node, conflict: Conflict, move: Boolean, p: Progress): Result {
        val r = Result()
        val todo = sources.filter { s ->
            when {
                s.isDir && isInside(dest, s) -> {
                    r.errors += "\"${s.name}\" can't go inside itself"; false
                }
                move && s.parent()?.let { norm(it.path) == norm(dest.path) } == true -> { r.skipped++; false }
                else -> true
            }
        }
        val needCopy = mutableListOf<Node>()
        if (move) for (s in todo) {
            p.check(); p.current = s.name
            try {
                val target = dest.child(s.name, s.isDir)
                if (!target.exists() && s.renameTo(target)) r.completed++ else needCopy += s
            } catch (e: IOException) { needCopy += s }
        } else needCopy += todo
        if (needCopy.isEmpty()) return r

        p.total = measure(needCopy, p)
        val free = dest.freeSpace()
        // Same-volume moves with a name clash are renamed below and need no extra room.
        if (!move && free in 0 until p.total)
            throw IOException("Not enough space: needs ${Format.size(p.total)}, only ${Format.size(free)} free")
        for (s in needCopy) {
            val sameFolder = s.parent()?.let { norm(it.path) == norm(dest.path) } == true
            transferOne(s, dest, if (sameFolder) Conflict.KEEP_BOTH else conflict, move, p, r)
        }
        return r
    }

    private fun transferOne(s: Node, dest: Node, c: Conflict, move: Boolean, p: Progress, r: Result) {
        p.check(); p.current = s.name
        try {
            var target = dest.child(s.name, s.isDir)
            val clash = target.exists()
            if (clash && !s.isDir && c == Conflict.SKIP) { r.skipped++; p.done += s.size; return }
            // A file must never replace a folder, nor a folder a file.
            val merge = clash && s.isDir && target.isDir && c != Conflict.KEEP_BOTH
            val replace = clash && !s.isDir && !target.isDir && c == Conflict.REPLACE
            if (clash && !merge && !replace) target = dest.child(uniqueName(dest, s.name, s.isDir), s.isDir)

            if (s.isDir) {
                if (move && !merge && runCatching { s.renameTo(target) }.getOrDefault(false)) { r.completed++; return }
                if (!merge) target.mkdir()
                for (k in s.list()) transferOne(k, target, c, move, p, r)
                // Anything skipped or failed stays in the source folder, which then can't be removed.
                if (move && s.list().isEmpty()) s.delete()
            } else {
                if (move && !replace && runCatching { s.renameTo(target) }.getOrDefault(false)) { p.done += s.size; r.completed++; return }
                copyFile(s, dest, target, replace, p)
                if (move) s.delete()
                r.completed++
            }
        } catch (e: Cancelled) {
            throw e
        } catch (e: IOException) {
            r.errors += "${s.name}: ${explain(e, s)}"
        }
    }

    /** Writes to a temporary name first, so a failure never leaves a broken file or harms the old one. */
    private fun copyFile(s: Node, dir: Node, target: Node, replace: Boolean, p: Progress) {
        val start = p.done
        if (target is CloudNode) {
            var sent = 0L
            s.input().use { i -> target.upload(i, s.size) { p.check(); sent += it; p.done = start + sent } }
            if (dir.child(target.name).size != s.size) throw IOException("the copy came out incomplete")
            return
        }
        val part = dir.child(uniqueName(dir, target.name + PART))
        try {
            var n = 0L
            s.input().use { i ->
                part.output().use { o ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        p.check()
                        val k = i.read(buf)
                        if (k < 0) break
                        o.write(buf, 0, k); n += k; p.done = start + n
                    }
                }
            }
            val written = dir.child(part.name).size
            if (n != s.size || written != n) throw IOException("the copy came out incomplete")
            part.touch(s.modified)
            finish(part, dir, target, replace)
        } catch (e: IOException) {
            runCatching { part.delete() }
            throw e
        }
    }

    /** Swaps a finished temporary file into place, putting the old file back if the swap fails. */
    private fun finish(part: Node, dir: Node, target: Node, replace: Boolean) {
        if (!replace) {
            if (!part.renameTo(target)) throw IOException("couldn't finish writing")
            return
        }
        val old = dir.child(uniqueName(dir, target.name + ".old$PART"))
        if (!dir.child(target.name).renameTo(old)) throw IOException("couldn't replace the old file")
        // Fresh child() objects here: network files remember for a while that the old name existed.
        val ok = runCatching { part.renameTo(dir.child(target.name)) }.getOrDefault(false)
        if (!ok) {
            old.renameTo(dir.child(target.name))
            throw IOException("couldn't replace the old file")
        }
        old.delete()
    }

    fun explain(e: IOException, s: Node? = null): String {
        val m = e.message ?: "something went wrong"
        return when {
            "EFBIG" in m || "File too large" in m || (s != null && s.size > FAT_LIMIT && "EINVAL" in m) ->
                "too big for this drive. Drives formatted as FAT32 can't hold files over 4 GB; reformat it as exFAT"
            "ENOSPC" in m || "No space" in m -> "the drive is full"
            "EACCES" in m || "EPERM" in m || "Permission denied" in m || "Operation not permitted" in m -> "Android won't allow writing here"
            "EROFS" in m || "Read-only" in m -> "this drive is read-only"
            else -> m
        }
    }

    fun deleteTree(n: Node, p: Progress) {
        p.check(); p.current = n.name
        if (n.isDir && !n.isLink) n.list().forEach { deleteTree(it, p) }
        n.delete()
    }

    fun rename(n: Node, newName: String) {
        nameProblem(newName)?.let { throw IOException(it) }
        val dir = n.parent() ?: throw IOException("This can't be renamed")
        if (!n.renameTo(dir.child(newName, n.isDir))) throw IOException("Couldn't rename \"${n.name}\"")
    }

    // ---- Zip ----

    fun zip(sources: List<Node>, dir: Node, name: String, p: Progress): Node {
        p.total = measure(sources, p)
        val target = dir.child(uniqueName(dir, name))
        val part = dir.child(uniqueName(dir, target.name + PART))
        try {
            ZipOutputStream(part.output().buffered(1 shl 16)).use { z -> sources.forEach { addToZip(z, it, "", p) } }
            if (!part.renameTo(target)) throw IOException("Couldn't finish the zip file")
        } catch (e: IOException) {
            runCatching { part.delete() }; throw e
        }
        return target
    }

    private fun addToZip(z: ZipOutputStream, n: Node, prefix: String, p: Progress) {
        p.check(); p.current = n.name
        if (n.isDir) {
            z.putNextEntry(ZipEntry("$prefix${n.name}/")); z.closeEntry()
            if (!n.isLink) n.list().forEach { addToZip(z, it, "$prefix${n.name}/", p) }
            return
        }
        z.putNextEntry(ZipEntry(prefix + n.name).apply { if (n.modified > 0) time = n.modified })
        n.input().use { i ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                p.check()
                val k = i.read(buf); if (k < 0) break
                z.write(buf, 0, k); p.done += k
            }
        }
        z.closeEntry()
    }

    /** Extracts into a new folder named after the zip. */
    fun unzip(zip: Node, dir: Node, p: Progress): Node {
        val base = zip.name.substringBeforeLast('.').ifBlank { "Extracted" }
        val out = dir.child(uniqueName(dir, base, true), true)
        out.mkdir()
        try {
            if (zip is LocalNode) ZipFile(zip.file).use { z ->
                val all = z.entries().toList()
                p.total = all.sumOf { it.size.coerceAtLeast(0) }
                val free = dir.freeSpace()
                if (free in 0 until p.total) throw IOException("Not enough space: needs ${Format.size(p.total)}")
                all.forEach { e -> extract(e, out, p) { z.getInputStream(e) } }
            } else ZipInputStream(zip.input().buffered(1 shl 16)).use { z ->
                while (true) { val e = z.nextEntry ?: break; extract(e, out, p) { NoClose(z) } }
            }
        } catch (e: Exception) {
            // The folder is new and holds nothing but what we just extracted.
            runCatching { deleteTree(dir.child(out.name, true), Progress()) }
            throw e as? IOException ?: IOException("This zip file is damaged", e)
        }
        return out
    }

    private class NoClose(i: java.io.InputStream) : java.io.FilterInputStream(i) { override fun close() {} }

    private fun extract(e: ZipEntry, out: Node, p: Progress, open: () -> java.io.InputStream) {
        p.check()
        val parts = e.name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        // Refuse entries that try to escape the destination folder.
        if (parts.isEmpty()) return
        if (parts.any { it == ".." }) throw IOException("This zip file is unsafe, so nothing was extracted")
        val clean = parts.map { s -> s.map { if (it in ":*?\"<>|" || it.code < 32) '_' else it }.joinToString("") }
        var d = out
        val dirs = if (e.isDirectory) clean else clean.dropLast(1)
        for (x in dirs) { d = d.child(x, true); if (!d.exists()) d.mkdir() }
        if (e.isDirectory) return
        p.current = clean.last()
        val t = d.child(uniqueName(d, clean.last()))
        open().use { i -> t.output().use { o ->
            val buf = ByteArray(1 shl 16)
            while (true) { p.check(); val k = i.read(buf); if (k < 0) break; o.write(buf, 0, k); p.done += k }
        } }
        if (e.time > 0) t.touch(e.time)
    }
}

/** A recycle bin on each drive. Deleting is a rename, so it is instant and can be undone. */
object Trash {
    const val DIR = ".HearthTrash"

    class Entry(val item: LocalNode, val original: String, val root: File, val deletedAt: Long)

    fun put(n: LocalNode, root: File, now: Long = System.currentTimeMillis()) {
        val bin = File(root, DIR)
        if (!bin.isDirectory && !bin.mkdir()) throw IOException("The recycle bin isn't available on this drive")
        File(bin, ".nomedia").createNewFile()
        var id = now
        while (!File(bin, "$id").mkdir()) {
            if (!File(bin, "$id").exists()) throw IOException("The recycle bin isn't available on this drive")
            id++
        }
        val slot = File(bin, "$id")
        try {
            File(slot, "info").writeText(n.file.relativeTo(root).path)
            val holder = File(slot, "item").apply { mkdir() }
            if (!n.file.renameTo(File(holder, n.name))) throw IOException("Couldn't move \"${n.name}\" to the recycle bin")
        } catch (e: IOException) {
            File(slot, "info").delete(); File(slot, "item").delete(); slot.delete()
            throw e
        }
    }

    fun list(roots: List<File>): List<Entry> = roots.flatMap { root ->
        File(root, DIR).listFiles().orEmpty().mapNotNull { slot ->
            val t = slot.name.toLongOrNull() ?: return@mapNotNull null
            val f = File(slot, "item").listFiles()?.firstOrNull() ?: return@mapNotNull null
            val rel = runCatching { File(slot, "info").readText() }.getOrDefault(f.name)
            Entry(LocalNode(f), rel, root, t)
        }
    }.sortedByDescending { it.deletedAt }

    /** Puts the item back. If its old name is taken again, it gets a numbered name. */
    fun restore(e: Entry): File {
        val want = File(e.root, e.original)
        val inRoot = want.canonicalPath.startsWith(e.root.canonicalPath + "/")
        val dir = if (inRoot) want.parentFile!! else e.root
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Couldn't recreate the original folder")
        val to = File(dir, Ops.uniqueName(LocalNode(dir), e.item.name, e.item.isDir))
        if (!e.item.file.renameTo(to)) throw IOException("Couldn't restore \"${e.item.name}\"")
        cleanup(e)
        return to
    }

    fun destroy(e: Entry, p: Progress) { Ops.deleteTree(e.item, p); cleanup(e) }

    private fun cleanup(e: Entry) {
        val slot = e.item.file.parentFile!!.parentFile!!
        File(slot, "item").delete(); File(slot, "info").delete(); slot.delete()
    }
}
