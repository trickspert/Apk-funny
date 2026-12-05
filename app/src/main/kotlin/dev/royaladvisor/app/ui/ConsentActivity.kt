package dev.royaladvisor.app.ui

import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import dev.royaladvisor.app.RoyalAdvisorApp

/**
 * First-run scope screen, and the explicit live-mode opt-in (typed confirmation, re-asked after updates).
 */
class ConsentActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = RoyalAdvisorApp.instance
        val live = intent.getBooleanExtra(EXTRA_LIVE, false)
        setContentView(scroll(column {
            title(if (live) "Enable live overlay?" else "What RoyalAdvisor does")
            text(
                "• Reads pixels only: from a video file (replay) or, if you opt in, from screen capture.\n" +
                    "• Never taps, swipes or plays cards. No accessibility service.\n" +
                    "• Never reads or modifies game memory, files or network traffic. No internet permission.\n" +
                    "• Ships no game art: card templates are captured from your own recordings.\n" +
                    "• Suggestions are hints, often wrong. Silence means low confidence.",
            )
            if (!live) {
                button("Understood, continue") { app.settings.consentSeen = true; setResult(RESULT_OK); finish() }
                return@column
            }
            text(
                "Live mode: using a real-time advisor during online matches very likely violates the game's " +
                    "Terms of Service and fair-play rules and may lead to action against your account. " +
                    "RoyalAdvisor is intended for replay analysis and personal training.",
                bold = true,
            )
            text("Type I UNDERSTAND to enable live mode for this app version:")
            val input = EditText(context).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS }
            addView(input)
            button("Enable live mode") {
                if (input.text.toString().trim() == "I UNDERSTAND") {
                    app.settings.liveOptIn = true; app.settings.consentSeen = true
                    setResult(RESULT_OK); finish()
                } else Toast.makeText(context, "Type exactly: I UNDERSTAND", Toast.LENGTH_SHORT).show()
            }
            button("Cancel (stay in replay mode)") { setResult(RESULT_CANCELED); finish() }
        }))
    }

    companion object { const val EXTRA_LIVE = "live" }
}
