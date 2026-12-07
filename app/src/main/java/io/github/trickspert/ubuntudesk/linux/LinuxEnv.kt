package io.github.trickspert.ubuntudesk.linux

import android.content.Context
import android.os.Build
import java.io.File

/** Ubuntu Base release the app installs. Values come from cdimage.ubuntu.com SHA256SUMS. */
data class RootfsSource(val url: String, val sha256: String, val sizeHint: Long)

object Distro {
    const val NAME = "Ubuntu 24.04.5 LTS"
    private const val BASE = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/"

    private val sources = mapOf(
        "arm64-v8a" to RootfsSource(
            BASE + "ubuntu-base-24.04.5-base-arm64.tar.gz",
            "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2", 28_000_000),
        "x86_64" to RootfsSource(
            BASE + "ubuntu-base-24.04.5-base-amd64.tar.gz",
            "e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86", 29_000_000),
    )

    /** The first device ABI we ship proot for. */
    fun abi(): String? = Build.SUPPORTED_ABIS.firstOrNull { it in sources }

    fun source(): RootfsSource? = abi()?.let { sources[it] }
}

/** All on-device paths the app uses. */
class LinuxEnv(val context: Context) {
    val files: File = context.filesDir
    val rootfs = File(files, "ubuntu")
    val sysdata = File(files, "sysdata")
    val shm = File(files, "shm")
    val prootTmp = File(context.cacheDir, "proot-tmp")
    val download = File(context.cacheDir, "rootfs.tar.gz")
    private val libDir = File(context.applicationInfo.nativeLibraryDir)
    val proot = File(libDir, "libproot.so")
    val loader = File(libDir, "libproot-loader.so")
    val loader32 = File(libDir, "libproot-loader32.so")

    /** Written after the tarball was fully unpacked and patched. */
    val extractedMarker = File(files, ".rootfs-extracted")
    /** Written by setup-desktop.sh inside the guest when the desktop is fully installed. */
    val setupMarker = File(rootfs, "var/lib/ubuntudesk/setup-complete")

    val isExtracted get() = extractedMarker.exists() && File(rootfs, "usr/bin").exists()
    val isSetUp get() = isExtracted && setupMarker.exists()

    /** The marker holds "ubuntudesk-setup N"; older setups wrote other text (version 0). */
    val setupVersion: Int get() = try {
        setupMarker.readText().trim().substringAfter("ubuntudesk-setup ", "0").trim().toIntOrNull() ?: 0
    } catch (_: Exception) { 0 }

    /** Session sockets: Xvnc (RFB) and the shell agent, as seen from Android. */
    val vncSocket = File(rootfs, GUEST_SOCK_DIR.removePrefix("/") + "/vnc.sock")
    val agentSocket = File(rootfs, GUEST_SOCK_DIR.removePrefix("/") + "/agent.sock")

    companion object {
        /** setup-desktop.sh version this app needs (see the marker it writes at the end). */
        const val SETUP_VERSION = 6
        const val GUEST_SOCK_DIR = "/tmp/.ud"
    }
}
