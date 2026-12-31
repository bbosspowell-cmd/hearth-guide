package com.hearth.files

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.*
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Needs a real server: set HEARTH_SMB to the address of a server on port 445, with share "media", user smbt, password pw1. */
class SmbTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = System.getenv("HEARTH_SMB")
    @Before fun need() = assumeTrue(host != null)
    private fun share() = SmbNode.open(Server(host!!, "NAS", "smbt", "pw1")).list().single { it.name == "media" }
    private fun text(n: Node) = n.input().use { it.readBytes().decodeToString() }

    @Test fun everything() {
        val m = share(); val top = m.child("t #1 é", true); if (top.exists()) Ops.deleteTree(top, Progress()); top.mkdir()
        val a = File(tmp.root, "a/x").apply { mkdirs() }; val big = ByteArray(3_000_000) { (it * 7).toByte() }
        File(a, "big.bin").writeBytes(big); File(a, "50% & é #2.txt").writeText("new")
        val r = Ops.transfer(listOf(LocalNode(a.parentFile!!)), top, Conflict.SKIP, false, Progress()); assertEquals(emptyList<String>(), r.errors)
        val x = top.child("a", true).child("x", true)
        assertEquals(setOf("big.bin", "50% & é #2.txt"), x.list().map { it.name }.toSet())
        val b = x.list().first { it.name == "big.bin" }; assertEquals(3_000_000L, b.size)
        assertArrayEquals(big.copyOfRange(2_000_000, 3_000_000), b.input(2_000_000).use { it.readBytes() })
        // Replace, rename, clash, move back, zip and extract.
        File(a, "50% & é #2.txt").writeText("newer")
        assertEquals(emptyList<String>(), Ops.transfer(listOf(LocalNode(File(a, "50% & é #2.txt"))), x, Conflict.REPLACE, false, Progress()).errors)
        assertEquals("newer", text(x.child("50% & é #2.txt"))); assertEquals(2, x.list().size)
        Ops.rename(x.child("50% & é #2.txt"), "c.txt"); assertEquals("newer", text(x.child("c.txt")))
        try { Ops.rename(x.child("c.txt"), "big.bin"); fail() } catch (_: IOException) {}
        Ops.rename(x, "y"); val y = top.child("a", true).child("y", true)
        assertEquals(emptyList<String>(), Ops.transfer(listOf(y.child("c.txt")), top, Conflict.SKIP, true, Progress()).errors); assertEquals("newer", text(top.child("c.txt")))
        val z = Ops.zip(listOf(y), top, "z.zip", Progress()); Ops.unzip(z, top, Progress()); assertTrue(top.child("z", true).child("y", true).child("big.bin").exists())
        val back = LocalNode(tmp.newFolder("back")); assertEquals(emptyList<String>(), Ops.transfer(listOf(y), back, Conflict.SKIP, true, Progress()).errors)
        assertArrayEquals(big, File(back.file, "y/big.bin").readBytes()); assertFalse(top.child("a", true).child("y", true).exists())
        Ops.deleteTree(top, Progress()); assertFalse(m.child("t #1 é", true).exists())
    }
    @Test fun wrongPasswordIsExplained() { try { SmbNode.open(Server(host!!, "NAS", "smbt", "bad")).list(); fail() } catch (e: IOException) { assertTrue(e.message!!, "password" in e.message!!) } }
}
