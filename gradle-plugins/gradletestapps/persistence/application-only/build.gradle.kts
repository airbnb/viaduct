import viaduct.gradle.ViaductApplicationConventions

plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

val fixtureJavaVersion = providers.gradleProperty("testJavaVersion").getOrElse("17")
kotlin { jvmToolchain(fixtureJavaVersion.toInt()) }

val viaduct = extensions.getByType<ViaductApplicationConventions>()
viaduct.pluginFinalSchema.create("dev.example.validation", "extra-schema").from(fileTree("src/finalSchema") {
    include("**/*.graphqls")
})
dependencies {
    implementation(libs.viaduct.runtime)
    runtimeOnly(libs.kotlin.reflect)
    runtimeOnly(libs.kotlinx.coroutines.core)
    runtimeOnly("org.reactivestreams:reactive-streams:1.0.4")
    testImplementation(libs.junit)
    testRuntimeOnly(libs.junit.engine)
    testRuntimeOnly(libs.junit.launcher)
    add(viaduct.schemaValidationPlugins.name, project("${path.substringBeforeLast(':')}:validation-rule"))
}

check("collectPersistenceModel" !in tasks.names)
check("generateViaductGRTClassFiles" !in tasks.names)

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(fixtureJavaVersion))
    })
    inputs.files(viaduct.centralSchemaFiles, viaduct.finalSchemaFiles)
    systemProperty("fixtureBuildDirectory", layout.buildDirectory.get().asFile.absolutePath)
}

val testSources = sourceSets.test.get()
val applicationJar = tasks.jar.flatMap { it.archiveFile }
val packagedTest = tasks.register<Test>("packagedTest") {
    testClassesDirs = testSources.output.classesDirs
    classpath = files(testSources.output, applicationJar) + configurations.testRuntimeClasspath.get()
    systemProperty("fixtureApplicationJar", applicationJar.get().asFile.name)
}
tasks.check { dependsOn(packagedTest) }
