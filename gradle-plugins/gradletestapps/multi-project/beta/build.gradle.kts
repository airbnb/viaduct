import viaduct.gradle.task.GenerateJavaResolverBasesTask
plugins {
    `java-library`
    id("conventions.java")
    id("com.airbnb.viaduct.module-java-gradle-plugin")
}

dependencies {
    implementation("com.airbnb.viaduct:api")
    implementation("com.airbnb.viaduct:javaapi-api")
    implementation("com.airbnb.viaduct:javaapi-runtime")
}

configurations.consumable("fixtureResolverBases") {
    outgoing.artifact(tasks.named<GenerateJavaResolverBasesTask>("generateViaductResolverBases").flatMap { it.outputDirectory })
}

providers.gradleProperty("viaductFixtureTransitionSources").orNull?.let { sources ->
    sourceSets.main { java.srcDir(file(sources).resolve("beta/java")) }
    extensions.getByType<viaduct.gradle.ViaductModuleConventions>().schemaSources.srcDir(file(sources).resolve("beta/schema"))
}
if (providers.gradleProperty("viaductFixtureInvalidRuntime").isPresent) {
    dependencies { runtimeOnly("unavailable.example:runtime:1") }
}
