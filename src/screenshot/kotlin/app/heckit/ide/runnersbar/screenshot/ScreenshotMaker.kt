package app.heckit.ide.runnersbar.screenshot

import app.heckit.ide.runnersbar.BarPosition
import app.heckit.ide.runnersbar.RunnersBarConfigurable
import app.heckit.ide.runnersbar.RunnersBarExecution
import app.heckit.ide.runnersbar.RunnersBarService
import app.heckit.ide.runnersbar.RunnersBarSettings
import app.heckit.ide.runnersbar.TabsAlignment
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.JBColor
import java.awt.Window
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JWindow
import java.awt.BorderLayout
import com.intellij.util.ui.JBUI
import javax.swing.RootPaneContainer
import javax.swing.SwingUtilities

/**
 * Erzeugt die Marketplace-Screenshots in der Sandbox-IDE (./gradlew runIde -Pscreenshots=...).
 * Zeichnet Frame und Popups selbst in ein Bild, braucht also keine Bildschirmaufnahme-Rechte.
 * Ist nur in Builds mit -Pscreenshots enthalten.
 */
object ScreenshotMaker {
    private const val SCALE = 2.0
    private val log = logger<ScreenshotMaker>()

    @JvmStatic
    fun start(project: Project, dir: String) {
        val out = File(dir).apply { mkdirs() }
        Thread({
            try {
                run(project, out)
            } catch (e: Throwable) {
                log.error("Screenshots failed", e)
            }
        }, "RunnersBar screenshots").start()
    }

    private fun run(project: Project, out: File) {
        val frame = edt { WindowManager.getInstance().getFrame(project) } ?: error("no frame")
        edt {
            frame.extendedState = JFrame.NORMAL
            frame.setBounds(60, 40, 1280, 800)
            project.guessProjectDir()?.findFileByRelativePath("src/server.js")?.let {
                FileEditorManager.getInstance(project).openFile(it, true)
            }
        }
        Thread.sleep(6000)

        val panel = RunnersBarService.getInstance(project).panel
        // Ergebnis des letzten Laufs: build endet erfolgreich (grüner Punkt), lint mit Fehler (roter Punkt).
        edt {
            val service = RunnersBarService.getInstance(project)
            listOf("build", "lint").forEach { name ->
                service.entries.firstOrNull { it.name == name }?.let(service::findSettings)?.let { RunnersBarExecution.execute(it, false) }
            }
        }
        Thread.sleep(6000)
        edt {
            val dev = RunnersBarService.getInstance(project).entries.first { it.name == "dev" }
            RunnersBarService.getInstance(project).findSettings(dev)?.let { RunnersBarExecution.execute(it, false) }
        }
        Thread.sleep(5000)
        shot(frame, File(out, "01-runners-bar.png"))

        popupShot(frame, File(out, "02-tab-menu.png")) {
            panel.tabComponents.first { it.entry.name == "test" }.showMenu()
        }
        popupShot(frame, File(out, "03-groups.png")) { panel.showGroupPopup(panel.groupSwitcher) }
        popupShot(frame, File(out, "04-add.png")) { panel.showAddPopup(panel.addButton) }

        // Leiste oben unter der Toolbar, Tabs mittig; danach die vorherigen Einstellungen wiederherstellen.
        val settings = RunnersBarSettings.getInstance()
        val previous = settings.position to settings.tabsAlignment
        edt {
            settings.position = BarPosition.TOP
            settings.tabsAlignment = TabsAlignment.CENTER
        }
        Thread.sleep(1500)
        shot(frame, File(out, "05-top.png"))
        edt {
            settings.position = previous.first
            settings.tabsAlignment = previous.second
        }
        settingsShot(project, File(out, "06-settings.png"))
        projectFileShot(project, frame, File(out, "07-project-file.png"))
        log.warn("Runners Bar: screenshots written to $out")
    }

    /** `.runners-bar` im Editor mit den Run-Icons im Gutter; die Datei entsteht erst hier, damit 01-05 unverändert bleiben. */
    private fun projectFileShot(project: Project, frame: JFrame, file: File) {
        val base = File(project.basePath ?: return)
        File(base, ".runners-bar").writeText(
            """
            {
              "groups": [
                {
                  "name": "Dev",
                  "runners": [
                    { "name": "Start", "command": "npm run dev", "terminal": false },
                    { "name": "Tests", "command": "npm test", "terminal": false },
                    { "name": "Lint", "command": "npm run lint", "terminal": false },
                    { "name": "Deploy", "command": "./deploy.sh", "terminal": false,
                      "confirm": "Deploy to production?", "description": "Uploads the shop" }
                  ]
                }
              ]
            }
            """.trimIndent() + "\n",
        )
        edt {
            com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(base, ".runners-bar"))?.let {
                FileEditorManager.getInstance(project).openFile(it, true)
            }
        }
        Thread.sleep(5000)
        shot(frame, file)
    }

    /** Die Einstellungsseite in einem eigenen, unsichtbaren Fenster gezeichnet. */
    private fun settingsShot(project: Project, file: File) = edt {
        val configurable = RunnersBarConfigurable(project)
        val component = configurable.createComponent()
        configurable.reset()
        val window = JWindow()
        window.contentPane.add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(16)
            add(component)
        })
        window.pack()
        window.setSize(760, window.height + 80)
        window.validate()
        val image = BufferedImage((window.width * SCALE).toInt(), (window.height * SCALE).toInt(), BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.scale(SCALE, SCALE)
        window.rootPane.paint(g)
        g.dispose()
        window.dispose()
        configurable.disposeUIResources()
        ImageIO.write(image, "png", file)
    }

    private fun popupShot(frame: JFrame, file: File, open: () -> JBPopup) {
        val popup = edt(open)
        Thread.sleep(1500)
        shot(frame, file)
        edt { popup.cancel() }
        Thread.sleep(500)
    }

    /** Zeichnet den Frame und alle darüber liegenden Fenster (Popups) in ein PNG. */
    private fun shot(frame: JFrame, file: File) = edt {
        val root = frame.rootPane
        val origin = root.locationOnScreen
        val image = BufferedImage((root.width * SCALE).toInt(), (root.height * SCALE).toInt(), BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.scale(SCALE, SCALE)
        root.paint(g)
        for (window in Window.getWindows()) {
            if (window === frame || !window.isShowing || window !is RootPaneContainer) continue
            if (SwingUtilities.getWindowAncestor(window) == null && window.owner == null) continue
            val pos = window.locationOnScreen
            val wg = g.create(pos.x - origin.x, pos.y - origin.y, window.width, window.height)
            window.rootPane.paint(wg)
            wg.dispose()
            // Rahmen und Schatten des Popups zeichnet sonst das Betriebssystem.
            g.color = JBColor.border()
            g.drawRoundRect(pos.x - origin.x, pos.y - origin.y, window.width - 1, window.height - 1, 8, 8)
        }
        g.dispose()
        ImageIO.write(image, "png", file)
    }

    private fun <T> edt(block: () -> T): T {
        var result: Result<T>? = null
        ApplicationManager.getApplication().invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
