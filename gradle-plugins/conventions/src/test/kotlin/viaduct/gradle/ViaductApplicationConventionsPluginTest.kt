package viaduct.gradle

import java.io.File
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.readLines
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.attributes.Usage
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import viaduct.bootstrap.ViaductResourceIndexes
import viaduct.gradle.task.AssembleCentralSchemaTask
import viaduct.gradle.task.GenerateExecutionRegistryResourceIndexTask
import viaduct.gradle.task.GenerateSchemaResourceIndexTask
import viaduct.utils.resources.ViaductResourcePaths

/**
 * Tests for ViaductApplicationConventionsPlugin base schema functionality.
 *
 * These tests focus on the AssembleCentralSchemaTask's ability to discover and process
 * base schema files from src/main/viaduct/schemabase directory.
 */
class ViaductApplicationConventionsPluginTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var project: Project
    private lateinit var task: AssembleCentralSchemaTask

    @BeforeEach
    fun setUp() {
        // Create a simple project for testing the task directly
        project = ProjectBuilder.builder()
            .withName("test")
            .withProjectDir(tempDir.toFile())
            .build()

        // Create the task directly instead of applying the full plugin
        task = project.tasks.register("testAssembleCentralSchema", AssembleCentralSchemaTask::class.java).get()
        task.outputDirectory.set(project.layout.buildDirectory.dir("test-output"))
    }

    @Test
    fun `plugin schema is copied unchanged and removed inputs leave no stale output`() {
        val inputs = tempDir.resolve("plugin-input").toFile()
        val relative = "viaduct/schema/plugin/dev.example.fixture/source/nested/directives.graphqls"
        val input = inputs.resolve(relative).apply {
            parentFile.mkdirs()
            writeText("\n\nscalar FieldSet\ndirective @fixture(value: [FieldSet!]) on OBJECT\n")
        }
        task.pluginSchemaFiles.from(inputs)
        task.taskAction()
        assertEquals(input.readText(), task.outputDirectory.get().asFile.resolve(ViaductResourcePaths.atStage(relative, "central-schema")).readText())
        input.delete()
        task.taskAction()
        assertTrue(!task.outputDirectory.get().asFile.resolve(ViaductResourcePaths.atStage(relative, "central-schema")).exists())
    }

    @Test
    fun `generated defaults deduplicate mixed files without rewriting their text`() {
        val base = tempDir.resolve("base").toFile().apply { mkdirs() }
        base.resolve("types.graphqls").writeText("type Shared { a: Int b: String }")
        val contributions = tempDir.resolve("contributions").toFile()
        val generated = contributions.resolve("viaduct/schema/module/catalog/generated/dev.example.defaults/types.graphqls").apply {
            parentFile.mkdirs()
            writeText("type Shared { b: String a: Int }\n\ntype Extra { value: String }\n")
        }
        task.baseSchemaFiles.from(project.fileTree(base))
        task.schemaContributionFiles.from(contributions)
        task.taskAction()
        assertEquals(
            generated.readText(),
            task.outputDirectory.get().asFile.resolve(ViaductResourcePaths.atStage(generated.relativeTo(contributions).invariantSeparatorsPath, "central-schema")).readText()
        )
    }

    @Test
    fun `invalid bundled and generated schema reports the responsible plugin before validation`() {
        listOf("viaduct/schema/plugin/dev.example.fixture/source/bad.graphqls", "viaduct/schema/module/catalog/generated/dev.example.generator/bad.graphqls").forEachIndexed { index, path ->
            val input = tempDir.resolve("invalid-$index").toFile()
            input.resolve(path).apply {
                parentFile.mkdirs()
                writeText("\n\ntype Broken { value: }")
            }
            task.pluginSchemaFiles.setFrom(input)
            val error = assertThrows<IllegalArgumentException> { task.taskAction() }
            assertTrue(error.message!!.contains("Internal framework/plugin error"), error.message)
            assertTrue(error.message!!.contains(ViaductResourcePaths.atStage(path, "central-schema")), error.message)
            assertTrue(error.message!!.contains(":3:"), error.message)
        }
    }

    @Test
    fun `plugin cannot overwrite the reserved built-in source`() {
        val input = tempDir.resolve("reserved-input").toFile()
        input.resolve(ViaductApplicationConventionsPlugin.BUILTIN_SCHEMA_FILE.replace("viaduct/central-schema/", "viaduct/schema/")).apply {
            parentFile.mkdirs()
            writeText("scalar Hijack")
        }
        task.pluginSchemaFiles.from(input)
        val error = assertThrows<IllegalArgumentException> { task.taskAction() }
        assertTrue(generateSequence(error as Throwable?) { it.cause }.any { it.message.orEmpty().contains("Reserved framework producer") })
    }

    @Test
    fun `duplicate schema destinations identify both input claims`() {
        val path = "viaduct/schema/plugin/dev.example.fixture/source/types.graphqls"
        val roots = listOf("first", "second").map { name ->
            tempDir.resolve(name).toFile().also { root ->
                root.resolve(path).apply {
                    parentFile.mkdirs()
                    writeText("directive @fixture on OBJECT")
                }
            }
        }
        task.pluginSchemaFiles.from(roots)

        val error = assertThrows<IllegalArgumentException> { task.taskAction() }
        val messages = generateSequence(error as Throwable?) { it.cause }.mapNotNull { it.message }.joinToString("\n")
        roots.forEach { assertTrue(messages.contains(it.resolve(path).path), messages) }
    }

    @Test
    fun `manifest index drops removed directory contributions`() {
        val root = tempDir.resolve("manifest-output").toFile()
        val manifest = root.resolve("viaduct/execution-manifest/module/example/generated/com.airbnb.viaduct.module-gradle-plugin/example.json").apply {
            parentFile.mkdirs()
            writeText(registryJson("example"))
        }
        val indexTask = project.tasks.register("testManifestRemoval", GenerateExecutionRegistryResourceIndexTask::class.java).get().apply {
            moduleClasspath.from(root)
            outputDirectory.set(project.layout.buildDirectory.dir("manifest-removal-index"))
        }

        indexTask.generate()
        val index = indexTask.outputDirectory.get().asFile.resolve(ViaductResourcePaths.fromArchive(ViaductResourceIndexes.EXECUTION_REGISTRY))
        assertEquals("META-INF/viaduct/execution-manifest/module/example/generated/com.airbnb.viaduct.module-gradle-plugin/example.json\n", index.readText())

        manifest.delete()
        indexTask.generate()

        assertEquals("", index.readText())
    }

    @Test
    fun `manifest index rejects duplicate paths across directory contributions`() {
        val roots = listOf("first", "second").map { name ->
            tempDir.resolve(name).toFile().also { root ->
                root.resolve("viaduct/execution-manifest/module/shared/generated/com.airbnb.viaduct.module-gradle-plugin/shared.json").apply {
                    parentFile.mkdirs()
                    writeText(registryJson("example/$name"))
                }
            }
        }
        val indexTask = project.tasks.register("testDuplicateManifestPaths", GenerateExecutionRegistryResourceIndexTask::class.java).get().apply {
            moduleClasspath.from(roots)
            outputDirectory.set(project.layout.buildDirectory.dir("duplicate-path-index"))
        }

        val exception = assertThrows<IllegalArgumentException> { indexTask.generate() }

        assertTrue(exception.message.orEmpty().contains("Conflicting Viaduct resource"))
        assertTrue(exception.message.orEmpty().contains("viaduct/execution-manifest/module/shared/generated/com.airbnb.viaduct.module-gradle-plugin/shared.json"))
    }

    @Test
    fun `directory and jar manifests yield identical canonical archive identities`() {
        val canonical = "viaduct/execution-manifest/module/catalog/generated/dev.generator/resolvers.json"
        val directory = tempDir.resolve("directory").toFile()
        directory.resolve(canonical).apply {
            parentFile.mkdirs()
            writeText(registryJson("catalog", "dev.generator:dev.generator.gradle.plugin"))
        }
        val jar = tempDir.resolve("manifest.jar").toFile()
        writeJar(jar, "META-INF/$canonical" to registryJson("catalog", "dev.generator:dev.generator.gradle.plugin"))
        val indexes = listOf(directory, jar).mapIndexed { index, artifact ->
            project.tasks.register("parity$index", GenerateExecutionRegistryResourceIndexTask::class.java).get().apply {
                moduleClasspath.from(artifact)
                outputDirectory.set(project.layout.buildDirectory.dir("parity-$index"))
                generate()
            }.outputDirectory.get().asFile.resolve(ViaductResourcePaths.fromArchive(ViaductResourceIndexes.EXECUTION_REGISTRY)).readText()
        }
        assertEquals(listOf("META-INF/$canonical\n", "META-INF/$canonical\n"), indexes)
    }

    @Test
    fun `manifest index rejects legacy manifests in a mixed-version classpath`() {
        val legacyPath = "META-INF/viaduct/modules/com.example.legacy.json"
        val legacyJar = tempDir.resolve("legacy.jar").toFile()
        writeJar(legacyJar, legacyPath to registryJson("legacy"))
        val legacyDirectory = tempDir.resolve("legacy-directory").toFile()
        legacyDirectory.resolve(legacyPath).apply {
            parentFile.mkdirs()
            writeText(registryJson("legacy"))
        }
        val canonicalJar = tempDir.resolve("canonical.jar").toFile()
        val canonicalPath = "META-INF/viaduct/execution-manifest/module/catalog/generated/dev.generator/resolvers.json"
        writeJar(canonicalJar, canonicalPath to registryJson("catalog", "dev.generator:dev.generator.gradle.plugin"))

        listOf(legacyJar, legacyDirectory).forEachIndexed { index, legacyArtifact ->
            val indexTask = project.tasks.register("legacyManifest$index", GenerateExecutionRegistryResourceIndexTask::class.java).get().apply {
                moduleClasspath.from(canonicalJar, legacyArtifact)
                outputDirectory.set(project.layout.buildDirectory.dir("legacy-index-$index"))
            }

            val failure = assertThrows<IllegalArgumentException> { indexTask.generate() }

            val message = failure.message.orEmpty()
            assertTrue(message.contains(legacyArtifact.name), message)
            assertTrue(message.contains(legacyPath), message)
            assertTrue(
                message.contains("Rebuild the module with a module language plugin that matches the application's Viaduct version."),
                message,
            )
        }
    }

    @Test
    fun `manifest aliases across a directory and jar fail with both contributors`() {
        val canonical = "viaduct/execution-manifest/application/generated/dev.generator/Resolvers.json"
        val directory = tempDir.resolve("directory").toFile()
        directory.resolve(canonical).apply {
            parentFile.mkdirs()
            writeText(registryJson("first"))
        }
        val jar = tempDir.resolve("manifest.jar").toFile()
        writeJar(jar, "META-INF/${canonical.replace("Resolvers.json", "resolvers.json")}" to registryJson("second"))
        val indexTask = project.tasks.register("portableManifestCollision", GenerateExecutionRegistryResourceIndexTask::class.java).get().apply {
            moduleClasspath.from(directory, jar)
            outputDirectory.set(project.layout.buildDirectory.dir("portable-index"))
        }
        val failure = assertThrows<IllegalArgumentException> { indexTask.generate() }
        assertTrue(failure.message!!.contains(directory.path))
        assertTrue(failure.message!!.contains(jar.path))
    }

    @Test
    fun `public application conventions expose producer backed schema and manifest collection`() {
        project.pluginManager.apply("java-library")
        project.registerViaductTopology(":")

        project.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)

        val conventions = project.extensions.getByType(ViaductApplicationConventions::class.java)
        assertEquals("com.example.test", conventions.modulePackagePrefix)
        assertEquals(setOf(conventions.modules.get()), project.configurations.getByName("viaductAllModuleManifestsIn").extendsFrom)
        assertTrue(!project.configurations.getByName("viaductAllModuleManifestsIn").isTransitive)
        assertEquals(
            ViaductArtifacts.USAGE,
            project.configurations.getByName("viaductCentralSchema").attributes.getAttribute(Usage.USAGE_ATTRIBUTE)?.name,
        )
        assertEquals(
            setOf(project.tasks.named("assembleViaductCentralSchema").get()),
            conventions.centralSchemaFiles.buildDependencies.getDependencies(null),
        )
    }

    @Test
    fun `accessor returns the conventions of a declared application`() {
        val project = ProjectBuilder.builder().build()
        project.registerViaductTopology(":")
        project.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)

        assertEquals(
            project.extensions.getByType(ViaductApplicationConventions::class.java),
            project.viaductApplicationConventions(),
        )
    }

    @Test
    fun `accessor rejects a project outside the topology`() {
        val root = ProjectBuilder.builder().build()
        root.registerViaductTopology(":")
        val library = ProjectBuilder.builder().withParent(root).withName("library").build()

        val error = assertThrows<GradleException> { library.viaductApplicationConventions() }

        assertTrue(error.message!!.contains("applies a Viaduct application plugin but is not part of a Viaduct application"), error.message)
    }

    @Test
    fun `accessor reports conventions missing from a declared application`() {
        val project = ProjectBuilder.builder().build()
        project.registerViaductTopology(":")

        val error = assertThrows<IllegalStateException> { project.viaductApplicationConventions() }

        assertTrue(error.message!!.contains("not applied to project"), error.message)
    }

    @Test
    @Suppress("USELESS_IS_CHECK")
    fun `task should be created successfully`() {
        assertNotNull(task)
        assertTrue(task is AssembleCentralSchemaTask)
    }

    @Test
    fun `task has no scope definitions until a file is wired in`() {
        assertTrue(task.scopesFile.isEmpty, "expected an empty scopesFile, got ${task.scopesFile.files}")
    }

    @Test
    fun `resource index task writes sorted schema and registry paths`() {
        val schemaDir = tempDir.resolve("central-schema").toFile()
        schemaDir.resolve("viaduct/final-schema/module/example/source/z.graphqls").apply {
            parentFile.mkdirs()
            writeText("extend type Query { z: String }")
        }
        schemaDir.resolve("viaduct/final-schema/module/example/source/a.graphqls").writeText("extend type Query { a: String }")
        schemaDir.resolve(ViaductResourcePaths.atStage(ViaductApplicationConventionsPlugin.BUILTIN_SCHEMA_FILE, "final-schema")).apply {
            parentFile.mkdirs()
            writeText("type Query")
        }
        val moduleJar = tempDir.resolve("module.jar").toFile()
        writeJar(
            moduleJar,
            "META-INF/viaduct/execution-manifest/module/com.example.module/generated/com.airbnb.viaduct.module-gradle-plugin/com.example.module.json" to registryJson("com/example/module"),
        )
        val schemaIndexTask = project.tasks.register("testGenerateSchemaResourceIndex", GenerateSchemaResourceIndexTask::class.java).get().apply {
            centralSchemaDirectory.set(schemaDir)
            outputDirectory.set(project.layout.buildDirectory.dir("test-schema-index"))
        }
        val registryIndexTask =
            project.tasks.register(
                "testGenerateExecutionRegistryResourceIndex",
                GenerateExecutionRegistryResourceIndexTask::class.java,
            ).get().apply {
                moduleClasspath.from(moduleJar)
                outputDirectory.set(project.layout.buildDirectory.dir("test-registry-index"))
            }

        schemaIndexTask.generate()
        registryIndexTask.generate()

        assertEquals(
            listOf(
                "META-INF/viaduct/final-schema/module/example/source/a.graphqls",
                "META-INF/viaduct/final-schema/module/example/source/z.graphqls",
            ),
            schemaIndexTask.outputDirectory.get().asFile.toPath().resolve(ViaductResourcePaths.fromArchive(ViaductResourceIndexes.SCHEMA)).readLines(),
        )
        assertEquals(
            listOf("META-INF/viaduct/execution-manifest/module/com.example.module/generated/com.airbnb.viaduct.module-gradle-plugin/com.example.module.json"),
            registryIndexTask.outputDirectory.get().asFile.toPath().resolve(ViaductResourcePaths.fromArchive(ViaductResourceIndexes.EXECUTION_REGISTRY)).readLines(),
        )
    }

    @Test
    fun `resource index task rejects duplicate registry keys`() {
        val moduleJar = tempDir.resolve("duplicate-module.jar").toFile()
        writeJar(
            moduleJar,
            "META-INF/viaduct/execution-manifest/module/example/generated/com.airbnb.viaduct.module-gradle-plugin/first/com.example.json" to registryJson("example"),
            "META-INF/viaduct/execution-manifest/module/example/generated/com.airbnb.viaduct.module-gradle-plugin/second/com.example.json" to registryJson("example"),
        )
        val indexTask =
            project.tasks.register(
                "testDuplicateResourceIndexes",
                GenerateExecutionRegistryResourceIndexTask::class.java,
            ).get().apply {
                moduleClasspath.from(moduleJar)
                outputDirectory.set(project.layout.buildDirectory.dir("duplicate-indexes"))
            }

        val exception = assertThrows<IllegalArgumentException> { indexTask.generate() }

        assertTrue(exception.message.orEmpty().contains("Duplicate execution registry config identities"))
    }

    @Test
    fun `application plugin wires the conventional scopes file path into the assembly task`() {
        val rootDir = tempDir.resolve("scoped").toFile().apply { mkdirs() }
        val scopesFile = rootDir.resolve(ViaductScopesYaml.RELATIVE_PATH).apply {
            parentFile.mkdirs()
            writeText("version: 1\nschemaScopes:\n  - public\n")
        }

        val root = ProjectBuilder.builder()
            .withName("root")
            .withProjectDir(rootDir)
            .build()
        root.pluginManager.apply("java-library")
        root.registerViaductTopology(":")
        root.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)

        val assembleTask = root.tasks.named(
            "assembleViaductCentralSchema",
            AssembleCentralSchemaTask::class.java,
        ).get()
        assertEquals(
            setOf(scopesFile.canonicalFile),
            assembleTask.scopesFile.files.map { it.canonicalFile }.toSet(),
        )
    }

    @Test
    fun `application plugin leaves the scopes file input empty when the project declares none`() {
        val rootDir = tempDir.resolve("unscoped").toFile().apply { mkdirs() }
        val root = ProjectBuilder.builder()
            .withName("root")
            .withProjectDir(rootDir)
            .build()
        root.pluginManager.apply("java-library")
        root.registerViaductTopology(":")
        root.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)

        val assembleTask = root.tasks.named(
            "assembleViaductCentralSchema",
            AssembleCentralSchemaTask::class.java,
        ).get()
        assertTrue(assembleTask.scopesFile.isEmpty)
    }

    @Test
    fun `application plugin can be applied to a non-root project`() {
        val rootDir = tempDir.resolve("root").toFile().apply { mkdirs() }
        val appDir = tempDir.resolve("root/app").toFile().apply { mkdirs() }

        val root = ProjectBuilder.builder()
            .withName("root")
            .withProjectDir(rootDir)
            .build()
        root.pluginManager.apply("java-library")

        val appProject = ProjectBuilder.builder()
            .withName("app")
            .withParent(root)
            .withProjectDir(appDir)
            .build()
        appProject.pluginManager.apply("java-library")
        root.registerViaductTopology(":app")

        appProject.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)

        assertNotNull(appProject.extensions.findByType(ViaductApplicationConventions::class.java))
    }

    @Test
    fun `application plugin skips self dependency in viaductModules bucket`() {
        val rootDir = tempDir.resolve("self-contained").toFile().apply { mkdirs() }
        val root = ProjectBuilder.builder()
            .withName("root")
            .withProjectDir(rootDir)
            .build()
        root.pluginManager.apply("java-library")
        root.registerViaductTopology(
            applicationProjectPath = ":",
            modules = mapOf(":" to "resolvers"),
        )

        root.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)

        val viaductModuleDependencies = root.configurations
            .getByName(ViaductPluginCommon.Configs.VIADUCT_MODULES)
            .dependencies
            .withType(ProjectDependency::class.java)
        assertTrue(viaductModuleDependencies.isEmpty())
    }

    @Test
    fun `application plugin rejects nested application projects`() {
        val rootDir = tempDir.resolve("tree").toFile().apply { mkdirs() }
        val appDir = tempDir.resolve("tree/app").toFile().apply { mkdirs() }
        val nestedDir = tempDir.resolve("tree/app/nested").toFile().apply { mkdirs() }

        val root = ProjectBuilder.builder()
            .withName("root")
            .withProjectDir(rootDir)
            .build()
        root.pluginManager.apply("java-library")

        val appProject = ProjectBuilder.builder()
            .withName("app")
            .withParent(root)
            .withProjectDir(appDir)
            .build()
        appProject.pluginManager.apply("java-library")

        val nestedProject = ProjectBuilder.builder()
            .withName("nested")
            .withParent(appProject)
            .withProjectDir(nestedDir)
            .build()
        nestedProject.pluginManager.apply("java-library")
        root.registerViaductTopology(":app")

        appProject.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)

        val ex = assertThrows<GradleException> {
            nestedProject.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)
        }
        val allMessages = generateSequence(ex as Throwable?) { it.cause }
            .mapNotNull { it.message }
            .joinToString("\n")
        assertTrue(allMessages.contains(":app:nested"))
        assertTrue(allMessages.contains("applies a Viaduct application plugin but is not part of a Viaduct application"))
    }

    @Test
    fun `task should have proper output directory configured`() {
        assertNotNull(task.outputDirectory.get())
        assertTrue(task.outputDirectory.get().toString().contains("test-output"))
    }

    @Test
    fun `task should discover base schema files when directory exists`() {
        val baseSchemaDir = File(project.projectDir, "src/main/viaduct/schemabase")
        baseSchemaDir.mkdirs()

        val directivesFile = File(baseSchemaDir, "directives.graphqls")
        directivesFile.writeText(
            """
            # Custom application directives
            directive @customDirective(
              value: String!
            ) on FIELD_DEFINITION
            """.trimIndent()
        )

        val typesFile = File(baseSchemaDir, "types.graphqls")
        typesFile.writeText(
            """
            # Base types for the application
            interface BaseEntity {
              id: ID!
              createdAt: String
              updatedAt: String
            }
            """.trimIndent()
        )

        task.baseSchemaFiles.setFrom(
            project.fileTree(baseSchemaDir) {
                include("**/*.graphqls")
            }
        )

        val baseSchemaFiles = task.baseSchemaFiles.files
        assertEquals(2, baseSchemaFiles.size)

        val fileNames = baseSchemaFiles.map { it.name }.sorted()
        assertEquals(listOf("directives.graphqls", "types.graphqls"), fileNames)
    }

    @Test
    fun `task should handle missing base schema directory gracefully`() {
        val baseSchemaFiles = task.baseSchemaFiles.files
        assertTrue(baseSchemaFiles.isEmpty())
    }

    private fun writeJar(
        file: File,
        vararg entries: Pair<String, String>,
    ) {
        ZipOutputStream(file.outputStream()).use { output ->
            entries.forEach { (path, contents) ->
                output.putNextEntry(ZipEntry(path))
                output.write(contents.toByteArray())
                output.closeEntry()
            }
        }
    }

    private fun registryJson(
        tenantName: String,
        apiName: String = "kotlin"
    ): String =
        """
        {
          "version": "1",
          "executorFactory": "com.example.ExecutorFactory",
          "tenantName": "$tenantName",
          "apiName": "$apiName",
          "nodes": [],
          "fields": []
        }
        """.trimIndent()

    @Test
    fun `task should only include graphqls files from base schema directory`() {
        val baseSchemaDir = File(project.projectDir, "src/main/viaduct/schemabase")
        baseSchemaDir.mkdirs()

        File(baseSchemaDir, "valid.graphqls").writeText("type Test { id: ID! }")
        File(baseSchemaDir, "readme.txt").writeText("This is not a schema file")
        File(baseSchemaDir, "config.json").writeText("{}")

        task.baseSchemaFiles.setFrom(
            project.fileTree(baseSchemaDir) {
                include("**/*.graphqls")
            }
        )

        val baseSchemaFiles = task.baseSchemaFiles.files
        assertEquals(1, baseSchemaFiles.size)
        assertEquals("valid.graphqls", baseSchemaFiles.first().name)
    }

    @Test
    fun `task should discover schema files in nested directories`() {
        val baseSchemaDir = File(project.projectDir, "src/main/viaduct/schemabase")
        val subDir = File(baseSchemaDir, "common")
        subDir.mkdirs()

        File(baseSchemaDir, "root.graphqls").writeText("type Root { id: ID! }")
        File(subDir, "nested.graphqls").writeText("type Nested { name: String! }")

        task.baseSchemaFiles.setFrom(
            project.fileTree(baseSchemaDir) {
                include("**/*.graphqls")
            }
        )

        val baseSchemaFiles = task.baseSchemaFiles.files
        assertEquals(2, baseSchemaFiles.size)
        val fileNames = baseSchemaFiles.map { it.name }.sorted()
        assertEquals(listOf("nested.graphqls", "root.graphqls"), fileNames)
    }

    @Test
    fun `task should handle empty schema files and multiple file extensions correctly`() {
        val baseSchemaDir = File(project.projectDir, "src/main/viaduct/schemabase")
        baseSchemaDir.mkdirs()

        // Empty file
        File(baseSchemaDir, "empty.graphqls").writeText("")

        // File with only comments
        File(baseSchemaDir, "comments.graphqls").writeText(
            """
            # This is just a comment file
            # No actual schema definitions
            """.trimIndent()
        )

        // Valid schema file
        File(baseSchemaDir, "valid.graphqls").writeText("type ValidType { id: ID! }")

        // Files that should be ignored
        File(baseSchemaDir, "schema.graphql").writeText("type Wrong { id: ID! }") // wrong extension
        File(baseSchemaDir, "README.md").writeText("Documentation")

        task.baseSchemaFiles.setFrom(
            project.fileTree(baseSchemaDir) {
                include("**/*.graphqls")
            }
        )

        val baseSchemaFiles = task.baseSchemaFiles.files
        assertEquals(3, baseSchemaFiles.size) // empty.graphqls, comments.graphqls, valid.graphqls

        val fileNames = baseSchemaFiles.map { it.name }.sorted()
        assertEquals(listOf("comments.graphqls", "empty.graphqls", "valid.graphqls"), fileNames)

        val allFileNames = baseSchemaDir.listFiles()?.map { it.name } ?: emptyList()
        assertTrue(allFileNames.contains("schema.graphql")) // File exists but not in result
        assertTrue(allFileNames.contains("README.md")) // File exists but not in result
    }

    @Test
    fun `discovers schema files`() {
        val dir = createCommonSchemaDir()
        File(dir, "schema.graphqls").writeText(
            """
        schema {
            query: AppQuery
        }
        type AppQuery { test: String }
            """.trimIndent()
        )
        File(dir, "mutations.graphqls").writeText(
            """
        schema {
            mutation: AppMutation
        }
        type AppMutation { foo: String }
            """.trimIndent()
        )
        task.commonSchemaFiles.setFrom(
            project.fileTree(dir) { include("**/*.graphqls") }
        )
        assertEquals(
            listOf("mutations.graphqls", "schema.graphqls"),
            task.commonSchemaFiles.files.map { it.name }.sorted()
        )
    }

    @Test
    fun `discovers graphqls files including nested`() {
        val dir = createCommonSchemaDir()
        val subDir = File(dir, "queries").apply { mkdirs() }

        File(dir, "schema.graphqls").writeText(
            """
        schema {
            query: RootQuery
        }
        type RootQuery { a: String }
            """.trimIndent()
        )
        File(subDir, "users.graphqls").writeText(
            """
        schema {
            query: UserQuery
        }
        type UserQuery { b: String }
            """.trimIndent()
        )
        File(dir, "readme.txt").writeText("ignored")

        task.commonSchemaFiles.setFrom(
            project.fileTree(dir) { include("**/*.graphqls") }
        )
        assertEquals(
            listOf("schema.graphqls", "users.graphqls"),
            task.commonSchemaFiles.files.map { it.name }.sorted()
        )
    }

    @Test
    fun `returns empty when directory missing`() {
        assertTrue(task.commonSchemaFiles.files.isEmpty())
    }

    @Test
    fun `independent from baseSchemaFiles`() {
        val baseDir = File(project.projectDir, "src/main/viaduct/schemabase").apply { mkdirs() }
        val rootDir = createCommonSchemaDir()

        File(baseDir, "base.graphqls").writeText("directive @test on FIELD")
        File(rootDir, "root.graphqls").writeText(
            """
        schema {
            query: CustomQuery
            mutation: CustomMutation
            subscription: CustomSubscription
        }
        type CustomQuery { health: String }
        type CustomMutation { refresh: Boolean }
        type CustomSubscription { events: String }
            """.trimIndent()
        )

        task.baseSchemaFiles.setFrom(project.fileTree(baseDir) { include("**/*.graphqls") })
        task.commonSchemaFiles.setFrom(
            project.fileTree(rootDir) { include("**/*.graphqls") }
        )
        assertEquals(listOf("base.graphqls"), task.baseSchemaFiles.files.map { it.name })
        assertEquals(listOf("root.graphqls"), task.commonSchemaFiles.files.map { it.name })
    }

    private fun createCommonSchemaDir(): File = File(project.projectDir, "src/viaduct/schema").apply { mkdirs() }

    private fun Project.registerViaductTopology(
        applicationProjectPath: String,
        modules: Map<String, String> = emptyMap(),
    ) {
        gradle.sharedServices.registerIfAbsent(
            ViaductTopologyService.NAME,
            ViaductTopologyService::class.java,
        ) {
            parameters.topologyJson.set(
                ViaductTopologyJson.encode(
                    ViaductApplicationMap(
                        applicationTopologies = mapOf(
                            applicationProjectPath to ViaductApplicationTopology(
                                applicationProjectPath = applicationProjectPath,
                                modulePackagePrefix = "com.example.test",
                                modulePackageSuffixes = modules,
                            ),
                        ),
                    ),
                ),
            )
        }
    }
}
