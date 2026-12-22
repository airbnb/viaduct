package viaduct.gradle

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import org.gradle.api.Project
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.bundling.Jar
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class ViaductResourceContributionsTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `all registries derive canonical paths and keep their real producers`() {
        val project = project()
        val cases = listOf(
            Triple("moduleSchema", "schema", "module/catalog"),
            Triple("pluginSchema", "schema", "plugin"),
            Triple("finalSchema", "final-schema-contribution", "plugin"),
            Triple("moduleManifest", "execution-manifest", "module/catalog"),
            Triple("applicationManifest", "execution-manifest", "application"),
        )
        cases.forEach { (name, category, owner) ->
            val stage = staging(project, name)
            val registry = when (name) {
                "moduleSchema" -> DefaultViaductSchemaContributions(project, stage, "catalog")
                "pluginSchema" -> DefaultViaductPluginSchemaContributions(project, stage)
                else -> DefaultViaductResourceContributions(project, stage, category, owner, "**/*")
            }
            val contribution = registry.create("dev.example.generator", "first")
            val other = registry.create("dev.example.generator", "second")
            assertNotEquals(contribution.outputDirectory.get(), other.outputDirectory.get())
            assertTrue(stage.get().taskDependencies.getDependencies(stage.get()).isEmpty())
            val producer = project.tasks.register("${name}Producer", Sync::class.java) { into(contribution.outputDirectory) }
            contribution.from(project.files(producer.map { it.destinationDir }))

            assertEquals(setOf(producer.get()), stage.get().taskDependencies.getDependencies(stage.get()))
            val scope = if (owner == "plugin") "plugin/dev.example.generator" else owner
            assertTrue(contribution.outputDirectory.get().asFile.invariantSeparatorsPath.endsWith("viaduct/$category/$scope/generated/dev.example.generator/first"))
        }
    }

    @Test
    fun `duplicate portable declarations fail across source and generated origins`() {
        val project = project()
        val registry = DefaultViaductPluginSchemaContributions(project, staging(project, "stage"))
        registry.bundled("dev.example.plugin", "schema")
        assertThrows(IllegalArgumentException::class.java) { registry.create("dev.example.plugin", "schema") }
        assertThrows(IllegalArgumentException::class.java) { registry.bundled("DEV.example.plugin", "SCHEMA") }
        listOf("", ".", "..", "CON", "a/b", "trailing.").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { registry.create(invalid, "valid") }
            assertThrows(IllegalArgumentException::class.java) { registry.create("dev.example.valid", invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { registry.create("VIADUCT.core", "schema") }
    }

    @Test
    fun `typed application extension has producer backed readers and no forwarding views`() {
        val project = project()
        topology(project)
        project.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)
        project.pluginManager.apply(ViaductModuleConventionsPlugin::class.java)
        val application = project.extensions.getByType(ViaductApplicationConventions::class.java)
        val module = project.extensions.getByType(ViaductModuleConventions::class.java)
        assertSame(application, project.extensions.getByName("viaductApplication"))
        assertEquals(null, project.extensions.findByName("viaductMetamodule"))
        assertEquals(null, project.extensions.findByName("viaductApplicationOutputs"))
        assertEquals(setOf(project.tasks.getByName("assembleViaductCentralSchema")), application.centralSchemaFiles.buildDependencies.getDependencies(null))
        assertEquals(setOf(project.tasks.getByName("assembleViaductFinalSchema")), application.finalSchemaFiles.buildDependencies.getDependencies(null))
        assertEquals(setOf(project.tasks.getByName("generateViaductSchemaScopingManifest")), application.schemaScopingManifestFiles.buildDependencies.getDependencies(null))
        val preparation = project.tasks.getByName("prepareViaductSchemaScopingManifest")
        assertEquals(setOf(preparation), module.schemaScopingManifestFiles.buildDependencies.getDependencies(null))
        assertEquals(setOf(project.tasks.getByName("generateViaductSchemaScopingManifest")), preparation.taskDependencies.getDependencies(preparation))
        val index = project.tasks.getByName("generateViaductExecutionRegistryResourceIndex") as viaduct.gradle.task.GenerateExecutionRegistryResourceIndexTask
        val finalSchema = project.tasks.getByName("assembleViaductFinalSchema") as viaduct.gradle.task.AssembleFinalSchemaTask
        assertEquals(finalSchema.outputDirectory.get(), index.finalSchemaDirectory.get())
    }

    @ParameterizedTest
    @CsvSource("catalog,catalog,dev.example.app.catalog.json", "shop.catalog,shop/catalog,dev.example.app.shop.catalog.json", "'',dev/example/app,dev.example.app.json")
    fun `manifest owners share canonical module identity including empty suffixes`(
        suffix: String,
        owner: String,
        filename: String
    ) {
        val project = project()
        topology(project, suffix)
        project.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)
        project.pluginManager.apply(ViaductModuleConventionsPlugin::class.java)
        val module = project.extensions.getByType(ViaductModuleConventions::class.java)

        assertEquals(owner, ViaductExecutionManifests.moduleOwner(module.layout))
        val index = project.tasks.getByName("generateViaductExecutionRegistryResourceIndex") as viaduct.gradle.task.GenerateExecutionRegistryResourceIndexTask
        assertEquals(mapOf(owner.replace('/', '.') to filename), index.moduleManifestFileNames.get())
    }

    @Test
    fun `JVM resource wiring is lazy and gives IDE classes builds their producer dependencies`() {
        val project = project()
        topology(project)
        project.pluginManager.apply(ViaductApplicationConventionsPlugin::class.java)
        project.pluginManager.apply(ViaductModuleConventionsPlugin::class.java)
        assertEquals(null, project.tasks.findByName("generateViaductApplicationResources"))
        project.pluginManager.apply("java-library")
        val resources = project.tasks.getByName("generateViaductApplicationResources") as Jar
        val moduleResources = project.tasks.getByName("generateViaductModuleResources") as Jar
        val classes = project.tasks.getByName("classes")
        assertTrue(classes.taskDependencies.getDependencies(classes).containsAll(listOf(resources, moduleResources)))
        val jar = project.tasks.getByName("jar") as Jar
        assertFalse(resources.taskDependencies.getDependencies(resources).contains(jar))
        assertFalse(moduleResources.taskDependencies.getDependencies(moduleResources).contains(jar))
        assertTrue(project.configurations.getByName("runtimeOnly").dependencies.isEmpty())
        assertTrue(project.configurations.getByName("testRuntimeOnly").dependencies.isEmpty())
    }

    @Test
    fun `overlapping contribution paths fail during staging`() {
        writeBuild(
            """
            val contribution = extensions.getByType<viaduct.gradle.ViaductApplicationConventions>()
                .pluginSchema.create("dev.example.fixture", "schema")
            contribution.from(files(fileTree("first"), fileTree("second")))
        """
        )
        write("first/nested/Types.graphqls", "type First { value: String }")
        write("second/nested/types.graphqls", "type Second { value: String }")

        val result = runner("prepareViaductPluginSchema").buildAndFail()

        assertTrue("Conflicting Viaduct resource" in result.output, result.output)
        assertTrue("Types.graphqls" in result.output && "types.graphqls" in result.output)
    }

    @Test
    fun `manifest registration diagnoses missing owner JVM artifact`() {
        writeBuild(
            """
            extensions.getByType<viaduct.gradle.ViaductApplicationConventions>()
                .applicationManifests.create("dev.example.fixture", "manifest").from(files("fixture.json"))
        """
        )

        val result = runner("help").buildAndFail()

        assertTrue("require a main JVM source set and owning JAR" in result.output, result.output)
    }

    @ParameterizedTest
    @ValueSource(strings = ["Application", "Module"])
    fun `manifest registration after evaluation accepts a JVM owner`(role: String) {
        val registry = if (role == "Application") "applicationManifests" else "moduleManifests"
        writeBuild(
            """
            plugins { `java-library` }
            val contribution = extensions.getByType<viaduct.gradle.Viaduct${role}Conventions>()
                .$registry.create("dev.example.fixture", "manifest")
            gradle.projectsEvaluated {
                contribution.from(files("fixture.json"))
            }
            """
        )

        runner("help").build()
    }

    @ParameterizedTest
    @ValueSource(strings = ["Application", "Module"])
    fun `manifest registration after evaluation diagnoses a missing JVM owner`(role: String) {
        val registry = if (role == "Application") "applicationManifests" else "moduleManifests"
        writeBuild(
            """
            val contribution = extensions.getByType<viaduct.gradle.Viaduct${role}Conventions>()
                .$registry.create("dev.example.fixture", "manifest")
            gradle.projectsEvaluated {
                contribution.from(files("fixture.json"))
            }
            """
        )

        val result = runner("help").buildAndFail()

        assertTrue("require a main JVM source set and owning JAR" in result.output, result.output)
        assertFalse("Cannot run Project.afterEvaluate" in result.output, result.output)
    }

    @Test
    fun `manifest registration before evaluation allows a later JVM plugin`() {
        writeBuild(
            """
            extensions.getByType<viaduct.gradle.ViaductApplicationConventions>()
                .applicationManifests.create("dev.example.fixture", "manifest").from(files("fixture.json"))
            apply(plugin = "java-library")
            """
        )

        runner("help").build()
    }

    @Test
    fun `unused manifest registries allow evaluation without a JVM plugin`() {
        writeBuild("")

        runner("help").build()
    }

    @Test
    fun `early scoping reader handles absent valid multiple and malformed manifests`() {
        writeBuild(
            """
            val module = extensions.getByType<viaduct.gradle.ViaductModuleConventions>()
            tasks.register<Sync>("readScopes") {
                from(module.schemaScopingManifestFiles)
                into(layout.buildDirectory.dir("scope-reader"))
            }
        """
        )
        val absent = runner("readScopes").build()
        assertEquals(null, absent.task(":assembleViaductCentralSchema"))
        assertTrue(directory.resolve("build/scope-reader").walkTopDown().none { it.isFile })

        val json = """{"version":"1","schemaScopes":["public"],"scopedSchemas":[{"id":"PUBLIC","scopes":["public"]}]}"""
        write("scoping/viaduct/schema-scoping-manifest/application/generated/viaduct.core/one.json", json)
        directory.resolve("build.gradle.kts").appendText(
            """

            configurations.named("viaductSchemaScoping") { outgoing.artifacts.clear() }
            dependencies.add("viaductSchemaScopingDependencies", files("scoping"))
            """.trimIndent()
        )
        val present = runner("readScopes").build()
        assertEquals(null, present.task(":assembleViaductCentralSchema"))
        assertEquals(json, directory.resolve("build/scope-reader/viaduct/schema-scoping-manifest/application/generated/viaduct.core/one.json").readText())

        write("scoping/viaduct/schema-scoping-manifest/application/generated/viaduct.core/two.json", json)
        assertTrue("Expected at most one schema-scoping manifest" in runner("readScopes").buildAndFail().output)
        directory.resolve("scoping/viaduct/schema-scoping-manifest/application/generated/viaduct.core/two.json").delete()
        write("scoping/viaduct/schema-scoping-manifest/application/generated/viaduct.core/one.json", "{")
        assertTrue("schema-scoping" in runner("readScopes").buildAndFail().output)
    }

    @Test
    fun `Problems for configured local SDL point to the original source`() {
        writeBuild(
            """
            extensions.getByType<viaduct.gradle.ViaductModuleConventions>().schemaSources.setSrcDirs(listOf("custom"))
        """
        )
        val original = write("custom/nested/broken.graphqls", "extend type Query { broken: MissingType }")

        val result = runner("assembleViaductCentralSchema").buildAndFail()

        assertTrue("MissingType" in result.output, result.output)
        assertTrue(original.canonicalFile in schemaProblemLocations(), "Expected original source location in Problems report")
        val schema = directory.resolve("build/viaduct/centralSchema")
        val projectPaths = setOf(directory.absolutePath, directory.canonicalPath)
        assertTrue(schema.walkTopDown().filter { it.isFile }.none { file -> projectPaths.any { it in file.readText() } })
    }

    @Test
    fun `early syntax Problems point to configured developer sources`() {
        writeBuild(
            """
            extensions.getByType<viaduct.gradle.ViaductModuleConventions>().schemaSources.setSrcDirs(listOf("custom"))
        """
        )
        val original = write("custom/nested/broken.graphqls", "\n\nextend type Query { broken: }")

        val result = runner("assembleViaductCentralSchema").buildAndFail()

        assertTrue("Invalid developer SDL" in result.output, result.output)
        assertTrue(original.canonicalFile in schemaProblemLocations(), "Expected original syntax-error location in Problems report")
    }

    @Test
    fun `early declaration conflict Problems retain both original sources`() {
        writeBuild(
            """
            extensions.getByType<viaduct.gradle.ViaductModuleConventions>().schemaSources.setSrcDirs(listOf("custom"))
        """
        )
        val first = write("custom/nested/first.graphqls", "type Shared { value: String }")
        val second = write("custom/nested/second.graphqls", "type Shared { value: Int }")

        val result = runner("assembleViaductCentralSchema").buildAndFail()

        assertTrue("Conflicting GraphQL definition 'Shared'" in result.output, result.output)
        val locations = schemaProblemLocations()
        listOf(first, second).forEach { original ->
            assertTrue(original.canonicalFile in locations, "Expected conflicting source ${original.name} in Problems report")
        }
    }

    @Test
    fun `application Problems point to both original roots`() {
        writeBuild("")
        write("src/main/viaduct/schema/catalog.graphqls", "extend type Query { catalogStatus: String }")
        val base = write("src/main/viaduct/schemabase/nested/base.graphqls", "type Shared { value: String }")
        val common = write("src/viaduct/schema/nested/common.graphqls", "type Shared { value: Int }")

        val result = runner("assembleViaductCentralSchema").buildAndFail()

        assertTrue("Conflicting GraphQL definition 'Shared'" in result.output, result.output)
        val locations = schemaProblemLocations()
        listOf(base, common).forEach { original ->
            assertTrue(original.canonicalFile in locations, "Expected original application source ${original.name}")
        }
    }

    @Test
    fun `central assembly accepts modules without the diagnostic source location variant`() {
        writeBuild("")
        val settings = directory.resolve("settings.gradle.kts")
        settings.writeText(settings.readText().replace("project(\":\"); modulePackageSuffix", "project(\":catalog\"); modulePackageSuffix"))
        write(
            "catalog/build.gradle.kts",
            """
            configurations.named("viaductSchemaSourceLocations") {
                attributes.attribute(viaduct.gradle.ViaductArtifacts.KIND, "unmatched-source-locations")
            }
            """.trimIndent()
        )
        write("catalog/src/main/viaduct/schema/catalog.graphqls", "extend type Query { catalogStatus: String }")

        runner("assembleViaductCentralSchema").build()

        val collected = directory.resolve("build/viaduct/centralSchema/viaduct/central-schema/module/catalog/source/catalog.graphqls")
        assertTrue(collected.readText().contains("catalogStatus: String"))
    }

    private fun schemaProblemLocations(): Set<File> {
        val report = directory.resolve("build/reports/problems/problems-report.html")
        assertTrue(report.isFile, "Expected schema failure to produce a Problems report")
        val data = report.readText().substringAfter("// begin-report-data").substringBefore("// end-report-data")
        return jacksonObjectMapper().readTree(data)["diagnostics"]
            .flatMap { it["locations"] ?: emptyList() }
            .mapNotNull { it["path"]?.asText() }
            .map { File(it).canonicalFile }
            .toSet()
    }

    private fun writeBuild(body: String) {
        write(
            "settings.gradle.kts",
            """
            plugins { id("com.airbnb.viaduct.settings-gradle-plugin") }
            rootProject.name = "contributions"
            includeViaductApplication {
                project(":")
                modulePackagePrefix("dev.example")
                includeModule { project(":"); modulePackageSuffix("catalog") }
            }
            """.trimIndent()
        )
        write("build.gradle.kts", body.trimIndent())
    }

    private fun write(
        path: String,
        text: String
    ): File =
        directory.resolve(path).apply {
            parentFile.mkdirs()
            writeText(text)
        }

    private fun runner(vararg tasks: String) =
        GradleRunner.create()
            .withProjectDir(directory)
            .withPluginClasspath(System.getProperty("java.class.path").split(File.pathSeparator).map(::File))
            .withArguments(*tasks, "--max-workers=2", "--configuration-cache", "--configuration-cache-problems=fail")

    private fun project(): Project = ProjectBuilder.builder().withProjectDir(directory).build()

    private fun staging(
        project: Project,
        name: String
    ) = project.tasks.register(name, Sync::class.java) {
        into(project.layout.buildDirectory.dir(name))
        duplicatesStrategy = DuplicatesStrategy.FAIL
        ViaductPluginCommon.validateResourcePaths(this)
    }

    private fun topology(
        project: Project,
        suffix: String = "catalog"
    ) {
        project.gradle.sharedServices.registerIfAbsent(ViaductTopologyService.NAME, ViaductTopologyService::class.java) {
            parameters.topologyJson.set(ViaductTopologyJson.encode(ViaductApplicationMap(mapOf(":" to ViaductApplicationTopology(":", "dev.example.app", mapOf(":" to suffix))))))
        }
    }
}
