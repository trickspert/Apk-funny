package io.github.trickspert.ubuntudesk.linux

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import io.github.trickspert.ubuntudesk.DesktopActivity
import io.github.trickspert.ubuntudesk.MainActivity
import io.github.trickspert.ubuntudesk.Prefs
import io.github.trickspert.ubuntudesk.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.net.ConnectivityManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address

/**
 * Owns the Linux processes: first-time install and the desktop session. Runs in the foreground so
 * Android keeps it (and its proot child processes) alive while the app is in the background.
 */
class LinuxService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var env: LinuxEnv
    private var job: Job? = null
    @Volatile private var desktop: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        env = LinuxEnv(this)
        createChannel()
        refreshPhase(env)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_INSTALL -> { foreground("Installing Ubuntu…"); runJob { install(rerunSetup = false) } }
            ACTION_RESETUP -> { foreground("Updating the desktop…"); runJob { install(rerunSetup = true) } }
            ACTION_START -> { foreground("Starting the desktop…"); runJob { startDesktop() } }
            // startForegroundService() obliges us to call startForeground() even when only stopping
            ACTION_STOP -> { foreground("Stopping…"); stopDesktop(); stopSelfIfIdle() }
            else -> { foreground("Ubuntu Desk"); stopSelfIfIdle() }
        }
        return START_NOT_STICKY
    }

    private fun runJob(block: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = scope.launch {
            try { block() } catch (t: Throwable) {
                LinuxState.log("ERROR: ${t.message ?: t}")
                LinuxState.set(Phase.Failed(t.message ?: t.toString(), env.isSetUp))
            } finally {
                if (desktop == null) stopSelfIfIdle()
            }
        }
    }

    // ------------------------------------------------------------------ install

    private suspend fun install(rerunSetup: Boolean) {
        acquireWakeLock()
        try {
            if (!env.isExtracted) {
                LinuxState.set(Phase.Installing("Preparing", -1f))
                RootfsInstaller(env) { LinuxState.log(it) }.install { f, text ->
                    LinuxState.set(Phase.Installing(text, f))
                    notify(text)
                }
            }
            copyAssets()
            if (rerunSetup) File(env.rootfs, "var/lib/ubuntudesk/theme.done").delete()
            LinuxState.set(Phase.Installing("Installing the desktop (downloads ~500 MB, takes 10-30 min)", -1f))
            notify("Installing the desktop…")
            val pb = Proot(env).command(listOf("/bin/bash", "/usr/share/ubuntudesk/setup-desktop.sh"))
            val code = runLogged(pb.start()) { line ->
                if (line.startsWith("==> ")) {
                    LinuxState.set(Phase.Installing(line.removePrefix("==> "), -1f))
                    notify(line.removePrefix("==> "))
                }
            }
            if (code == 0 && env.setupMarker.exists()) {
                LinuxState.log("Desktop installed.")
                LinuxState.set(Phase.Installed)
            } else {
                throw IllegalStateException("Setup stopped with exit code $code. Check the internet connection and tap Retry.")
            }
        } finally {
            releaseWakeLock()
        }
    }

    /** Scripts and artwork from the APK into the guest (refreshed on every start, so updates apply). */
    private fun copyAssets() {
        val dest = File(env.rootfs, "usr/share/ubuntudesk").apply { mkdirs() }
        for (name in assets.list("linux") ?: emptyArray()) {
            assets.open("linux/$name").use { i -> File(dest, name).outputStream().use { o -> i.copyTo(o) } }
            File(dest, name).setExecutable(name.endsWith(".sh"), false)
        }
        // keep the in-guest launcher copy current too
        File(dest, "start-desktop.sh").copyTo(File(env.rootfs, "usr/local/bin/ubuntudesk-start").also { it.parentFile?.mkdirs() }, true)
        File(env.rootfs, "usr/local/bin/ubuntudesk-start").setExecutable(true, false)
        File(env.rootfs, "usr/local/bin/ubuntudesk-session-init").delete()
        File(dest, "session-init.sh").delete()
        writeResolvConf()
    }

    /**
     * The guest has no resolver of its own: give it the DNS servers Android is using right now
     * (Wi-Fi or mobile data), with public fallbacks. Without this some networks block 8.8.8.8 and
     * the browser can't resolve anything.
     */
    private fun writeResolvConf() {
        val servers = LinkedHashSet<String>()
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val lp = cm.activeNetwork?.let { cm.getLinkProperties(it) }
            lp?.dnsServers?.forEach { a ->
                when {
                    a is Inet4Address && !a.isLinkLocalAddress && !a.isLoopbackAddress -> servers += a.hostAddress ?: return@forEach
                    a is Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress && a.scopeId == 0 ->
                        servers += (a.hostAddress ?: return@forEach).substringBefore('%')
                }
            }
        } catch (_: Exception) {}
        servers += listOf("1.1.1.1", "8.8.8.8")
        val text = servers.take(3).joinToString("") { "nameserver $it\n" } + "options timeout:2 attempts:2\n"
        val f = File(env.rootfs, "etc/resolv.conf")
        try {
            if (f.parentFile?.isDirectory == true && (!f.exists() || f.readText() != text)) { f.delete(); f.writeText(text) }
        } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ desktop

    private suspend fun startDesktop() {
        if (desktop?.isAlive == true && socketOpen(env.vncSocket)) {
            val p = LinuxState.phase.value
            if (p !is Phase.Running) LinuxState.set(Phase.Running(0, 0, 0))
            foreground("Desktop is running"); return
        }
        if (!env.isSetUp) throw IllegalStateException("Ubuntu is not installed yet")
        if (env.setupVersion < LinuxEnv.SETUP_VERSION) {
            // this version of the app needs a newer desktop setup (new shell agent, browser fixes)
            LinuxState.log("Desktop setup ${env.setupVersion} is older than ${LinuxEnv.SETUP_VERSION}: updating")
            install(rerunSetup = true)
        }
        // a session left over from a killed app process would hold the port
        Proot.quit(env, "start-desktop.sh")
        delay(300)
        copyAssets()
        val prefs = Prefs(this)
        val (w, h) = prefs.desktopSize()
        val (mTop, mBottom) = prefs.initialMargins(w)
        LinuxState.set(Phase.Starting)
        LinuxState.log("Starting desktop ${w}x$h")
        env.vncSocket.delete(); env.agentSocket.delete()
        val pb = Proot(env).command(
            listOf("/bin/bash", "/usr/share/ubuntudesk/start-desktop.sh"),
            mapOf(
                "UD_WIDTH" to "$w", "UD_HEIGHT" to "$h", "UD_DPI" to "96",
                "UD_APPEARANCE" to prefs.appearance,
                "UD_MARGIN_TOP" to "$mTop", "UD_MARGIN_BOTTOM" to "$mBottom",
                "UD_SOCK_DIR" to LinuxEnv.GUEST_SOCK_DIR,
            ),
            asUser = true,
        )
        val proc = pb.start()
        desktop = proc
        scope.launch {
            val code = runLogged(proc) {}
            LinuxState.log("Desktop session ended (exit $code)")
            if (desktop === proc) {
                desktop = null
                LinuxState.set(if (env.isSetUp) Phase.Installed else Phase.NotInstalled)
                stopSelfIfIdle()
            }
        }
        // wait for Xvnc's Unix socket (private to the app: no TCP port is opened)
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline && proc.isAlive) {
            if (socketOpen(env.vncSocket)) {
                LinuxState.set(Phase.Running(0, w, h))
                foreground("Desktop is running")
                return
            }
            delay(400)
        }
        if (proc.isAlive) {
            stopDesktop()
            throw IllegalStateException("The desktop did not start within 90 s")
        }
        throw IllegalStateException("The desktop exited during start-up (see log)")
    }

    private fun stopDesktop() {
        val p = desktop
        desktop = null
        val n = Proot.quit(env, "start-desktop.sh")
        p?.let { proc ->
            Thread {
                try {
                    if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) proc.destroyForcibly()
                } catch (_: Exception) {}
            }.start()
        }
        LinuxState.log("Stopped the desktop ($n process tree${if (n == 1) "" else "s"})")
        LinuxState.set(if (env.isSetUp) Phase.Installed else Phase.NotInstalled)
    }

    private fun runLogged(proc: Process, onLine: (String) -> Unit): Int {
        proc.outputStream.close()
        proc.inputStream.bufferedReader().useLines { seq ->
            seq.forEach { line ->
                LinuxState.log(line)
                onLine(line)
            }
        }
        return proc.waitFor()
    }

    private fun socketOpen(f: File): Boolean {
        if (!f.exists()) return false
        val s = LocalSocket()
        return try {
            s.connect(LocalSocketAddress(f.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)); true
        } catch (_: Exception) { false } finally { try { s.close() } catch (_: Exception) {} }
    }

    // ------------------------------------------------------------------ foreground plumbing

    private fun stopSelfIfIdle() {
        if (job?.isActive != true && desktop == null) {
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Ubuntu session", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun buildNotification(text: String): Notification {
        val running = desktop != null
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, if (running) DesktopActivity::class.java else MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Ubuntu Desk")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
        if (running) {
            val stop = PendingIntent.getService(this, 1,
                Intent(this, LinuxService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Stop", stop).build())
        }
        return b.build()
    }

    private fun foreground(text: String) = startForeground(NOTIFICATION_ID, buildNotification(text))

    private fun notify(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else stopForeground(true)
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ubuntudesk:install").apply {
            setReferenceCounted(false); acquire(60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() { wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null }

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "session"
        private const val NOTIFICATION_ID = 1
        const val ACTION_INSTALL = "install"
        const val ACTION_RESETUP = "resetup"
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"

        fun send(ctx: Context, action: String) {
            val i = Intent(ctx, LinuxService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        /** Initial phase from what's on disk, when nothing is running. */
        fun refreshPhase(env: LinuxEnv) {
            val p = LinuxState.phase.value
            if (p is Phase.Unknown || p is Phase.NotInstalled || p is Phase.Installed) {
                LinuxState.set(if (env.isSetUp) Phase.Installed else Phase.NotInstalled)
            }
        }
    }
}
