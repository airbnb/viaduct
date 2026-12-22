pluginManagement {
    val viaductVersion: String by settings
    val kotlinVersion: String by settings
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
        id("org.jetbrains.kotlin.jvm") version kotlinVersion
    }
}

plugins {
    id("com.airbnb.viaduct.settings-gradle-plugin")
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

rootProject.name = "independent-api"

includeViaductApplication {
    project(":")
    modulePackagePrefix("example")
    includeModule {
        project(":independent")
        modulePackageSuffix("independent")
    }
}
