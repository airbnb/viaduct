plugins {
    `kotlin-dsl`
}

repositories {
    exclusiveContent {
        forRepository { mavenLocal() }
        filter { includeGroupByRegex("com[.]airbnb[.]viaduct([.].*)?") }
    }
    val mirror = System.getenv("VIADUCT_ARTIFACTORY_MIRROR")
    if (mirror != null) maven(mirror) else mavenCentral()
}

val viaductVersion = providers.gradleProperty("viaductVersion").orElse(providers.fileContents(layout.projectDirectory.file("../../../../VERSION")).asText.map(String::trim)).get()

dependencies {
    implementation("com.airbnb.viaduct.gradle:conventions:$viaductVersion")
}

gradlePlugin {
    plugins {
        create("persistence") {
            id = "dev.example.persistence"
            implementationClass = "fixture.persistence.PersistenceSettingsPlugin"
        }
        create("persistenceModule") {
            id = "dev.example.persistence.module"
            implementationClass = "fixture.persistence.PersistenceModulePlugin"
        }
        create("status") {
            id = "dev.example.status"
            implementationClass = "fixture.persistence.StatusSettingsPlugin"
        }
        create("revision") {
            id = "dev.example.revision"
            implementationClass = "fixture.persistence.RevisionSettingsPlugin"
        }
    }
}
