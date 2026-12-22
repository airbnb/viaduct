plugins {
    id("buildroot.orchestration")
}

allprojects {
    providers.gradleProperty("viaductFixtureBuildRoot").orNull?.let { root ->
        layout.buildDirectory.set(file(root).resolve(project.path.replace(':', '/').trim('/')).resolve("build"))
    }
}

listOf("orchestrationCheckAll", "orchestrationTestAll").forEach { name ->
    tasks.named(name) {
        dependsOn(":independent-api:check", ":persistence:check")
    }
}
