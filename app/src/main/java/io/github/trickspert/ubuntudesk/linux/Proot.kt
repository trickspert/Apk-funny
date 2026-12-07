package io.github.trickspert.ubuntudesk.linux

import android.system.Os
import java.io.File
import java.io.FileInputStream

/** Builds proot command lines that run Ubuntu with the app's rootfs. */
class Proot(private val env: LinuxEnv) {

    /**
     * @param asUser run as the desktop user (uid 1000, sudo works through proot's setuid emulation);
     *               false runs as fake root, used for setup and maintenance.
     */
    fun command(
        guestArgs: List<String>,
        guestEnv: Map<String, String> = emptyMap(),
        asUser: Boolean = false,
    ): ProcessBuilder {
        prepareHostDirs()
        val home = if (asUser) "/home/user" else "/root"
        val args = ArrayList<String>()
        args += env.proot.path
        args += listOf("--kill-on-exit", "--link2symlink", "--sysvipc", "-L")
        args += if (asUser) "--change-id=$USER_UID:$USER_UID" else "-0"
        args += listOf("-r", env.rootfs.path)
        for (b in listOf("/dev", "/proc", "/sys", "/dev/urandom:/dev/random", "/proc/self/fd:/dev/fd")) {
            args += listOf("-b", b)
        }
        for ((i, name) in listOf("stdin", "stdout", "stderr").withIndex()) {
            if (!File("/dev/$name").exists()) args += listOf("-b", "/proc/self/fd/$i:/dev/$name")
        }
        args += listOf("-b", "${env.shm.path}:/dev/shm")
        // Android hides parts of /proc from apps; give the guest harmless stand-ins
        for ((name, guestPath) in FakeProc.files) {
            if (!readable(guestPath)) args += listOf("-b", "${File(env.sysdata, name).path}:$guestPath")
        }
        storageBinds().forEach { args += listOf("-b", it) }
        args += listOf("-w", if (asUser && File(env.rootfs, "home/user").isDirectory) home else "/")

        val base = linkedMapOf(
            "HOME" to home,
            "USER" to if (asUser) "user" else "root",
            "LANG" to "C.UTF-8",
            "TERM" to "xterm-256color",
            "TMPDIR" to "/tmp",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        )
        base.putAll(guestEnv)
        args += "/usr/bin/env"; args += "-i"
        base.forEach { (k, v) -> args += "$k=$v" }
        args += guestArgs

        val pb = ProcessBuilder(args).redirectErrorStream(true)
        val e = pb.environment()
        e.clear()
        e["PROOT_TMP_DIR"] = env.prootTmp.path
        e["PROOT_LOADER"] = env.loader.path
        if (env.loader32.exists()) e["PROOT_LOADER_32"] = env.loader32.path
        e["PATH"] = "/system/bin:/system/xbin"
        e["HOME"] = env.files.path
        e["TMPDIR"] = env.prootTmp.path
        System.getenv("ANDROID_ROOT")?.let { e["ANDROID_ROOT"] = it }
        System.getenv("ANDROID_DATA")?.let { e["ANDROID_DATA"] = it }
        pb.directory(env.files)
        return pb
    }

    private fun prepareHostDirs() {
        env.prootTmp.mkdirs()
        env.shm.mkdirs()
        env.sysdata.mkdirs()
        FakeProc.write(env.sysdata, Runtime.getRuntime().availableProcessors())
        // sudo and friends resolve the kernel's host name, which is the phone's
        try {
            val node = Os.uname().nodename.takeIf { it.isNotBlank() && it.all { c -> c.isLetterOrDigit() || c in "-._" } }
            val names = listOfNotNull("localhost", "ubuntu-desk", node?.takeIf { it != "localhost" }).joinToString(" ")
            val hosts = File(env.rootfs, "etc/hosts")
            val text = "127.0.0.1   $names\n::1         localhost ip6-localhost ip6-loopback\n"
            if (hosts.parentFile?.isDirectory == true && (!hosts.exists() || hosts.readText() != text)) hosts.writeText(text)
        } catch (_: Exception) {}
    }

