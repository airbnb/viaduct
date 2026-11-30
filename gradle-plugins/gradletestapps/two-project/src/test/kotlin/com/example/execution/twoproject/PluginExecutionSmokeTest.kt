package com.example.execution.twoproject

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.service.BasicViaductFactory
import viaduct.service.SchemaScopeInfo
import viaduct.service.api.ExecutionInput

class PluginExecutionSmokeTest {
    @Test
    fun modulePartitionAndApplicationCentralSchemaAreWiredBidirectionally() {
        val applicationBuildDir = Path.of(System.getProperty("projectBuildDir"))
        val resolverBasesDir = Path.of(System.getProperty("resolverBasesDir"))
        val partitionSchema = applicationBuildDir.resolve(
            "viaduct/centralSchema/viaduct/central-schema/module/resolvers/source/schema.graphqls"
        )
        val resolverBases = resolverBasesDir.resolve(
            "com/example/execution/twoproject/resolvers/resolverbases/QueryResolvers.kt"
        )

        assertTrue(partitionSchema.exists(), "Expected the module partition in the application central schema")
        assertTrue(partitionSchema.readText().contains("greeting: String @resolver"))
        assertTrue(resolverBases.exists(), "Expected resolver bases generated from the application central schema")
    }

    @Test
    fun moduleExtensionContributionIsTransportedToTheApplicationSchema() {
        val applicationBuildDir = Path.of(System.getProperty("projectBuildDir"))
        val contribution = applicationBuildDir.resolve(
            "viaduct/centralSchema/viaduct/central-schema/module/resolvers/generated/com.example.test-schema-contribution/directives/contribution.graphqls"
        )

        assertTrue(
            contribution.readText().contains("directive @fromModuleExtension"),
            "Expected the module-extension contribution in the application central schema",
        )
    }

    @Test
    fun queriesAndMutationsExecuteThroughViaduct() {
        val viaduct = BasicViaductFactory.create()

        val queryResult = viaduct.executeAsync(
            ExecutionInput.create("query { greeting author }")
        ).join()
        assertTrue(queryResult.errors.isEmpty(), "Expected query execution without errors: ${queryResult.errors}")
        assertEquals(
            mapOf(
                "greeting" to "hello from two-project",
                "author" to "gradletestapps",
            ),
            queryResult.getData(),
        )

        val mutationResult = viaduct.executeAsync(
            ExecutionInput.create("""mutation { echo(message: "plugin e2e") }""")
        ).join()
        assertTrue(mutationResult.errors.isEmpty(), "Expected mutation execution without errors: ${mutationResult.errors}")
        assertEquals(mapOf("echo" to "plugin e2e"), mutationResult.getData())
    }

    @Test
    fun declaredScopeDefinitionsAreWrittenForPackaging() {
        val applicationBuildDir = Path.of(System.getProperty("projectBuildDir"))
        val manifest = applicationBuildDir.resolve("viaduct/schemaScoping/viaduct/schema-scoping-manifest/application/generated/viaduct.core/schema-scoping.json")

        assertTrue(manifest.exists(), "Expected the schema scoping manifest to be generated")
        assertEquals(
            """{"schemaScopes":["default"],"scopedSchemas":[{"id":"publicSchema","scopes":["default"]}],""" +
                """"version":"1"}""",
            manifest.readText(),
        )
    }

    @Test
    fun wildcardOnlySchemaServesTheScopedViewTheBuildDeclared() {
        // The schema's only @scope is the ["*"] wildcard, which EngineSchema.scopes() filters out, so
        // without the declared universe reaching runtime this view cannot be built at all.
        val declared = SchemaScopeInfo.fromResources()
        assertEquals(listOf(SchemaScopeInfo.Scoped("publicSchema", setOf("default"))), declared)

        val viaduct = BasicViaductFactory.create(scopedSchemas = declared + SchemaScopeInfo.Base)
        val result = viaduct.executeAsync(
            ExecutionInput.create("query { greeting author }"),
            declared.single().schemaId,
        ).join()

        assertTrue(result.errors.isEmpty(), "Expected query execution without errors: ${result.errors}")
        assertEquals(
            mapOf(
                "greeting" to "hello from two-project",
                "author" to "gradletestapps",
            ),
            result.getData(),
        )
    }

    @Test
    fun invalidFieldProducesValidationError() {
        val viaduct = BasicViaductFactory.create()

        val result = viaduct.executeAsync(
            ExecutionInput.create("query { notAField }")
        ).join()

        assertNull(result.getData())
        assertTrue(result.errors.isNotEmpty(), "Expected validation errors for undefined field")
        assertTrue(result.errors.first().message.contains("notAField"))
    }
}
