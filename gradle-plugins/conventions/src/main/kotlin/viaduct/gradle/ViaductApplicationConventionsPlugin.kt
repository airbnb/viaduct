package viaduct.gradle

import centralSchemaDirectory
import org.gradle.api.NamedDomainObjectProvider
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.file.Directory
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileTree
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.register
import schemaScopingManifestDirectory
import viaduct.apiannotations.InternalApi
import viaduct.apiannotations.StableApi
import viaduct.gradle.ViaductApplicationConventionsPlugin.Companion.BUILTIN_SCHEMA_FILE
import viaduct.gradle.ViaductPluginCommon.validateApplicationProjectPlacement
import viaduct.gradle.task.AssembleCentralSchemaTask
import viaduct.gradle.task.AssembleFinalSchemaTask
import viaduct.gradle.task.GenerateExecutionRegistryResourceIndexTask
import viaduct.gradle.task.GenerateSchemaResourceIndexTask
import viaduct.gradle.task.GenerateSchemaScopingManifestTask
import viaduct.gradle.task.GenerateSchemaSourceLocationsTask
import viaduct.gradle.task.ValidateSchemaExtensionsTask
import viaduct.graphql.schema.SchemaProvenance
import viaduct.scoping.SchemaScopeDefinitions
import viaduct.utils.resources.ViaductResourcePaths