    companion object {
        const val USER_UID = 1000

        /** proot ignores SIGTERM; SIGQUIT makes it SIGKILL every tracee and exit. */
        const val SIGQUIT = 3

        /** PIDs of our proot processes whose command line contains [marker]. */
        fun findProotPids(env: LinuxEnv, marker: String): List<Int> {
            val out = ArrayList<Int>()
            val proc = File("/proc").listFiles() ?: return out
            for (d in proc) {
                val pid = d.name.toIntOrNull() ?: continue
                val cmd = try { File(d, "cmdline").readBytes() } catch (_: Exception) { continue }
                if (cmd.isEmpty()) continue
                val parts = String(cmd, Charsets.UTF_8).split('\u0000')
                if (parts[0] == env.proot.path && parts.any { it.contains(marker) }) out += pid
            }
            return out
        }

        fun quit(env: LinuxEnv, marker: String): Int {
            val pids = findProotPids(env, marker)
            pids.forEach { android.os.Process.sendSignal(it, SIGQUIT) }
            return pids.size
        }
    }

    private fun storageBinds(): List<String> {
        val out = ArrayList<String>()
        val primary = File("/storage/emulated/0")
        if (primary.canRead()) {
            out += "${primary.path}:/sdcard"
            out += "${primary.path}:/storage/emulated/0"
        }
        return out
    }

    private fun readable(path: String): Boolean = try {
        FileInputStream(path).use { it.read() }; true
    } catch (_: Exception) { false }
}

/** Stand-ins for /proc entries an untrusted Android app may not read (same idea as proot-distro). */
object FakeProc {
    val files = listOf(
        "loadavg" to "/proc/loadavg",
        "stat" to "/proc/stat",
        "uptime" to "/proc/uptime",
        "version" to "/proc/version",
        "vmstat" to "/proc/vmstat",
        "cap_last_cap" to "/proc/sys/kernel/cap_last_cap",
        "max_user_watches" to "/proc/sys/fs/inotify/max_user_watches",
    )

    fun write(dir: File, cpus: Int) {
        fun put(name: String, text: String) {
            val f = File(dir, name)
            if (!f.exists() || f.readText() != text) f.writeText(text)
        }
        put("loadavg", "0.30 0.25 0.20 2/300 1234\n")
        val sb = StringBuilder()
        val n = cpus.coerceIn(1, 64)
        sb.append("cpu  ${1957L * n} 0 ${2877L * n} ${93280L * n} ${262L * n} ${342L * n} ${254L * n} 0 0 0\n")
        for (i in 0 until n) sb.append("cpu$i 1957 0 2877 93280 262 342 254 0 0 0\n")
        sb.append("intr 0\nctxt 140223\nbtime 1700000000\nprocesses 772\nprocs_running 2\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n")
        put("stat", sb.toString())
        put("uptime", "12408.08 ${93280 * n / 100}.80\n")
        put("version", "Linux version 6.1.0-ubuntudesk (builder@ubuntu-desk) (gcc version 13.2.0) #1 SMP PREEMPT\n")
        put("vmstat", buildString {
            for ((k, v) in listOf(
                "nr_free_pages" to 146626, "nr_zone_inactive_anon" to 196, "nr_zone_active_anon" to 18069,
                "nr_zone_inactive_file" to 40975, "nr_zone_active_file" to 30458, "nr_zone_unevictable" to 0,
                "nr_zone_write_pending" to 0, "nr_mlock" to 0, "nr_bounce" to 0, "nr_free_cma" to 0,
                "nr_inactive_anon" to 196, "nr_active_anon" to 18069, "nr_inactive_file" to 40975,
                "nr_active_file" to 30458, "nr_unevictable" to 0, "nr_anon_pages" to 17982,
                "nr_mapped" to 23584, "nr_file_pages" to 71933, "nr_dirty" to 0, "nr_writeback" to 0,
                "nr_shmem" to 500, "pgpgin" to 890508, "pgpgout" to 0, "pswpin" to 0, "pswpout" to 0,
                "pgfault" to 176973, "pgmajfault" to 488,
            )) append(k).append(' ').append(v).append('\n')
        })
        put("cap_last_cap", "40\n")
        put("max_user_watches", "8192\n")
    }
}
