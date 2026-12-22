package example

import java.net.JarURLConnection
import java.net.URL
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.InjectionStrategy
import viaduct.bootstrap.ViaductResourceIndexes
import viaduct.service.SchemaScopeInfo
import viaduct.service.ViaductBuilder
import viaduct.service.api.ExecutionInput

class IndependentApiTest {
    private val classLoader = javaClass.classLoader

    @Test
    fun resourcesLoadOnceFromTheirExpectedLocations() {
        val schemaIndex = onlyResource(ViaductResourceIndexes.SCHEMA)
        val manifestIndex = onlyResource(ViaductResourceIndexes.EXECUTION_REGISTRY)
        val path = "META-INF/viaduct/execution-manifest/module/independent/generated/dev.example.greeting_api/resolvers/example.independent.json"
        assertEquals(listOf(path), manifestIndex.openStream().bufferedReader().use { it.readLines() })
        val manifestResource = onlyResource(path)
        val factory = onlyResource("example/independent/GreetingExecutorFactory.class")

        assertEquals(jarFor(schemaIndex), jarFor(manifestIndex))
        val packagedApplication = System.getProperty("fixtureApplicationJar")
        if (packagedApplication == null) {
            assertResourcesOnly(schemaIndex, "-generateViaductApplicationResources.jar")
        } else {
            assertEquals(packagedApplication, jarFor(schemaIndex).fileName.toString())
        }

        if (System.getProperty("fixtureModuleClassDirectories") == "true") {
            assertEquals("file", factory.protocol, factory.toString())
            assertResourcesOnly(manifestResource, "-generateViaductModuleResources.jar")
        } else {
            assertEquals(jarFor(factory), jarFor(manifestResource))
        }

        val manifest = manifestResource.openStream().use { ExecutionRegistryConfigFile.parse(it) }
        assertEquals("independent", manifest.tenantName)
        assertEquals("dev.example.greeting_api:dev.example.greeting_api.gradle.plugin", manifest.apiName)
        assertEquals(InjectionStrategy.NONE, manifest.injectionStrategy)
    }

    @Test
    fun executesWithoutServiceInjector() {
        val service = ViaductBuilder().withScopedSchemas(listOf(SchemaScopeInfo.Base)).build()
        val result = service.executeAsync(
            ExecutionInput.create(
                """
            query {
                named: independentGreeting(name: "Viaduct")
                unnamed: independentGreeting
            }
                """.trimIndent()
            )
        ).join()
        assertTrue(result.errors.isEmpty(), result.errors.toString())
        assertEquals(
            mapOf(
                "named" to "Hello from the independent API, Viaduct!",
                "unnamed" to "Hello from the independent API, world!",
            ),
            result.getData()
        )
    }

    private fun onlyResource(path: String): URL {
        val copies = classLoader.getResources(path).toList()
        assertEquals(1, copies.size, "Expected exactly one $path, found $copies")
        return copies.single()
    }

    private fun jarFor(resource: URL): Path {
        assertEquals("jar", resource.protocol, resource.toString())
        return Path.of((resource.openConnection() as JarURLConnection).jarFileURL.toURI())
    }

    private fun assertResourcesOnly(
        resource: URL,
        nameSuffix: String
    ) {
        assertTrue(jarFor(resource).fileName.toString().endsWith(nameSuffix), resource.toString())
        val connection = resource.openConnection() as JarURLConnection
        connection.useCaches = false
        connection.jarFile.use { jar ->
            assertTrue(jar.entries().asSequence().none { it.name.endsWith(".class") }, jar.name)
        }
    }
}
