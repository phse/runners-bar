package app.heckit.ide.runnersbar

import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.SystemNotifications

/** Systemmitteilung, wenn ein langer Lauf endet, während die IDE im Hintergrund ist. */
object RunFinishedNotifier {
    private const val MIN_DURATION_MS = 30_000L

    fun maybeNotify( name: String, run: LastRun) {
        val active = ApplicationManager.getApplication().isActive
        if (run.stopped || run.durationMs < MIN_DURATION_MS || active) return
        val title = if (run.failed) {
            RunnersBarBundle.message("notify.failed", name, run.exitCode)
        } else {
            RunnersBarBundle.message("notify.finished", name)
        }
        // Die Variante mit Klick-Aktion (Runnable) fehlt in 2026.1.
        SystemNotifications.getInstance().notify("Runners Bar", title, formatDuration(run.durationMs))
    }
}

/** „12 s“, „2:14 min“, „1:05:03 h“. */
fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return when {
        s < 60 -> "$s s"
        s < 3600 -> "%d:%02d min".format(s / 60, s % 60)
        else -> "%d:%02d:%02d h".format(s / 3600, s / 60 % 60, s % 60)
    }
}
