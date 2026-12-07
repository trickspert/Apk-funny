package io.github.trickspert.ubuntudesk.linux

import android.system.Os
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

class AndroidFsOps : FsOps {
    override fun symlink(target: String, link: File) = Os.symlink(target, link.path)
    override fun chmod(file: File, mode: Int) = Os.chmod(file.path, mode)
}

/** Downloads, verifies and unpacks Ubuntu Base, then applies the Android-specific fixups. */
class RootfsInstaller(private val env: LinuxEnv, private val log: (String) -> Unit) {

    fun interface ProgressSink { fun update(fraction: Float, text: String) }

    fun install(progress: ProgressSink) {
        val src = Distro.source() ?: throw IOException("This device's CPU (${android.os.Build.SUPPORTED_ABIS.joinToString()}) is not supported")
        if (!env.download.exists() || sha256(env.download) != src.sha256) {
            download(src, progress)
        } else log("Using cached ${env.download.name}")

        progress.update(-1f, "Verifying download")
        val sum = sha256(env.download)
        if (sum != src.sha256) {
            env.download.delete()
            throw IOException("Checksum mismatch (got $sum). The download was corrupted; please retry.")
        }
        log("SHA-256 OK: $sum")

        // a previous half-finished extraction is discarded
        env.extractedMarker.delete()
        if (env.rootfs.exists()) {
            progress.update(-1f, "Removing old files")
            deleteTree(env.rootfs)
        }
        progress.update(0f, "Unpacking ${Distro.NAME}")
        val extractor = TarExtractor(AndroidFsOps())
        val n = GZIPInputStream(BufferedInputStream(env.download.inputStream(), 1 shl 16), 1 shl 16).use { gz ->
            extractor.extract(gz, env.rootfs) { count, _ ->
                progress.update((count / 3600f).coerceAtMost(0.99f), "Unpacking: $count files")
            }
        }
        log("Unpacked $n entries")
        postExtract()
        env.extractedMarker.writeText(Distro.NAME + "\n")
        env.download.delete()
        progress.update(1f, "Base system ready")
    }

    /** Things Ubuntu expects that an app sandbox doesn't provide. */
    fun postExtract() {
        val etc = File(env.rootfs, "etc")
        File(etc, "resolv.conf").let {
            it.delete() // usually a symlink into systemd's runtime dir
            it.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\nnameserver 2001:4860:4860::8888\n")
        }
        File(etc, "hosts").writeText(
            "127.0.0.1   localhost ubuntu-desk\n::1         localhost ip6-localhost ip6-loopback\n")
        File(etc, "hostname").writeText("ubuntu-desk\n")
        File(env.rootfs, "tmp").apply { mkdirs(); Os.chmod(path, 0x3ff /* 1777 */) }
        File(env.rootfs, "root").mkdirs()
        // Android user's groups show up as unknown gids inside the guest: give them names
        val groupFile = File(etc, "group")
        val known = groupFile.readLines().mapNotNull { it.split(':').getOrNull(2)?.toIntOrNull() }.toSet()
        val extra = StringBuilder()
        try {
            val groups = File("/proc/self/status").readLines().firstOrNull { it.startsWith("Groups:") }
                ?.substringAfter(':')?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toIntOrNull() } ?: emptyList()
            for (gid in groups + Os.getgid()) {
                if (gid !in known && extra.indexOf(":$gid:") < 0) extra.append("aid_$gid:x:$gid:\n")
            }
        } catch (_: Exception) {}
        if (extra.isNotEmpty()) groupFile.appendText(extra.toString())
    }

    private fun download(src: RootfsSource, progress: ProgressSink) {
        log("Downloading ${src.url}")
        val part = File(env.download.path + ".part")
        var attempt = 0
        while (true) {
            attempt++
            try {
                downloadOnce(src, part, progress)
                if (!part.renameTo(env.download)) throw IOException("cannot move download into place")
                return
            } catch (e: IOException) {
                log("Download attempt $attempt failed: ${e.message}")
                if (attempt >= 4) throw IOException("Download failed: ${e.message}", e)
                Thread.sleep(2000L * attempt)
            }
        }
    }

    private fun downloadOnce(src: RootfsSource, part: File, progress: ProgressSink) {
        var have = if (part.exists()) part.length() else 0L
        var url = URL(src.url)
        var conn: HttpURLConnection
        var redirects = 0
        while (true) {
            conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000; conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
            val code = conn.responseCode
            if (code in 300..399 && redirects++ < 5) {
                url = URL(url, conn.getHeaderField("Location")); conn.disconnect(); continue
            }
            if (code == 416) { part.delete(); have = 0; conn.disconnect(); continue }
            if (code != 200 && code != 206) throw IOException("HTTP $code")
            if (code == 200) have = 0
            break
        }
        val total = if (conn.contentLengthLong > 0) conn.contentLengthLong + have else src.sizeHint
        conn.inputStream.use { input ->
            FileOutputStream(part, have > 0).use { out ->
                val buf = ByteArray(1 shl 16)
                var done = have
                var lastReport = 0L
                while (true) {
                    val r = input.read(buf); if (r < 0) break
                    out.write(buf, 0, r); done += r
                    val now = System.currentTimeMillis()
                    if (now - lastReport > 250) {
                        lastReport = now
                        progress.update((done.toFloat() / total).coerceIn(0f, 1f),
                            "Downloading ${Distro.NAME}: ${done / 1_000_000} / ${total / 1_000_000} MB")
                    }
                }
            }
        }
        conn.disconnect()
    }

    companion object {
        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i ->
                val buf = ByteArray(1 shl 16)
                while (true) { val r = i.read(buf); if (r < 0) break; md.update(buf, 0, r) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** Deletes a rootfs without following its symlinks (absolute ones would point at the host). */
        fun deleteTree(f: File) {
            if (java.nio.file.Files.isSymbolicLink(f.toPath())) { f.delete(); return }
            if (f.isDirectory) {
                f.setWritable(true, true); f.setExecutable(true, true); f.setReadable(true, true)
                f.listFiles()?.forEach { deleteTree(it) }
            }
            f.delete()
        }
    }
}
