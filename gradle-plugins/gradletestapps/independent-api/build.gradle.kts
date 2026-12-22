import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import viaduct.gradle.ViaductApplicationConventions

plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(libs.viaduct.runtime)
    runtimeOnly(libs.kotlin.reflect)
    runtimeOnly(libs.kotlinx.coroutines.core)
    runtimeOnly("org.reactivestreams:reactive-streams:1.0.4")
    testImplementation(libs.junit)
    testRuntimeOnly(libs.junit.engine)
    testRuntimeOnly(libs.junit.launcher)
}

check(extensions.getByName("viaductApplication") === extensions.getByType<ViaductApplicationConventions>())

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(providers.gradleProperty("testJavaVersion").getOrElse("17")))
    })
}

val testSources = sourceSets.test.get()
val applicationJar = tasks.jar.flatMap { it.archiveFile }
val packagedTest = tasks.register<Test>("packagedTest") {
    testClassesDirs = testSources.output.classesDirs
    classpath = files(testSources.output, applicationJar) + configurations.testRuntimeClasspath.get()
    systemProperty("fixtureApplicationJar", applicationJar.get().asFile.name)
}

val modulePath = "${path.trimEnd(':')}:independent"
val localModuleDependencies = configurations.dependencyScope("fixtureLocalModuleDependencies")
val localModule = configurations.resolvable("fixtureLocalModule") {
    extendsFrom(localModuleDependencies.get())
    isTransitive = false
}
dependencies {
    add(localModuleDependencies.name, project(mapOf("path" to modulePath, "configuration" to "fixtureLocalModule")))
}

val moduleJarOnTestClasspath = configurations.testRuntimeClasspath.get().incoming.artifactView {
    componentFilter { it is ProjectComponentIdentifier && it.projectPath == modulePath }
}.files
val moduleClassDirectoryTest = tasks.register<Test>("moduleClassDirectoryTest") {
    testClassesDirs = testSources.output.classesDirs
    classpath = testSources.runtimeClasspath.minus(moduleJarOnTestClasspath) + localModule.get()
    systemProperty("fixtureModuleClassDirectories", "true")
}

tasks.check { dependsOn(packagedTest, moduleClassDirectoryTest) }
