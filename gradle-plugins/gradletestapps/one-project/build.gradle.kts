plugins {
    id("conventions.kotlin")
    id("conventions.ksp")
    id("com.airbnb.viaduct.module-kotlin-gradle-plugin")
}

dependencies {
    implementation("com.airbnb.viaduct:api")
    implementation("com.airbnb.viaduct:runtime")
}

val moduleJar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
val schemaJar = tasks.named<Jar>("generateViaductSchemaResources").flatMap { it.archiveFile }
val applicationResourcesJar = tasks.named<Jar>("generateViaductApplicationResources").flatMap { it.archiveFile }

tasks.withType<Test>().configureEach {
    systemProperty("projectBuildDir", layout.buildDirectory.asFile.get().absolutePath)
    systemProperty("moduleJar", moduleJar.get().asFile.absolutePath)
    systemProperty("schemaJar", schemaJar.get().asFile.absolutePath)
    systemProperty("applicationResourcesJar", applicationResourcesJar.get().asFile.absolutePath)
    inputs.files(moduleJar, schemaJar, applicationResourcesJar)
}
