package app.heckit.ide.runnersbar

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.jetbrains.jsonSchema.extension.JsonSchemaFileProvider
import com.jetbrains.jsonSchema.extension.JsonSchemaProviderFactory
import com.jetbrains.jsonSchema.extension.SchemaType
import com.jetbrains.jsonSchema.impl.JsonSchemaVersion

/**
 * JSON-Schema für jede `.runners-bar` (auch in Unterordnern, die sich importieren lassen): Vervollständigung der Schlüssel,
 * Beschreibung beim Überfahren, Warnung bei Tippfehlern und falschen Typen. Muss zu [RunnersBarFile.parse] passen.
 */
class RunnersBarFileSchema : JsonSchemaProviderFactory, DumbAware {
    override fun getProviders(project: Project): List<JsonSchemaFileProvider> = listOf(Provider)

    private object Provider : JsonSchemaFileProvider {
        override fun isAvailable(file: VirtualFile): Boolean = file.name == RunnersBarFile.FILE_NAME

        override fun getName(): String = "Runners Bar"

        override fun getSchemaFile(): VirtualFile? =
            JsonSchemaProviderFactory.getResourceFile(RunnersBarFileSchema::class.java, "/schemas/runners-bar.schema.json")

        override fun getSchemaType(): SchemaType = SchemaType.embeddedSchema

        override fun getSchemaVersion(): JsonSchemaVersion = JsonSchemaVersion.SCHEMA_7
    }
}
