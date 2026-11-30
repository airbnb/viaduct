import viaduct.gradle.ViaductApplicationConventions
import viaduct.gradle.apollo.GenerateApolloSchema

plugins {
    id("conventions.kotlin")
}

dependencies {
    testImplementation("com.airbnb.viaduct:api")
    testImplementation("com.airbnb.viaduct:runtime")
}

tasks.named<GenerateApolloSchema>("generateApolloSchema") {
    keyDirectiveName.set("apollo__key")
}

val viaduct = extensions.getByType<ViaductApplicationConventions>()
viaduct.pluginSchema.bundled("dev.example.apollo", "directives").from(files(layout.projectDirectory.file("directives.graphqls")))
val duplicateDirectives = viaduct.pluginSchema.create("dev.example.apollo", "duplicate-directives")
val generateDuplicateDirectives = tasks.register<Sync>("generateDuplicateApolloDirectives") {
    from(layout.projectDirectory.file("directives.graphqls"))
    into(duplicateDirectives.outputDirectory)
}
duplicateDirectives.from(files(generateDuplicateDirectives.map { it.destinationDir }))

val grts = tasks.named<Jar>("generateViaductGRTs").flatMap { it.archiveFile }
tasks.withType<Test>().configureEach {
    inputs.files(viaduct.finalSchemaFiles).withPropertyName("finalSchema").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(grts).withPropertyName("centralGrts").withPathSensitivity(PathSensitivity.NONE)
    systemProperty("projectBuildDir", layout.buildDirectory.get().asFile.absolutePath)
    systemProperty("centralGrts", grts.get().asFile.absolutePath)
}
