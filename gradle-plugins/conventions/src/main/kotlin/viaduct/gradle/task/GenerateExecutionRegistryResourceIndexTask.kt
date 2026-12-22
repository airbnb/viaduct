package viaduct.gradle.task

import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import viaduct.apiannotations.InternalApi
import viaduct.bootstrap.ConfigKey
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.InjectionStrategy
import viaduct.bootstrap.ViaductResourceIndexes
import viaduct.gradle.ViaductExecutionManifests
import viaduct.gradle.ViaductExecutionManifests.APPLICATION_OWNER
import viaduct.graphql.schema.SchemaProvenance
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.schema.graphqljava.extensions.fromTypeDefinitionRegistry
import viaduct.graphql.schema.graphqljava.readTypesFromFiles
import viaduct.utils.resources.ViaductResourceClaims
import viaduct.utils.resources.ViaductResourcePaths

@CacheableTask
@InternalApi
abstract class GenerateExecutionRegistryResourceIndexTask : DefaultTask() {
    @get:Classpath
    abstract val moduleClasspath: ConfigurableFileCollection

    @get:Classpath
    abstract val applicationClasspath: ConfigurableFileCollection

    @get:Input
    abstract val moduleManifestFileNames: MapProperty<String, String>

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val finalSchemaDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    init {
        moduleManifestFileNames.convention(emptyMap())
    }

    @TaskAction
    fun generate() {
        val contributions = moduleClasspath.files.sortedBy(File::getPath).flatMap { registryContributions(it, "module") } +
            applicationClasspath.files.sortedBy(File::getPath).flatMap { registryContributions(it, "application") }
        val claims = ViaductResourceClaims()
        contributions.forEach { claims.claim(ViaductResourcePaths.fromArchive(it.path), it.origin) }
        contributions.forEach(::validateIdentity)
        val duplicateKeys = contributions.groupBy(RegistryContribution::key).filterValues { it.size > 1 }
        require(duplicateKeys.isEmpty()) {
            "Duplicate execution registry config identities. " +
                "Each producer may contribute only one manifest per module or application owner. " +
                "Combine its resolver entries into one manifest:\n" +
                duplicateKeys.entries.sortedBy { it.key.toString() }.joinToString("\n") { (key, entries) ->
                    "  $key from ${entries.map { "${it.path} in ${it.origin}" }.sorted()}"
                }
        }
        validateResolverRegistrations(contributions)
        writeIndex(
            outputDirectory.get().asFile,
            ViaductResourceIndexes.EXECUTION_REGISTRY,
            contributions.map(RegistryContribution::path).sorted(),
        )
    }

    private fun registryContributions(
        artifact: File,
        scope: String
    ): List<RegistryContribution> =
        when {
            artifact.isDirectory -> {
                val legacy = artifact.resolve(LEGACY_REGISTRY_RESOURCE_ROOT)
                    .listFiles { file -> file.isFile && file.extension == "json" }
                    ?.minByOrNull(File::getName)
                if (legacy != null) {
                    rejectLegacyManifest(artifact, "$LEGACY_REGISTRY_RESOURCE_ROOT/${legacy.name}")
                }
                artifact.resolve(REGISTRY_RESOURCE_ROOT).walkTopDown()
                    .filter { it.isFile && it.extension == "json" }
                    .map { file ->
                        val path = file.relativeTo(artifact).invariantSeparatorsPath
                        file.inputStream().use { input -> registryContribution(ViaductResourcePaths.archive(path), artifact.path, scope, input) }
                    }
                    .toList()
            }
            artifact.isFile && artifact.extension == "jar" ->
                ZipFile(artifact).use { zip ->
                    zip.entries().asSequence()
                        .filter { !it.isDirectory && it.name.endsWith(".json") }
                        .filter { entry ->
                            if (entry.name.substringBeforeLast('/') == LEGACY_REGISTRY_RESOURCE_ROOT) {
                                rejectLegacyManifest(artifact, entry.name)
                            }
                            entry.name.startsWith("META-INF/$REGISTRY_RESOURCE_ROOT/")
                        }
                        .map { entry ->
                            zip.getInputStream(entry).use { input ->
                                registryContribution(entry.name, artifact.path, scope, input)
                            }
                        }
                        .toList()
                }
            else -> emptyList()
        }

    private fun rejectLegacyManifest(
        artifact: File,
        path: String
    ): Nothing =
        throw IllegalArgumentException(
            "Legacy Viaduct execution manifest '$path' found in '${artifact.path}'. " +
                "Rebuild the module with a module language plugin that matches the application's Viaduct version."
        )

    private fun registryContribution(
        path: String,
        origin: String,
        scope: String,
        input: InputStream,
    ): RegistryContribution {
        ViaductResourcePaths.fromArchive(path)
        val config = ExecutionRegistryConfigFile.parse(input)
        val tenantName = config.tenantName?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("Execution registry resource '$path' in '$origin' must include a non-blank tenantName")
        val apiName = config.apiName?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("Execution registry resource '$path' in '$origin' must include a non-blank apiName")
        return RegistryContribution(path, origin, scope, ConfigKey(tenantName, apiName), config)
    }

