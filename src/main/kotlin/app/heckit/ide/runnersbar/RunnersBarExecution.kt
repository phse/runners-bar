package app.heckit.ide.runnersbar

import com.intellij.execution.ExecutionListener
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
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project

object RunnersBarExecution {
    fun execute(settings: RunnerAndConfigurationSettings, debug: Boolean) {
        val executor = if (debug && canDebug(settings)) {
            DefaultDebugExecutor.getDebugExecutorInstance()
        } else {
            DefaultRunExecutor.getRunExecutorInstance()
        }
        ProgramRunnerUtil.executeConfiguration(settings, executor)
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

    /** Für Konfigurationen, die die Leiste neu anlegt: Vorgabe aus den Einstellungen, vor addConfiguration aufrufen. */
    fun applyDefault(settings: RunnerAndConfigurationSettings) {
        if (RunnersBarSettings.getInstance().runInBackground) applyBackground(settings, true)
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
    project: Project,
    parent: Disposable,
    private val onChange: () -> Unit,
) {
    /** Laufende Prozesse je Konfiguration, mit ihrer Umgebung für „Neu starten“. */
    private val running = mutableMapOf<String, MutableMap<ProcessHandler, ExecutionEnvironment>>()
    private val startedAt = mutableMapOf<ProcessHandler, Long>()
    /** Prozesse, deren Ende angefordert wurde (Stop, Neu starten), solange sie noch liefen. */
    private val stopRequested = mutableSetOf<ProcessHandler>()
    private val lastRuns = mutableMapOf<String, LastRun>()

    init {
        project.messageBus.connect(parent).subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
            override fun processStarted(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) {
                val id = env.runnerAndConfigurationSettings?.uniqueID ?: return
                val now = System.currentTimeMillis()
                onEdt {
                    running.getOrPut(id) { mutableMapOf() }[handler] = env
                    startedAt[handler] = now
                    lastRuns.remove(id)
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
                    lastRuns[id] = result
                    RunFinishedNotifier.maybeNotify(settings.name, result)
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

    fun lastRun(configId: String): LastRun? = lastRuns[configId]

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
