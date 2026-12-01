package viaduct.gradle.task

import java.io.File
import java.util.Properties
import org.gradle.api.GradleException
import org.gradle.api.tasks.Sync
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AssembleSchemaPartitionTaskTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `partition copies configured roots and filters and removes stale paths`() {
        val project = ProjectBuilder.builder().withProjectDir(directory).build()
        val sources = project.objects.sourceDirectorySet("schemas", "schemas").apply {
            srcDirs("custom", "additional")
            include("**/*.graphqls")
            exclude("**/excluded.graphqls")
        }
        val text = "# original text\nextend type Query { value: String }\n"
        write("custom/nested/input.graphqls", text)
        write("custom/excluded.graphqls", "excluded")
        write("custom/notes.txt", "notes")
        write("additional/other.graphqls", "type Other { value: String }")
        write("generated/plugin.graphqls", "generated")
        val task = project.tasks.register("partition", AssembleSchemaPartitionTask::class.java).get().apply {
            schemaFiles.from(sources)
            prefixPath.set("viaduct/schema/module/catalog/source")
            outputDirectory.set(project.layout.buildDirectory.dir("partition"))
        }

        task.taskAction()

        val output = task.outputDirectory.get().asFile.resolve("viaduct/schema/module/catalog/source")
        assertEquals(text, output.resolve("nested/input.graphqls").readText())
        assertEquals(setOf("nested/input.graphqls", "other.graphqls"), output.walkTopDown().filter { it.isFile }.map { it.relativeTo(output).invariantSeparatorsPath }.toSet())
        directory.resolve("custom/nested/input.graphqls").renameTo(directory.resolve("custom/nested/renamed.graphqls"))
        directory.resolve("additional/other.graphqls").delete()

        task.taskAction()

        assertFalse(output.resolve("nested/input.graphqls").exists())
        assertFalse(output.resolve("other.graphqls").exists())
        assertEquals(text, output.resolve("nested/renamed.graphqls").readText())
    }

    @Test
    fun `task backed roots retain their producer and source location metadata stays separate`() {
        val project = ProjectBuilder.builder().withProjectDir(directory).build()
        val producer = project.tasks.register("produce", Sync::class.java) { it.into(project.layout.buildDirectory.dir("local")) }
        val sources = project.objects.sourceDirectorySet("schemas", "schemas").apply {
            srcDir(producer.map { it.destinationDir })
            include("**/*.graphqls")
        }
        val task = project.tasks.register("partition", AssembleSchemaPartitionTask::class.java).get().apply {
            schemaFiles.from(sources)
            prefixPath.set("viaduct/schema/module/catalog/source")
            outputDirectory.set(project.layout.buildDirectory.dir("partition"))
        }
        assertEquals(setOf(producer.get()), task.schemaFiles.buildDependencies.getDependencies(task))
        write("build/local/nested/input.graphqls", "type Product { value: String }")
        val locations = project.tasks.register("locations", GenerateSchemaSourceLocationsTask::class.java).get().apply {
            schemaFiles.from(sources)
            prefixPath.set(task.prefixPath)
            outputFile.set(project.layout.buildDirectory.file("locations.properties"))
        }

        locations.generate()
        task.taskAction()

        val metadata = Properties().apply { locations.outputFile.get().asFile.reader().use { load(it) } }
        assertEquals(project.projectDir.resolve("build/local/nested/input.graphqls").absolutePath, metadata.getProperty("viaduct/schema/module/catalog/source/nested/input.graphqls"))
        val projectPaths = setOf(directory.absolutePath, project.projectDir.absolutePath)
        assertFalse(task.outputDirectory.get().asFile.walkTopDown().filter { it.isFile }.any { file -> projectPaths.any { it in file.readText() } })
    }

    @Test
    fun `relative paths from different roots cannot alias on portable filesystems`() {
        val project = ProjectBuilder.builder().withProjectDir(directory).build()
        write("first/Types.graphqls", "type First { value: String }")
        write("second/types.graphqls", "type Second { value: String }")
        val sources = project.objects.sourceDirectorySet("schemas", "schemas").apply { srcDirs("first", "second") }
        val task = project.tasks.register("partition", AssembleSchemaPartitionTask::class.java).get().apply {
            schemaFiles.from(sources)
            prefixPath.set("viaduct/schema/module/catalog/source")
            outputDirectory.set(project.layout.buildDirectory.dir("partition"))
        }

        val error = assertThrows(Exception::class.java) { task.taskAction() }

        val messages = generateSequence<Throwable>(error) { it.cause }.mapNotNull { it.message }.joinToString()
        assertTrue("Conflicting Viaduct resource" in messages)
        assertTrue("Types.graphqls" in messages && "types.graphqls" in messages)
    }

    @Test
    fun `empty configured selection gives an actionable diagnostic`() {
        val project = ProjectBuilder.builder().withProjectDir(directory).build()
        val task = project.tasks.register("partition", AssembleSchemaPartitionTask::class.java).get()
        val error = assertThrows(GradleException::class.java) { task.taskAction() }
        assertTrue("schemaSources" in error.message.orEmpty())
        task.schemaFiles.from(write("custom/notes.txt", "not SDL"))
        assertThrows(GradleException::class.java) { task.taskAction() }
    }

    private fun write(
        path: String,
        text: String
    ) = directory.resolve(path).apply {
        parentFile.mkdirs()
        writeText(text)
    }
}
