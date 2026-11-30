package viaduct.gradle

import org.gradle.api.NamedDomainObjectProvider
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Usage
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileTree
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.tasks.Sync
import org.gradle.kotlin.dsl.register
import viaduct.apiannotations.StableApi
import viaduct.gradle.ViaductPluginCommon.validateModuleProjectPlacement

@StableApi
class ViaductModuleConventionsPlugin : Plugin<Project> {
    override fun apply(project: Project): Unit =
        with(project) {
            val topology = validateModuleProjectPlacement("Viaduct module conventions")
            val layout = ViaductModulePluginSupport.modulePackageLayout(this, topology)

            ViaductModulePluginSupport.configureDirectModuleDependencyChecks(this, topology)

            val applicationConfiguration =
                ViaductModulePluginSupport.setupViaductApplicationConfiguration(this)
            val schemaSources = objects.sourceDirectorySet("viaductSchema", "Local Viaduct SDL").apply {
                srcDir("src/main/viaduct/schema")
                include("**/*.graphqls")
            }
            val assembleSchemaPartitionTask =
                ViaductModulePluginSupport.setupAssembleSchemaPartitionTask(this, layout, schemaSources)
            ViaductModulePluginSupport.setupOutgoingConfigurationForPartitionSchema(
                this,
                assembleSchemaPartitionTask,
            )
            val centralSchemaConfiguration =
                ViaductModulePluginSupport.setupIncomingConfigurationForCentralSchema(
                    this,
                    applicationConfiguration,
                )
            ViaductModulePluginSupport.wireCentralSchemaToTopologyApplicationProject(
                this,
                topology,
                applicationConfiguration,
            )
            setupSchemaResourcesForTests(topology, applicationConfiguration)
            val sourceLocations = tasks.register<viaduct.gradle.task.GenerateSchemaSourceLocationsTask>("generateViaductSchemaSourceLocations") {
                schemaFiles.from(schemaSources)
                prefixPath.set(layout.schemaPartitionPrefixPath)
                outputFile.set(project.layout.buildDirectory.file("viaduct/sourceLocations/module.properties"))
            }
            configurations.consumable("viaductSchemaSourceLocations") {
                attributes {
                    attribute(ViaductArtifacts.KIND, SCHEMA_SOURCE_LOCATIONS_KIND)
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
                }
                outgoing.artifact(sourceLocations.flatMap { it.outputFile })
            }

            val assembleSchemaContributions = tasks.register<Sync>("assembleViaductSchemaContributions") {
                into(project.layout.buildDirectory.dir("viaduct/schemaContributions"))
                duplicatesStrategy = DuplicatesStrategy.FAIL
                ViaductPluginCommon.validateResourcePaths(this)
            }
            val schemaContributions = DefaultViaductSchemaContributions(this, assembleSchemaContributions, ViaductModulePluginSupport.schemaModuleId(layout))
            extensions.add(SCHEMA_CONTRIBUTIONS_EXTENSION_NAME, schemaContributions)
            configurations.create(ViaductPluginCommon.Configs.SCHEMA_CONTRIBUTIONS_OUTGOING).apply {
                isCanBeConsumed = true
                isCanBeDeclared = false
                isCanBeResolved = false
                attributes {
                    attribute(
                        ViaductPluginCommon.VIADUCT_KIND,
                        ViaductPluginCommon.Kind.SCHEMA_BASE_CONTRIBUTION,
                    )
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
                }
                outgoing.artifact(assembleSchemaContributions)
            }

            ViaductGRTSupport.publishModuleRequirements(this)
            val manifests = configurations.consumable("viaductModuleManifests") {
                attributes {
                    attribute(ViaductArtifacts.KIND, ViaductArtifacts.MODULE_MANIFEST)
                    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
                }
            }
            val preparedManifests = tasks.register<Sync>("prepareViaductModuleManifests") {
                into(project.layout.buildDirectory.dir("viaduct/moduleManifests"))
                includeEmptyDirs = false
                duplicatesStrategy = DuplicatesStrategy.FAIL
                ViaductPluginCommon.validateResourcePaths(this)
            }
            manifests.configure { outgoing.artifact(preparedManifests) }
            val manifestContributions = DefaultViaductResourceContributions(
                this,
                preparedManifests,
                "execution-manifest",
                "module/${ViaductModulePluginSupport.schemaModuleId(layout)}",
                "**/*.json",
                ViaductPluginCommon.manifestJvmArtifactValidator(this),
            )
            ViaductPluginCommon.wireManifestResources(this, preparedManifests.map { it.destinationDir }.let { files(it) })
            val scoping = ViaductPluginCommon.schemaScopingFiles(this, topology, applicationConfiguration)
            extensions.add(
                ViaductModuleConventions::class.java,
                "viaductModule",
                DefaultViaductModuleConventions(
                    application = configurations.named(applicationConfiguration.name),
                    schemaSources = schemaSources,
                    centralSchemaFiles = centralSchemaConfiguration.incoming.artifactView {}.files.asFileTree.matching { include("**/*.graphqls") },
                    schemaScopingManifestFiles = scoping,
                    moduleManifests = manifestContributions,
                    layout = layout,
                ),
            )
        }

    private fun Project.setupSchemaResourcesForTests(
        topology: ViaductApplicationTopology,
        application: Configuration,
    ) {
        if (topology.applicationProjectPath == path) return
        val schemaDependencies = configurations.dependencyScope("viaductSchemaResourceDependencies").get()
        val schemaResources = configurations.resolvable("viaductSchemaResourcesIn") {
            extendsFrom(schemaDependencies)
            isTransitive = false
            extendsFrom(application)
            attributes {
                attribute(ViaductArtifacts.KIND, ViaductArtifacts.SCHEMA_RESOURCES)
                attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, ViaductArtifacts.USAGE))
            }
        }
        configurations.matching {
            it.name == "testRuntimeOnly" || it.name == "testFixturesRuntimeOnly"
        }.configureEach {
            project.dependencies.add(name, files(schemaResources))
        }
    }

    companion object {
        const val SCHEMA_CONTRIBUTIONS_EXTENSION_NAME = "viaductSchemaContributions"
    }
}

internal data class DefaultViaductModuleConventions(
    override val application: NamedDomainObjectProvider<Configuration>,
    override val schemaSources: SourceDirectorySet,
    override val centralSchemaFiles: FileTree,
    override val schemaScopingManifestFiles: FileCollection,
    override val moduleManifests: ViaductResourceContributions,
    override val layout: ViaductModulePackageLayout,
) : ViaductModuleConventions
