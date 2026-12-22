package fixture.persistence

import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.initialization.Settings
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.getByType
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.FieldEntryConfig
import viaduct.bootstrap.InjectionStrategy
import viaduct.gradle.ViaductApplicationConventions
import viaduct.gradle.ViaductExecutionManifests
import viaduct.gradle.registerViaductPlugin

class StatusSettingsPlugin : Plugin<Settings> {
    override fun apply(settings: Settings) = settings.registerViaductPlugin("dev.example.status", StatusApplicationPlugin::class.java)
}

class RevisionSettingsPlugin : Plugin<Settings> {
    override fun apply(settings: Settings) = settings.registerViaductPlugin("dev.example.revision", RevisionApplicationPlugin::class.java)
}

class StatusApplicationPlugin : Plugin<Project> {
    override fun apply(project: Project) = project.registerField("dev.example.status", "fixtureStatus", "ready")
}

class RevisionApplicationPlugin : Plugin<Project> {
    override fun apply(project: Project) = project.registerField("dev.example.revision", "fixtureRevision", "one")
}

private fun Project.registerField(
    id: String,
    fieldName: String,
    response: String
) {
    val viaduct = extensions.getByType<ViaductApplicationConventions>()
    val addition = viaduct.pluginFinalSchema.create(id, "field")
    val manifest = viaduct.applicationManifests.create(id, "resolvers")
    val producer = tasks.register("generate${fieldName.replaceFirstChar(Char::uppercaseChar)}", GenerateApplicationField::class.java) {
        pluginId.set(id)
        field.set(fieldName)
        value.set(response)
        schemaDirectory.set(addition.outputDirectory)
        manifestDirectory.set(manifest.outputDirectory)
    }
    addition.from(files(producer.flatMap { it.schemaDirectory }))
    manifest.from(files(producer.flatMap { it.manifestDirectory }))
}

@CacheableTask
abstract class GenerateApplicationField : DefaultTask() {
    @get:Input
    abstract val pluginId: Property<String>

    @get:Input
    abstract val field: Property<String>

    @get:Input
    abstract val value: Property<String>

    @get:OutputDirectory
    abstract val schemaDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val manifestDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val id = pluginId.get()
        val fieldName = field.get()
        val typeName = fieldName.replaceFirstChar(Char::uppercaseChar)
        schemaDirectory.file("field.graphqls").get().asFile.apply {
            parentFile.mkdirs()
            writeText("type $typeName { value: String }\nextend type Query { $fieldName: $typeName @resolver }\n")
        }
        val config = ExecutionRegistryConfigFile(
            tenantName = ViaductExecutionManifests.APPLICATION_OWNER,
            apiName = ViaductExecutionManifests.apiName(id),
            executorFactory = "example.application.ApplicationExecutorFactory",
            injectionStrategy = InjectionStrategy.NONE,
            fields = listOf(
                FieldEntryConfig(
                    typeName = "Query",
                    fieldName = fieldName,
                    isBatching = false,
                    isSelective = false,
                    attribution = id,
                    tenantAPIData = mapOf("typeName" to typeName, "value" to value.get()),
                )
            ),
        )
        manifestDirectory.file("viaduct.application.json").get().asFile.apply {
            parentFile.mkdirs()
            writeText(ExecutionRegistryConfigFile.toJson(config))
        }
    }
}
