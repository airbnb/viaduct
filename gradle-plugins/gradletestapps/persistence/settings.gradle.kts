pluginManagement {
    includeBuild("fixture-plugin")
    val viaductVersion: String by settings
    val kotlinVersion: String by settings
    val kspVersion: String by settings
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroupByRegex("com[.]airbnb[.]viaduct([.].*)?") }
        }
        val mirror = System.getenv("VIADUCT_ARTIFACTORY_MIRROR")
        if (mirror != null) maven(mirror) else gradlePluginPortal()
    }
    plugins {
        id("com.airbnb.viaduct.settings-gradle-plugin") version viaductVersion
        id("com.airbnb.viaduct.kotlinapi") version viaductVersion
        id("com.airbnb.viaduct.module-kotlin-gradle-plugin") version viaductVersion
        id("org.jetbrains.kotlin.jvm") version kotlinVersion
        id("com.google.devtools.ksp") version kspVersion
    }
}

plugins {
    id("com.airbnb.viaduct.settings-gradle-plugin")
    id("com.airbnb.viaduct.kotlinapi") apply false
    id("dev.example.persistence") apply false
    id("dev.example.status") apply false
    id("dev.example.revision") apply false
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroupByRegex("com[.]airbnb[.]viaduct([.].*)?") }
        }
        val mirror = System.getenv("VIADUCT_ARTIFACTORY_MIRROR")
        if (mirror != null) maven(mirror) else mavenCentral()
    }
    val viaductVersion: String by settings
    versionCatalogs {
        create("libs") {
            from(files("libs.versions.toml"))
            version("project", viaductVersion)
        }
    }
}

rootProject.name = "persistence-consumer"
include(":validation-rule")

includeViaductApplication {
    usePlugin("com.airbnb.viaduct.kotlinapi")
    usePlugin("dev.example.persistence")
    project(":app")
    modulePackagePrefix("example.persistence")
    includeModule {
        project(":app:catalog")
        modulePackageSuffix("catalog")
    }
    includeModule {
        project(":app:optout")
        modulePackageSuffix("optout")
    }
}

includeViaductApplication {
    usePlugin("dev.example.status")
    usePlugin("dev.example.revision")
    project(":application-only")
    modulePackagePrefix("example.application")
}
