import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.FieldEntryConfig
import viaduct.bootstrap.InjectionStrategy
import viaduct.gradle.ViaductExecutionManifests
import viaduct.gradle.ViaductModuleConventions

plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

kotlin { jvmToolchain(17) }

dependencies {
    compileOnly(libs.viaduct.runtime)
}

@CacheableTask
abstract class GenerateGreetingManifest : DefaultTask() {
    @get:Input
    abstract val tenant: Property<String>

    @get:Input
    abstract val tenantPackage: Property<String>

    @get:Input
    abstract val apiName: Property<String>

    @get:Input
    abstract val resolverField: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val manifest = ExecutionRegistryConfigFile(
            executorFactory = "example.independent.GreetingExecutorFactory",
            tenantName = tenant.get(),
            apiName = apiName.get(),
            injectionStrategy = InjectionStrategy.NONE,
            fields = listOf(FieldEntryConfig(
                typeName = "Query",
                fieldName = resolverField.get(),
                isBatching = false,
                isSelective = false,
                attribution = "example.independent.GreetingResolver",
                tenantAPIData = mapOf("prefix" to "Hello from the independent API,"),
            )),
        )
        outputDirectory.get().asFile.apply { mkdirs() }
            .resolve("${tenantPackage.get()}.json").writeText(ExecutionRegistryConfigFile.toJson(manifest))
    }
}

val conventions = extensions.getByType<ViaductModuleConventions>()
check(extensions.getByName("viaductModule") === conventions)
val pluginId = "dev.example.greeting_api"
val contribution = conventions.moduleManifests.create(pluginId, "resolvers")
val generateGreetingManifest = tasks.register<GenerateGreetingManifest>("generateGreetingManifest") {
    tenant.set(providers.gradleProperty("fixtureManifestOwner").orElse(ViaductExecutionManifests.moduleOwner(conventions.layout)))
    tenantPackage.set(conventions.layout.fullTenantPackage)
    apiName.set(providers.gradleProperty("fixtureManifestApi").orElse(ViaductExecutionManifests.apiName(pluginId)))
    resolverField.set(providers.gradleProperty("fixtureResolverField").orElse("independentGreeting"))
    outputDirectory.set(contribution.outputDirectory)
}
contribution.from(files(generateGreetingManifest.flatMap { it.outputDirectory }))

val moduleClasses = tasks.named<KotlinCompile>("compileKotlin").flatMap { it.destinationDirectory }
val moduleResources = tasks.named<Jar>("generateViaductModuleResources").flatMap { it.archiveFile }
configurations.consumable("fixtureLocalModule") {
    outgoing.artifact(moduleClasses)
    outgoing.artifact(moduleResources)
}
