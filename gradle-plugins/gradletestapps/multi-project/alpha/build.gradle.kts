import viaduct.gradle.task.GenerateResolverBasesTask
import viaduct.gradle.ViaductModuleConventions
plugins {
    id("conventions.kotlin")
    id("conventions.ksp")
    id("com.airbnb.viaduct.module-kotlin-gradle-plugin")
}

dependencies {
    implementation("com.airbnb.viaduct:api")
}

@OptIn(viaduct.apiannotations.ExperimentalApi::class)
@CacheableTask
abstract class GenerateLocalSchema : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val scoping: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        check(scoping.files.size <= 1)
        scoping.singleOrNull()?.let { viaduct.gradle.schema.SchemaScopingManifest.parse(it.readText()) }
        outputDirectory.get().asFile.resolve("nested/local.graphqls").apply {
            parentFile.mkdirs()
            writeText("type LocalSourceFixture { value: String }\n")
        }
    }
}

val moduleConventions = extensions.getByType<ViaductModuleConventions>()
val localSchema = tasks.register<GenerateLocalSchema>("generateLocalFixtureSchema") {
    scoping.from(moduleConventions.schemaScopingManifestFiles)
    outputDirectory.set(layout.buildDirectory.dir("fixture-local-schema"))
}
moduleConventions.schemaSources.srcDir(localSchema.flatMap { it.outputDirectory })

providers.gradleProperty("viaductFixtureTransitionSources").orNull?.let { sources ->
    kotlin.sourceSets.named("main") { kotlin.srcDir(file(sources).resolve("alpha/kotlin")) }
    moduleConventions.schemaSources.srcDir(file(sources).resolve("alpha/schema"))
}
if (providers.gradleProperty("viaductFixtureInvalidRuntime").isPresent) {
    dependencies { runtimeOnly("unavailable.example:runtime:1") }
}

configurations.consumable("fixtureResolverBases") {
    outgoing.artifact(tasks.named<GenerateResolverBasesTask>("generateViaductResolverBases").flatMap { it.outputDirectory })
}
