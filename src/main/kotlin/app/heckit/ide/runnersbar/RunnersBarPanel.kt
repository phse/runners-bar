package app.heckit.ide.runnersbar

import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerListener
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.impl.RunDialog
import com.intellij.execution.runners.ExecutionUtil
import com.intellij.ui.RowIcon
import com.intellij.icons.AllIcons
import com.intellij.openapi.util.IconLoader
import com.intellij.ide.IdeEventQueue
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Constraints
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.InputValidatorEx
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.impl.IdeBackgroundUtil
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import java.awt.AWTEvent
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT
import java.awt.GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSPARENT
import java.awt.geom.Area
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JWindow
import javax.swing.SwingConstants
import javax.swing.Timer
import javax.swing.SwingUtilities

/** Knopf fürs Menü der Leiste, siehe [ButtonIcon]. */
private fun buttonIcon(): Icon = when (RunnersBarSettings.getInstance().buttonIcon) {
    ButtonIcon.PILL -> IconLoader.getIcon("/icons/barAdd.svg", RunnersBarPanel::class.java)
    ButtonIcon.PLAY -> IconLoader.getIcon("/icons/barPlay.svg", RunnersBarPanel::class.java)
    ButtonIcon.PLAY_OUTLINE -> IconLoader.getIcon("/icons/barPlayOutline.svg", RunnersBarPanel::class.java)
    ButtonIcon.PLUS -> AllIcons.General.Add
}

/** Die eigentliche Leiste: links das Leistenmenü und Gruppen-Umschalter, rechts davon die Tabs. */
class RunnersBarPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()) {

    private val service get() = RunnersBarService.getInstance(project)
    private val tabs = TabsPanel()
    internal val tabComponents: List<RunnersBarTab> get() = tabs.components.filterIsInstance<RunnersBarTab>()
    private val tracker = RunningTracker(project, parent) { refreshTabs() }

    internal val addButton = HoverLabel(
        icon = buttonIcon(),
        tooltip = RunnersBarBundle.message("bar.add.tooltip"),
    ).also { it.onClick = { showAddPopup(it) } }

    internal val groupSwitcher = HoverLabel(
        icon = AllIcons.General.ChevronDown,
        tooltip = RunnersBarBundle.message("group.switch.tooltip"),
    ).also {
        it.horizontalTextPosition = SwingConstants.LEADING
        it.onClick = { showGroupPopup(it) }
        it.onPopup = it.onClick
    }

