package io.github.trickspert.ubuntudesk

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.trickspert.ubuntudesk.databinding.ActivityMainBinding
import io.github.trickspert.ubuntudesk.linux.Distro
import io.github.trickspert.ubuntudesk.linux.LinuxEnv
import io.github.trickspert.ubuntudesk.linux.LinuxService
import io.github.trickspert.ubuntudesk.linux.LinuxState
import io.github.trickspert.ubuntudesk.linux.Phase
import io.github.trickspert.ubuntudesk.linux.RootfsInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var env: LinuxEnv
    private var logVisible = false
    private var openDesktopWhenRunning = false
    private var logAutoOpened = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        env = LinuxEnv(this)
        LinuxService.refreshPhase(env)

        setupSettings()
        b.phantomWarning.isVisible = Build.VERSION.SDK_INT >= 31
        b.logToggle.setOnClickListener {
            logVisible = !logVisible
            b.log.isVisible = logVisible
            b.logToggle.setText(if (logVisible) R.string.hide_log else R.string.show_log)
            renderLog()
        }
        b.resetup.setOnClickListener {
            if (!env.isExtracted) return@setOnClickListener
            LinuxService.send(this, LinuxService.ACTION_STOP)
            LinuxService.send(this, LinuxService.ACTION_RESETUP)
        }
        b.delete.setOnClickListener { confirmDelete() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { LinuxState.phase.collect { render(it) } }
                launch { LinuxState.logVersion.collect { if (logVisible) renderLog() } }
            }
        }
        askStoragePermission()
    }

    private fun render(p: Phase) {
        b.secondary.isVisible = false
        b.progress.isVisible = false
        b.primary.isEnabled = true
        b.resetup.isEnabled = env.isExtracted && p !is Phase.Installing
        b.delete.isEnabled = p !is Phase.Installing
        when (p) {
            is Phase.Unknown, is Phase.NotInstalled -> {
                b.statusTitle.text = "Not installed"
                b.statusDetail.text = "Downloads ${Distro.NAME} (about 30 MB), then the desktop and its apps " +
                    "(about 500 MB). Needs about 2.5 GB of free space and Wi-Fi. Free now: ${freeGb()}."
                b.primary.setText(R.string.install)
                b.primary.setOnClickListener { install() }
            }
            is Phase.Installing -> {
                b.statusTitle.text = "Installing…"
                b.statusDetail.text = p.text + "\nYou can leave the app; installation continues in the background."
                b.progress.isVisible = true
                if (p.progress < 0) {
                    if (!b.progress.isIndeterminate) { b.progress.isVisible = false; b.progress.isIndeterminate = true; b.progress.isVisible = true }
                } else {
                    b.progress.isIndeterminate = false
                    b.progress.setProgressCompat((p.progress * 100).toInt(), true)
                }
                b.primary.isEnabled = false
                b.primary.text = "Installing…"
                if (!logVisible && !logAutoOpened) { logAutoOpened = true; b.logToggle.performClick() }
            }
            is Phase.Installed -> {
                b.statusTitle.text = "Ready"
                b.statusDetail.text = "${Distro.NAME} with the macOS-style desktop is installed."
                b.primary.setText(R.string.start)
                b.primary.setOnClickListener { openDesktop() }
            }
            is Phase.Starting -> {
                b.statusTitle.text = "Starting…"
                b.statusDetail.text = "Starting the X server and the desktop."
                b.progress.isVisible = true; b.progress.isIndeterminate = true
                b.primary.setText(R.string.open)
                b.primary.setOnClickListener { openDesktop() }
            }
            is Phase.Running -> {
                b.statusTitle.text = "Running"
                b.statusDetail.text = "The desktop is running in the background."
                b.primary.setText(R.string.open)
                b.primary.setOnClickListener { openDesktop() }
                b.secondary.isVisible = true
                b.secondary.setOnClickListener { LinuxService.send(this, LinuxService.ACTION_STOP) }
                if (openDesktopWhenRunning) { openDesktopWhenRunning = false; openDesktop() }
            }
            is Phase.Failed -> {
                b.statusTitle.text = "Something went wrong"
                b.statusDetail.text = p.message
                b.primary.setText(R.string.retry)
                b.primary.setOnClickListener { if (p.installed) openDesktop() else install() }
                if (!logVisible && !logAutoOpened) { logAutoOpened = true; b.logToggle.performClick() }
            }
        }
    }

    private fun install() {
        LinuxState.clearLog()
        LinuxState.set(Phase.Installing("Starting", -1f))
        LinuxService.send(this, LinuxService.ACTION_INSTALL)
    }

    private fun openDesktop() {
        startActivity(Intent(this, DesktopActivity::class.java))
    }

    private fun renderLog() {
        val text = LinuxState.logText()
        val lines = text.lineSequence().toList()
        b.log.text = if (lines.size > 200) lines.takeLast(200).joinToString("\n") else text
    }

    private fun freeGb(): String = try {
        val st = StatFs(filesDir.path)
        "%.1f GB".format(st.availableBytes / 1e9)
    } catch (_: Exception) { "unknown" }

    // ------------------------------------------------------------------ settings

    private fun setupSettings() {
        updateResolutionLabel()
        b.resolutionRow.setOnClickListener {
            val auto = Prefs(this).let { p -> val old = p.resolution; p.resolution = "auto"; val s = p.desktopSize(); p.resolution = old; s }
            val native = Prefs(this).let { p -> val old = p.resolution; p.resolution = "native"; val s = p.desktopSize(); p.resolution = old; s }
            val values = listOf("auto", "1280x720", "1366x768", "1600x900", "1920x1080", "2560x1440", "native")
            val labels = values.map {
                when (it) {
                    "auto" -> "Automatic (${auto.first}×${auto.second})"
                    "native" -> "Screen pixels (${native.first}×${native.second})"
                    else -> it.replace("x", "×")
                }
            }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.resolution)
                .setSingleChoiceItems(labels, values.indexOf(prefs.resolution).coerceAtLeast(0)) { d, which ->
                    prefs.resolution = values[which]; updateResolutionLabel(); d.dismiss()
                }
                .show()
        }
        b.darkSwitch.isChecked = prefs.appearance == "Dark"
        b.darkSwitch.setOnCheckedChangeListener { _, on -> prefs.appearance = if (on) "Dark" else "Light" }
        b.trackpadSwitch.isChecked = prefs.trackpadMode
        b.trackpadSwitch.setOnCheckedChangeListener { _, on -> prefs.trackpadMode = on }
        b.screenOnSwitch.isChecked = prefs.keepScreenOn
        b.screenOnSwitch.setOnCheckedChangeListener { _, on -> prefs.keepScreenOn = on }
    }

    private fun updateResolutionLabel() {
        val (w, h) = prefs.desktopSize()
        b.resolutionValue.text = when (prefs.resolution) {
            "auto" -> "Automatic · $w×$h"
            "native" -> "Screen · $w×$h"
            else -> "$w×$h"
        }
    }

    private fun confirmDelete() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Ubuntu?")
            .setMessage("This removes the whole Linux system and every file inside it (your phone storage is not touched).")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                LinuxService.send(this, LinuxService.ACTION_STOP)
                b.delete.isEnabled = false
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        env.extractedMarker.delete()
                        RootfsInstaller.deleteTree(env.rootfs)
                        env.download.delete()
                    }
                    LinuxState.set(Phase.NotInstalled)
                }
            }
            .show()
    }

    private fun askStoragePermission() {
        // lets Ubuntu see the phone's shared storage at /sdcard
        val perm = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(perm, Manifest.permission.READ_EXTERNAL_STORAGE), 1)
        }
    }
}
