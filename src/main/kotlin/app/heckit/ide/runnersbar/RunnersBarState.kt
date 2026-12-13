package app.heckit.ide.runnersbar

/** Eine Run Configuration in der Leiste, referenziert über [com.intellij.execution.RunnerAndConfigurationSettings.getUniqueID]. */
class RunnersBarEntry {
    var configId: String = ""

    /** Zuletzt bekannter Name, damit verwaiste Einträge noch lesbar angezeigt werden. */
    var name: String = ""

    /** Ein Klick startet im Debug-Modus statt normal. */
    var debug: Boolean = false

    /** Vor dem Start nachfragen: null = nein, leer = Standardtext, sonst eigener Text (aus `.runners-bar`). */
    var confirm: String? = null

    /** Beschreibung im Tooltip des Tabs (aus `.runners-bar`). */
    var description: String? = null

    /** Übernimmt Debug-Modus, Rückfrage und Beschreibung, z. B. beim Kopieren in eine andere Gruppe. */
    fun copyOptionsFrom(other: RunnersBarEntry) {
        debug = other.debug
        confirm = other.confirm
        description = other.description
    }
}

/** Tabs einer Gruppe; persönlich in [RunnersBarState] oder fürs Team in [RunnersBarSharedState]. */
class RunnersBarGroup {
    var name: String = DEFAULT_GROUP
    var entries: MutableList<RunnersBarEntry> = mutableListOf()

    companion object {
        const val DEFAULT_GROUP = "Default"
    }
}

class RunnersBarState {
    var groups: MutableList<RunnersBarGroup> = mutableListOf()
    var activeGroup: String = RunnersBarGroup.DEFAULT_GROUP

    /** Bis 1.0.0: Leiste in diesem Projekt ausgeblendet. Wird beim Laden in [visible] übernommen. */
    var hidden: Boolean = false

    // Sichtbarkeit und Darstellung nur für dieses Projekt; null = Vorgabe.
    var visible: Boolean? = null
    var position: BarPosition? = null
    var controlsAlignment: ControlsAlignment? = null
    var tabsAlignment: TabsAlignment? = null
    var showMenuArrow: Boolean? = null

    /** Aus .vscode/tasks.json übernommene Tasks ([VsCodeTasks.Task.key]) und ihre Konfigurationen. */
    var vsCodeTasks: MutableList<RunnersBarImportedTask> = mutableListOf()

    /** Tasks, die im Import-Dialog schon zur Wahl standen; nur neue Tasks lösen wieder eine Meldung aus. */
    var offeredVsCodeTasks: MutableList<String> = mutableListOf()

    /** Ergebnis des letzten Laufs je Konfiguration, damit der rote Punkt einen IDE-Neustart übersteht. */
    var lastRuns: MutableList<RunnersBarLastRun> = mutableListOf()
}

class RunnersBarLastRun {
    var configId: String = ""
    var exitCode: Int = 0
    var endedAt: Long = 0
    var durationMs: Long = 0
}

class RunnersBarImportedTask {
    var key: String = ""
    var configId: String = ""
}

/** Gruppen, die mit dem Team geteilt werden: liegen in .idea/runnersBar.xml und damit in der Versionskontrolle. */
class RunnersBarSharedState {
    var groups: MutableList<RunnersBarGroup> = mutableListOf()
}