    /** Leistenmenü, Gruppen-Umschalter und Trennlinie; je nach Ausrichtung links oder rechts. */
    private val controls = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(2), JBUI.scale(2))).apply { isOpaque = false }
    private val separatorLine = VerticalLine()

    /** Zuletzt übernommene Darstellung, siehe [applySettings]. */
    internal var layout: RunnersBarLayout = service.layout
        private set

    init {
        isOpaque = true
        background = JBColor.namedColor("StatusBar.background", UIUtil.getPanelBackground())
        add(tabs, BorderLayout.CENTER)
        // Rechtsklick auf freie Fläche zeigt das Runners-Bar-Untermenü des Leistenmenüs; Tabs und Bedienelemente haben eigene Menüs.
        val contextMenu = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = showContextMenu(e)
            override fun mouseReleased(e: MouseEvent) = showContextMenu(e)
            private fun showContextMenu(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                e.consume()
                showActionPopup(RunnersBarBundle.message("bar.options"), barOptionsGroup(), addButton, RelativePoint(e))
            }
        }
        addMouseListener(contextMenu)
        tabs.addMouseListener(contextMenu)
        controls.addMouseListener(contextMenu)
        applySettings()

        val connection = project.messageBus.connect(parent)
        connection.subscribe(RunnersBarListener.TOPIC, object : RunnersBarListener {
            override fun entriesChanged() = rebuild()
            override fun entryUpdated(entry: RunnersBarEntry) = refreshTabs()
        })
        connection.subscribe(RunManagerListener.TOPIC, object : RunManagerListener {
            override fun runConfigurationAdded(settings: RunnerAndConfigurationSettings) = refreshTabs()
            override fun runConfigurationRemoved(settings: RunnerAndConfigurationSettings) = refreshTabs()
            override fun runConfigurationChanged(settings: RunnerAndConfigurationSettings, existingId: String?) {
                service.configurationChanged(settings, existingId)
                refreshTabs()
            }

            override fun stateLoaded(runManager: RunManager, isFirstLoadState: Boolean) = refreshTabs()
        })
        rebuild()
    }

    /** Übernimmt Position (Trennlinie oben oder unten), Ausrichtung und Menüpfeil aus [RunnersBarService.layout]. */
    fun applySettings() {
        val settings = service.layout
        layout = settings
        // Oben geht die Leiste nahtlos in die Toolbar über, unten trennt eine Linie sie vom Editor.
        border = if (settings.position == BarPosition.TOP) {
            JBUI.Borders.empty(0, 4)
        } else {
            JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(0, 4))
        }

        val right = settings.controlsAlignment == ControlsAlignment.RIGHT
        controls.removeAll()
        (if (right) listOf(separatorLine, groupSwitcher, addButton) else listOf(addButton, groupSwitcher, separatorLine))
            .forEach { controls.add(it) }
        remove(controls)
        add(controls, if (right) BorderLayout.EAST else BorderLayout.WEST)
        (tabs.layout as FlowLayout).alignment = when (settings.tabsAlignment) {
            TabsAlignment.LEFT -> FlowLayout.LEFT
            TabsAlignment.CENTER -> FlowLayout.CENTER
            TabsAlignment.RIGHT -> FlowLayout.RIGHT
        }
        tabComponents.forEach { it.showMenuArrow = settings.showMenuArrow }
        addButton.icon = buttonIcon()
        // Die Tab-Fläche behält ihre Größe und würde sonst nicht neu angeordnet.
        tabs.revalidate()
        revalidate()
        repaint()
    }

    /**
     * Oben liegt die Leiste im Bereich, in dem die IDE den Fensterhintergrund mit dem Farbverlauf der Projektfarbe
     * malt. Über [IdeBackgroundUtil.withFrameBackground] läuft der Verlauf durch die Leiste weiter, statt abzubrechen.
     */
    override fun paintComponent(g: Graphics) {
        if (layout.position != BarPosition.TOP) return super.paintComponent(g)
        val g2 = IdeBackgroundUtil.withFrameBackground(g, this)
        g2.color = background
        g2.fillRect(0, 0, width, height)
    }

    private fun rebuild() {
        if (project.isDisposed) return
        val entries = service.entries
        val groups = service.groupNames

        // Mit Gruppen-Umschalter wäre der Text bei einer leeren Gruppe zu viel; das Leistenmenü allein reicht.
        addButton.text = if (entries.isEmpty() && service.groupNames.size <= 1) RunnersBarBundle.message("bar.add.empty") else null
        groupSwitcher.isVisible = groups.size > 1
        groupSwitcher.text = groupDisplayName(service.activeGroupName)
        updateRunningBadge()

        tabs.removeAll()
        entries.forEach { tabs.add(RunnersBarTab(project, it, tracker, this)) }
        revalidate()
        repaint()
    }

    private fun refreshTabs() {
        tabs.components.filterIsInstance<RunnersBarTab>().forEach { it.refresh() }
        updateRunningBadge()
    }

    /**
     * Laufende Konfigurationen je anderer Gruppe; Konfigurationen, die auch in der aktiven Gruppe liegen, zählen nicht, ihr
     * Tab zeigt den Lauf schon.
     */
    private fun runningInOtherGroups(): Map<String, Int> {
        val active = service.activeGroupName
        val visible = service.entries.mapTo(HashSet()) { it.configId }
        return service.groupNames.filter { it != active }.associateWith { name ->
            service.groupEntries(name).map { it.configId }.distinct().count { it !in visible && tracker.isRunning(it) }
        }.filterValues { it > 0 }
    }

    /** Zahl am Gruppen-Umschalter: so viele Läufe gibt es in Gruppen, die gerade nicht zu sehen sind. */
    private fun updateRunningBadge() {
        val running = runningInOtherGroups()
        val visible = service.entries.mapTo(HashSet()) { it.configId }
        // Eine Konfiguration in zwei anderen Gruppen zählt einmal.
        val total = service.groupNames.filter { it != service.activeGroupName }
            .flatMap { name -> service.groupEntries(name).map { it.configId } }
            .distinct().count { it !in visible && tracker.isRunning(it) }
        groupSwitcher.icon = if (total > 0) RowIcon(CountBadgeIcon(total), AllIcons.General.ChevronDown) else AllIcons.General.ChevronDown
        groupSwitcher.toolTipText = RunnersBarBundle.message("group.switch.tooltip") + if (running.isEmpty()) "" else {
            " · " + RunnersBarBundle.message(
                "group.running.tooltip",
                running.entries.joinToString(", ") { (name, count) -> "${groupDisplayName(name)} ($count)" },
            )
        }
    }

    // ---- Popups ----

    internal fun showAddPopup(anchor: JComponent): JBPopup {
        val candidates = RunManager.getInstance(project).allSettings.filter { !service.contains(it) && !it.isTemporary }
        val temporary = service.temporarySettings
        val commands = service.recentCommands
        val group = DefaultActionGroup()
        if (candidates.isEmpty() && temporary.isEmpty() && commands.isEmpty()) {
            group.add(popupAction(RunnersBarBundle.message("bar.add.nothing"), null, enabled = false) {})
        }
        // Erst, was noch in keiner Gruppe steht; danach je Gruppe ein Untermenü mit den Kurznamen.
        val byGroup = candidates.map { it to service.groupsOf(it) }
        byGroup.filter { it.second.isEmpty() }.forEach { (settings, _) ->
            group.add(popupAction(settings.name, settings.configuration.icon) { service.add(settings) })
        }
        byGroup.flatMap { (settings, groups) -> groups.map { it to settings } }
            .groupBy({ it.first }, { it.second })
            .toSortedMap(compareBy<String> { it != RunnersBarGroup.DEFAULT_GROUP }.thenBy { it.lowercase() })
            .also { if (it.isNotEmpty()) group.add(Separator.create(RunnersBarBundle.message("bar.add.otherGroups"))) }
            .forEach { (name, list) ->
                val sub = submenu(groupDisplayName(name), AllIcons.Nodes.Folder)
                list.forEach { settings ->
                    sub.add(popupAction(tabText(settings.name, name), settings.configuration.icon) { service.add(settings) })
                }
                group.add(sub)
            }
        if (temporary.isNotEmpty() || commands.isNotEmpty()) {
            group.add(Separator.getInstance())
            val sub = submenu(RunnersBarBundle.message("bar.add.temporary"), AllIcons.Actions.Lightning)
            temporary.forEach { settings ->
                sub.add(popupAction(settings.name, settings.configuration.icon) { addTemporary(settings) })
            }
            if (temporary.isNotEmpty() && commands.isNotEmpty()) sub.add(Separator.getInstance())
            commands.forEach { run ->
                sub.add(popupAction(run.command, AllIcons.Nodes.Console) {
                    askConfigurationName(project, run.command, RunnersBarBundle.message("dialog.keep.title"))?.let { service.keep(run, it) }
                })
            }
            group.add(sub)
        }
        group.add(Separator.getInstance())
        group.add(newConfigurationGroup())
        group.add(popupAction(RunnersBarBundle.message("group.new"), AllIcons.Actions.NewFolder) { newGroup() })
        group.add(barOptionsGroup())
        return showActionPopup(RunnersBarBundle.message("bar.add.title"), group, anchor)
    }

    /** Temporäre Konfigurationen heißen oft wie der ganze Befehl: vor dem Behalten den Namen abfragen. */
    private fun addTemporary(settings: RunnerAndConfigurationSettings) {
        val name = askConfigurationName(project, settings.name, RunnersBarBundle.message("dialog.keep.title")) ?: return
        service.keep(settings, name)
    }

    /** Untermenü mit allen Konfigurationstypen; Typen mit mehreren Varianten bekommen ein eigenes Untermenü. */
    private fun newConfigurationGroup(): ActionGroup {
        val group = submenu(RunnersBarBundle.message("bar.newConfig"), AllIcons.General.Add)
        ConfigurationType.CONFIGURATION_TYPE_EP.extensionList
            .filter { it.isManaged }
            .map { type -> type to type.configurationFactories.filter { it.isApplicable(project) } }
            .filter { (_, factories) -> factories.isNotEmpty() }
            .sortedBy { (type, _) -> type.displayName.lowercase() }
            .forEach { (type, factories) ->
                if (factories.size == 1) {
                    group.add(popupAction(type.displayName, type.icon) { createConfiguration(factories.single()) })
                } else {
                    val sub = submenu(type.displayName, type.icon)
                    factories.forEach { factory -> sub.add(popupAction(factory.name, factory.icon) { createConfiguration(factory) }) }
                    group.add(sub)
                }
            }
        ddevGroup()?.let { group.add(it, Constraints.FIRST) }
        return group
    }

    /** „DDEV“ in „New Run Configuration“: ein Befehl als Shell-Konfiguration (wie beim Import), direkt in die aktive Gruppe. */
    private fun ddevGroup(): ActionGroup? {
        if (!RunnersBarShell.isAvailable) return null
        val tasks = DdevCommands.find(project.basePath).ifEmpty { return null }
        val several = tasks.map { it.folder }.distinct().size > 1
        val sub = submenu("DDEV", AllIcons.Nodes.Console)
        tasks.forEach { task ->
            val text = if (several) "${task.label} (${VsCodeTasksImport.groupName(project, task)})" else task.label
            sub.add(popupAction(text, null) { service.add(VsCodeTasksImport.importOne(project, task)) })
        }
        return sub
    }

    /** Legt eine Konfiguration an, öffnet ihren Editor und nimmt sie nach „OK“ direkt in die aktive Gruppe auf. */
    private fun createConfiguration(factory: ConfigurationFactory) {
        val runManager = RunManager.getInstance(project)
        val settings = runManager.createConfiguration(runManager.suggestUniqueName(factory.name, factory.type), factory)
        RunnersBarExecution.applyDefault(settings)
        if (!RunDialog.editConfiguration(project, settings, RunnersBarBundle.message("dialog.new.title"))) return
        runManager.addConfiguration(settings)
        service.add(settings)
    }

    /**
     * Untermenü „Runners Bar“: Gruppe anlegen, ausblenden, Position, Ausrichtung und Menüpfeil.
     * Die Darstellung gilt nur für dieses Projekt; entspricht die Wahl der Vorgabe, folgt das Projekt wieder der Vorgabe.
     */
    private fun barOptionsGroup(): ActionGroup {
        val current = service.layout
        val defaults = RunnersBarSettings.getInstance()
        fun check(selected: Boolean) = if (selected) AllIcons.Actions.Checked else EmptyIcon.ICON_16
        fun <T> own(value: T, default: T): T? = value.takeUnless { it == default }
        return submenu(RunnersBarBundle.message("bar.options"), AllIcons.General.Settings).apply {
            add(shareAction(service.activeGroupName))
            tidyActions(service.activeGroupName).forEach(::add)
            add(popupAction(RunnersBarBundle.message("bar.hide"), AllIcons.Actions.Close) { hideInProject() })
            if (RunnersBarShell.isAvailable && VsCodeTasks.hasTasks(project.basePath)) {
                add(popupAction(RunnersBarBundle.message("action.RunnersBar.ImportVsCodeTasks.text"), AllIcons.ToolbarDecorator.Import) {
                    VsCodeTasksImport.open(project)
                })
            }
            if (RunnersBarShell.isAvailable && DdevCommands.hasProjects(project.basePath)) {
                add(popupAction(RunnersBarBundle.message("action.RunnersBar.ImportDdevCommands.text"), AllIcons.ToolbarDecorator.Import) {
                    VsCodeTasksImport.open(project, TaskSource.DDEV)
                })
            }
            if (RunnersBarShell.isAvailable && ProjectScripts.hasScripts(project.basePath)) {
                add(popupAction(RunnersBarBundle.message("action.RunnersBar.ImportProjectScripts.text"), AllIcons.ToolbarDecorator.Import) {
                    VsCodeTasksImport.open(project, TaskSource.SCRIPTS)
                })
            }
            add(Separator.create(RunnersBarBundle.message("settings.position")))
            listOf(BarPosition.TOP, BarPosition.BOTTOM).forEach { value ->
                add(popupAction(RunnersBarBundle.message("settings.position.${value.name.lowercase()}"), check(current.position == value)) {
                    service.position = own(value, defaults.position)
                })
            }
            add(Separator.create(RunnersBarBundle.message("settings.tabs")))
            TabsAlignment.entries.forEach { value ->
                add(popupAction(alignmentText(value.name), check(current.tabsAlignment == value)) {
                    service.tabsAlignment = own(value, defaults.tabsAlignment)
                })
            }
            add(popupAction(RunnersBarBundle.message("bar.menuArrow"), check(current.showMenuArrow)) {
                service.showMenuArrow = own(!current.showMenuArrow, defaults.showMenuArrow)
            })
            add(Separator.create(RunnersBarBundle.message("settings.controls")))
            ControlsAlignment.entries.forEach { value ->
                add(popupAction(alignmentText(value.name), check(current.controlsAlignment == value)) {
                    service.controlsAlignment = own(value, defaults.controlsAlignment)
                })
            }
            add(Separator.getInstance())
            add(popupAction(RunnersBarBundle.message("bar.settings"), null) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, RunnersBarConfigurable::class.java)
            })
        }
    }

    private fun alignmentText(name: String): String = RunnersBarBundle.message("settings.${name.lowercase()}")

    internal fun showGroupPopup(anchor: JComponent): JBPopup {
        val active = service.activeGroupName
        val group = DefaultActionGroup()
        val (shared, personal) = service.groupNames.partition { service.isShared(it) }
        val running = runningInOtherGroups()
        fun groupItem(name: String) {
            val icon = when {
                name == active -> AllIcons.Actions.Checked
                name in running -> ExecutionUtil.getLiveIndicator(EmptyIcon.ICON_16)
                else -> EmptyIcon.ICON_16
            }
            val text = running[name]?.let { RunnersBarBundle.message("group.running.item", groupDisplayName(name), it) }
                ?: groupDisplayName(name)
            group.add(popupAction(text, icon) { service.selectGroup(name) })
        }
        personal.forEach(::groupItem)
        if (shared.isNotEmpty()) group.add(Separator.create(RunnersBarBundle.message("group.shared.section")))
        shared.forEach(::groupItem)
        group.add(Separator.getInstance())
        group.add(popupAction(RunnersBarBundle.message("group.new"), AllIcons.Actions.NewFolder) { newGroup() })
        group.add(shareAction(active))
        group.add(popupAction(RunnersBarBundle.message("group.rename", groupDisplayName(active)), AllIcons.Actions.Edit) {
            renameGroup(active)
        })
        tidyActions(active).forEach(group::add)
        group.add(popupAction(RunnersBarBundle.message("group.remove", groupDisplayName(active)), AllIcons.General.Remove) {
            removeGroup(active)
        })
        return showActionPopup(null, group, anchor)
    }

    private fun hideInProject() {
        val previous = service.visible
        service.setVisibleInProject(false)
        NotificationGroupManager.getInstance().getNotificationGroup("Runners Bar")
            .createNotification(RunnersBarBundle.message("notification.hidden"), NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimpleExpiring(RunnersBarBundle.message("notification.undo")) {
                service.visible = previous
            })
            .notify(project)
    }

    /** Verschiebt oder kopiert den Tab in eine andere Gruppe und meldet es, mit „Zur Gruppe wechseln“. */
    internal fun moveToGroup(entry: RunnersBarEntry, target: String, copy: Boolean) {
        val name = service.findSettings(entry)?.name ?: entry.name
        val source = service.activeGroupName
        val index = service.entries.indexOf(entry)
        if (!service.moveToGroup(entry, target, copy)) return
        val key = if (copy) "notification.copiedToGroup" else "notification.movedToGroup"
        NotificationGroupManager.getInstance().getNotificationGroup("Runners Bar")
            .createNotification(RunnersBarBundle.message(key, name, groupDisplayName(target)), NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimpleExpiring(RunnersBarBundle.message("notification.revert")) {
                service.undoMoveToGroup(entry, source, index, target, copy)
                val undone = if (copy) "notification.copyUndone" else "notification.moveUndone"
                NotificationGroupManager.getInstance().getNotificationGroup("Runners Bar")
                    .createNotification(RunnersBarBundle.message(undone, name, groupDisplayName(target), groupDisplayName(source)), NotificationType.INFORMATION)
                    .notify(project)
            })
            .addAction(NotificationAction.createSimpleExpiring(RunnersBarBundle.message("notification.showGroup")) {
                service.selectGroup(target)
            })
            .notify(project)
    }

    /** Name für eine neue Gruppe abfragen; null bei Abbruch. */
    internal fun askNewGroupName(): String? = askGroupName(RunnersBarBundle.message("group.new.title"), "")

    private fun newGroup() {
        val name = askGroupName(RunnersBarBundle.message("group.new.title"), "") ?: return
        service.addGroup(name)
    }

    private fun renameGroup(name: String) {
        val newName = askGroupName(RunnersBarBundle.message("group.rename.title"), groupDisplayName(name), name) ?: return
        service.renameGroup(name, newName)
    }

    private fun shareAction(name: String): AnAction {
        val shared = service.isShared(name)
        return popupAction(
            RunnersBarBundle.message(if (shared) "group.unshare" else "group.share", groupDisplayName(name)),
            if (shared) AllIcons.Actions.Undo else AllIcons.Actions.Upload,
        ) { toggleShared(name) }
    }

    /** Teilen bzw. zurückholen nach Rückfrage; beim Teilen wird gesagt, welche Konfigurationen zu Projektdateien werden. */
    private fun toggleShared(name: String) {
        val share = !service.isShared(name)
        val message = if (share) {
            val unshared = service.unsharedConfigurations(name)
            RunnersBarBundle.message("group.share.confirm", groupDisplayName(name)) +
                if (unshared.isEmpty()) "" else "\n\n" + RunnersBarBundle.message("group.share.configs", unshared.joinToString(", ") { it.name })
        } else {
            RunnersBarBundle.message("group.unshare.confirm", groupDisplayName(name))
        }
        val title = RunnersBarBundle.message(if (share) "group.share.title" else "group.unshare.title")
        if (Messages.showYesNoDialog(project, message, title, Messages.getQuestionIcon()) == Messages.YES) {
            service.setShared(name, share)
        }
    }

    /** Sortieren und Aufräumen der aktiven Gruppe; im Gruppen-Umschalter und im Runners-Bar-Menü (das es auch bei nur einer Gruppe gibt). */
    private fun tidyActions(name: String): List<AnAction> {
        val orphaned = service.orphanedEntries()
        return listOf(
            popupAction(RunnersBarBundle.message("group.sort"), AllIcons.ObjectBrowser.Sorted, service.entries.size > 1) {
                service.sortActiveGroup()
            },
            popupAction(RunnersBarBundle.message("group.cleanup"), AllIcons.Actions.GC, orphaned.isNotEmpty()) {
                cleanupGroup(name, orphaned)
            },
        )
    }

    /** Tabs ohne Run Configuration nach Rückfrage (mit ihren Namen) aus der Gruppe entfernen. */
    private fun cleanupGroup(name: String, orphaned: List<RunnersBarEntry>) {
        val answer = Messages.showYesNoDialog(
            project,
            RunnersBarBundle.message("group.cleanup.confirm", groupDisplayName(name), orphaned.joinToString(", ") { it.name }),
            RunnersBarBundle.message("group.cleanup.title"),
            Messages.getQuestionIcon(),
        )
        if (answer == Messages.YES) service.removeOrphaned()
    }

    private fun removeGroup(name: String) {
        val confirm = if (service.isShared(name)) "group.remove.confirmShared" else "group.remove.confirm"
        val answer = Messages.showYesNoDialog(
            project,
            RunnersBarBundle.message(confirm, groupDisplayName(name)),
            RunnersBarBundle.message("group.remove.title"),
            Messages.getQuestionIcon(),
        )
        if (answer == Messages.YES) service.removeGroup(name)
    }

    private fun askGroupName(title: String, initial: String, currentName: String? = null): String? {
        val validator = object : InputValidatorEx {
            override fun getErrorText(inputString: String): String? {
                val name = inputString.trim()
                return when {
                    name.isEmpty() -> RunnersBarBundle.message("group.name.empty")
                    name != currentName && service.hasGroup(name) -> RunnersBarBundle.message("group.name.exists")
                    else -> null
                }
            }
        }
        return Messages.showInputDialog(
            project,
            RunnersBarBundle.message("group.name.label"),
            title,
            null,
            initial,
            validator,
        )?.trim()?.takeIf { it != currentName }
    }

    // ---- Drag & Drop ----

    private var ghost: DragGhost? = null

    /**
     * Schwebende Liste der anderen Gruppen. Erscheint erst, wenn der Tab kurz außerhalb der Leiste bleibt, und neben dem
     * Mauszeiger: Rausziehen zum Entfernen (der häufigere Fall) bleibt so ein schneller Wurf.
     */
    private var groupDrop: GroupDropList? = null
    private var groupDropTimer: Timer? = null
    private var lastDragPoint: Point? = null

    /** Per Escape abgebrochenes Ziehen: weitere Mausbewegungen bis zum Loslassen ignorieren. */
    private var cancelledDrag: RunnersBarTab? = null

    /** Wie bei Editor-Tabs: Eine Kopie des Tabs folgt der Maus, die übrigen Tabs rücken zur Seite. */
    fun dragMoved(tab: RunnersBarTab, e: MouseEvent) {
        if (tab === cancelledDrag) return
        val ghost = ghost ?: DragGhost(tab, e).also { ghost = it }
        val outside = isOutside(e)
        lastDragPoint = e.locationOnScreen
        if (!outside) {
            disposeGroupDrop()
        } else if (groupDrop == null && groupDropTimer == null && service.groupNames.size > 1) {
            groupDropTimer = Timer(GROUP_DROP_DELAY) {
                groupDropTimer = null
                val point = lastDragPoint ?: return@Timer
                if (this.ghost == null) return@Timer
                groupDrop = GroupDropList(tab.entry, point)
                // Die gezogene Kopie bleibt über der Liste sichtbar.
                this.ghost?.toFront()
            }.apply {
                isRepeats = false
                start()
            }
        }
        updateDragState(tab, e)
        if (!outside) tabs.place(tab, pointIn(tabs, e))
        tabs.revalidate()
        tabs.repaint()
    }

    private fun updateDragState(tab: RunnersBarTab, e: InputEvent) {
        val point = lastDragPoint ?: return
        val target = groupDrop?.targetAt(point)
        tab.dragState = when {
            target != null -> RunnersBarTab.DragState.GROUP
            isOutside(point) -> RunnersBarTab.DragState.REMOVE
            else -> RunnersBarTab.DragState.MOVE
        }
        ghost?.update(point, tab.dragState, copy = target != null && isCopyGesture(e))
    }

    fun dragEnded(tab: RunnersBarTab, e: MouseEvent) {
        if (tab === cancelledDrag) {
            cancelledDrag = null
            return
        }
        ghost?.dispose()
        ghost = null
        val target = groupDrop?.targetAt(e.locationOnScreen)
        disposeGroupDrop()
        val outside = isOutside(e)
        tab.dragState = RunnersBarTab.DragState.NONE
        if (outside) {
            if (target != null) moveToGroup(tab.entry, target, isCopyGesture(e)) else service.remove(tab.entry)
            return
        }
        val from = service.entries.indexOf(tab.entry)
        val to = tabComponents.indexOf(tab)
        if (from >= 0 && to >= 0 && from != to) {
            service.moveTo(tab.entry, if (to > from) to + 1 else to)
        } else {
            tabs.revalidate()
            tabs.repaint()
        }
    }

    /** Escape während des Ziehens: Tab zurück an die Ausgangsposition, nichts speichern. */
    private fun cancelDrag(tab: RunnersBarTab, startIndex: Int) {
        ghost?.dispose()
        ghost = null
        disposeGroupDrop()
        cancelledDrag = tab
        tab.dragState = RunnersBarTab.DragState.NONE
        if (tab.parent === tabs) tabs.setComponentZOrder(tab, startIndex)
        tabs.revalidate()
        tabs.repaint()
    }

    private fun isOutside(e: MouseEvent): Boolean = isOutside(e.locationOnScreen)

    private fun isOutside(screen: Point): Boolean {
        val p = Point(screen).also { SwingUtilities.convertPointFromScreen(it, this) }
        val margin = JBUI.scale(12)
        return !Rectangle(-margin, -margin, width + 2 * margin, height + 2 * margin).contains(p)
    }

    /** Bildschirmkoordinaten statt e.point, weil der gezogene Tab während des Ziehens seine Position ändert. */
    private fun pointIn(target: JComponent, e: MouseEvent): Point =
        Point(e.locationOnScreen).also { SwingUtilities.convertPointFromScreen(it, target) }

    /** Schwebende Kopie des gezogenen Tabs, eigenes Fenster, damit sie auch außerhalb der Leiste sichtbar bleibt. */
    private inner class DragGhost(tab: RunnersBarTab, e: MouseEvent) {
        private val copy = RunnersBarTab(project, tab.entry, tracker, this@RunnersBarPanel, ghost = true)
        private val tabSize = tab.size

        /** Das (+) liegt mit seiner Mitte auf der Ecke unten rechts des Tabs; das Fenster ist dafür um den Radius größer. */
        private val badgeRadius = JBUI.scale(8)
        private var badge = false
        private val content = object : JPanel(null) {
            init {
                isOpaque = false
                add(copy)
                copy.setBounds(0, 0, tabSize.width, tabSize.height)
            }

            override fun paint(g: Graphics) {
                super.paint(g)
                if (!badge) return
                // Grünes (+) wie beim Kopieren in der IDE und im Finder.
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    val r = badgeRadius
                    val cx = tabSize.width
                    val cy = tabSize.height
                    g2.color = COPY_BADGE
                    g2.fillOval(cx - r, cy - r, 2 * r, 2 * r)
                    g2.color = JBColor.WHITE
                    g2.stroke = BasicStroke(JBUI.scale(2).toFloat())
                    val arm = r / 2
                    g2.drawLine(cx - arm, cy, cx + arm, cy)
                    g2.drawLine(cx, cy - arm, cx, cy + arm)
                } finally {
                    g2.dispose()
                }
            }
        }

        private val offset = SwingUtilities.convertPoint(e.component, e.point, tab)
        private val disposable = Disposer.newDisposable("RunnersBar.drag")
        private var window = createWindow()

        /**
         * Auf dem Mac ist das Fenster nicht zuverlässig durchsichtig: Was außerhalb von Tab und (+) liegt, würde schwarz.
         * Deshalb bestimmt die Fensterform, was sichtbar ist (abgerundeter Tab, mit (+) zusätzlich der Kreis). Ein sichtbares
         * Fenster wird dabei nicht umgeformt oder per toFront nach vorn geholt, sondern durch ein neues ersetzt.
         */
        private fun createWindow(location: Point? = null): JWindow =
            JWindow(SwingUtilities.getWindowAncestor(this@RunnersBarPanel)).apply {
                focusableWindowState = false
                rootPane.putClientProperty("Window.shadow", false)
                if (graphicsConfiguration.device.isWindowTranslucencySupported(PERPIXEL_TRANSLUCENT)) {
                    background = Color(0, 0, 0, 0)
                }
                contentPane = content
                size = Dimension(tabSize.width + badgeRadius, tabSize.height + badgeRadius)
                if (graphicsConfiguration.device.isWindowTranslucencySupported(PERPIXEL_TRANSPARENT)) {
                    val arc = JBUI.scale(8).toDouble()
                    val area = Area(RoundRectangle2D.Double(0.0, 0.0, tabSize.width.toDouble(), tabSize.height.toDouble(), arc, arc))
                    if (badge) {
                        val r = badgeRadius.toDouble()
                        area.add(Area(Ellipse2D.Double(tabSize.width - r, tabSize.height - r, 2 * r, 2 * r)))
                    }
                    shape = area
                }
                location?.let {
                    setLocation(it)
                    isVisible = true
                }
            }

        private fun replaceWindow() {
            val old = window
            window = createWindow(old.location.takeIf { old.isVisible })
            old.dispose()
        }

        init {
            // Vor dem Keymap-Dispatcher, sonst schluckt z. B. der Editor das Escape. Nur Swing, daher ohne Lock.
            // Die Kopier-Taste zeigt das (+) sofort, nicht erst bei der nächsten Mausbewegung.
            val startIndex = tabs.getComponentZOrder(tab)
            IdeEventQueue.getInstance().addDispatcher(object : IdeEventQueue.NonLockedEventDispatcher {
                override fun dispatch(e: AWTEvent): Boolean {
                    if (e !is KeyEvent) return false
                    if (e.keyCode == KeyEvent.VK_ESCAPE) {
                        if (e.id == KeyEvent.KEY_PRESSED) cancelDrag(tab, startIndex)
                        return true
                    }
                    if (e.keyCode == KeyEvent.VK_ALT || e.keyCode == KeyEvent.VK_CONTROL) updateDragState(tab, e)
                    return false
                }
            }, disposable)
        }

        fun update(screen: Point, state: RunnersBarTab.DragState, copy: Boolean) {
            this.copy.dragState = state
            if (badge != copy) {
                badge = copy
                replaceWindow()
            }
            window.setLocation(screen.x - offset.x, screen.y - offset.y)
            if (!window.isVisible) window.isVisible = true
        }

        fun toFront() = replaceWindow()

        fun dispose() {
            Disposer.dispose(disposable)
            window.dispose()
        }
    }

    private fun disposeGroupDrop() {
        groupDropTimer?.stop()
        groupDropTimer = null
        groupDrop?.dispose()
        groupDrop = null
    }

    /**
     * Liste der anderen Gruppen neben der Leiste, dort wo der Tab sie verlassen hat. Ablegen auf einer Gruppe verschiebt
     * (mit Kopier-Taste: kopiert) den Tab dorthin; Gruppen, in denen er schon liegt, sind ausgegraut.
     */
    private inner class GroupDropList(private val entry: RunnersBarEntry, exit: Point) {
        private val rows = service.groupNames.filter { it != service.activeGroupName }.map { name ->
            val display = groupDisplayName(name)
            name to JBLabel(display, AllIcons.Nodes.Folder, SwingConstants.LEFT).apply {
                border = JBUI.Borders.empty(3, 8)
                isOpaque = true
                isEnabled = !service.groupContains(name, entry)
            }
        }
        private var highlighted: JBLabel? = null
        private val window = JWindow(SwingUtilities.getWindowAncestor(this@RunnersBarPanel)).apply {
            focusableWindowState = false
            contentPane = JPanel(GridLayout(0, 1)).apply {
                border = JBUI.Borders.customLine(JBColor.border())
                background = JBUI.CurrentTheme.Popup.BACKGROUND
                add(JBLabel(RunnersBarBundle.message("drag.groups.title", COPY_KEY)).apply {
                    border = JBUI.Borders.empty(3, 8)
                    foreground = UIUtil.getContextHelpForeground()
                })
                rows.forEach { (_, label) ->
                    label.background = background
                    add(label)
                }
            }
            pack()
            // Rechts neben dem Mauszeiger, nicht darunter; zur Leiste hin bündig mit ihm, damit sie nicht über die Leiste ragt.
            val gap = JBUI.scale(24)
            val y = if (this@RunnersBarPanel.layout.position == BarPosition.TOP) exit.y else exit.y - height
            setLocation(exit.x + gap, y)
            isVisible = true
        }

        /** Gruppe unter dem Mauszeiger, sofern der Tab dort noch nicht liegt. */
        fun targetAt(screen: Point): String? {
            val hit = rows.firstOrNull { (_, label) ->
                val p = Point(screen).also { SwingUtilities.convertPointFromScreen(it, label) }
                label.contains(p)
            }?.takeIf { it.second.isEnabled }
            if (highlighted !== hit?.second) {
                highlighted?.background = window.contentPane.background
                hit?.second?.background = JBUI.CurrentTheme.List.Selection.background(true)
                highlighted = hit?.second
            }
            return hit?.first
        }

        fun dispose() = window.dispose()
    }

    private companion object {
        /** So lange muss der Tab außerhalb der Leiste bleiben, bis die Gruppenliste erscheint (ms). */
        const val GROUP_DROP_DELAY = 500
        val COPY_BADGE = JBColor(0x369650, 0x57965C)
    }

    private inner class TabsPanel : JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(2), JBUI.scale(2))) {
        init {
            isOpaque = false
        }

        /**
         * Mindestens eine Zeile Tab-Höhe, auch ohne Tabs: Sonst ist die Leiste leer etwas niedriger als mit Tabs,
         * deren Text (Unterlängen wie g, p, q) höher ist als die Icons neben dem +.
         */
        override fun getPreferredSize(): Dimension {
            val size = super.getPreferredSize()
            val probe = HoverLabel(icon = AllIcons.Actions.Execute, text = "Ag").preferredSize.height
            val row = probe + JBUI.scale(2) + 2 * (layout as FlowLayout).vgap
            return Dimension(size.width, maxOf(size.height, row))
        }

        /**
         * Schiebt den gezogenen [tab] an die Stelle unter [p]: vor alle Tabs, deren Mitte links davon liegt
         * (bzw. die in einer Zeile darüber stehen). Der Vergleich mit den Mitten verhindert ein Hin- und Herspringen.
         */
        fun place(tab: RunnersBarTab, p: Point) {
            val others = components.filterIsInstance<RunnersBarTab>().filter { it !== tab }
            if (others.isEmpty()) return
            val y = p.y.coerceIn(others.minOf { it.y }, others.maxOf { it.y + it.height } - 1)
            val index = others.count { it.y + it.height <= y || (y >= it.y && it.x + it.width / 2 < p.x) }
            // setComponentZOrder verschiebt ohne removeNotify, das Ziehen läuft also ungestört weiter.
            if (getComponentZOrder(tab) != index) setComponentZOrder(tab, index)
        }
    }

    private class VerticalLine : JComponent() {
        override fun getPreferredSize() = Dimension(JBUI.scale(9), JBUI.scale(20))

        override fun paintComponent(g: Graphics) {
            g.color = JBColor.border()
            val x = width / 2
            g.drawLine(x, JBUI.scale(3), x, height - JBUI.scale(3))
        }
    }

    private fun groupDisplayName(name: String): String =
        if (name == RunnersBarGroup.DEFAULT_GROUP) RunnersBarBundle.message("group.default") else name

    /** [at]: an der Maus statt an [anchor] (Rechtsklick auf die Leiste). */
    private fun showActionPopup(title: String?, group: ActionGroup, anchor: JComponent, at: RelativePoint? = null): JBPopup =
        JBPopupFactory.getInstance()
            .createActionGroupPopup(
                title,
                group,
                SimpleDataContext.getProjectContext(project),
                JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
                true,
            )
            // Untermenüs (z. B. Gruppen im Add-Menü) beim Darüberfahren öffnen, wie in den Menüs der IDE.
            .apply { setShowSubmenuOnHover(true) }
            .also { if (at != null) it.show(at) else it.showAtBar(anchor, layout) }
}

