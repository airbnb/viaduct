import fixture.persistence.CollectPersistenceModel
import viaduct.gradle.ViaductApplicationConventions

plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

val fixtureJavaVersion = providers.gradleProperty("testJavaVersion").getOrElse("17")
kotlin { jvmToolchain(fixtureJavaVersion.toInt()) }
layout.buildDirectory.set(layout.projectDirectory.dir("build/alternate"))

val viaduct = extensions.getByType<ViaductApplicationConventions>()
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

check(viaduct === extensions.getByName("viaductApplication"))
check("generateFixtureStatus" !in tasks.names)

val modelFile = tasks.named<CollectPersistenceModel>("collectPersistenceModel").flatMap { it.modelFile }
val testSources = sourceSets.test.get()
val applicationJar = tasks.jar.flatMap { it.archiveFile }
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(fixtureJavaVersion))
    })
    inputs.file(modelFile)
    systemProperty("fixturePersistenceModel", modelFile.get().asFile.absolutePath)
}

val packagedTest = tasks.register<Test>("packagedTest") {
    testClassesDirs = testSources.output.classesDirs
    classpath = files(testSources.output, applicationJar) + configurations.testRuntimeClasspath.get()
}
tasks.check { dependsOn(packagedTest) }
