package fixture.persistence

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import viaduct.apiannotations.ExperimentalApi
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.FieldEntryConfig
import viaduct.bootstrap.InjectionStrategy
import viaduct.gradle.ViaductExecutionManifests
import viaduct.gradle.schema.SchemaScopingManifest

@CacheableTask
abstract class WritePersistenceDirective : DefaultTask() {
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun write() {
        outputDirectory.file("directive.graphqls").get().asFile.apply {
            parentFile.mkdirs()
            writeText("directive @persisted on OBJECT\n")
        }
    }
}

@CacheableTask
@OptIn(ExperimentalApi::class)
abstract class PreparePersistenceModule : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val localSchema: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val scopingManifest: ConfigurableFileCollection

    @get:Input
    abstract val tenant: Property<String>

    @get:OutputDirectory
    abstract val schemaDirectory: DirectoryProperty

    @get:OutputFile
    abstract val descriptorFile: RegularFileProperty

    @TaskAction
    fun prepare() {
        val scope = SchemaScopingManifest.parse(scopingManifest.singleFile.readText()).scopeUniverse.single()
        val type = localSchema.files.flatMap { source ->
            Regex("""type\s+(\w+)\s+@persisted\b""").findAll(source.readText()).map { it.groupValues[1] }.toList()
        }.single()
        schemaDirectory.file("persistence.graphqls").get().asFile.apply {
            parentFile.mkdirs()
            writeText("extend type Query @scope(to: [\"$scope\"]) { persistedRecord: String @resolver }\n")
        }
        descriptorFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText("${tenant.get()}|$type|$scope\n")
        }
    }
}

@CacheableTask
abstract class CollectPersistenceModel : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val descriptorFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val centralSchema: ConfigurableFileCollection

    @get:OutputFile
    abstract val modelFile: RegularFileProperty

    @TaskAction
    fun collect() {
        val rows = descriptorFiles.files.flatMap { it.readLines() }.sorted()
        val schema = centralSchema.files.joinToString("\n") { it.readText() }
        rows.forEach { row ->
            val (_, type, scope) = row.split('|')
            check("type $type" in schema && "persistedRecord:" in schema && "\"$scope\"" in schema) {
                "Persistence descriptor '$row' is missing from the validated central schema"
            }
        }
        modelFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(rows.joinToString("\n", postfix = "\n"))
        }
    }
}

@CacheableTask
abstract class GeneratePersistenceResolvers : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val modelFiles: ConfigurableFileCollection

    @get:Input
    abstract val tenant: Property<String>

    @get:Input
    abstract val moduleName: Property<String>

    @get:OutputDirectory
    abstract val sourceDirectory: DirectoryProperty

    @get:OutputFile
    abstract val manifestFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val owner = tenant.get()
        val rows = modelFiles.singleFile.readLines().filter(String::isNotBlank)
        val modelRow = rows.single { it.substringBefore('|') == owner }
        val generatedPackage = "$owner.generated.persistence"
        val template = requireNotNull(GeneratePersistenceResolvers::class.java.getResourceAsStream("/PersistenceExecutor.kt.template"))
            .bufferedReader().use { it.readText() }
        sourceDirectory.file("${generatedPackage.replace('.', '/')}/PersistenceExecutorFactory.kt").get().asFile.apply {
            parentFile.mkdirs()
            writeText(template.replace("@PACKAGE@", generatedPackage).replace("@MODEL@", modelRow))
        }
        val config = ExecutionRegistryConfigFile(
            tenantName = moduleName.get(),
            apiName = ViaductExecutionManifests.apiName(PLUGIN_ID),
            executorFactory = "$generatedPackage.PersistenceExecutorFactory",
            injectionStrategy = InjectionStrategy.NONE,
            fields = listOf(
                FieldEntryConfig(
                    typeName = "Query",
                    fieldName = "persistedRecord",
                    isBatching = false,
                    isSelective = false,
                    attribution = "$generatedPackage.PersistenceExecutorFactory",
                    tenantAPIData = mapOf("type" to modelRow.split('|')[1]),
                )
            ),
        )
        manifestFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(ExecutionRegistryConfigFile.toJson(config))
        }
    }
}
