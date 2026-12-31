package com.hearth.files

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.util.zip.*

class OpsTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun f(p: String, t: String = p) = File(tmp.root, p).apply { parentFile!!.mkdirs(); writeText(t) }
    private fun d(p: String) = LocalNode(File(tmp.root, p).apply { mkdirs() })
    private fun n(x: File) = LocalNode(x)
    private fun noLeftovers() = assertTrue(tmp.root.walk().none { Ops.PART in it.name })

    /** Refuses fast renames, like moving between two drives. */
    private class Foreign(val x: LocalNode) : Node by x {
        override fun renameTo(target: Node) = false
        override fun list() = x.list().map { Foreign(it as LocalNode) }
    }
    /** Dies halfway through reading, like a pulled USB stick. */
    private class Broken(val x: LocalNode) : Node by x {
        override fun renameTo(target: Node) = false
        override fun input(offset: Long): InputStream = object : InputStream() {
            var c = 0; override fun read(): Int { if (c++ > 3) throw IOException("gone"); return 65 }
        }
    }

    @Test fun copyTreeKeepsSourceAndDates() {
        f("a/x/1.txt").setLastModified(1_600_000_000_000); f("a/2.txt"); d("a/empty")
        val r = Ops.transfer(listOf(d("a")), d("out"), Conflict.SKIP, false, Progress())
        assertTrue(r.errors.isEmpty())
        assertEquals("a/x/1.txt", File(tmp.root, "out/a/x/1.txt").readText())
        assertEquals(1_600_000_000_000, File(tmp.root, "out/a/x/1.txt").lastModified())
        assertTrue(File(tmp.root, "out/a/empty").isDirectory); assertTrue(File(tmp.root, "a/2.txt").exists()); noLeftovers()
    }
    @Test fun conflictModes() {
        val s = f("a/t.txt", "new"); f("b/t.txt", "old"); val b = d("b")
        assertEquals(1, Ops.transfer(listOf(n(s)), b, Conflict.SKIP, false, Progress()).skipped)
        assertEquals("old", File(tmp.root, "b/t.txt").readText())
        Ops.transfer(listOf(n(s)), b, Conflict.KEEP_BOTH, false, Progress())
        assertEquals("new", File(tmp.root, "b/t (2).txt").readText()); assertEquals("old", File(tmp.root, "b/t.txt").readText())
        Ops.transfer(listOf(n(s)), b, Conflict.REPLACE, false, Progress())
        assertEquals("new", File(tmp.root, "b/t.txt").readText()); noLeftovers()
    }
    @Test fun failedReplaceKeepsOldFileAndSource() {
        val s = f("a/t.txt", "new"); f("b/t.txt", "old")
        for (move in listOf(false, true)) {
            val r = Ops.transfer(listOf(Broken(n(s))), d("b"), Conflict.REPLACE, move, Progress())
            assertEquals(1, r.errors.size)
        }
        assertEquals("old", File(tmp.root, "b/t.txt").readText()); assertEquals("new", s.readText()); noLeftovers()
    }
    @Test fun moveAcrossDrives() {
        f("a/x/1.txt"); f("a/2.txt")
        val r = Ops.transfer(listOf(Foreign(d("a"))), d("b"), Conflict.SKIP, true, Progress())
        assertTrue(r.errors.toString(), r.errors.isEmpty()); assertFalse(File(tmp.root, "a").exists())
        assertEquals("a/x/1.txt", File(tmp.root, "b/a/x/1.txt").readText())
    }
    @Test fun moveMergeSkipKeepsSkippedSource() {
        f("a/s/1.txt", "mine"); f("a/s/2.txt"); f("b/s/1.txt", "theirs")
        Ops.transfer(listOf(d("a/s")), d("b"), Conflict.SKIP, true, Progress())
        assertEquals("mine", File(tmp.root, "a/s/1.txt").readText()); assertEquals("theirs", File(tmp.root, "b/s/1.txt").readText())
        assertTrue(File(tmp.root, "b/s/2.txt").exists()); assertFalse(File(tmp.root, "a/s/2.txt").exists())
    }
    @Test fun folderIntoItselfRefused() {
        f("a/b/1.txt")
        for (m in listOf(true, false)) assertEquals(1, Ops.transfer(listOf(d("a")), d("a/b"), Conflict.REPLACE, m, Progress()).errors.size)
        assertTrue(File(tmp.root, "a/b/1.txt").exists())
    }
    @Test fun sameFolder() {
        val s = f("a/1.txt")
        Ops.transfer(listOf(n(s)), d("a"), Conflict.REPLACE, true, Progress()); assertEquals("a/1.txt", s.readText())
        Ops.transfer(listOf(n(s)), d("a"), Conflict.REPLACE, false, Progress())
        assertTrue(File(tmp.root, "a/1 (2).txt").exists()); assertTrue(s.exists())
    }
    @Test fun fileNeverReplacesFolder() {
        val s = f("a/x", "file"); f("b/x/keep.txt")
        Ops.transfer(listOf(n(s)), d("b"), Conflict.REPLACE, false, Progress())
        assertTrue(File(tmp.root, "b/x/keep.txt").exists()); assertEquals("file", File(tmp.root, "b/x (2)").readText())
    }
    @Test fun cancelCleansUp() {
        val s = f("a/1.txt")
        try { Ops.transfer(listOf(n(s)), d("b"), Conflict.SKIP, false, Progress().apply { cancelled = true }); fail() } catch (_: Cancelled) {}
        assertTrue(s.exists()); noLeftovers()
    }
    @Test fun renameRefusesClashAndBadNames() {
        val a = f("a.txt"); f("b.txt")
        for (bad in listOf("b.txt", "x/y", "..", " ")) try { Ops.rename(n(a), bad); fail(bad) } catch (_: IOException) {}
        assertEquals("b.txt", File(tmp.root, "b.txt").readText())
        Ops.rename(n(a), "c.txt"); assertTrue(File(tmp.root, "c.txt").exists())
    }
    @Test fun deleteDoesNotFollowLinks() {
        f("keep/1.txt"); d("a"); java.nio.file.Files.createSymbolicLink(File(tmp.root, "a/l").toPath(), File(tmp.root, "keep").toPath())
        Ops.deleteTree(d("a"), Progress()); assertTrue(File(tmp.root, "keep/1.txt").exists()); assertFalse(File(tmp.root, "a").exists())
    }
    @Test fun trashRoundTrip() {
        f("m/film/1.mkv", "v"); Trash.put(d("m/film"), tmp.root); f("m/film/1.mkv", "other")
        val e = Trash.list(listOf(tmp.root)).single(); assertEquals("m/film", e.original)
        assertEquals("film (2)", Trash.restore(e).name); assertEquals("v", File(tmp.root, "m/film (2)/1.mkv").readText())
        assertTrue(Trash.list(listOf(tmp.root)).isEmpty())
        Trash.put(n(f("z.txt")), tmp.root, 5); Trash.put(n(f("z.txt")), tmp.root, 5)
        assertEquals(2, Trash.list(listOf(tmp.root)).size); Trash.list(listOf(tmp.root)).forEach { Trash.destroy(it, Progress()) }
        assertTrue(Trash.list(listOf(tmp.root)).isEmpty())
    }
    @Test fun zipRoundTripAndSlip() {
        f("a/x/1.txt"); d("a/e")
        val z = Ops.zip(listOf(d("a")), d("out"), "a.zip", Progress())
        val o = Ops.unzip(z, d("out"), Progress()); assertEquals("a/x/1.txt", File(o.path, "a/x/1.txt").readText()); assertTrue(File(o.path, "a/e").isDirectory)
        val o2 = Ops.unzip(Foreign(z as LocalNode), d("out"), Progress()); assertEquals("a/x/1.txt", File(o2.path, "a/x/1.txt").readText())
        val evil = File(tmp.root, "evil.zip"); ZipOutputStream(evil.outputStream()).use { it.putNextEntry(ZipEntry("ok.txt")); it.write(1); it.closeEntry(); it.putNextEntry(ZipEntry("../../pwn")); it.write(1); it.closeEntry() }
        try { Ops.unzip(n(evil), d("out"), Progress()); fail() } catch (_: IOException) {}
        assertFalse(File(tmp.root, "out/evil").exists()); assertFalse(File(tmp.root, "pwn").exists()); noLeftovers()
    }
    @Test fun sorting() = assertEquals(listOf("Ep 2", "ep 10", "ep 10b"), listOf("ep 10b", "ep 10", "Ep 2").sortedWith(Natural))
}
