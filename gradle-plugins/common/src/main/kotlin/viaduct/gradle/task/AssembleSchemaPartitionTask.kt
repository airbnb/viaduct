package viaduct.gradle.task

import java.util.Properties
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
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
import org.gradle.work.DisableCachingByDefault
import viaduct.apiannotations.InternalApi
import viaduct.utils.resources.ViaductResourceClaims

@InternalApi
@CacheableTask
abstract class AssembleSchemaPartitionTask
    @Inject
    constructor(
        private var fileSystemOperations: FileSystemOperations
    ) : DefaultTask() {
        init {
            description = "Copies this module's .graphqls files into a structured partition to be merged into the application's central schema. (this task is useful for debugging but is NOT part of our stable API so don't use it in your CI scripts)."
        }

        @get:Input
        abstract val prefixPath: Property<String>

        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val schemaFiles: ConfigurableFileCollection

        @get:OutputDirectory
        abstract val outputDirectory: DirectoryProperty

        @TaskAction
        fun taskAction() {
            val selected = schemaFiles.asFileTree.matching { it.include("**/*.graphqls") }
            if (selected.isEmpty) {
                throw GradleException(
                    "Viaduct module has no configured .graphqls schema files. " +
                        "Configure viaductModule.schemaSources (default: src/main/viaduct/schema) " +
                        "with at least one schema file."
                )
            }
            val claims = ViaductResourceClaims()
            fileSystemOperations.sync { spec ->
                spec.eachFile { claims.claim(it.path, it.file.toString()) }
                spec.from(selected) { copySpec ->
                    copySpec.into(prefixPath.get())
                }
                spec.into(outputDirectory.get())
                spec.includeEmptyDirs = false
            }
        }
    }

@InternalApi
@DisableCachingByDefault(because = "Original source locations belong to this checkout only")
abstract class GenerateSchemaSourceLocationsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val schemaFiles: ConfigurableFileCollection

    @get:Input
    abstract val prefixPath: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun generate() {
        val locations = Properties()
        schemaFiles.asFileTree.matching { it.include("**/*.graphqls") }.visit {
            if (!it.isDirectory) locations.setProperty("${prefixPath.get()}/${it.relativePath.pathString}", it.file.absolutePath)
        }
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writer(Charsets.UTF_8).use { locations.store(it, null) }
        }
    }
}
