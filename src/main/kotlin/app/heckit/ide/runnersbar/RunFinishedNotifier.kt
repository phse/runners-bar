package app.heckit.ide.runnersbar

import com.intellij.execution.Executor
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.ui.SystemNotifications

/**
 * Meldet das Ende eines langen Laufs, während die IDE im Hintergrund ist: Systemmitteilung (ohne Aktionen, die Variante mit
 * Klick-Aktion fehlt in 2026.1) und eine Meldung in der IDE mit „Ausgabe anzeigen“ und „Erneut starten“, die man beim
 * Zurückkehren vorfindet. Einstellbar unter Settings | Runners Bar | Fertige Läufe melden.
 */
object RunFinishedNotifier {
    fun maybeNotify(project: Project, settings: RunnerAndConfigurationSettings, executor: Executor, run: LastRun, tracker: RunningTracker) {
        if (!shouldNotify(run, RunnersBarSettings.getInstance(), ApplicationManager.getApplication().isActive)) return
        val name = settings.name
        val title = if (run.failed) {
            RunnersBarBundle.message("notify.failed", name, run.exitCode)
        } else {
            RunnersBarBundle.message("notify.finished", name)
        }
        val duration = formatDuration(run.durationMs)
        SystemNotifications.getInstance().notify("Runners Bar", title, duration)
        if (project.isDisposed) return
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("Runners Bar")
            .createNotification(title, RunnersBarBundle.message("notify.duration", duration), if (run.failed) NotificationType.ERROR else NotificationType.INFORMATION)
            .setIcon(if (run.failed) AllIcons.General.Error else AllIcons.RunConfigurations.TestPassed)
        notification.addAction(NotificationAction.createSimple(RunnersBarBundle.message("menu.showOutput")) {
            RunnersBarOutput.find(project, settings, tracker)?.invoke()
        })
        notification.addAction(NotificationAction.createSimpleExpiring(RunnersBarBundle.message("notify.rerun")) {
            val debug = executor.id == DefaultDebugExecutor.EXECUTOR_ID
            val service = RunnersBarService.getInstance(project)
            if (RunnersBarExecution.confirmStart(project, settings, debug, service.confirmationFor(settings))) {
                ProgramRunnerUtil.executeConfiguration(settings, executor)
            }
        })
        notification.notify(project)
    }

    /** Abgebrochene Läufe nie, sonst je nach Einstellung; nur wenn die IDE gerade nicht im Vordergrund ist. */
    internal fun shouldNotify(run: LastRun, settings: RunnersBarSettings, ideActive: Boolean): Boolean = when {
        ideActive || run.stopped || !settings.notifyFinished -> false
        run.durationMs < settings.notifyMinSeconds * 1000L -> false
        settings.notifyOnlyFailures && !run.failed -> false
        else -> true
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
