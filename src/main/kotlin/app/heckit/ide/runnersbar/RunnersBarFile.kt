package app.heckit.ide.runnersbar

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.VirtualFileManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/**
 * `.runners-bar` im Projektordner (JSON, Kommentare erlaubt): Gruppen mit Befehlen, die automatisch als Shell-Konfigurationen
 * in der Leiste landen - z. B. von einem KI-Agenten beim Anlegen eines Projekts geschrieben. Die Datei ist die Quelle:
 * Befehl, Ordner, Umgebung, Terminal, Hintergrund, Rückfrage und Beschreibung werden bei jeder Änderung nachgezogen, entfernte Runner verschwinden
 * wieder. Das Format beschreibt `schemas/runners-bar.schema.json` (Vervollständigung im Editor, siehe [RunnersBarFileSchema]).
 *
 * ```
 * { "groups": [ { "name": "Plugin", "runners": [
 *     { "name": "Sandbox", "command": "./gradlew runIde", "terminal": false, "background": true, "cwd": ".", "env": { "A": "1" } },
 *     { "name": "Deploy", "command": "./deploy.sh", "confirm": "Deploy to production?", "description": "Builds and uploads" } ] } ] }
 * ```
 */
object RunnersBarFile {
    const val FILE_NAME = ".runners-bar"
    private const val KEY_PREFIX = "runners-bar:"

    fun path(basePath: String?): Path? = basePath?.let { Path.of(it, FILE_NAME) }

    fun read(basePath: String?): List<VsCodeTasks.Task>? {
        val file = path(basePath)?.takeIf { it.isRegularFile() } ?: return null
        return runCatching { parse(file.readText(), file.parent) }
            .onFailure { logger<RunnersBarFile>().warn("Runners Bar: cannot read $file", it) }
            .getOrNull()
    }

