package viaduct.gradle

import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.ViaductResourceIndexes
import viaduct.gradle.task.GenerateExecutionRegistryResourceIndexTask
import viaduct.utils.resources.ViaductResourcePaths

class ExecutionManifestValidationTest {
    @TempDir
    lateinit var directory: File
    private lateinit var task: GenerateExecutionRegistryResourceIndexTask
    private val json = jacksonObjectMapper()

    @BeforeEach
    fun configureIndexing() {
        val project = ProjectBuilder.builder().withProjectDir(directory).build()
        task = project.tasks.register("index", GenerateExecutionRegistryResourceIndexTask::class.java).get()
        task.moduleClasspath.from(directory.resolve("modules"))
        task.applicationClasspath.from(directory.resolve("applications"))
        task.moduleManifestFileNames.set(mapOf("catalog" to "dev.example.catalog.json", "other" to "dev.example.other.json"))
        task.finalSchemaDirectory.set(directory.resolve("schema"))
        task.outputDirectory.set(directory.resolve("index"))
        write(
            "schema/viaduct/final-schema/module/catalog/source/schema.graphqls",
            "type Query { greeting: String generated: String }\ntype CatalogItem { id: ID }\n"
        )
        write(
            "schema/viaduct/final-schema/module/other/source/schema.graphqls",
            "extend type Query { other: String }\ntype OtherItem { id: ID }\n"
        )
        write(
            "schema/viaduct/final-schema/plugin/dev.example.app/generated/dev.example.app/field/schema.graphqls",
            "extend type Query { application: String }\n"
        )
        write(
            "schema/viaduct/final-schema/application/source/common/schema.graphqls",
            "extend type Query { applicationSource: String }\n"
        )
        write(
            "schema/viaduct/final-schema/plugin/viaduct.core/generated/viaduct.core/BUILTIN_SCHEMA.graphqls",
            "extend type Query { node: String }\n"
        )
    }

    @Test
    fun primarySupplementalAndApplicationManifestsRetainDistinctIdentitiesAndOwners() {
        manifest(
            "module",
            "catalog",
            "com.airbnb.viaduct.module-gradle-plugin",
            "primary",
            mapOf("version" to "1", "apiName" to "kotlin", "injectionStrategy" to "SE_DEFINED", "fields" to listOf(field("greeting")))
        )
        manifest(
            "module",
            "catalog",
            "dev.example.supplement_plugin",
            "supplement",
            mapOf("fields" to listOf(field("generated")))
        )
        manifest(
            "application",
            "viaduct.application",
            "dev.example.app",
            "app",
            mapOf("fields" to listOf(field("application"), field("applicationSource")))
        )
        task.generate()
        val index = task.outputDirectory.file(ViaductResourcePaths.fromArchive(ViaductResourceIndexes.EXECUTION_REGISTRY)).get().asFile.readLines()
        assertEquals(3, index.size)
        assertEquals(index.sorted(), index)
    }

