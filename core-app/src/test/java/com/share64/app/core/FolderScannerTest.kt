package com.share64.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FolderScannerTest {
    private fun tmp(): File = Files.createTempDirectory("s64scan").toFile().also { it.deleteOnExit() }

    private fun File.write(rel: String, size: Int): File {
        val f = File(this, rel)
        f.parentFile.mkdirs()
        f.writeBytes(ByteArray(size) { 1 })
        return f
    }

    @Test fun readsFilesWithTheirPlaceInsideTheFolder() {
        val root = File(tmp(), "Photos").also { it.mkdirs() }
        root.write("a.jpg", 10)
        root.write("2024/b.jpg", 20)
        root.write("2024/trip/c.jpg", 30)
        root.write("2023/d.jpg", 40)
        val scan = FolderScanner.scan(root)
        assertEquals("Photos", scan.name)
        assertEquals(0, scan.skipped)
        assertEquals(100L, scan.totalBytes)
        assertEquals(
            listOf("" to "a.jpg", "2023" to "d.jpg", "2024" to "b.jpg", "2024/trip" to "c.jpg"),
            scan.entries.map { it.relDir to it.name },
        )
        assertEquals(listOf(10L, 40L, 20L, 30L), scan.entries.map { it.size })
    }

    @Test fun sameNamedFilesInDifferentFoldersAreBothKept() {
        val root = File(tmp(), "F").also { it.mkdirs() }
        root.write("x/a.txt", 5)
        root.write("y/a.txt", 5)
        val scan = FolderScanner.scan(root)
        assertEquals(listOf("x", "y"), scan.entries.map { it.relDir })
    }

    @Test fun anEmptyFolderHasNoFiles() {
        val root = File(tmp(), "Empty").also { it.mkdirs() }
        File(root, "inner").mkdirs()
        val scan = FolderScanner.scan(root)
        assertTrue(scan.entries.isEmpty())
        assertEquals(0L, scan.totalBytes)
    }

    @Test fun linksAreNotFollowed() {
        val outside = tmp().also { File(it, "secret.txt").writeText("secret") }
        val root = File(tmp(), "F").also { it.mkdirs() }
        root.write("real.txt", 3)
        Files.createSymbolicLink(File(root, "linkdir").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "linkfile.txt").toPath(), File(outside, "secret.txt").toPath())
        // a link back to the folder itself must not loop either
        Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
        val scan = FolderScanner.scan(root)
        assertEquals(listOf("real.txt"), scan.entries.map { it.name })
        assertEquals(3, scan.skipped)
    }

    @Test fun veryDeepFoldersAreCutOff() {
        val root = File(tmp(), "Deep").also { it.mkdirs() }
        root.write("top.txt", 1)
        var path = ""
        for (i in 1..30) path += "d$i/"
        root.write(path + "bottom.txt", 1)
        val scan = FolderScanner.scan(root)
        assertTrue(scan.entries.any { it.name == "top.txt" })
        assertFalse("nothing deeper than ${FolderScanner.MAX_DEPTH} levels", scan.entries.any { it.name == "bottom.txt" })
        assertTrue(scan.entries.all { it.relDir.split('/').size <= FolderScanner.MAX_DEPTH })
        assertTrue(scan.skipped > 0)
    }

    @Test fun allPathsInTheResultAreSafe() {
        val root = File(tmp(), "F").also { it.mkdirs() }
        root.write("a b/c.d/e f.txt", 1)
        root.write(".hidden/x", 1)
        val scan = FolderScanner.scan(root)
        for (e in scan.entries) {
            assertTrue(com.share64.core.GroupInfo.isSafeRelDir(e.relDir))
            assertTrue(com.share64.core.GroupInfo.isSafeName(e.name))
        }
        assertEquals(2, scan.entries.size)
    }
}
