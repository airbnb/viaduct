package viaduct.gradle

import org.gradle.api.NamedDomainObjectProvider
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileTree
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.Provider
import viaduct.apiannotations.StableApi
import viaduct.gradle.ViaductPluginCommon.validateApplicationProjectPlacement
import viaduct.gradle.ViaductPluginCommon.validateModuleProjectPlacement

@StableApi
object ViaductArtifacts {
    val KIND: Attribute<String> = Attribute.of("viaduct.kind", String::class.java)
    const val USAGE = "viaduct-contribution"
    const val SCHEMA_PARTITION = "schema-partition"
    const val CENTRAL_SCHEMA = "central-schema"
    const val SCHEMA_SCOPING = "schema-scoping"
    const val SCHEMA_RESOURCES = "schema-resources"
    const val MODULE_MANIFEST = "module-manifest"
}

@StableApi
interface ViaductModuleConventions {
    val application: NamedDomainObjectProvider<Configuration>

    /** Local SDL roots and filters shared with partition preparation; generated contributions are separate. */
    val schemaSources: SourceDirectorySet

    /** Validated central SDL with artifact-relative provenance paths and producer dependencies. */
    val centralSchemaFiles: FileTree

    /** Zero or one scoping manifest, available before schema assembly and compilation. */
    val schemaScopingManifestFiles: FileCollection
    val moduleManifests: ViaductResourceContributions
    val layout: ViaductModulePackageLayout
}

@StableApi
interface ViaductApplicationConventions {
    val pluginSchema: ViaductPluginSchemaContributions
    val pluginFinalSchema: ViaductResourceContributions
    val applicationManifests: ViaductResourceContributions
    val schemaValidationPlugins: NamedDomainObjectProvider<Configuration>
    val centralSchemaFiles: FileTree

    /** Validated final SDL, including registered final-schema additions. */
    val finalSchemaFiles: FileTree

    /** Zero or one scoping manifest, independently produced from scopes.yaml. */
    val schemaScopingManifestFiles: FileCollection
    val modules: NamedDomainObjectProvider<Configuration>
    val modulePackagePrefix: String
}

/** Checks the conventions' preconditions before returning the extension. */
@StableApi
fun Project.viaductModuleConventions(): ViaductModuleConventions {
    validateModuleProjectPlacement()
    return checkNotNull(extensions.findByType(ViaductModuleConventions::class.java)) {
        "Viaduct module conventions are not applied to project $path."
    }
}

/** Checks the conventions' preconditions before returning the extension. */
@StableApi
fun Project.viaductApplicationConventions(): ViaductApplicationConventions {
    validateApplicationProjectPlacement()
    return checkNotNull(extensions.findByType(ViaductApplicationConventions::class.java)) {
        "Viaduct application conventions are not applied to project $path."
    }
}

@StableApi
interface ViaductResourceContributions {
    /** Declares a unique producer/name pair; only [ViaductResourceContribution.from] connects its output. */
    fun create(
        pluginId: String,
        name: String
    ): ViaductResourceContribution
}

@StableApi
interface ViaductSchemaContributions : ViaductResourceContributions

@StableApi
interface ViaductPluginSchemaContributions : ViaductResourceContributions {
    /**
     * Declares source-origin SDL supplied by a plugin.
     * The producer/name pair must be unique across [bundled] and [create].
     */
    fun bundled(
        pluginId: String,
        name: String
    ): ViaductResourceContribution
}

@StableApi
interface ViaductResourceContribution {
    /** Exclusive output leaf for a producer task; write paths relative to this directory. */
    val outputDirectory: Provider<Directory>

    /**
     * Adds inputs while preserving producer dependencies and directory-relative paths.
     * Individual files keep only their filename. Repeated calls add inputs to the same contribution.
     */
    fun from(files: FileCollection)
}
