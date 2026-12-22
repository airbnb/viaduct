@file:OptIn(viaduct.apiannotations.InternalApi::class)

import fixtures.GenerateFinalSchema
import fixtures.PluginSchemaResources
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.InjectionStrategy
import viaduct.gradle.ViaductExecutionManifests
import viaduct.gradle.viaductApplicationConventions

plugins {
    id("conventions.kotlin")
    id("com.gradleup.shadow")
}

dependencies {
    implementation("com.airbnb.viaduct:api")
    implementation("com.airbnb.viaduct:runtime")
}

val alphaFixtureDependencies = configurations.dependencyScope("alphaFixtureDependencies")
val alphaResolverBases = configurations.resolvable("alphaResolverBases") {
    extendsFrom(alphaFixtureDependencies.get())
    isTransitive = false
}
dependencies {
    add(alphaFixtureDependencies.name, project(mapOf("path" to ":multi-project:alpha", "configuration" to "fixtureResolverBases")))
}

val betaFixtureDependencies = configurations.dependencyScope("betaFixtureDependencies")
val betaResolverBases = configurations.resolvable("betaResolverBases") {
    extendsFrom(betaFixtureDependencies.get())
    isTransitive = false
}
dependencies {
    add(betaFixtureDependencies.name, project(mapOf("path" to ":multi-project:beta", "configuration" to "fixtureResolverBases")))
}

val copyAlphaResolverBases = tasks.register<Sync>("copyAlphaResolverBases") {
    from(alphaResolverBases)
    into(layout.buildDirectory.dir("fixture-outputs/alpha"))
}
val copyBetaResolverBases = tasks.register<Sync>("copyBetaResolverBases") {
    from(betaResolverBases)
    into(layout.buildDirectory.dir("fixture-outputs/beta"))
}

tasks.withType<Test>().configureEach {
    systemProperty("projectBuildDir", layout.buildDirectory.asFile.get().absolutePath)
    systemProperty("fixtureProbes", providers.gradleProperty("viaductFixtureProbes").getOrElse("false"))
    inputs.dir(copyAlphaResolverBases.map { it.destinationDir }).withPropertyName("alphaResolverBases").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("alphaResolverBasesDir", layout.buildDirectory.dir("fixture-outputs/alpha").get().asFile.absolutePath)
    inputs.dir(copyBetaResolverBases.map { it.destinationDir }).withPropertyName("betaResolverBases").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("betaResolverBasesDir", layout.buildDirectory.dir("fixture-outputs/beta").get().asFile.absolutePath)
}

val fixtureSdl = resources.text.fromUri(requireNotNull(
    PluginSchemaResources::class.java.getResource("/dev/example/fixture/schema/directives.graphqls")
))
val conventions = viaductApplicationConventions()
val bundledSchema = conventions.pluginSchema.bundled("dev.example.fixture", "directives")
val copyBundledSchema = tasks.register<Sync>("copyFixturePluginSchema") {
    from(fixtureSdl) { rename { "directives.graphqls" } }
    into(bundledSchema.outputDirectory)
}
bundledSchema.from(files(copyBundledSchema.map { it.destinationDir }))
val generatedSchema = conventions.pluginSchema.create("dev.example.fixture", "generated")
val generatedFixtureSdl = tasks.register<Sync>("generateFixturePluginSchema") {
    from(layout.projectDirectory.file("fixture-generated.graphqls"))
    into(generatedSchema.outputDirectory)
}
generatedSchema.from(files(generatedFixtureSdl.map { it.destinationDir }))

val applicationConventions = viaductApplicationConventions()
@CacheableTask
abstract class GenerateApplicationManifest : DefaultTask() {
    @get:Input
    abstract val fixtureName: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        outputDirectory.get().asFile.resolve("fixture.json").apply {
            parentFile.mkdirs()
            val id = "dev.example.fixture-${fixtureName.get()}"
            writeText(ExecutionRegistryConfigFile.toJson(ExecutionRegistryConfigFile(
                executorFactory = "viaduct.tenant.runtime.bootstrap.ViaductModernExecutorFactory",
                tenantName = ViaductExecutionManifests.APPLICATION_OWNER,
                apiName = ViaductExecutionManifests.apiName(id),
                injectionStrategy = InjectionStrategy.NONE,
            )))
        }
    }
}
listOf("first", "second").forEach { name ->
    val manifest = applicationConventions.applicationManifests.create("dev.example.fixture-$name", name)
    val producer = tasks.register<GenerateApplicationManifest>("generate${name.replaceFirstChar { it.uppercase() }}ApplicationManifest") {
        fixtureName.set(name)
        outputDirectory.set(manifest.outputDirectory)
    }
    manifest.from(files(producer.flatMap { it.outputDirectory }))
}
dependencies {
    add(applicationConventions.schemaValidationPlugins.name, project(":validation-rules"))
}
val finalContribution = applicationConventions.pluginFinalSchema.create("dev.example.fixture", "final")
val finalFixtureSchema = tasks.register<GenerateFinalSchema>("generateFinalFixtureSchema") {
    centralSchema.from(applicationConventions.centralSchemaFiles)
    outputDirectory.set(finalContribution.outputDirectory)
}
finalContribution.from(files(finalFixtureSchema.flatMap { it.outputDirectory }))
tasks.withType<Test>().configureEach {
    inputs.files(applicationConventions.finalSchemaFiles).withPropertyName("finalSchema").withPathSensitivity(PathSensitivity.RELATIVE)
}

val verifyIdeLaunch = tasks.register<fixtures.VerifyRuntimeResources>("verifyIdeLaunch") {
    dependsOn(tasks.named("classes"))
    runtimeClasspath.from(sourceSets.main.map { it.runtimeClasspath })
}
val verifyPackagedLaunch = tasks.register<fixtures.VerifyRuntimeResources>("verifyPackagedLaunch") {
    runtimeClasspath.from(tasks.named<Jar>("jar").flatMap { it.archiveFile }, configurations.runtimeClasspath)
}
val shadowArchive = tasks.named<Jar>("shadowJar").flatMap { it.archiveFile }
tasks.withType<Test>().configureEach {
    inputs.file(shadowArchive).withPropertyName("shadowArchive").withPathSensitivity(PathSensitivity.NONE)
    systemProperty("shadowArchive", shadowArchive.get().asFile.absolutePath)
}
val verifyShadowResources = tasks.register<fixtures.VerifyRuntimeResources>("verifyShadowResources") {
    runtimeClasspath.from(shadowArchive)
}
tasks.named("check") { dependsOn(verifyIdeLaunch, verifyPackagedLaunch, verifyShadowResources) }
