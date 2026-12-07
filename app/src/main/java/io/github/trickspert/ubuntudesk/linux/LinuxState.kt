package io.github.trickspert.ubuntudesk.linux

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed class Phase {
    data object Unknown : Phase()
    data object NotInstalled : Phase()
    /** [progress] in 0..1, or negative when indeterminate. */
    data class Installing(val text: String, val progress: Float) : Phase()
    data object Installed : Phase()
    data object Starting : Phase()
    data class Running(val port: Int, val width: Int, val height: Int) : Phase()
    data class Failed(val message: String, val installed: Boolean) : Phase()
}

/** Process-wide state shared by the service and the activities. */
object LinuxState {
    private val _phase = MutableStateFlow<Phase>(Phase.Unknown)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private const val MAX_LINES = 600
    private val lines = ArrayDeque<String>()
    private val _logVersion = MutableStateFlow(0)
    /** Bumped on every new log line; read [logText] to get the content. */
    val logVersion: StateFlow<Int> = _logVersion.asStateFlow()

    fun set(p: Phase) { _phase.value = p }

    fun log(line: String) {
        val clean = line.replace(Regex("\u001B\\[[0-9;?]*[A-Za-z]"), "").trimEnd()
        if (clean.isEmpty()) return
        synchronized(lines) {
            lines.addLast(clean)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        _logVersion.value = _logVersion.value + 1
    }

    fun logText(): String = synchronized(lines) { lines.joinToString("\n") }

    fun clearLog() {
        synchronized(lines) { lines.clear() }
        _logVersion.value = _logVersion.value + 1
    }
}
