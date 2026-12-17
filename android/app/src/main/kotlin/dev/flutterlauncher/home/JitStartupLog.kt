package dev.flutterlauncher.home

import android.content.Context
import android.os.SystemClock
import java.nio.file.Path
import java.util.Locale

internal class JitStartupLog(private val context: Context, private val project: String, private val session: String,
                             private val diagnostics: PreviewDiagnostics, private val root: Path) {
    @JvmField val started: Long = SystemClock.elapsedRealtime()
    private var current = R.string.ui_waiting_to_compile
    private var stageStart = started
    private val tail = StringBuilder()
    private val compilerOutput = StringBuilder()
    private var revision = 0
    @Synchronized fun stage(resource: Int) {
        current = resource
        stageStart = SystemClock.elapsedRealtime()
        val line = context.getString(R.string.studio_stage_time, seconds(stageStart - started), context.getString(resource))
        append(line)
        if (compilerOutput.isNotEmpty()) { diagnostics.record(project, session, "frontend", "info", compilerOutput.toString(), null, root); compilerOutput.setLength(0) }
        diagnostics.record(project, session, "initial", "info", line, null, null)
    }
    @Synchronized fun output(line: String) { compilerOutput.append(line).append('\n'); append(line) }
    fun failed(message: String) {
        synchronized(this) { current = R.string.ui_compilation_failed; if (compilerOutput.isEmpty() || message != compilerOutput.toString()) append(message) }
        diagnostics.record(project, session, "initial", "error", message, null, root)
    }
    private fun append(line: String) { tail.append(line).append('\n'); if (tail.length > 32768) tail.delete(0, tail.length - 32768); revision++ }
    @JvmRecord data class Snapshot(val stage: String, val stageStart: Long, val revision: Int, val text: String?)
    @Synchronized fun snapshot(displayed: Int) = Snapshot(context.getString(current), stageStart, revision, if (revision == displayed) null else tail.toString())
    companion object { @JvmStatic fun seconds(millis: Long): String = String.format(Locale.ROOT, "%.1f", millis / 1000.0) }
}
