package app.heckit.ide.runnersbar

import com.intellij.execution.ExecutionListener
import com.intellij.execution.Executor
import com.intellij.execution.ExecutionManager
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.BaseProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionUtil
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindowManager

object RunnersBarExecution {
    fun execute(settings: RunnerAndConfigurationSettings, debug: Boolean) {
        val executor = if (debug && canDebug(settings)) {
            DefaultDebugExecutor.getDebugExecutorInstance()
        } else {
            DefaultRunExecutor.getRunExecutorInstance()
        }
        ProgramRunnerUtil.executeConfiguration(settings, executor)
    }

    /**
     * Fragt vor dem Start nach, wenn der Tab es verlangt ([confirm] wie [RunnersBarEntry.confirm]: null = nicht fragen, leer =
     * Standardtext). True = starten.
     */
    fun confirmStart(project: Project, settings: RunnerAndConfigurationSettings, debug: Boolean, confirm: String?): Boolean {
        if (confirm == null) return true
        val message = confirm.ifBlank { RunnersBarBundle.message(if (debug) "confirm.debug" else "confirm.run", settings.name) }
        return Messages.showOkCancelDialog(
            project,
            message,
            RunnersBarBundle.message("confirm.title", settings.name),
            RunnersBarBundle.message(if (debug) "confirm.debug.ok" else "confirm.run.ok"),
            Messages.getCancelButton(),
            Messages.getQuestionIcon(),
        ) == Messages.OK
    }

    fun canDebug(settings: RunnerAndConfigurationSettings): Boolean =
        ProgramRunner.getRunner(DefaultDebugExecutor.EXECUTOR_ID, settings.configuration) != null

    /**
     * Startet im Hintergrund: die IDE öffnet beim Start weder das Run-Fenster noch das Terminal, die Ausgabe landet trotzdem
     * dort. Das ist „Before launch: Activate tool window“ der Run Configuration (und „Focus tool window“, das ebenfalls öffnet),
     * gilt also auch beim Start über die IDE.
     */
    fun runsInBackground(settings: RunnerAndConfigurationSettings): Boolean =
        !settings.isActivateToolWindowBeforeRun && !settings.isFocusToolWindowBeforeRun

    /** Schaltet [runsInBackground] um; addConfiguration lässt die IDE die Änderung speichern. */
    fun setRunInBackground(project: Project, settings: RunnerAndConfigurationSettings, background: Boolean) {
        applyBackground(settings, background)
        RunManager.getInstance(project).addConfiguration(settings)
    }

    /**
     * Für Konfigurationen, die die Leiste neu anlegt, vor addConfiguration aufrufen: [background] (aus `.runners-bar`),
     * sonst die Vorgabe aus den Einstellungen.
     */
    fun applyDefault(settings: RunnerAndConfigurationSettings, background: Boolean? = null) {
        when {
            background != null -> applyBackground(settings, background)
            RunnersBarSettings.getInstance().runInBackground -> applyBackground(settings, true)
        }
    }

    /** Übernimmt [runsInBackground] von [from], z. B. beim Duplizieren oder Umwandeln. */
    fun copyBackground(from: RunnerAndConfigurationSettings, to: RunnerAndConfigurationSettings) {
        to.isActivateToolWindowBeforeRun = from.isActivateToolWindowBeforeRun
        to.isFocusToolWindowBeforeRun = from.isFocusToolWindowBeforeRun
    }

    private fun applyBackground(settings: RunnerAndConfigurationSettings, background: Boolean) {
        settings.isActivateToolWindowBeforeRun = !background
        if (background) settings.isFocusToolWindowBeforeRun = false
    }
}

/** Ergebnis des letzten beendeten Laufs einer Konfiguration. */
data class LastRun(val exitCode: Int, val endedAt: Long, val durationMs: Long, val stopped: Boolean) {
    val failed: Boolean get() = !stopped && exitCode != 0
}

