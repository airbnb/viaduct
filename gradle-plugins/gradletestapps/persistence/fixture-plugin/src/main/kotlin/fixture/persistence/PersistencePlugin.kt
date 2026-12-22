package fixture.persistence

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Usage
import org.gradle.api.initialization.Settings
import org.gradle.kotlin.dsl.getByType
import viaduct.gradle.ViaductApplicationConventions
import viaduct.gradle.ViaductArtifacts
import viaduct.gradle.ViaductExecutionManifests
import viaduct.gradle.ViaductModuleConventions
import viaduct.gradle.ViaductSchemaContributions
import viaduct.gradle.registerViaductPlugin

internal const val PLUGIN_ID = "dev.example.persistence"
private const val DESCRIPTORS = "fixturePersistenceDescriptors"
private const val MODEL = "fixturePersistenceModel"

class PersistenceSettingsPlugin : Plugin<Settings> {
    override fun apply(settings: Settings) {
        settings.registerViaductPlugin(
            PLUGIN_ID,
            PersistenceApplicationPlugin::class.java,
            PersistenceModuleStubPlugin::class.java,
        )
    }
}

class PersistenceModuleStubPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.configurations.consumable(DESCRIPTORS) { attributesFor(project, "descriptor") }
    }
}

class PersistenceApplicationPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val viaduct = project.extensions.getByType<ViaductApplicationConventions>()
        val directive = viaduct.pluginSchema.create(PLUGIN_ID, "directive")
        val writeDirective = project.tasks.register("writePersistenceDirective", WritePersistenceDirective::class.java) {
            outputDirectory.set(directive.outputDirectory)
        }
        directive.from(project.files(writeDirective.flatMap { it.outputDirectory }))

        val descriptors = project.configurations.resolvable(DESCRIPTORS) {
            extendsFrom(viaduct.modules.get())
            isTransitive = false
            attributesFor(project, "descriptor")
        }
        val collect = project.tasks.register("collectPersistenceModel", CollectPersistenceModel::class.java) {
            descriptorFiles.from(descriptors)
            centralSchema.from(viaduct.centralSchemaFiles)
            modelFile.set(project.layout.buildDirectory.file("fixture-persistence/model.txt"))
        }
        project.configurations.consumable(MODEL) {
            attributesFor(project, "model")
            outgoing.artifact(collect.flatMap { it.modelFile })
        }
    }
}

class PersistenceModulePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val viaduct = project.extensions.getByType<ViaductModuleConventions>()
        val schema = project.extensions.getByType<ViaductSchemaContributions>().create(PLUGIN_ID, "generated")
        val prepare = project.tasks.register("preparePersistenceModule", PreparePersistenceModule::class.java) {
            localSchema.from(viaduct.schemaSources)
            scopingManifest.from(viaduct.schemaScopingManifestFiles)
            tenant.set(viaduct.layout.fullTenantPackage)
            schemaDirectory.set(schema.outputDirectory)
            descriptorFile.set(project.layout.buildDirectory.file("fixture-persistence/module.txt"))
        }
        schema.from(project.files(prepare.flatMap { it.schemaDirectory }))
        project.configurations.named(DESCRIPTORS) {
            outgoing.artifact(prepare.flatMap { it.descriptorFile })
        }

        val model = project.configurations.resolvable(MODEL) {
            extendsFrom(viaduct.application.get())
            isTransitive = false
            attributesFor(project, "model")
        }
        val manifest = viaduct.moduleManifests.create(PLUGIN_ID, "resolvers")
        val generated = project.tasks.register("generatePersistenceResolvers", GeneratePersistenceResolvers::class.java) {
            modelFiles.from(model)
            tenant.set(viaduct.layout.fullTenantPackage)
            moduleName.set(ViaductExecutionManifests.moduleOwner(viaduct.layout))
            sourceDirectory.set(project.layout.buildDirectory.dir("generated/sources/$PLUGIN_ID/resolvers/kotlin/main"))
            manifestFile.set(manifest.outputDirectory.zip(tenant) { directory, name -> directory.file("$name.json") })
        }
        manifest.from(project.files(generated.flatMap { it.manifestFile }))
    }
}

private fun Configuration.attributesFor(
    project: Project,
    kind: String
) {
    attributes {
        attribute(ViaductArtifacts.KIND, "$PLUGIN_ID.$kind")
        attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, ViaductArtifacts.USAGE))
    }
}
