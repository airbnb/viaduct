package fixtures

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

@CacheableTask
abstract class GenerateFinalSchema : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val centralSchema: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val input = centralSchema.files.joinToString("\n") { it.readText() }
        check("greeting: String" in input && "author: String" in input)
        check("FixtureFinal" !in input && "finalOnly" !in input)
        val output = outputDirectory.get().asFile
        output.deleteRecursively()
        output.mkdirs()
        output.resolve("final.graphqls").writeText("type FixtureFinal { value: String }\nextend interface PluginInputs { finalOnly: String }\n")
    }
}

abstract class VerifyRuntimeResources : DefaultTask() {
    @get:org.gradle.api.tasks.Classpath
    abstract val runtimeClasspath: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        java.net.URLClassLoader(runtimeClasspath.files.map { it.toURI().toURL() }.toTypedArray(), null).use { loader ->
            val root = "META-INF/viaduct/resource-index/application/generated/viaduct.core"
            listOf("$root/schema-v1.index", "$root/execution-registry-v1.index").forEach { index ->
                val indexes = loader.getResources(index).toList()
                check(indexes.size == 1) { "Expected exactly one $index, found $indexes" }
                val entries = indexes.single().readText().lineSequence().filter { it.isNotBlank() }.toList()
                check(entries.isNotEmpty()) { "Empty resource index $index" }
                entries.forEach { path ->
                    val resources = loader.getResources(path).toList()
                    check(resources.size == 1) { "Expected exactly one indexed $path, found $resources" }
                }
            }
        }
        runtimeClasspath.files.filter { it.name.contains("generateViaduct") && it.extension == "jar" }.forEach { file ->
            java.util.zip.ZipFile(file).use { jar ->
                check(jar.entries().asSequence().none { it.name.endsWith(".class") || it.name.startsWith("META-INF/viaduct/central-schema/") || it.name.startsWith("META-INF/viaduct/schema/") })
            }
        }
    }
}
