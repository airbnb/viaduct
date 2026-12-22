import fixture.persistence.GeneratePersistenceResolvers
import viaduct.gradle.ViaductModuleConventions

plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
    id("com.google.devtools.ksp")
    id("com.airbnb.viaduct.module-kotlin-gradle-plugin")
    id("dev.example.persistence.module")
}

val generatedResolvers = tasks.named<GeneratePersistenceResolvers>("generatePersistenceResolvers")
val fixtureJavaVersion = providers.gradleProperty("testJavaVersion").getOrElse("17")
layout.buildDirectory.set(layout.projectDirectory.dir("build/alternate"))
kotlin {
    jvmToolchain(fixtureJavaVersion.toInt())
    sourceSets.named("main") {
        kotlin.srcDir(generatedResolvers.flatMap { it.sourceDirectory })
    }
}

dependencies {
    implementation(libs.viaduct.api)
    compileOnly(libs.viaduct.runtime)
}

extensions.getByType<ViaductModuleConventions>().schemaSources.setSrcDirs(listOf("src/catalog/viaduct"))