/** Fragt einen Namen für eine Run Configuration ab; null bei Abbruch. */
fun askConfigurationName(project: Project, initial: String, title: String): String? {
    val validator = object : InputValidatorEx {
        override fun getErrorText(inputString: String): String? =
            if (inputString.isBlank()) RunnersBarBundle.message("group.name.empty") else null
    }
    return Messages.showInputDialog(project, RunnersBarBundle.message("group.name.label"), title, null, initial, validator)?.trim()
}

fun submenu(text: String, icon: Icon?): DefaultActionGroup =
    DefaultActionGroup(text, true).apply { templatePresentation.icon = icon }

fun popupAction(text: String, icon: Icon?, enabled: Boolean = true, secondary: String? = null, block: () -> Unit): AnAction =
    object : DumbAwareAction(text, null, icon) {
        override fun actionPerformed(e: AnActionEvent) = block()
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = enabled
            if (secondary != null) e.presentation.putClientProperty(ActionUtil.SECONDARY_TEXT, secondary)
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

/**
 * Zeigt ein Popup an der Leiste an: über der Komponente, wenn die Leiste unten sitzt, sonst darunter.
 * Stehen die Bedienelemente rechts, schließt das Popup rechtsbündig mit der Komponente ab.
 */
fun JBPopup.showAtBar(anchor: JComponent, settings: RunnersBarLayout) {
    val size = content.preferredSize
    val x = if (settings.controlsAlignment == ControlsAlignment.RIGHT) anchor.width - size.width else 0
    val y = if (settings.position == BarPosition.TOP) anchor.height else -size.height
    show(RelativePoint(anchor, Point(x, y)))
}

/** Grüne Pille mit Zahl, z. B. „2“ laufende Konfigurationen in anderen Gruppen. */
internal class CountBadgeIcon(private val count: Int) : Icon {
    private val text = if (count > 9) "9+" else count.toString()
    private val font get() = JBUI.Fonts.miniFont().asBold()

    override fun getIconHeight() = JBUI.scale(14)

    override fun getIconWidth(): Int {
        val width = font.getStringBounds(text, java.awt.font.FontRenderContext(null, true, true)).width.toInt()
        return maxOf(iconHeight, width + JBUI.scale(8))
    }

    override fun paintIcon(c: java.awt.Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.color = BADGE_BACKGROUND
            g2.fillRoundRect(x, y, iconWidth, iconHeight, iconHeight, iconHeight)
            g2.font = font
            g2.color = Color.WHITE
            val metrics = g2.fontMetrics
            val tx = x + (iconWidth - metrics.stringWidth(text)) / 2
            val ty = y + (iconHeight - metrics.height) / 2 + metrics.ascent
            g2.drawString(text, tx, ty)
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        val BADGE_BACKGROUND = JBColor(0x3FA34D, 0x499C54)
    }
}
