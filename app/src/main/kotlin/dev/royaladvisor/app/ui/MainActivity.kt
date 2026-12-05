package dev.royaladvisor.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.royaladvisor.app.BuildConfig
import dev.royaladvisor.app.RoyalAdvisorApp
import dev.royaladvisor.app.capture.CaptureService
import dev.royaladvisor.app.capture.LiveBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Onboarding + permission state + entry points. Replay is the default path. */
class MainActivity : AppCompatActivity() {
    private val app get() = RoyalAdvisorApp.instance
    private lateinit var status: TextView

    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
    private val overlayPerm = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        status.postDelayed({ refresh() }, 300)   // some OEMs grant asynchronously
    }
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }
    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK && r.data != null) {
            ContextCompat.startForegroundService(this, Intent(this, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_RESULT_CODE, r.resultCode)
                .putExtra(CaptureService.EXTRA_RESULT_DATA, r.data))
            Toast.makeText(this, "Live overlay started. Long-press the bubble to stop.", Toast.LENGTH_LONG).show()
        } else Toast.makeText(this, "Screen capture denied", Toast.LENGTH_SHORT).show()
    }
    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { openReplay(it) } }
    private val pickCalibVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { persist(it); startActivity(Intent(this, CalibrationActivity::class.java).setData(it)) }
    }
    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) { app.models.import(uri, app.models.modelFile); withContext(Dispatchers.Main) { pickLabels.launch(arrayOf("text/plain")) } }
    }
    private val pickLabels = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            app.models.import(uri, app.models.labelsFile)
            val (_, msg) = app.models.loadDetector()
            withContext(Dispatchers.Main) { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show(); refresh() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!app.settings.consentSeen) consent.launch(Intent(this, ConsentActivity::class.java))
        setContentView(scroll(column {
            title("RoyalAdvisor")
            text("Read-only advisor for your own recordings. It never touches the game: no input, no memory, no network.", 13f)
            status = text("", 13f)

            text("Replay (recommended)", 17f, bold = true)
            button("▶ Open recording") { pickVideo.launch(arrayOf("video/*")) }
            button("▶ Demo (synthetic match, no footage needed)") {
                startActivity(Intent(this@MainActivity, ReplayActivity::class.java).putExtra(ReplayActivity.EXTRA_DEMO, true))
            }
            button("Calibrate on a recording or screenshot") { pickCalibVideo.launch(arrayOf("video/*", "image/*")) }
            button("Calibrate on last live snapshot") {
                val f = java.io.File(filesDir, "snapshots/last.png")
                if (!f.exists()) Toast.makeText(this@MainActivity, "No snapshot yet: during live, tap Snapshot in the notification", Toast.LENGTH_LONG).show()
                else startActivity(Intent(this@MainActivity, CalibrationActivity::class.java).setData(Uri.fromFile(f)))
            }
            button("Teach cards (label what it couldn't name)") { startActivity(Intent(this@MainActivity, TeachActivity::class.java)) }

            text("Setup", 17f, bold = true)
            button("Decks") { startActivity(Intent(this@MainActivity, DeckListActivity::class.java)) }
            button("Import detector model (.tflite, then labels.txt)") { pickModel.launch(arrayOf("*/*")) }
            button("Remove detector model") { app.models.remove(); refresh() }
            button("Reset calibration") {
                AlertDialog.Builder(this@MainActivity).setMessage("Delete layout, hand templates and learned digits?")
                    .setPositiveButton("Reset") { _, _ -> app.calibration.reset(); refresh() }.setNegativeButton("Cancel", null).show()
            }

            if (BuildConfig.LIVE_MODE_AVAILABLE) {
                text("Live overlay (opt-in)", 17f, bold = true)
                text("Using a real-time advisor in online matches likely violates the game's Terms of Service.", 12f)
                text("Live is automatic: it finds the layout, learns your hand cards from elixir costs, spots units by health bar and counters with your deck. Overlay only: it never taps.", 12f)
                button("Start live overlay") { startLive() }
                button("Stop live overlay") { startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP)) }
                button("Withdraw live opt-in") { app.settings.liveOptIn = false; refresh() }
            }
        }))
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        lifecycleScope.launch { LiveBus.status.collect { refresh() } }
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        if (!::status.isInitialized) return
        val cal = app.calibration.state.value
        val notifOk = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        status.text = buildString {
            appendLine("• Decks: ${app.decks.snapshot().size}")
            appendLine("• Calibration: ${cal.layout.source}, ${cal.handTemplates.size} hand templates, ${cal.digitTemplates.count { it.samples >= 3 }}/10 digits learned")
            appendLine("• Detector: ${if (app.models.installed) "imported" else "none (unit/spell detection off)"}")
            appendLine("• Notifications: ${if (notifOk) "allowed" else "denied"}")
            appendLine("• Overlay permission: ${if (Settings.canDrawOverlays(this@MainActivity)) "granted" else "not granted (live only)"}")
            append("• Live opt-in: ${if (app.settings.liveOptIn) "yes" else "no"} · ${LiveBus.status.value}")
        }
    }

    private fun persist(uri: Uri) {
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private fun openReplay(uri: Uri) {
        persist(uri)
        startActivity(Intent(this, ReplayActivity::class.java).setData(uri))
    }

    private fun startLive() {
        if (!app.settings.liveOptIn) {
            consent.launch(Intent(this, ConsentActivity::class.java).putExtra(ConsentActivity.EXTRA_LIVE, true)); return
        }
        if (!Settings.canDrawOverlays(this)) {
            overlayPerm.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))); return
        }
        // Live learning names hand cards against the active deck: make sure one is chosen.
        val decks = app.decks.snapshot()
        if (decks.isEmpty()) { Toast.makeText(this, "Add your deck first (Decks)", Toast.LENGTH_LONG).show(); return }
        AlertDialog.Builder(this).setTitle("Which deck are you playing?")
            .setItems(decks.map { it.name }.toTypedArray()) { _, i ->
                app.settings.activeDeckId = decks[i].id
                // The consent token is single-use: request it every session.
                projection.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
            }.setNegativeButton("Cancel", null).show()
    }
}
