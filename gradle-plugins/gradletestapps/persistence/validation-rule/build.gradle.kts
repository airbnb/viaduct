plugins {
    id("org.jetbrains.kotlin.jvm")
}

// Schema validation loads this provider in the Gradle JVM.
kotlin { jvmToolchain(JavaVersion.current().majorVersion.toInt()) }

val viaductVersion = libs.versions.project.get()
dependencies {
    compileOnly("com.airbnb.viaduct.gradle:common:$viaductVersion")
}
