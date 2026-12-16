// When part of composite build, use local gradle-plugins.
// When standalone, use Maven Central after the version is published.
pluginManagement {
    val viaductVersion: String by settings

    if (gradle.parent != null) {
        includeBuild("../../gradle-plugins")
    } else {
        repositories {
            if (System.getenv("USE_MAVEN_LOCAL")?.toBoolean() == true) mavenLocal()
            if (System.getenv("USE_VIADUCT_SNAPSHOT_REPO")?.toBoolean() == true) {
                maven("https://central.sonatype.com/repository/maven-snapshots/")
            }
            val artifactoryMirror = System.getenv("VIADUCT_ARTIFACTORY_MIRROR")
            if (artifactoryMirror != null) {
                maven { url = uri(artifactoryMirror) }
            } else {
                gradlePluginPortal()
            }
        }
    }
    plugins {
        id("com.airbnb.viaduct.settings-gradle-plugin") version viaductVersion
    }
}

// tag::viaduct_settings_plugins
plugins {
    id("com.airbnb.viaduct.settings-gradle-plugin")
}
// end::viaduct_settings_plugins

val viaductVersion: String by settings

dependencyResolutionManagement {
    repositories {
        if (System.getenv("USE_MAVEN_LOCAL")?.toBoolean() == true) mavenLocal()
        if (System.getenv("USE_VIADUCT_SNAPSHOT_REPO")?.toBoolean() == true) {
            maven("https://central.sonatype.com/repository/maven-snapshots/")
        }
        val artifactoryMirror = System.getenv("VIADUCT_ARTIFACTORY_MIRROR")
        if (artifactoryMirror != null) {
            maven { url = uri(artifactoryMirror) }
        } else {
            mavenCentral()
        }
    }
    versionCatalogs {
        create("libs") {
            from(files("gradle/viaduct.versions.toml"))
            version("viaduct", viaductVersion)
        }
    }
}

rootProject.name = "starwars-java"

include(":common")

// tag::viaduct_settings_topology
includeViaductApplication {
    usePlugin("com.airbnb.viaduct.javaapi")
    project(":")
    modulePackagePrefix("com.example.starwars")

    includeModule {
        project(":modules:filmography")
        modulePackageSuffix("filmography")
    }
    includeModule {
        project(":modules:universe")
        modulePackageSuffix("universe")
    }
}
// end::viaduct_settings_topology