/** Merkt sich, welche Konfigurationen gerade laufen und wie ihr letzter Lauf endete. Alle Zugriffe auf dem EDT. */
class RunningTracker(
    private val project: Project,
    parent: Disposable,
    private val onChange: () -> Unit,
) {
    private val service get() = RunnersBarService.getInstance(project)

    /** Laufende Prozesse je Konfiguration, mit ihrer Umgebung für „Neu starten“. */
    private val running = mutableMapOf<String, MutableMap<ProcessHandler, ExecutionEnvironment>>()
    private val startedAt = mutableMapOf<ProcessHandler, Long>()
    /** Prozesse, deren Ende angefordert wurde (Stop, Neu starten), solange sie noch liefen. */
    private val stopRequested = mutableSetOf<ProcessHandler>()
    /** Executor und Prozess des letzten Starts je Konfiguration, um seinen Reiter im Run- bzw. Debug-Fenster wiederzufinden. */
    private val lastProcesses = mutableMapOf<String, Pair<Executor, ProcessHandler>>()

    init {
        project.messageBus.connect(parent).subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
            override fun processStarted(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) {
                val id = env.runnerAndConfigurationSettings?.uniqueID ?: return
                val now = System.currentTimeMillis()
                onEdt {
                    running.getOrPut(id) { mutableMapOf() }[handler] = env
                    startedAt[handler] = now
                    service.setLastRun(id, null)
                    lastProcesses[id] = env.executor to handler
                }
            }

            // Feuert sowohl bei Stop (Prozess lebt noch, destroyProcess) als auch beim natürlichen Ende (Prozess schon
            // beendet). Nur Ersteres ist ein Abbruch - kein Fehler, auch wenn der Exit-Code dann 130/143 ist.
            override fun processTerminating(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) {
                if ((handler as? BaseProcessHandler<*>)?.process?.isAlive == true) onEdt { stopRequested += handler }
            }

            override fun processTerminated(
                executorId: String,
                env: ExecutionEnvironment,
                handler: ProcessHandler,
                exitCode: Int,
            ) {
                val settings = env.runnerAndConfigurationSettings ?: return
                val id = settings.uniqueID
                val now = System.currentTimeMillis()
                onEdt {
                    running[id]?.let {
                        it.remove(handler)
                        if (it.isEmpty()) running.remove(id)
                    }
                    val start = startedAt.remove(handler) ?: now
                    val stopped = stopRequested.remove(handler) ||
                        (handler !is BaseProcessHandler<*> && exitCode in KILLED_EXIT_CODES)
                    val result = LastRun(exitCode, now, now - start, stopped)
                    service.setLastRun(id, result)
                    RunFinishedNotifier.maybeNotify(project, settings, env.executor, result, this@RunningTracker)
                }
            }
        })
    }

    private fun onEdt(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            block()
            onChange()
        }
    }

    /** Gemerkt im Workspace, übersteht also einen Neustart der IDE (siehe [RunnersBarService.setLastRun]). */
    fun lastRun(configId: String): LastRun? = service.lastRun(configId)

    /**
     * Reiter des letzten Laufs im Run- bzw. Debug-Fenster (auch nach dem Ende), mit seinem Executor; null, wenn die
     * Konfiguration seit dem IDE-Start nicht dort lief oder der Reiter geschlossen ist.
     */
    fun output(configId: String): Pair<Executor, RunContentDescriptor>? {
        val (executor, handler) = lastProcesses[configId] ?: return null
        return RunContentManager.getInstance(project).findContentDescriptor(executor, handler)?.let { executor to it }
    }

    fun isRunning(configId: String): Boolean =
        running[configId]?.keys?.any { !it.isProcessTerminated && !it.isProcessTerminating } == true

    fun stop(configId: String) {
        running[configId]?.keys?.toList()?.forEach { it.destroyProcess() }
    }

    /** Wie „Rerun“ im Run-Fenster: beendet den laufenden Prozess und startet in derselben Umgebung (Run bzw. Debug) neu. */
    fun restart(configId: String) {
        running[configId]?.entries?.lastOrNull { !it.key.isProcessTerminated }?.value?.let(ExecutionUtil::restart)
    }

    private companion object {
        /** SIGINT/SIGKILL/SIGTERM: Abbruch bei Prozessen, deren Lebendigkeit wir nicht prüfen können. */
        val KILLED_EXIT_CODES = setOf(130, 137, 143)
    }
}

/** „Ausgabe anzeigen“: Reiter des letzten Laufs im Run- bzw. Debug-Fenster, bei Shell-Script im Terminal im Terminal. */
object RunnersBarOutput {
    /** ID des Terminal-Fensters (`TerminalToolWindowFactory.TOOL_WINDOW_ID`; das Terminal-Plugin ist keine Abhängigkeit). */
    private const val TERMINAL_TOOL_WINDOW = "Terminal"

    /**
     * Holt den Reiter nach vorn und zeigt sein Fenster, ohne den Fokus zu holen. Null, wenn es keinen gibt: seit dem
     * IDE-Start nicht gelaufen oder Reiter geschlossen.
     */
    fun find(project: Project, settings: RunnerAndConfigurationSettings, tracker: RunningTracker): (() -> Unit)? {
        val runContent = tracker.output(settings.uniqueID)?.let { (executor, descriptor) ->
            { RunContentManager.getInstance(project).toFrontRunContent(executor, descriptor) }
        }
        // Gerade aufs Terminal umgestellt: ein älterer Lauf im Run-Fenster ist nur der Ersatz.
        if (RunnersBarShell.executesInTerminal(settings) != true) return runContent
        return terminalTab(project, settings.name) ?: runContent
    }

    /** Shell-Script im Terminal hat keinen Prozess in der IDE; der Reiter trägt den Namen der Konfiguration. */
    private fun terminalTab(project: Project, name: String): (() -> Unit)? {
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW) ?: return null
        val content = toolWindow.contentManager.contents.lastOrNull { it.displayName == name } ?: return null
        return {
            toolWindow.contentManager.setSelectedContent(content)
            toolWindow.show()
        }
    }
}