    @Test
    fun standaloneIndexingDoesNotRequireAFinalSchema() {
        manifest("module", "catalog", "dev.example.fixture", "resolvers", mapOf("fields" to listOf(field("greeting"))))
        write("settings.gradle.kts", "rootProject.name = \"standalone-index\"")
        write(
            "build.gradle.kts",
            """
            import viaduct.gradle.task.GenerateExecutionRegistryResourceIndexTask

            plugins { id("com.airbnb.viaduct.kotlinapi") apply false }

            tasks.register<GenerateExecutionRegistryResourceIndexTask>("standaloneIndex") {
                moduleClasspath.from(layout.projectDirectory.dir("modules"))
                outputDirectory.set(layout.buildDirectory.dir("index"))
            }
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(directory)
            .withPluginClasspath(System.getProperty("java.class.path").split(File.pathSeparator).map(::File))
            .withArguments("standaloneIndex", "--max-workers=2", "--configuration-cache", "--configuration-cache-problems=fail")
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":standaloneIndex")?.outcome)
        val index = directory.resolve("build/index/${ViaductResourcePaths.fromArchive(ViaductResourceIndexes.EXECUTION_REGISTRY)}")
        assertEquals(
            listOf("META-INF/viaduct/execution-manifest/module/catalog/generated/dev.example.fixture/resolvers/dev.example.catalog.json"),
            index.readLines(),
        )
    }

    @ParameterizedTest
    @CsvSource(
        "dev.example.fixture,dev.example.fixture:dev.example.fixture.gradle.plugin",
        "dev.example.my_plugin,dev.example.my_plugin:dev.example.my_plugin.gradle.plugin",
        "com.airbnb.viaduct.module-gradle-plugin,kotlin",
        "com.airbnb.viaduct.module-java-gradle-plugin,java",
    )
    fun publicManifestApiNamesMatchTheirProducerIdentity(
        producer: String,
        apiName: String
    ) {
        assertEquals(apiName, ViaductExecutionManifests.apiName(producer))
        ExecutionRegistryConfigFile.requireValidApiName(ViaductExecutionManifests.apiName(producer))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "dev/example", "viaduct.core", "VIADUCT.core", "dev..example", ".dev.example"])
    fun invalidOrReservedManifestProducersAreRejected(producer: String) {
        assertThrows<IllegalArgumentException> { ViaductExecutionManifests.apiName(producer) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["module", "application"])
    fun repeatedManifestsForOneProducerAndOwnerExplainHowToCombineEntries(scope: String) {
        val owner = if (scope == "module") "catalog" else "viaduct.application"
        listOf("first", "second").forEach { name -> manifest(scope, owner, "dev.example.fixture", name) }

        val failure = assertThrows<IllegalArgumentException> { task.generate() }

        assertTrue(failure.message.orEmpty().contains("Each producer may contribute only one manifest per module or application owner"))
        assertTrue(failure.message.orEmpty().contains("Combine its resolver entries into one manifest"))
        assertTrue(failure.message.orEmpty().contains("$owner"))
        assertTrue(failure.message.orEmpty().contains("dev.example.fixture"))
        assertTrue(failure.message.orEmpty().contains("first/"))
        assertTrue(failure.message.orEmpty().contains("second/"))
    }

    @Test
    fun moduleManifestFilenamesMustMatchTheDeclaredTenantPackage() {
        manifest("module", "catalog", "dev.example.fixture", "resolvers", filename = "fixture.json")

        val failure = assertThrows<IllegalArgumentException> { task.generate() }

        assertTrue(failure.message.orEmpty().contains("must be named 'dev.example.catalog.json'"), failure.message)
        assertTrue(failure.message.orEmpty().contains("resolvers/fixture.json"), failure.message)
    }

    @ParameterizedTest
    @CsvSource(
        "catalog,dev.example.catalog,catalog",
        "shop.catalog,dev.example.shop.catalog,shop/catalog",
        "dev.example,dev.example,dev/example",
    )
    fun moduleOwnersAndFilenamesAgreeForSimpleCompoundAndEmptySuffixes(
        moduleId: String,
        tenantPackage: String,
        owner: String
    ) {
        task.moduleManifestFileNames.set(mapOf(moduleId to "$tenantPackage.json"))
        task.finalSchemaDirectory.set(directory.resolve("canonical-schema"))
        write("canonical-schema/viaduct/final-schema/module/$moduleId/source/schema.graphqls", "type Query { greeting: String }\n")
        manifest(
            "module",
            moduleId,
            "dev.example.fixture",
            "resolvers",
            mapOf("tenantName" to owner, "fields" to listOf(field("greeting"))),
            filename = "$tenantPackage.json",
        )

        task.generate()

        val index = task.outputDirectory.file(ViaductResourcePaths.fromArchive(ViaductResourceIndexes.EXECUTION_REGISTRY)).get().asFile
        assertTrue(index.readText().contains("module/$moduleId/generated/dev.example.fixture/resolvers/$tenantPackage.json"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "reserved-owner",
            "owner-mismatch",
            "producer-mismatch",
            "reserved-producer",
            "invalid-producer",
            "unknown-coordinate",
            "cross-owner",
            "unsupported-version",
            "invalid-bootstrap",
            "application-origin",
        ]
    )
    fun invalidModuleDeclarationsFailWithAnActionableDiagnostic(case: String) {
        val overrides: Map<String, Any> = when (case) {
            "reserved-owner" -> mapOf("tenantName" to "viaduct.application")
            "owner-mismatch" -> mapOf("tenantName" to "other")
            "producer-mismatch" -> mapOf("apiName" to "kotlin")
            "unknown-coordinate" -> mapOf("fields" to listOf(field("missing")))
            "cross-owner" -> mapOf("fields" to listOf(field("other")))
            "unsupported-version" -> mapOf("version" to "99", "injectionStrategy" to "SE_DEFINED")
            "invalid-bootstrap" -> mapOf("bootstrapClass" to "example.Bootstrap")
            else -> emptyMap()
        }
        val producer = when (case) {
            "reserved-producer" -> "viaduct.core"
            "invalid-producer" -> "dev..example"
            else -> "dev.example.fixture"
        }
        val origin = if (case == "application-origin") "applications" else "modules"
        manifest("module", "catalog", producer, "invalid", overrides, origin)
        val exception = if (case == "invalid-bootstrap") {
            assertThrows<JsonMappingException> { task.generate() }
        } else {
            assertThrows<IllegalArgumentException> { task.generate() }
        }
        val expected = when (case) {
            "reserved-owner" -> "uses reserved application owner"
            "owner-mismatch" -> "but its owner is 'catalog'"
            "producer-mismatch" -> "but producer 'dev.example.fixture' requires"
            "reserved-producer" -> "reserved producer"
            "invalid-producer" -> "Execution registry manifest 'META-INF/"
            "application-origin" -> "must have generated application origin"
            "unknown-coordinate" -> "no defining schema contribution"
            "cross-owner" -> "owned by 'other'"
            "unsupported-version" -> "version '99' is not supported"
            else -> "NONE requires bootstrapClass"
        }
        assertTrue(exception.message.orEmpty().contains(expected), exception.message)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun duplicateResolverCoordinatesAreRejectedAcrossDistinctProducerIdentities(withFinalSchema: Boolean) {
        if (!withFinalSchema) task.finalSchemaDirectory.unset()
        listOf("dev.example.first", "dev.example.second").forEach { producer ->
            manifest("module", "catalog", producer, "resolver", mapOf("fields" to listOf(field("greeting"))))
        }
        val failure = assertThrows<IllegalArgumentException> { task.generate() }
        assertTrue(failure.message.orEmpty().contains("Duplicate execution registry resolver coordinates"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["injection", "first-party-producer", "module-origin", "cross-owner", "framework-owner"])
    fun applicationDeclarationsEnforceApplicationOwnershipAndDirectInjection(case: String) {
        val overrides = when (case) {
            "injection" -> mapOf("injectionStrategy" to "SE_DEFINED")
            "cross-owner" -> mapOf("fields" to listOf(field("greeting")))
            "framework-owner" -> mapOf("fields" to listOf(field("node")))
            else -> emptyMap<String, Any>()
        }
        val producer = if (case == "first-party-producer") "com.airbnb.viaduct.module-gradle-plugin" else "dev.example.app"
        val origin = if (case == "module-origin") "modules" else "applications"
        manifest("application", "viaduct.application", producer, "app", overrides, origin)
        val failure = assertThrows<IllegalArgumentException> { task.generate() }
        val expected = when (case) {
            "injection" -> "requires injectionStrategy NONE"
            "first-party-producer" -> "reserved tenant API producer"
            "module-origin" -> "must have generated module origin"
            "framework-owner" -> "owned by 'viaduct.core'"
            else -> "owned by 'catalog'"
        }
        assertTrue(failure.message.orEmpty().contains(expected), failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["CatalogItem", "OtherItem", "MissingItem"])
    fun nodeRegistrationsUseTheDefiningTypeOwner(type: String) {
        val node = mapOf(
            "typeName" to type,
            "isBatching" to false,
            "isSelective" to false,
            "attribution" to "fixture",
            "tenantAPIData" to emptyMap<String, Any>(),
        )
        manifest("module", "catalog", "dev.example.nodes", "nodes", mapOf("nodes" to listOf(node)))
        if (type == "CatalogItem") {
            task.generate()
            assertTrue(task.outputDirectory.get().asFile.walkTopDown().any { it.extension == "index" })
        } else {
            val failure = assertThrows<IllegalArgumentException> { task.generate() }
            val expected = if (type == "OtherItem") "owned by 'other'" else "no defining schema contribution"
            assertTrue(failure.message.orEmpty().contains(expected), failure.message)
        }
    }

    private fun field(name: String) =
        mapOf(
            "typeName" to "Query",
            "fieldName" to name,
            "isBatching" to false,
            "isSelective" to false,
            "attribution" to "fixture",
            "tenantAPIData" to emptyMap<String, Any>(),
        )

    private fun manifest(
        scope: String,
        owner: String,
        producer: String,
        name: String,
        overrides: Map<String, Any> = emptyMap(),
        origin: String = if (scope == "module") "modules" else "applications",
        filename: String = if (scope == "module") "dev.example.$owner.json" else "fixture.json",
    ) {
        val path = if (scope == "module") "module/$owner" else "application"
        val config = mapOf(
            "version" to "2",
            "tenantName" to owner,
            "apiName" to "$producer:$producer.gradle.plugin",
            "executorFactory" to "example.Factory",
            "injectionStrategy" to "NONE",
        ) + overrides
        write("$origin/viaduct/execution-manifest/$path/generated/$producer/$name/$filename", json.writeValueAsString(config))
    }

    private fun write(
        path: String,
        content: String
    ) {
        directory.resolve(path).apply {
            parentFile.mkdirs()
            writeText(content)
        }
    }
}
