package example.persistence

import java.net.JarURLConnection
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.InjectionStrategy
import viaduct.service.BasicViaductFactory
import viaduct.service.api.ExecutionInput

class PersistenceTest {
    @Test
    fun primaryAndSupplementalResolversExecuteTogether() {
        val result = BasicViaductFactory.create().executeAsync(
            ExecutionInput.create("query { catalogGreeting persistedRecord }")
        ).join()
        assertTrue(result.errors.isEmpty(), result.errors.toString())
        assertEquals(
            mapOf("catalogGreeting" to "catalog tenant", "persistedRecord" to "CatalogItem in catalog"),
            result.getData(),
        )
    }

    @Test
    fun onlyParticipatingModulesContributeAndTheirCodeShipsWithTheirManifests() {
        val modelFile = Path.of(System.getProperty("fixturePersistenceModel"))
        assertEquals(listOf("example.persistence.catalog|CatalogItem|catalog"), Files.readAllLines(modelFile))
        val root = "META-INF/viaduct/execution-manifest/module"
        val name = "example.persistence.catalog.json"
        val primary = manifest("$root/catalog/generated/com.airbnb.viaduct.module-gradle-plugin/resolvers/$name")
        val persistencePath = "$root/catalog/generated/dev.example.persistence/resolvers/$name"
        val persistence = manifest(persistencePath)
        assertEquals(InjectionStrategy.SE_DEFINED, primary.injectionStrategy)
        assertEquals(InjectionStrategy.NONE, persistence.injectionStrategy)
        assertEquals(primary.tenantName, persistence.tenantName)
        assertEquals("dev.example.persistence:dev.example.persistence.gradle.plugin", persistence.apiName)

        val source = onlyResource(persistencePath).openConnection() as JarURLConnection
        val factory = onlyResource(persistence.executorFactory.replace('.', '/') + ".class").openConnection() as JarURLConnection
        assertEquals(source.jarFileURL, factory.jarFileURL)
    }

    private fun manifest(path: String) = onlyResource(path).openStream().use { ExecutionRegistryConfigFile.parse(it) }

    private fun onlyResource(path: String) =
        javaClass.classLoader.getResources(path).toList().also {
            assertEquals(1, it.size, path)
        }.single()
}