@StableApi
abstract class ViaductApplicationConventionsPlugin : Plugin<Project> {
    override fun apply(project: Project): Unit =
        with(project) {
            val topology = validateApplicationProjectPlacement()
            val modules = setupViaductModulesConfiguration()
            val contributions = setupSchemaContributionsConfiguration(modules)
            val preparedPluginSchema = resourceStaging("prepareViaductPluginSchema", "pluginSchema")
            val pluginSchema = DefaultViaductPluginSchemaContributions(this, preparedPluginSchema)
            val scoping = setupGenerateSchemaScopingManifestTask()
            val scopingFiles = files(scoping.flatMap { it.outputDirectory }).asFileTree.matching { include("**/*.json") }
            configurations.consumable("viaductSchemaScoping") {
                attributes {
                    attribute(ViaductArtifacts.KIND, ViaductArtifacts.SCHEMA_SCOPING)
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
                }
                outgoing.artifact(scoping.flatMap { it.outputDirectory })
            }
            val validationPlugins = configurations.dependencyScope("viaductSchemaValidationPlugins")
            val validationClasspath = configurations.resolvable("viaductSchemaValidationClasspath") {
                extendsFrom(validationPlugins.get())
                attributes {
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
                    attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
                    attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, LibraryElements.JAR))
                }
            }
            val baseSchemaSources = fileTree("src/main/viaduct/schemabase") { include("**/*.graphqls") }
            val commonSchemaSources = fileTree("src/viaduct/schema") { include("**/*.graphqls") }
            val schema = setupAssembleCentralSchemaTask(modules, contributions, preparedPluginSchema, baseSchemaSources, commonSchemaSources)
            val sourceLocations = configurations.resolvable("viaductSchemaSourceLocationsIn") {
                extendsFrom(modules)
                isTransitive = false
                attributes {
                    attribute(ViaductArtifacts.KIND, SCHEMA_SOURCE_LOCATIONS_KIND)
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
                }
            }
            val diagnosticLocations = files(
                sourceLocations.map { configuration ->
                    configuration.incoming.artifactView { isLenient = true }.files
                }
            )
            val localLocations = listOf("schemabase" to baseSchemaSources, "common" to commonSchemaSources).map { (name, sources) ->
                tasks.register<GenerateSchemaSourceLocationsTask>("generateViaduct${name.replaceFirstChar { it.uppercase() }}SourceLocations") {
                    schemaFiles.from(sources)
                    prefixPath.set(SchemaProvenance.applicationSourceDirectory(name))
                    outputFile.set(layout.buildDirectory.file("viaduct/sourceLocations/$name.properties"))
                }.flatMap { it.outputFile }
            }
            diagnosticLocations.from(localLocations)
            configurations.matching { it.name == "viaductSchemaSourceLocations" }.all {
                diagnosticLocations.from(outgoing.artifacts.files)
            }
            schema.configure {
                schemaValidationClasspath.from(validationClasspath)
                schemaSourceLocations.from(diagnosticLocations)
                dependsOn(diagnosticLocations)
            }
            val preparedFinalSchema = resourceStaging("prepareViaductPluginFinalSchema", "pluginFinalSchema")
            val pluginFinalSchema = DefaultViaductResourceContributions(this, preparedFinalSchema, "final-schema-contribution", "plugin", "**/*.graphqls")
            val finalSchema = tasks.register<AssembleFinalSchemaTask>("assembleViaductFinalSchema") {
                centralSchemaDirectory.set(schema.flatMap { it.outputDirectory })
                schemaSourceLocations.from(diagnosticLocations)
                dependsOn(diagnosticLocations)
                pluginSchemaFiles.from(preparedFinalSchema.map { it.destinationDir })
                schemaValidationClasspath.from(validationClasspath)
                scopesFile.from(declaredScopesFile())
                outputDirectory.set(layout.buildDirectory.dir("viaduct/finalSchema"))
            }
            val validation = tasks.register("validateViaductSchema") {
                group = "verification"
                description = "Validate the central and final Viaduct schemas."
                dependsOn(schema, finalSchema)
            }
            tasks.matching { it.name == "check" }.configureEach { dependsOn(validation) }
            setupValidateSchemaExtensionsTask(contributions, preparedPluginSchema, baseSchemaSources, commonSchemaSources)
            setupOutgoingConfigurationForCentralSchema(schema)
            setupIncomingDependenciesFromTopology(topology, modules)
            val manifests = configurations.resolvable("viaductAllModuleManifestsIn") {
                extendsFrom(modules)
                isTransitive = false
                attributes {
                    attribute(ViaductArtifacts.KIND, ViaductArtifacts.MODULE_MANIFEST)
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
                }
            }
            val preparedApplicationManifests = resourceStaging("prepareViaductApplicationManifests", "applicationManifests")
            val applicationManifests = DefaultViaductResourceContributions(
                this,
                preparedApplicationManifests,
                "execution-manifest",
                "application",
                "**/*.json",
                ViaductPluginCommon.manifestJvmArtifactValidator(this),
            )
            extensions.add(
                ViaductApplicationConventions::class.java,
                "viaductApplication",
                DefaultViaductApplicationConventions(
                    pluginSchema = pluginSchema,
                    pluginFinalSchema = pluginFinalSchema,
                    applicationManifests = applicationManifests,
                    schemaValidationPlugins = configurations.named(validationPlugins.name),
                    centralSchemaFiles = files(schema.flatMap { it.outputDirectory }).asFileTree.matching { include("**/*.graphqls") },
                    finalSchemaFiles = files(finalSchema.flatMap { it.outputDirectory }).asFileTree.matching { include("**/*.graphqls") },
                    schemaScopingManifestFiles = scopingFiles,
                    modules = configurations.named(modules.name),
                    modulePackagePrefix = topology.modulePackagePrefix,
                ),
            )
            val registryIndex = setupGenerateExecutionRegistryResourceIndexTask(manifests.get()).also { task ->
                task.configure {
                    applicationClasspath.from(preparedApplicationManifests.map { it.destinationDir })
                    finalSchemaDirectory.set(finalSchema.flatMap { it.outputDirectory })
                    moduleManifestFileNames.set(
                        topology.modulePackageSuffixes.values.associate { suffix ->
                            val moduleLayout = ViaductModulePluginSupport.modulePackageLayout(topology.modulePackagePrefix, suffix)
                            ViaductModulePluginSupport.schemaModuleId(moduleLayout) to "${moduleLayout.fullTenantPackage}.json"
                        }
                    )
                }
            }
            val schemaResourceIndex = setupGenerateSchemaResourceIndexTask(finalSchema.flatMap { it.outputDirectory })
            val schemaResourceFiles = files(
                finalSchema.flatMap { it.outputDirectory }.map {
                    it.asFileTree.matching {
                        include("**/*.graphqls")
                        exclude(ViaductResourcePaths.atStage(BUILTIN_SCHEMA_FILE, "final-schema"))
                    }
                },
                scoping.flatMap { it.outputDirectory },
                schemaResourceIndex.flatMap { it.outputDirectory },
            )
            val schemaResources = setupSchemaResourcesJar(schemaResourceFiles)
            configurations.consumable("viaductSchemaResources") {
                attributes {
                    attribute(ViaductArtifacts.KIND, ViaductArtifacts.SCHEMA_RESOURCES)
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
                }
                outgoing.artifact(schemaResources.flatMap { it.archiveFile })
            }
            ViaductPluginCommon.wireManifestResources(
                this,
                files(
                    schemaResourceFiles,
                    registryIndex.flatMap { it.outputDirectory },
                    preparedApplicationManifests.map { it.destinationDir },
                ),
                "generateViaductApplicationResources",
            )
        }

    companion object {
        const val BUILTIN_SCHEMA_FILE = SchemaProvenance.BUILTIN_SCHEMA_FILE
    }

    private fun Project.setupIncomingDependenciesFromTopology(
        topology: ViaductApplicationTopology,
        viaductModules: Configuration,
    ) {
        topology.modulePackageSuffixes.keys.forEach { modulePath ->
            if (modulePath != path) {
                dependencies.add(
                    viaductModules.name,
                    dependencies.project(mapOf("path" to modulePath)),
                )
            } else {
                configurations.matching { it.name == ViaductPluginCommon.Configs.SCHEMA_PARTITION_OUTGOING }.configureEach {
                    val localPartitions = outgoing.artifacts.files
                    tasks.named("assembleViaductCentralSchema", AssembleCentralSchemaTask::class.java).configure {
                        schemaPartitions.from(localPartitions)
                    }
                }
                configurations.matching { it.name == ViaductPluginCommon.Configs.SCHEMA_CONTRIBUTIONS_OUTGOING }.configureEach {
                    val localContributions = outgoing.artifacts.files
                    tasks.named("assembleViaductCentralSchema", AssembleCentralSchemaTask::class.java).configure {
                        schemaContributionFiles.from(localContributions)
                    }
                }
            }
        }
    }

    private fun Project.setupViaductModulesConfiguration(): Configuration {
        val viaductModules = configurations.create(ViaductPluginCommon.Configs.VIADUCT_MODULES).apply {
            description = "Dependency bucket for Viaduct module projects used by this application."
            isCanBeConsumed = false
            isCanBeResolved = false
        }

        pluginManager.withPlugin("java") {
            configurations.named("runtimeOnly").configure {
                extendsFrom(viaductModules)
            }
        }

        return viaductModules
    }

    private fun Project.setupValidateSchemaExtensionsTask(
        schemaContributions: Configuration,
        pluginSchema: TaskProvider<Sync>,
        baseSchemaSources: FileTree,
        commonSchemaSources: FileTree,
    ) {
        tasks.register<ValidateSchemaExtensionsTask>("validateViaductSchemaExtensions") {
            pluginSchemaFiles.from(pluginSchema.map { it.destinationDir })
            baseSchemaFiles.setFrom(baseSchemaSources)
            commonSchemaFiles.setFrom(commonSchemaSources)
            schemaContributionFiles.setFrom(schemaContributions.incoming.artifactView {}.files)
        }
    }

    private fun Project.setupSchemaContributionsConfiguration(viaductModules: Configuration): Configuration =
        configurations.create(ViaductPluginCommon.Configs.ALL_SCHEMA_CONTRIBUTIONS_INCOMING).apply {
            description = "Schema definitions contributed by Viaduct module-extension plugins."
            isTransitive = false
            isCanBeConsumed = false
            isCanBeResolved = true
            isCanBeDeclared = false
            extendsFrom(viaductModules)
            attributes {
                attribute(
                    ViaductPluginCommon.VIADUCT_KIND,
                    ViaductPluginCommon.Kind.SCHEMA_BASE_CONTRIBUTION,
                )
                attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
            }
        }

    private fun Project.setupGenerateSchemaResourceIndexTask(finalSchema: Provider<Directory>): TaskProvider<GenerateSchemaResourceIndexTask> =
        tasks.register<GenerateSchemaResourceIndexTask>("generateViaductSchemaResourceIndex") {
            centralSchemaDirectory.set(finalSchema)
            outputDirectory.set(layout.buildDirectory.dir("generated-resources/viaduct-schema-index"))
        }

    private fun Project.setupGenerateExecutionRegistryResourceIndexTask(moduleManifests: Configuration): TaskProvider<GenerateExecutionRegistryResourceIndexTask> {
        val task = tasks.register<GenerateExecutionRegistryResourceIndexTask>("generateViaductExecutionRegistryResourceIndex") {
            moduleClasspath.from(moduleManifests)
            outputDirectory.set(layout.buildDirectory.dir("generated-resources/viaduct-execution-registry-index"))
        }
        configurations.matching { it.name == "viaductModuleManifests" }.all {
            val localManifests = outgoing.artifacts.files
            task.configure { moduleClasspath.from(localManifests) }
        }
        return task
    }

    private fun Project.resourceStaging(
        name: String,
        directory: String
    ): TaskProvider<Sync> =
        tasks.register<Sync>(name) {
            into(layout.buildDirectory.dir("viaduct/$directory"))
            includeEmptyDirs = false
            duplicatesStrategy = DuplicatesStrategy.FAIL
            ViaductPluginCommon.validateResourcePaths(this)
        }

    @OptIn(InternalApi::class)
    private fun Project.setupAssembleCentralSchemaTask(
        viaductModules: Configuration,
        schemaContributions: Configuration,
        pluginSchema: TaskProvider<Sync>,
        baseSchemaSources: FileTree,
        commonSchemaSources: FileTree,
    ): TaskProvider<AssembleCentralSchemaTask> {
        val allPartitions = configurations.create(ViaductPluginCommon.Configs.ALL_SCHEMA_PARTITIONS_INCOMING).apply {
            description = "Resolvable configuration for schema partitions contributed by declared Viaduct modules."
            isCanBeConsumed = false
            isCanBeResolved = true
            isCanBeDeclared = false
            isTransitive = false
            extendsFrom(viaductModules)
            attributes {
                attribute(ViaductArtifacts.KIND, ViaductArtifacts.SCHEMA_PARTITION)
                attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
            }
        }

        val assembleCentralSchemaTask = tasks.register<AssembleCentralSchemaTask>("assembleViaductCentralSchema") {
            pluginSchemaFiles.from(pluginSchema.map { it.destinationDir })
            schemaPartitions.setFrom(allPartitions.incoming.artifactView {}.files)
            schemaContributionFiles.setFrom(schemaContributions.incoming.artifactView {}.files)

            baseSchemaFiles.setFrom(baseSchemaSources)
            commonSchemaFiles.setFrom(commonSchemaSources)

            outputDirectory.set(centralSchemaDirectory())

            scopesFile.setFrom(declaredScopesFile())
        }

        return assembleCentralSchemaTask
    }

    @OptIn(InternalApi::class)
    private fun Project.setupGenerateSchemaScopingManifestTask(): TaskProvider<GenerateSchemaScopingManifestTask> =
        tasks.register<GenerateSchemaScopingManifestTask>("generateViaductSchemaScopingManifest") {
            outputDirectory.set(schemaScopingManifestDirectory())

            scopesFile.setFrom(declaredScopesFile())
        }

    @OptIn(InternalApi::class)
    private fun Project.declaredScopesFile() =
        fileTree(ViaductScopesYaml.SOURCE_DIRECTORY) {
            include(SchemaScopeDefinitions.SOURCE_FILE_NAME)
        }

    private fun Project.setupSchemaResourcesJar(resources: FileCollection): TaskProvider<Jar> =
        tasks.register<Jar>("generateViaductSchemaResources") {
            description = "Package the application schema, resource index, and scope definitions."
            archiveBaseName.set("viaduct-schema")
            includeEmptyDirs = false

            from(resources) { into("META-INF") }
        }

    private fun Project.setupOutgoingConfigurationForCentralSchema(assembleCentralSchemaTask: TaskProvider<AssembleCentralSchemaTask>) {
        configurations.create(ViaductPluginCommon.Configs.CENTRAL_SCHEMA_OUTGOING).apply {
            description = "Central schema retaining artifact-relative schema provenance paths."
            isCanBeConsumed = true
            isCanBeDeclared = false
            isCanBeResolved = false
            attributes {
                attribute(ViaductArtifacts.KIND, ViaductArtifacts.CENTRAL_SCHEMA)
                attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
            }
            outgoing.artifact(assembleCentralSchemaTask)
        }
    }
}

internal data class DefaultViaductApplicationConventions(
    override val pluginSchema: ViaductPluginSchemaContributions,
    override val pluginFinalSchema: ViaductResourceContributions,
    override val applicationManifests: ViaductResourceContributions,
    override val schemaValidationPlugins: NamedDomainObjectProvider<Configuration>,
    override val centralSchemaFiles: FileTree,
    override val finalSchemaFiles: FileTree,
    override val schemaScopingManifestFiles: FileCollection,
    override val modules: NamedDomainObjectProvider<Configuration>,
    override val modulePackagePrefix: String,
) : ViaductApplicationConventions
