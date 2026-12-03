import viaduct.gradle.viaductSchemaContributions

plugins {
    // Viaduct Java integration requires the `api` configuration that `java-library` creates.
    `java-library`
    id("conventions.java")
    id("conventions.test-retry")
    id("com.airbnb.viaduct.module-java-gradle-plugin")
}

dependencies {
    implementation("com.airbnb.viaduct:api")
    implementation("com.airbnb.viaduct:runtime")
    implementation("com.airbnb.viaduct:javaapi-api")
    implementation("com.airbnb.viaduct:javaapi-runtime")

    // Shares javac's processor path with Viaduct's, to catch bundled classes whose signatures changed.
    annotationProcessor(project(":second-processor"))
}

viaductSchemaContributions.create("dev.example.fixture", "common").from(
    files(layout.projectDirectory.file("src/viaduct/schema/common.graphqls")),
)

// The smoke test asserts on what the module actually ships: the assembled registry is packaged by
// `jar`, and the raw APT descriptors must not be. `test` does not build the jar on its own, and
// build/libs also holds the application's generated GRT jars, so hand the test the exact path.
val moduleJar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
val schemaJar = tasks.named<Jar>("generateViaductSchemaResources").flatMap { it.archiveFile }

tasks.withType<Test>().configureEach {
    systemProperty("projectBuildDir", layout.buildDirectory.asFile.get().absolutePath)
    systemProperty("moduleJar", moduleJar.get().asFile.absolutePath)
    systemProperty("schemaJar", schemaJar.get().asFile.absolutePath)

    inputs.files(moduleJar, schemaJar)
}