    fun parse(text: String, base: Path): List<VsCodeTasks.Task> {
        val root = JsonParser.parseString(VsCodeTasks.stripJsonc(text)).asJsonObject
        return root.getAsJsonArray("groups")?.filterIsInstance<JsonObject>().orEmpty().flatMap { group ->
            val groupName = group.string("name")?.takeIf { it.isNotBlank() } ?: RunnersBarGroup.DEFAULT_GROUP
            group.getAsJsonArray("runners")?.filterIsInstance<JsonObject>().orEmpty().mapNotNull { runner ->
                val command = runner.string("command")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val name = runner.string("name")?.takeIf { it.isNotBlank() } ?: command
                val cwd = runner.string("cwd")?.let { base.resolve(it).normalize() } ?: base
                val env = runner.getAsJsonObject("env")?.entrySet().orEmpty()
                    .filter { it.value.isJsonPrimitive }.associate { it.key to it.value.asString }
                VsCodeTasks.Task(
                    folder = groupName, label = name, command = command, workingDirectory = cwd.toString(), env = env,
                    group = groupName, keyPrefix = KEY_PREFIX,
                    terminal = runner.boolean("terminal"), background = runner.boolean("background"),
                    confirm = runner.confirm(), tooltip = runner.string("description")?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    /** Bringt die Leiste auf den Stand der Datei. Neue Runner kommen in ihre Gruppe, entfernte werden gelöscht. */
    fun sync(project: Project, runners: List<VsCodeTasks.Task>) {
        if (project.isDisposed || !RunnersBarShell.isAvailable) return
        val service = RunnersBarService.getInstance(project)
        // Gleiche Namen in zwei Gruppen: nur der erste zählt.
        val unique = runners.distinctBy { it.key }
        for (runner in unique) {
            // In der IDE immer „Name (Gruppe)“, damit gleiche Namen aus mehreren Gruppen eindeutig sind; die Leiste zeigt
            // innerhalb der Gruppe nur „Name“ (siehe [tabText]).
            val fullName = qualifiedName(runner.label, runner.group!!)
            var existing = service.importedSettings(runner.key)
            // Eine gleichnamige Shell-Konfiguration (z. B. von Hand angelegt) übernehmen statt eine Doppelung daneben anzulegen;
            // eine früher so angelegte Doppelung wird dabei wieder gelöscht.
            val sameName = if (existing == null) adoptable(project, fullName) ?: adoptable(project, runner.label) else adoptable(project, fullName)
            if (sameName != null && sameName != existing) {
                existing?.let(service::delete)
                service.markImported(runner.key, sameName)
                service.addToGroup(runner.group, sameName)
                existing = sameName
            }
            if (existing == null) {
                val settings = RunnersBarShell.createOrUpdate(project, runner, fullName, null, runner.inTerminal)
                service.markImported(runner.key, settings)
                service.addToGroup(runner.group, settings)
            } else {
                if (RunnersBarShell.differs(existing, runner)) RunnersBarShell.createOrUpdate(project, runner, existing.name, existing)
                if (RunnersBarShell.executesInTerminal(existing) != runner.inTerminal) {
                    RunnersBarShell.setExecuteInTerminal(project, existing, runner.inTerminal)
                }
                // Ohne "background" bleibt die Einstellung des Tabs (Menü), mit dem Schlüssel gilt die Datei.
                val background = runner.background
                if (background != null && RunnersBarExecution.runsInBackground(existing) != background) {
                    RunnersBarExecution.setRunInBackground(project, existing, background)
                }
                service.rename(existing, fullName)
            }
            // Ohne "confirm" bleibt die Rückfrage des Tabs (Menü); die Beschreibung kommt nur aus der Datei.
            service.importedSettings(runner.key)?.let { service.applyFileOptions(it, runner.confirm, runner.tooltip) }
        }
        val keys = unique.mapTo(HashSet()) { it.key }
        service.importedKeys(KEY_PREFIX).filter { it !in keys }.forEach { key ->
            service.importedSettings(key)?.let(service::delete)
            service.forgetImported(key)
        }
    }

    /** Schlüssel, unter dem der Runner [label] aus [group] übernommen ist (siehe [VsCodeTasks.Task.key]). */
    fun key(group: String, label: String): String = "$KEY_PREFIX$group/$label"

    fun qualifiedName(name: String, group: String): String = "$name ($group)"

    private fun adoptable(project: Project, name: String): RunnerAndConfigurationSettings? {
        val service = RunnersBarService.getInstance(project)
        return RunManager.getInstance(project).allSettings.firstOrNull {
            it.name == name && it.type.id == "ShConfigurationType" && !it.isTemporary && !service.isImported(it)
        }
    }

    /** Liest die Datei im Hintergrund und gleicht danach auf dem EDT ab; eine fehlende Datei entfernt die Runner daraus. */
    fun syncLater(project: Project) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val runners = read(project.basePath)
            // Unlesbare Datei (z. B. halb getippt): nichts löschen, auf die nächste Änderung warten.
            if (runners == null && path(project.basePath)?.isRegularFile() == true) return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater({ sync(project, runners.orEmpty()) }, project.disposed)
        }
    }
}

/** Liest `.runners-bar` beim Öffnen des Projekts und bei jeder Änderung der Datei. */
class RunnersBarFileStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (!RunnersBarShell.isAvailable) return
        val runners = withContext(Dispatchers.IO) { RunnersBarFile.read(project.basePath) }
        withContext(Dispatchers.EDT) { if (runners != null) RunnersBarFile.sync(project, runners) }
        val path = RunnersBarFile.path(project.basePath)?.toString()?.replace('\\', '/') ?: return
        project.messageBus.connect(RunnersBarService.getInstance(project)).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (events.any { it.path == path }) RunnersBarFile.syncLater(project)
            }
        })
    }
}

private fun JsonObject.string(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString

/** `"confirm"`: true = Standardtext, Text = eigene Frage, false = keine Rückfrage, fehlt = null (Tab behält seine Einstellung). */
private fun JsonObject.confirm(): FileOption<String?>? {
    val value = get("confirm")?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
    return when {
        value.isBoolean -> FileOption(if (value.asBoolean) "" else null)
        value.isString -> FileOption(value.asString.trim())
        else -> null
    }
}

/** Ein Wert aus `.runners-bar`, der auch null sein darf; die Option selbst ist null, wenn der Schlüssel fehlt. */
data class FileOption<T>(val value: T)

private fun JsonObject.boolean(name: String): Boolean? = get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
