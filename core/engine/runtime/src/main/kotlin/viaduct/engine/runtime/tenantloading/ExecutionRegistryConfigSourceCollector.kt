package viaduct.engine.runtime.tenantloading

import java.io.IOException
import viaduct.bootstrap.ViaductResourceIndexes
import viaduct.engine.api.bootstrap.executionregistry.ModuleConfigSource
import viaduct.service.api.spi.InputStreamSource
import viaduct.utils.resources.ClasspathResourceIndex
import viaduct.utils.resources.ViaductResourceClaims
import viaduct.utils.resources.ViaductResourcePaths
import viaduct.utils.resources.requireResourceUrl

private const val REGISTRY_RESOURCE_PATH = "META-INF/${ViaductResourcePaths.MANIFEST_ROOT}"

object ExecutionRegistryConfigSourceCollector {
    /** Loads indexed configs, filtering only module manifests by [packagePrefix] and rejecting duplicate tenant/API keys. */
    fun fromResources(packagePrefix: String? = null): List<ModuleConfigSource> = fromResources(packagePrefix, discoveryClassLoader())

    fun fromResources(packagePrefixes: Collection<String>): List<ModuleConfigSource> = fromResources(packagePrefixes, discoveryClassLoader())

    fun fromResourcesIfPresent(): List<ModuleConfigSource> = fromResources(null, discoveryClassLoader(), requireIndex = false)

    internal fun fromResources(
        packagePrefix: String?,
        classLoader: ClassLoader,
        requireIndex: Boolean = true,
    ): List<ModuleConfigSource> = collectResources(packagePrefix?.let(::listOf), classLoader, requireIndex)

    internal fun fromResources(
        packagePrefixes: Collection<String>,
        classLoader: ClassLoader,
    ): List<ModuleConfigSource> = collectResources(packagePrefixes, classLoader, requireIndex = true)

    private fun collectResources(
        packagePrefixes: Collection<String>?,
        classLoader: ClassLoader,
        requireIndex: Boolean,
    ): List<ModuleConfigSource> {
        val prefix = "$REGISTRY_RESOURCE_PATH/"
        val index = ClasspathResourceIndex.load(ViaductResourceIndexes.EXECUTION_REGISTRY, classLoader)
        if (index == null) {
            require(!requireIndex) {
                "No Viaduct execution-registry resource index found at '${ViaductResourceIndexes.EXECUTION_REGISTRY}'. " +
                    "Declare the application with includeViaductApplication in settings.gradle.kts and rebuild, or supply module config sources explicitly. " +
                    "Use settings and module language plugins compatible with this runtime. " +
                    "Replace legacy META-INF/viaduct/modules manifests with indexed manifest resources."
            }
            return emptyList()
        }
        val claims = ViaductResourceClaims()
        val paths = index.paths.filter { it.startsWith(prefix) && it.endsWith(".json") }.filter { path ->
            val resourcePath = ViaductResourcePaths.fromArchive(path)
            claims.claim(resourcePath, path)
            resourcePath.startsWith("${ViaductResourcePaths.MANIFEST_ROOT}/application/") ||
                packagePrefixes == null || packagePrefixes.any { packagePrefix ->
                    ViaductResourcePaths.matchesPackage(ViaductResourcePaths.manifestPackage(resourcePath), packagePrefix)
                }
        }
        return fromResourcePaths(paths, classLoader)
    }

    fun fromResourcePaths(paths: Iterable<String>): List<ModuleConfigSource> = fromResourcePaths(paths, discoveryClassLoader())

    private fun discoveryClassLoader(): ClassLoader = Thread.currentThread().contextClassLoader ?: ExecutionRegistryConfigSourceCollector::class.java.classLoader

    internal fun fromResourcePaths(
        paths: Iterable<String>,
        classLoader: ClassLoader,
    ): List<ModuleConfigSource> {
        val sortedPaths = paths.toList().sorted()
        require(sortedPaths.all(String::isNotBlank)) { "Execution registry resource paths must not be blank" }
        require(sortedPaths.distinct().size == sortedPaths.size) { "Execution registry resource paths must be unique" }

        val sources = sortedPaths.map { path ->
            val source = InputStreamSource.fromUrl(classLoader.requireResourceUrl(path))
            // Parser errors can omit the source name, so keep the indexed path in startup diagnostics.
            try {
                ModuleConfigSource.from(source)
            } catch (e: IOException) {
                throw IllegalArgumentException("Could not read execution registry manifest '$path': ${e.message}", e)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid execution registry manifest '$path': ${e.message}", e)
            }
        }
        return ModuleConfigSource.requireUniqueKeys(sources)
    }
}
