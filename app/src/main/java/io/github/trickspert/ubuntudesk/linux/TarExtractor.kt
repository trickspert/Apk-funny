package io.github.trickspert.ubuntudesk.linux

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/** File-system operations that differ between Android (android.system.Os) and a JVM test. */
interface FsOps {
    fun symlink(target: String, link: File)
    fun chmod(file: File, mode: Int)
}

/**
 * Unpacks a Linux root file system tarball the way Linux would, as far as an app can:
 * keeps symlinks (absolute ones too: they are resolved by proot inside the guest), turns hard links
 * into copies (apps may not create hard links), keeps permission bits, skips device nodes.
 */
class TarExtractor(private val fs: FsOps) {

    fun interface Progress { fun onEntry(count: Int, name: String) }

    fun extract(input: InputStream, dest: File, progress: Progress? = null): Int {
        val root = dest.canonicalFile
        root.mkdirs()
        val deferredLinks = ArrayList<Pair<File, File>>() // hard link -> target, when the target comes later
        val dirModes = ArrayList<Pair<File, Int>>()
        var count = 0
        TarArchiveInputStream(input).use { tar ->
            while (true) {
                val e: TarArchiveEntry = tar.nextEntry ?: break
                val rel = normalize(e.name) ?: continue
                val out = File(root, rel)
                ensureInside(root, out, e.name)
                // never write through a symlink that the archive itself planted (e.g. "lib -> /")
                out.parentFile?.let { parent -> if (parent.exists()) ensureCanonicalInside(root, parent, e.name) }
                val mode = e.mode and 0x0fff
                when {
                    e.isDirectory -> {
                        out.mkdirs()
                        fs.chmod(out, mode or 0x1c0) // owner rwx so we can keep writing into it
                        dirModes += out to mode
                    }
                    e.isSymbolicLink -> {
                        out.parentFile?.mkdirs()
                        deleteIfExists(out)
                        fs.symlink(e.linkName, out)
                    }
                    e.isLink -> {
                        val targetRel = normalize(e.linkName) ?: continue
                        val target = File(root, targetRel)
                        ensureInside(root, target, e.linkName)
                        out.parentFile?.mkdirs()
                        if (target.isFile) copyFile(target, out, mode) else deferredLinks += out to target
                    }
                    e.isFile -> {
                        out.parentFile?.mkdirs()
                        deleteIfExists(out)
                        out.outputStream().use { tar.copyTo(it, 1 shl 16) }
                        fs.chmod(out, mode or 0x180) // owner rw
                    }
                    else -> { /* char/block devices, fifos: provided by the host /dev bind */ }
                }
                count++
                if (count % 200 == 0) progress?.onEntry(count, rel)
            }
        }
        for ((link, target) in deferredLinks) {
            if (target.isFile) copyFile(target, link, null)
        }
        // keep directories usable by the app's own uid even if the tarball says otherwise
        for ((dir, mode) in dirModes) fs.chmod(dir, mode or 0x1c0)
        progress?.onEntry(count, "")
        return count
    }

    private fun copyFile(from: File, to: File, mode: Int?) {
        deleteIfExists(to)
        from.inputStream().use { i -> to.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        fs.chmod(to, (mode ?: 0x1ed) or 0x180)
    }

    private fun deleteIfExists(f: File) {
        // File.exists() follows symlinks; a dangling symlink must still be removed
        if (f.exists() || isSymlink(f)) {
            if (f.isDirectory && !isSymlink(f)) f.deleteRecursively() else f.delete()
        }
    }

    private fun isSymlink(f: File): Boolean = try {
        java.nio.file.Files.isSymbolicLink(f.toPath())
    } catch (_: Exception) { false }

    companion object {
        /** Strips "./" and leading "/", rejects "..": returns null for the archive root entry. */
        fun normalize(name: String): String? {
            val parts = name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.isEmpty()) return null
            if (parts.any { it == ".." }) throw IOException("unsafe path in archive: $name")
            return parts.joinToString("/")
        }

        private fun ensureCanonicalInside(root: File, dir: File, name: String) {
            val p = dir.canonicalPath
            if (p != root.path && !p.startsWith(root.path + File.separator)) {
                throw IOException("archive entry escapes through a symlink: $name")
            }
        }

        private fun ensureInside(root: File, f: File, name: String) {
            // compare lexically: symlinks inside the rootfs may legitimately point anywhere
            val p = f.absoluteFile.normalize().path
            if (p != root.path && !p.startsWith(root.path + File.separator)) {
                throw IOException("unsafe path in archive: $name")
            }
        }
    }
}
