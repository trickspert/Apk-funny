package io.github.trickspert.ubuntudesk

import io.github.trickspert.ubuntudesk.linux.FsOps
import io.github.trickspert.ubuntudesk.linux.TarExtractor
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPInputStream

class JvmFs : FsOps {
    override fun symlink(target: String, link: File) { Files.createSymbolicLink(link.toPath(), Paths.get(target)) }
    override fun chmod(file: File, mode: Int) {
        val p = HashSet<PosixFilePermission>()
        val bits = PosixFilePermission.values() // OWNER_READ..OTHERS_EXECUTE = 0400..0001
        for ((i, perm) in bits.withIndex()) if (mode and (0x100 shr i) != 0) p += perm
        Files.setPosixFilePermissions(file.toPath(), p)
    }
}

class TarExtractorTest {

    private fun tar(build: TarArchiveOutputStream.() -> Unit): ByteArray {
        val bos = ByteArrayOutputStream()
        TarArchiveOutputStream(bos).use { it.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX); it.build() }
        return bos.toByteArray()
    }

    private fun TarArchiveOutputStream.file(name: String, text: String, mode: Int = 0x1a4) {
        val data = text.toByteArray()
        putArchiveEntry(TarArchiveEntry(name).apply { size = data.size.toLong(); this.mode = mode }); write(data); closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.link(name: String, target: String, type: Byte) {
        putArchiveEntry(TarArchiveEntry(name, type).apply { linkName = target }); closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.dir(name: String) {
        putArchiveEntry(TarArchiveEntry(name)); closeArchiveEntry()
    }

    @Test
    fun extractsFilesSymlinksAndHardLinks() {
        val data = tar {
            dir("./"); dir("./usr/"); dir("./usr/bin/")
            file("./usr/bin/tool", "#!/bin/sh\n", 0x1ed)
            link("./bin", "usr/bin", TarConstants.LF_SYMLINK)
            link("./etc/alt", "/usr/bin/tool", TarConstants.LF_SYMLINK) // absolute: kept as-is
            link("./usr/bin/tool2", "./usr/bin/tool", TarConstants.LF_LINK)
            link("./early", "./late", TarConstants.LF_LINK)              // target appears later
            file("./late", "late")
        }
        val dest = Files.createTempDirectory("tx").toFile()
        val n = TarExtractor(JvmFs()).extract(ByteArrayInputStream(data), dest)
        assertEquals(8, n)
        assertEquals("#!/bin/sh\n", File(dest, "usr/bin/tool").readText())
        assertTrue(File(dest, "usr/bin/tool").canExecute())
        assertEquals("usr/bin", Files.readSymbolicLink(File(dest, "bin").toPath()).toString())
        assertEquals("/usr/bin/tool", Files.readSymbolicLink(File(dest, "etc/alt").toPath()).toString())
        assertEquals("#!/bin/sh\n", File(dest, "usr/bin/tool2").readText())
        assertFalse(Files.isSymbolicLink(File(dest, "usr/bin/tool2").toPath()))
        assertEquals("late", File(dest, "early").readText())
        dest.deleteRecursively()
    }

    @Test(expected = IOException::class)
    fun rejectsParentTraversal() {
        val data = tar { file("../evil", "x") }
        TarExtractor(JvmFs()).extract(ByteArrayInputStream(data), Files.createTempDirectory("tx").toFile())
    }

    @Test(expected = IOException::class)
    fun rejectsWritingThroughPlantedSymlink() {
        val outside = Files.createTempDirectory("outside").toFile()
        val data = tar {
            link("./lib", outside.path, TarConstants.LF_SYMLINK)
            file("./lib/payload", "x")
        }
        try {
            TarExtractor(JvmFs()).extract(ByteArrayInputStream(data), Files.createTempDirectory("tx").toFile())
        } finally {
            assertFalse(File(outside, "payload").exists())
        }
    }

    /** Optional: UBUNTU_BASE=/path/ubuntu-base-*.tar.gz runs the extractor on the real rootfs tarball. */
    @Test
    fun realUbuntuBaseIfProvided() {
        val path = System.getenv("UBUNTU_BASE")
        assumeTrue(path != null && File(path).exists())
        val dest = File(System.getenv("UBUNTU_BASE_OUT") ?: Files.createTempDirectory("ub").toString())
        val n = GZIPInputStream(File(path!!).inputStream().buffered()).use { TarExtractor(JvmFs()).extract(it, dest) }
        println("extracted $n entries into $dest")
        assertTrue(n > 3000)
        assertEquals("usr/bin", Files.readSymbolicLink(File(dest, "bin").toPath()).toString())
        assertTrue(File(dest, "usr/bin/bash").canExecute())
        assertEquals("/bin/more", Files.readSymbolicLink(File(dest, "etc/alternatives/pager").toPath()).toString())
    }
}
