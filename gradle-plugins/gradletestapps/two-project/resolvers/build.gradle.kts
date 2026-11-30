import viaduct.gradle.task.GenerateResolverBasesTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import viaduct.gradle.ViaductSchemaContributions

plugins {
    id("conventions.kotlin")
    id("conventions.ksp")
    id("com.airbnb.viaduct.module-kotlin-gradle-plugin")
}

dependencies {
    implementation("com.airbnb.viaduct:api")
    testImplementation("com.airbnb.viaduct:test-fixtures")
    testImplementation(libs.kotlinx.coroutines.test)
}

class TestSchemaContributionPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val contribution = project.extensions.getByType(ViaductSchemaContributions::class.java).create("com.example.test-schema-contribution", "directives")
        val output = contribution.outputDirectory.map { it.file("contribution.graphqls") }
        val prepareSchemaContribution = project.tasks.register("prepareTestSchemaContribution") {
            outputs.file(output)
            doLast {
                output.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText("directive @fromModuleExtension on FIELD_DEFINITION")
                }
            }
        }
        val contributionFiles = project.objects.fileCollection().from(prepareSchemaContribution)
        contribution.from(contributionFiles)
    }
}

apply<TestSchemaContributionPlugin>()

configurations.consumable("fixtureResolverBases") {
    outgoing.artifact(tasks.named<GenerateResolverBasesTask>("generateViaductResolverBases").flatMap { it.outputDirectory })
}