    private fun validateIdentity(contribution: RegistryContribution) {
        val resourcePath = ViaductResourcePaths.fromArchive(contribution.path)
        val provenance = requireNotNull(SchemaProvenance.parse(resourcePath))
        val producer = provenance.generator
        val diagnostic = "Execution registry manifest '${contribution.path}' in '${contribution.origin}'"
        require(provenance.scope == contribution.scope && producer != null) {
            "$diagnostic must have generated ${contribution.scope} origin"
        }
        val owner = provenance.tenantModule ?: APPLICATION_OWNER
        require(contribution.scope == "application" || (provenance.owner != APPLICATION_OWNER && contribution.config.tenantName != APPLICATION_OWNER)) {
            "$diagnostic uses reserved application owner '$APPLICATION_OWNER' in a module"
        }
        require(contribution.config.tenantName == owner) {
            "$diagnostic declares tenantName '${contribution.config.tenantName}' but its owner is '$owner'"
        }
        if (contribution.scope == "module") {
            val expectedName = moduleManifestFileNames.get()[provenance.owner]
            require(expectedName == null || resourcePath.substringAfterLast('/') == expectedName) {
                "$diagnostic must be named '$expectedName' for module '${provenance.owner}'"
            }
        }
        require(producer != ViaductResourcePaths.FRAMEWORK) { "$diagnostic uses reserved producer '$producer'" }
        val apiName = try {
            ViaductExecutionManifests.apiName(producer)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("$diagnostic: ${e.message}", e)
        }
        require(contribution.scope == "module" || producer !in setOf(ViaductResourcePaths.KOTLIN_GENERATOR, ViaductResourcePaths.JAVA_GENERATOR)) {
            "$diagnostic uses a reserved tenant API producer '$producer' for an application manifest"
        }
        require(contribution.config.apiName == apiName) {
            "$diagnostic declares apiName '${contribution.config.apiName}' but producer '$producer' requires '$apiName'"
        }
        require(contribution.scope == "module" || contribution.config.injectionStrategy == InjectionStrategy.NONE) {
            "$diagnostic requires injectionStrategy NONE for application-owned resolvers"
        }
    }

    private fun validateResolverRegistrations(contributions: List<RegistryContribution>) {
        val registrations = contributions.flatMap { contribution ->
            contribution.config.fields.map { ResolverRegistration(it.typeName, it.fieldName, contribution) } +
                contribution.config.nodes.map { ResolverRegistration(it.typeName, null, contribution) }
        }
        if (registrations.isEmpty()) return

        val duplicates = registrations.groupBy(ResolverRegistration::coordinate).filterValues { it.size > 1 }
        require(duplicates.isEmpty()) {
            "Duplicate execution registry resolver coordinates:\n" +
                duplicates.toSortedMap().entries.joinToString("\n") { (coordinate, entries) ->
                    "  $coordinate from ${entries.map { it.contribution.path }.sorted()}"
                }
        }

        val root = finalSchemaDirectory.orNull?.asFile ?: return
        val files = root.walkTopDown().filter { it.isFile && it.extension == "graphqls" }.sortedBy(File::getPath).toList()
        val schema = ViaductSchema.fromTypeDefinitionRegistry(readTypesFromFiles(files, root))
        registrations.forEach { registration ->
            val type = schema.types[registration.type] as? ViaductSchema.OutputRecord
            val location = if (registration.field == null) type?.sourceLocation else type?.field(registration.field)?.sourceLocation
            val provenance = SchemaProvenance.parse(location?.sourceName)
            val contributor = registration.contribution.path
            require(provenance != null) {
                "Execution registry manifest '$contributor' registers '${registration.coordinate}' with no defining schema contribution"
            }
            val owner = when {
                provenance.supplyingPlugin == ViaductResourcePaths.FRAMEWORK -> ViaductResourcePaths.FRAMEWORK
                else -> provenance.tenantModule ?: APPLICATION_OWNER
            }
            require(owner == registration.contribution.config.tenantName) {
                "Execution registry manifest '$contributor' registers '${registration.coordinate}' owned by '$owner' in '${location?.sourceName}'"
            }
        }
    }

    private data class RegistryContribution(
        val path: String,
        val origin: String,
        val scope: String,
        val key: ConfigKey,
        val config: ExecutionRegistryConfigFile,
    )

    private data class ResolverRegistration(val type: String, val field: String?, val contribution: RegistryContribution) {
        val coordinate get() = field?.let { "$type.$it" } ?: type
    }

    private companion object {
        const val LEGACY_REGISTRY_RESOURCE_ROOT = "META-INF/viaduct/modules"
        const val REGISTRY_RESOURCE_ROOT = ViaductResourcePaths.MANIFEST_ROOT
    }
}
