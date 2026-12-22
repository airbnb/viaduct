plugins {
    `java-library`
}

val fixtureJavaVersion = providers.gradleProperty("testJavaVersion").getOrElse("17")
java { toolchain.languageVersion.set(JavaLanguageVersion.of(fixtureJavaVersion.toInt())) }
