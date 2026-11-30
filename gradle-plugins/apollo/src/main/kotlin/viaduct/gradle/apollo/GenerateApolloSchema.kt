package viaduct.gradle.apollo

import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

@CacheableTask
abstract class GenerateApolloSchema : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val centralSchemaFiles: ConfigurableFileCollection

    @get:Input
    abstract val keyDirectiveName: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    init {
        keyDirectiveName.convention("key")
    }

    @TaskAction
    fun generate() {
        val output = outputFile.get().asFile
        output.delete()
        val files = mutableListOf<Pair<String, File>>()
        centralSchemaFiles.asFileTree.visit {
            if (!isDirectory) files += relativePath.pathString to file
        }
        val sources = files.sortedBy { it.first }.asSequence().map { (path, file) -> path to file.readText(Charsets.UTF_8) }
        val sdl = ApolloSchemaGenerator.generate(sources, keyDirectiveName.get())
        output.parentFile.mkdirs()
        output.writeText(sdl, Charsets.UTF_8)
    }
}
