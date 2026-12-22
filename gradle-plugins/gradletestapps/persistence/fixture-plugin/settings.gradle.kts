pluginManagement {
    repositories {
        val mirror = System.getenv("VIADUCT_ARTIFACTORY_MIRROR")
        if (mirror != null) maven(mirror) else gradlePluginPortal()
    }
}

rootProject.name = "plugin-api-fixture"
if (!providers.gradleProperty("viaductFixturePublished").isPresent) {
    includeBuild("../../..")
}
