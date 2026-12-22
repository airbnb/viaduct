package example.application

import java.net.JarURLConnection
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.bootstrap.ViaductResourceIndexes
import viaduct.service.SchemaScopeInfo
import viaduct.service.ViaductBuilder
import viaduct.service.api.ExecutionInput

class ApplicationOnlyTest {
    @Test
    fun applicationManifestsExecuteWithoutModulesOrServiceInjection() {
        val service = ViaductBuilder().withScopedSchemas(listOf(SchemaScopeInfo.Base)).build()
        val result = service.executeAsync(
            ExecutionInput.create("query { fixtureStatus { __typename value } fixtureRevision { __typename value } }")
        ).join()
        assertTrue(result.errors.isEmpty(), result.errors.toString())
        assertEquals(
            mapOf(
                "fixtureStatus" to mapOf("__typename" to "FixtureStatus", "value" to "ready"),
                "fixtureRevision" to mapOf("__typename" to "FixtureRevision", "value" to "one"),
            ),
            result.getData(),
        )

        val loader = javaClass.classLoader
        val registry = loader.getResources(ViaductResourceIndexes.EXECUTION_REGISTRY).toList().single()
        val expected = listOf("dev.example.revision", "dev.example.status").map {
            "META-INF/viaduct/execution-manifest/application/generated/$it/resolvers/viaduct.application.json"
        }
        assertEquals(expected, registry.openStream().bufferedReader().use { it.readLines() })
        System.getProperty("fixtureApplicationJar")?.let { jarName ->
            val resolver = requireNotNull(loader.getResource("example/application/ApplicationExecutorFactory.class"))
            for (resource in listOf(resolver, registry) + expected.map { loader.getResources(it).toList().single() }) {
                val jar = resource.openConnection() as JarURLConnection
                assertEquals(jarName, Path.of(jar.jarFileURL.toURI()).fileName.toString())
            }
        }

        val build = Path.of(System.getProperty("fixtureBuildDirectory"))
        val path = "plugin/dev.example.status/generated/dev.example.status/field/field.graphqls"
        assertFalse(build.resolve("viaduct/centralSchema/viaduct/central-schema/$path").toFile().exists())
        val final = loader.getResources("META-INF/viaduct/final-schema/$path").toList().single()
        assertTrue(final.readText().contains("type FixtureStatus"))
        val central = build.resolve("viaduct/centralSchema").toFile().walkTopDown()
            .filter { it.isFile && it.extension == "graphqls" }.joinToString("\n") { it.readText() }
        listOf("FixtureStatus", "FixtureRevision").forEach { type ->
            assertFalse(central.contains(type), central)
            listOf("api", "java").forEach { api ->
                val grt = "viaduct/$api/grts/$type.class"
                assertNull(loader.getResource(grt), grt)
            }
        }
    }
}
