package app.heckit.ide.runnersbar

import com.intellij.execution.impl.RunDialog
import com.intellij.execution.runners.ExecutionUtil
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.openapi.util.text.StringUtil
import java.awt.AlphaComposite
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Ein Eintrag der Leiste: Klick auf den Namen startet, der Pfeil öffnet das Menü, Ziehen verschiebt. */
class RunnersBarTab(
    private val project: Project,
    val entry: RunnersBarEntry,
    private val tracker: RunningTracker,
    private val bar: RunnersBarPanel,
    /** Schwebende Kopie, die beim Ziehen der Maus folgt (siehe [RunnersBarPanel.dragMoved]). */
    private val ghost: Boolean = false,
) : JPanel(BorderLayout()) {

    /** Beim Ziehen ist der Tab in der Leiste nur ein leerer Platzhalter, die [ghost]-Kopie zeigt den Zustand. */
    enum class DragState { NONE, MOVE, REMOVE, GROUP }


    var dragState = DragState.NONE
        set(value) {
            if (field == value) return
            field = value
            refresh()
            revalidate()
        }

    private val service get() = RunnersBarService.getInstance(project)
    private val main = HoverLabel()
    private val arrow = HoverLabel(icon = AllIcons.General.ChevronDown, tooltip = RunnersBarBundle.message("tab.menu.tooltip"))

    init {
        isOpaque = false
        background = JBColor.namedColor("StatusBar.background", UIUtil.getPanelBackground())
        border = JBUI.Borders.empty(1)
        add(main, BorderLayout.CENTER)
        add(arrow, BorderLayout.EAST)
        main.onClick = { run(entry.debug) }
        main.onPopup = { showMenu(isCopyGesture(main.lastEvent)) }
        arrow.onClick = { showMenu(isCopyGesture(arrow.lastEvent)) }
        arrow.onPopup = { showMenu(isCopyGesture(arrow.lastEvent)) }
        val drag = object : HoverLabel.DragListener {
            override fun dragMoved(e: MouseEvent) = bar.dragMoved(this@RunnersBarTab, e)
            override fun dragEnded(e: MouseEvent) = bar.dragEnded(this@RunnersBarTab, e)
        }
        main.dragListener = drag
        arrow.dragListener = drag
        arrow.isVisible = bar.layout.showMenuArrow
        refresh()
    }

    /** Ohne Pfeil bleibt das Menü per Rechtsklick erreichbar. */
    var showMenuArrow: Boolean
        get() = arrow.isVisible
        set(value) {
            arrow.isVisible = value
        }

    fun refresh() {
        val settings = service.findSettings(entry)
        val name = settings?.name ?: entry.name
        val running = tracker.isRunning(entry.configId)
        val baseIcon: Icon = when {
            dragState == DragState.REMOVE -> AllIcons.Actions.GC
            settings == null -> AllIcons.General.Warning
            entry.debug -> AllIcons.Actions.StartDebugger
            else -> AllIcons.Actions.Execute
        }
        val last = if (running || settings == null) null else tracker.lastRun(entry.configId)?.takeUnless { it.stopped }
        val dotAlpha = last?.let { resultDotAlpha(it, System.currentTimeMillis()) } ?: 0f
        updateFadeTimer(last != null && !last.failed && dotAlpha > 0f)
        main.icon = when {
            dragState == DragState.REMOVE -> baseIcon
            running -> ExecutionUtil.getLiveIndicator(baseIcon)
            last != null && dotAlpha > 0f -> ResultDotIcon(baseIcon, if (last.failed) FAILED_DOT else SUCCESS_DOT, dotAlpha)
            else -> baseIcon
        }
        main.text = tabText(name, service.activeGroupName)
        main.foreground = if (settings == null) UIUtil.getContextHelpForeground() else UIUtil.getLabelForeground()
        val background = settings != null && RunnersBarExecution.runsInBackground(settings)
        val action = when {
            settings == null -> RunnersBarBundle.message("tab.tooltip.missing", name)
            entry.debug -> RunnersBarBundle.message(if (background) "tab.tooltip.debugBackground" else "tab.tooltip.debug", name)
            else -> RunnersBarBundle.message(if (background) "tab.tooltip.runBackground" else "tab.tooltip.run", name)
        } + when {
            running -> " " + RunnersBarBundle.message("tab.tooltip.running")
            last != null -> " · " + lastRunText(last)
            else -> ""
        }
        main.toolTipText = if (ghost) null else tabTooltip(entry.description, action)
        repaint()
    }

    /**
     * Blendet den grünen Punkt nach [SUCCESS_VISIBLE_MS] aus: wartet bis kurz vorher, dann einige Bilder lang, bis er weg ist.
     * Der rote Punkt bleibt bis zum nächsten Start.
     */
    private var fadeTimer: Timer? = null

    private fun updateFadeTimer(fading: Boolean) {
        if (!fading || ghost) {
            fadeTimer?.stop()
            fadeTimer = null
            return
        }
        if (fadeTimer != null) return
        val last = tracker.lastRun(entry.configId) ?: return
        val untilFade = (last.endedAt + SUCCESS_VISIBLE_MS - FADE_MS - System.currentTimeMillis()).coerceAtLeast(0)
        fadeTimer = Timer(FADE_FRAME_MS) { refresh() }.apply {
            initialDelay = untilFade.toInt()
            start()
        }
    }

    override fun removeNotify() {
        super.removeNotify()
        fadeTimer?.stop()
        fadeTimer = null
    }

    private fun run(debug: Boolean) {
        val settings = service.findSettings(entry) ?: return
        if (!RunnersBarExecution.confirmStart(project, settings, debug && RunnersBarExecution.canDebug(settings), entry.confirm)) return
        RunnersBarExecution.execute(settings, debug)
    }

    private fun canDebug(): Boolean = service.findSettings(entry)?.let { RunnersBarExecution.canDebug(it) } == true

    /** [copy]: beim Öffnen war die Kopier-Taste gedrückt, „In Gruppe verschieben“ wird zu „In Gruppe kopieren“. */
    internal fun showMenu(copy: Boolean = false): JBPopup {
        val group = DefaultActionGroup()

        // Text und Icon hängen am aktuellen Modus, damit der Eintrag nach dem Umschalten stimmt.
        group.add(object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = run(!entry.debug)
            override fun update(e: AnActionEvent) {
                val p = e.presentation
                if (entry.debug) {
                    p.text = RunnersBarBundle.message("menu.runOnce")
                    p.icon = AllIcons.Actions.Execute
                    p.isEnabled = service.findSettings(entry) != null
                } else {
                    p.text = RunnersBarBundle.message("menu.debugOnce")
                    p.icon = AllIcons.Actions.StartDebugger
                    p.isEnabled = canDebug()
                }
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        group.add(object : DumbAwareToggleAction(RunnersBarBundle.message("menu.debugMode")) {
            override fun isSelected(e: AnActionEvent) = entry.debug
            override fun setSelected(e: AnActionEvent, state: Boolean) = service.setDebug(entry, state)
            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.isEnabled = entry.debug || canDebug()
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        // Run-Fenster bzw. Terminal beim Start nicht öffnen; die Einstellung gehört zur Run Configuration.
        group.add(object : DumbAwareToggleAction(RunnersBarBundle.message("menu.background")) {
            override fun isSelected(e: AnActionEvent) = service.findSettings(entry)?.let(RunnersBarExecution::runsInBackground) == true
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                service.findSettings(entry)?.let { RunnersBarExecution.setRunInBackground(project, it, state) }
                refresh()
            }

            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.isEnabled = service.findSettings(entry) != null
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        // Schutz für Deploy & Co.: Rückfrage bei jedem Start aus der Leiste. Eigener Text nur per .runners-bar.
        group.add(object : DumbAwareToggleAction(RunnersBarBundle.message("menu.confirm")) {
            override fun isSelected(e: AnActionEvent) = entry.confirm != null
            override fun setSelected(e: AnActionEvent, state: Boolean) = service.setConfirm(entry, state)
            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.isEnabled = service.findSettings(entry) != null
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        // Gerade bei Läufen im Hintergrund: Run-Fenster bzw. Terminal mit dem Reiter dieses Laufs öffnen.
        val output = service.findSettings(entry)?.let { RunnersBarOutput.find(project, it, tracker) }
        group.add(popupAction(RunnersBarBundle.message("menu.showOutput"), AllIcons.Debugger.Console, output != null) { output?.invoke() })
        if (tracker.isRunning(entry.configId)) {
            group.add(popupAction(RunnersBarBundle.message("menu.restart"), AllIcons.Actions.Restart) {
                val s = service.findSettings(entry)
                if (s == null || RunnersBarExecution.confirmStart(project, s, entry.debug, entry.confirm)) tracker.restart(entry.configId)
            })
            group.add(popupAction(RunnersBarBundle.message("menu.stop"), AllIcons.Actions.Suspend) { tracker.stop(entry.configId) })
        }
        group.add(Separator.getInstance())

        val settings = service.findSettings(entry)
        group.add(popupAction(RunnersBarBundle.message("menu.settings"), AllIcons.General.Settings, settings != null) {
            settings?.let { RunDialog.editConfiguration(project, it, RunnersBarBundle.message("dialog.edit.title")) }
        })
        group.add(popupAction(RunnersBarBundle.message("menu.rename"), AllIcons.Actions.Edit, settings != null) {
            settings?.let { s -> askConfigurationName(project, s.name, RunnersBarBundle.message("dialog.rename.title"))?.let { service.rename(s, it) } }
        })
        group.add(popupAction(RunnersBarBundle.message("menu.duplicate"), AllIcons.Actions.Copy, settings != null) {
            settings?.let { service.duplicate(entry, it, RunnersBarBundle.message("dialog.duplicate.title")) }
        })
        settings?.let { s ->
            if (RunnersBarShell.executesInTerminal(s) != null) {
                val shell = submenu(RunnersBarBundle.message("menu.shell"), AllIcons.Nodes.Console)
                shell.add(object : DumbAwareToggleAction(RunnersBarBundle.message("menu.executeInTerminal")) {
                    override fun isSelected(e: AnActionEvent) = RunnersBarShell.executesInTerminal(s) == true
                    override fun setSelected(e: AnActionEvent, state: Boolean) = RunnersBarShell.setExecuteInTerminal(project, s, state)
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                })
                val command = RunnersBarShell.command(s)
                if (command != null && RunnersBarDelegate.find(RunnersBarDelegate.context(project, RunnersBarShell.workingDirectory(project, s)), command) != null) {
                    shell.add(popupAction(RunnersBarBundle.message("menu.convert"), AllIcons.Actions.Refresh) {
                        RunnersBarDelegate.convert(project, entry, s)
                    })
                }
                group.add(shell)
            }
        }
        group.add(groupTargets(copy))
        group.add(Separator.getInstance())
        group.add(popupAction(RunnersBarBundle.message("menu.remove"), AllIcons.General.Remove) { service.remove(entry) })
        group.add(popupAction(RunnersBarBundle.message("menu.delete"), AllIcons.Actions.GC, settings != null) {
            settings?.let { s ->
                val answer = Messages.showYesNoDialog(
                    project,
                    RunnersBarBundle.message("dialog.delete.confirm", s.name),
                    RunnersBarBundle.message("dialog.delete.title"),
                    Messages.getWarningIcon(),
                )
                if (answer == Messages.YES) service.delete(s)
            }
        })

        return JBPopupFactory.getInstance()
            .createActionGroupPopup(
                null,
                group,
                SimpleDataContext.getProjectContext(project),
                JBPopupFactory.ActionSelectionAid.MNEMONICS,
                true,
            )
            .apply { setShowSubmenuOnHover(true) }
            .also { popup ->
                popup.showAtBar(this, bar.layout)
                reopenOnCopyKey(popup, copy)
            }
    }

    /**
     * Drückt oder löst man die Kopier-Taste bei offenem Menü, wird es neu geöffnet, damit „In Gruppe verschieben“ und
     * „In Gruppe kopieren“ sofort wechseln: Ein offenes Aktionsmenü aktualisiert seine Einträge nicht von selbst. Das kurze
     * Flackern ist gewollt in Kauf genommen, so sieht man, ob die richtige Taste gedrückt ist.
     */
    private fun reopenOnCopyKey(popup: JBPopup, copy: Boolean) {
        val copyKey = if (SystemInfo.isMac) KeyEvent.VK_ALT else KeyEvent.VK_CONTROL
        val focusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val dispatcher = KeyEventDispatcher { e ->
            if (e.keyCode != copyKey || popup.isDisposed) return@KeyEventDispatcher false
            val pressed = e.id == KeyEvent.KEY_PRESSED
            if ((e.id == KeyEvent.KEY_PRESSED || e.id == KeyEvent.KEY_RELEASED) && pressed != copy) {
                popup.cancel()
                SwingUtilities.invokeLater { if (isShowing) showMenu(pressed) }
            }
            true
        }
        focusManager.addKeyEventDispatcher(dispatcher)
        popup.addListener(object : JBPopupListener {
            override fun onClosed(event: LightweightWindowEvent) = focusManager.removeKeyEventDispatcher(dispatcher)
        })
    }

    /**
     * Untermenü mit den anderen Gruppen; Gruppen, in denen die Konfiguration schon liegt, sind ausgegraut.
     * Die Kopier-Taste beim Klick auf eine Gruppe kopiert ebenfalls.
     */
    private fun groupTargets(copy: Boolean): DefaultActionGroup {
        val key = if (copy) "menu.copyToGroup" else "menu.moveToGroup"
        val sub = submenu(RunnersBarBundle.message(key), if (copy) AllIcons.Actions.Copy else AllIcons.Actions.MoveTo2)
        service.groupNames.filter { it != service.activeGroupName }.forEach { name ->
            val display = if (name == RunnersBarGroup.DEFAULT_GROUP) RunnersBarBundle.message("group.default") else name
            sub.add(object : DumbAwareAction(display, null, AllIcons.Nodes.Folder) {
                override fun actionPerformed(e: AnActionEvent) = bar.moveToGroup(entry, name, copy || isCopyGesture(e.inputEvent))
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = !service.groupContains(name, entry)
                }

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }
        sub.add(Separator.getInstance())
        sub.add(popupAction(RunnersBarBundle.message("group.new"), AllIcons.Actions.NewFolder) {
            val name = bar.askNewGroupName() ?: return@popupAction
            service.createGroup(name)
            bar.moveToGroup(entry, name, copy)
        })
        if (!copy) sub.add(popupAction(RunnersBarBundle.message("menu.copyHint", COPY_KEY), null, enabled = false) {})
        return sub
    }

    /** Platzhalter: hält beim Verschieben die Lücke frei, beim Rausziehen schrumpft er auf null. */
    override fun getPreferredSize(): Dimension {
        val size = super.getPreferredSize()
        return when {
            !ghost && (dragState == DragState.REMOVE || dragState == DragState.GROUP) -> Dimension(0, size.height)
            else -> size
        }
    }

    override fun paint(g: Graphics) {
        if (!ghost && dragState != DragState.NONE) return
        super.paint(g)
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8)
            val fill = when {
                dragState == DragState.REMOVE -> REMOVE_BACKGROUND
                tracker.isRunning(entry.configId) -> RUNNING_BACKGROUND
                ghost -> background
                else -> null
            }
            if (fill != null) {
                g2.color = fill
                // Die schwebende Kopie ganz füllen, ihr Fenster ist selbst abgerundet; sonst bleiben die letzte Spalte
                // und Zeile unbemalt und erscheinen auf dem Mac als schwarzer Schatten unten und rechts.
                if (ghost) g2.fillRect(0, 0, width, height) else g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            }
            g2.color = if (dragState == DragState.REMOVE) JBColor.RED else JBColor.border()
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g2.dispose()
        }
    }

    private fun lastRunText(run: LastRun): String {
        val time = DateFormatUtil.formatTime(run.endedAt)
        val duration = formatDuration(run.durationMs)
        return if (run.failed) RunnersBarBundle.message("tab.tooltip.lastFailed", run.exitCode, time, duration)
        else RunnersBarBundle.message("tab.tooltip.lastOk", time, duration)
    }

    private companion object {
        val SUCCESS_DOT = JBColor(0x3FA34D, 0x57A64A)
        val FAILED_DOT = JBColor(0xDB3B4B, 0xE55765)
        val RUNNING_BACKGROUND = JBColor(0xE6F4EA, 0x2B3A2F)
        const val FADE_FRAME_MS = 40
        val REMOVE_BACKGROUND = JBColor(0xFADBD8, 0x5E2D2D)
    }
}

/** Kopier-Taste wie beim Ziehen im System: ⌥ auf dem Mac (Ctrl ist dort Rechtsklick), sonst Ctrl. */
fun isCopyGesture(e: InputEvent?): Boolean = e != null && if (SystemInfo.isMac) e.isAltDown else e.isControlDown

val COPY_KEY: String get() = if (SystemInfo.isMac) "\u2325" else "Ctrl"

/** Label mit Hover-Hintergrund, das Klicks, Kontextmenü-Gesten und Ziehen meldet. */
class HoverLabel(icon: Icon? = null, text: String? = null, tooltip: String? = null) : JBLabel(text ?: "", icon, LEFT) {

    interface DragListener {
        fun dragMoved(e: MouseEvent)
        fun dragEnded(e: MouseEvent)
    }

    var onClick: (() -> Unit)? = null
    var onPopup: (() -> Unit)? = null
    var dragListener: DragListener? = null

    /** Auslösendes Mausereignis für [onClick]/[onPopup], z. B. um gedrückte Tasten abzufragen. */
    var lastEvent: MouseEvent? = null
        private set

    private var hovered = false
    private var pressed = false
    private var pressPoint: Point? = null
    private var dragging = false

    init {
        toolTipText = tooltip
        border = JBUI.Borders.empty(2, 6)
        iconTextGap = JBUI.scale(4)
        val mouse = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                hovered = true
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hovered = false
                repaint()
            }

            override fun mousePressed(e: MouseEvent) {
                if (handlePopup(e)) return
                if (SwingUtilities.isLeftMouseButton(e)) {
                    pressed = true
                    pressPoint = e.point
                    repaint()
                }
            }

            override fun mouseDragged(e: MouseEvent) {
                val listener = dragListener ?: return
                val start = pressPoint ?: return
                if (!dragging && start.distance(e.point) < JBUI.scale(DRAG_THRESHOLD)) return
                dragging = true
                listener.dragMoved(e)
            }

            override fun mouseReleased(e: MouseEvent) {
                val wasPressed = pressed
                val wasDragging = dragging
                pressed = false
                pressPoint = null
                dragging = false
                repaint()
                if (wasDragging) {
                    dragListener?.dragEnded(e)
                    return
                }
                if (handlePopup(e)) return
                if (wasPressed && SwingUtilities.isLeftMouseButton(e) && contains(e.point)) {
                    lastEvent = e
                    onClick?.invoke()
                }
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
    }

    private fun handlePopup(e: MouseEvent): Boolean {
        if (!e.isPopupTrigger) return false
        lastEvent = e
        (onPopup ?: onClick)?.invoke()
        return true
    }

    override fun paintComponent(g: Graphics) {
        if ((hovered || pressed) && !dragging) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = if (pressed) {
                    JBUI.CurrentTheme.ActionButton.pressedBackground()
                } else {
                    JBUI.CurrentTheme.ActionButton.hoverBackground()
                }
                val arc = JBUI.scale(6)
                g2.fillRoundRect(0, 0, width, height, arc, arc)
            } finally {
                g2.dispose()
            }
        }
        super.paintComponent(g)
    }

    private companion object {
        const val DRAG_THRESHOLD = 5
    }
}

/** „Sandbox (Plugin)“ heißt in der Gruppe „Plugin“ nur „Sandbox“ - die Gruppe steht schon im Reiter darüber. */
internal fun tabText(name: String, group: String): String =
    name.removeSuffix(" ($group)").ifBlank { name }

/** So lange bleibt der grüne Punkt nach einem erfolgreichen Lauf, die letzte [FADE_MS] davon verblasst er. */
internal const val SUCCESS_VISIBLE_MS = 10_000L
internal const val FADE_MS = 1_000L

/** Deckkraft des Ergebnis-Punkts: Fehler immer 1, Erfolg [SUCCESS_VISIBLE_MS] lang, am Ende verblassend, danach 0. */
internal fun resultDotAlpha(run: LastRun, now: Long): Float {
    if (run.failed) return 1f
    val left = run.endedAt + SUCCESS_VISIBLE_MS - now
    return when {
        left <= 0 -> 0f
        left >= FADE_MS -> 1f
        else -> left.toFloat() / FADE_MS
    }
}

/** Tooltip des Tabs; mit Beschreibung aus `.runners-bar` steht sie in der ersten Zeile. */
internal fun tabTooltip(description: String?, action: String): String {
    if (description.isNullOrBlank()) return action
    return "<html>" + StringUtil.escapeXmlEntities(description).replace("\n", "<br>") + "<br>" +
        "<span style='color:#808080'>" + StringUtil.escapeXmlEntities(action) + "</span></html>"
}

/** Icon mit kleinem farbigem Punkt unten rechts (Ergebnis des letzten Laufs), [alpha] beim Verblassen. */
private class ResultDotIcon(private val base: Icon, private val color: java.awt.Color, private val alpha: Float = 1f) : Icon {
    override fun getIconWidth() = base.iconWidth
    override fun getIconHeight() = base.iconHeight
    override fun paintIcon(c: java.awt.Component?, g: Graphics, x: Int, y: Int) {
        base.paintIcon(c, g, x, y)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            if (alpha < 1f) g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha)
            val d = JBUI.scale(5)
            val ring = JBUI.scale(1)
            val dx = x + iconWidth - d
            val dy = y + iconHeight - d
            // Ring in Hintergrundfarbe trennt den Punkt vom Icon.
            g2.color = c?.background ?: UIUtil.getPanelBackground()
            g2.fillOval(dx - ring, dy - ring, d + 2 * ring, d + 2 * ring)
            g2.color = color
            g2.fillOval(dx, dy, d, d)
        } finally {
            g2.dispose()
        }
    }
}
