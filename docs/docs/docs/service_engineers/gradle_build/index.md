---
title: Gradle Build
description: How a Viaduct application is built with Gradle, and how to set up its settings, application project and module projects.
---

Every Viaduct application is built with Gradle, using plugins that Viaduct provides. This page describes the structure of that build, the stages it runs through, and the build scripts a service engineer writes to set it up.

Viaduct is designed so that many teams can contribute to one application, each through its own module. That design shapes the build, so this page mentions it as background. The build structure is the same for an application with one module as for one with hundreds. For guidance specific to organizing many teams, see [Multi-tenancy](../multi_tenancy/index.md).

## Structure of a Viaduct Build

A Viaduct build is a Gradle multi-project build with two kinds of Viaduct projects:

- One **application project**, which owns the `Viaduct` runtime and its integration with your web framework.
- One or more **module projects**, each of which contributes GraphQL SDL (a *schema partition*) and the resolvers that implement it.

The build's settings file declares which project is the application and which projects are its modules. Viaduct uses that declaration, called the *settings topology*, to wire the projects together: it feeds each module's schema partition into the application's schema and puts each module's compiled code on the application's runtime classpath. Because the topology does this wiring, the application's build script does not list its modules in a `dependencies` block, as it would in an ordinary multi-project build.

## Build Stages

A Viaduct build has three stages, ordered by artifact dependencies:

![The three stages of a Viaduct build: schema inputs feed the central-schema stage, whose output feeds the module stage and the application-assembly stage](build-stages.svg)

- The **central-schema stage** collects the schema partitions of every module, the application's own [schema extensions](../schema_extensions/index.md) and Viaduct's built-in schema. It assembles and validates them into one *central schema* and generates the GraphQL representational types (GRTs) for it.
- The **module stage** runs once for each module. It uses the central schema and GRTs to generate resolver base classes, compile the module's code, and produce manifests that describe the module's resolvers.
- The **application-assembly stage** combines the module outputs with the central schema to produce the resources the `Viaduct` runtime loads, and puts the modules on the application's runtime classpath.

Two consequences are worth knowing:

- Every module compiles against the whole central schema, so a module can reference or extend a type that another module defines without a Gradle dependency between them.
- A change to any module's SDL changes the central schema, which is an input to every module's build.

## Viaduct Gradle Plugins

A Viaduct build uses two kinds of Gradle plugins:

- **Settings plugins** are applied in `settings.gradle.kts`. `com.airbnb.viaduct.settings-gradle-plugin` provides the topology declaration. The language settings plugins, `com.airbnb.viaduct.kotlinapi` and `com.airbnb.viaduct.javaapi`, make a resolver language available to an application that selects them with `usePlugin(...)`.
- **Module language plugins** are applied in a module's build script and select that module's resolver language. Apply `com.airbnb.viaduct.module-kotlin-gradle-plugin` for a Kotlin module or `com.airbnb.viaduct.module-java-gradle-plugin` for a Java module.

There is no plugin to apply in the application project's build script. Viaduct installs the application's conventions from the settings declaration.

The languages an application selects in settings must cover the languages its modules use. If any module applies the Kotlin module language plugin, the application's settings declaration must include `usePlugin("com.airbnb.viaduct.kotlinapi")`. If any module applies the Java module language plugin, it must include `usePlugin("com.airbnb.viaduct.javaapi")`. The build fails when a module uses a language its application has not selected.

An application with both Kotlin and Java modules needs to `usePlugin` both language plugins. A schema-only application, whose modules contribute SDL but apply no module language plugin, needs neither.

## Settings Topology

Declare the Viaduct application and its modules in `settings.gradle.kts`. The examples on this page come from the Star Wars demo apps, which have one application project at the root and two modules, `filmography` and `universe`.

The settings `plugins` block applies the Viaduct settings plugin:

{{ codetag("demoapps/starwars/settings.gradle.kts", "viaduct_settings_plugins") }}

The `includeViaductApplication` block declares the application project and its modules, and selects the application's languages with `usePlugin`:

===! "Kotlin"

    {{ codetag("demoapps/starwars/settings.gradle.kts", "viaduct_settings_topology") | indent(4) }}

=== "Java"

    {{ codetag("demoapps/starwars-java/settings.gradle.kts", "viaduct_settings_topology") | indent(4) }}

Viaduct uses the topology information provided by `includeViaductApplication` to wire module schema partitions and runtime dependencies. Module language plugins use it to find the owning application and generate code under the declared package layout.

The module package prefix and suffixes are explained under [Module Projects](#package-layout).

## Application Project

The application project owns the runtime. Its build script applies an ordinary JVM plugin, `org.jetbrains.kotlin.jvm` for Kotlin or `java-library` for Java, and declares the Viaduct runtime dependencies:

===! "Kotlin"

    {{ codetag("demoapps/starwars/build.gradle.kts", "viaduct_app_dependencies") | indent(4) }}

=== "Java"

    {{ codetag("demoapps/starwars-java/build.gradle.kts", "viaduct_app_dependencies") | indent(4) }}

These lines are from the `dependencies` block of each demo's application build script. The rest of each script configures Micronaut, the main class and tests. The `libs` aliases refer to the version catalog supplied by the demo app. Build scripts use Gradle's Kotlin DSL for both languages.

An application that hosts Java modules must include `viaduct-javaapi-runtime` alongside the shared service API and main runtime, as the Java example shows. (The `viaduct-runtime` dependency already includes the runtime for Kotlin modules, so a Kotlin application needs no additional runtime dependency.)

Viaduct adds the modules declared in the topology to the application's runtime classpath, so the runtime can find their resolver classes and generated metadata. It keeps module implementation code off the application project's compilation classpath.

The application project also holds application-wide Viaduct inputs:

- schema extensions in `src/main/viaduct/schemabase` (see [Schema Extensions](../schema_extensions/index.md))
- scope definitions in `src/main/viaduct/scopes.yaml` (see [Scope Schemas](../scope_schemas/index.md))

## Module Projects

Module projects own application schema and the logic that implements it. Each module project applies the module language plugin for its resolver language.

===! "Kotlin"

    {{ codefile("demoapps/starwars/modules/filmography/build.gradle.kts") | indent(4) }}

=== "Java"

    {{ codefile("demoapps/starwars-java/modules/filmography/build.gradle.kts") | indent(4) }}

These are the build scripts of the `filmography` module in the Kotlin and Java Star Wars demo apps. Their plugins and dependencies fall into three groups:

- **Required by Viaduct.** Every module applies the module language plugin for its language and depends on that language's tenant API: `viaduct-api` for Kotlin, `viaduct-javaapi-api` for Java. A Kotlin module must also apply the Kotlin JVM plugin and the KSP plugin, which Viaduct uses to process resolver classes. A Java module must apply `java-library`. It needs no counterpart to KSP, because Gradle's Java support includes annotation processing.
- **Required by Micronaut.** The demos use Micronaut for dependency injection. That choice brings in the `micronaut-inject` dependency and Micronaut's annotation processors, and in the Kotlin script the kapt plugin that runs them. An application that uses another dependency-injection framework, or none, replaces or drops these lines.
- **Other application conventions.** The dependency on `:common`, a library intended to be shared by all tenant modules, is the demo's own design and has nothing to do with Viaduct or Micronaut. The same goes for testing: the demos use JUnit in the idiomatic way, and the `testImplementation`, `testRuntimeOnly` and `useJUnitPlatform()` lines are the usual Gradle setup for it. The one Viaduct-specific test line is the dependency on Viaduct's test fixtures, `viaduct-test-fixtures` for Kotlin and `viaduct-javaapi-test-fixtures` for Java, which supply the `ResolverTestBase` harness described under [Module tests](#module-tests).

The `filmography` module is laid out as follows (most source files omitted):

===! "Kotlin"

    ```text
    modules/filmography/
      build.gradle.kts
      src/main/viaduct/schema/
        Character.graphqls
        Film.graphqls
      src/main/kotlin/com/example/starwars/modules/filmography/
        characters/resolvers/CharacterNodeResolver.kt
        films/resolvers/FilmCharactersResolver.kt
        ...
      src/test/kotlin/com/example/starwars/modules/filmography/
        CharacterResolverUnitTests.kt
        FilmResolverUnitTests.kt
        ...
    ```

=== "Java"

    ```text
    modules/filmography/
      build.gradle.kts
      src/main/viaduct/schema/
        Character.graphqls
        Film.graphqls
      src/main/java/com/example/starwars/modules/filmography/
        characters/resolvers/CharacterNodeResolver.java
        films/resolvers/FilmCharactersResolver.java
        ...
      src/test/java/com/example/starwars/modules/filmography/
        CharacterResolverUnitTests.java
        FilmResolverUnitTests.java
        ...
    ```

### Schema sources

Viaduct reads a module's SDL through the module's `schemaSources` source set. By default it selects `**/*.graphqls` under `src/main/viaduct/schema`.

### Package layout

The topology's `modulePackagePrefix` followed by a module's `modulePackageSuffix` gives the package Viaduct uses for that module. Viaduct generates the module's resolver base classes in the `resolverbases` package beneath it. The demos declare `modulePackagePrefix("com.example.starwars")` and `modulePackageSuffix("filmography")`, so the resolver base classes for the `filmography` module are generated in:

```text
com.example.starwars.filmography.resolverbases
```

The module's own resolvers import their base classes from that package. In the demos the handwritten code lives in a separate package, `com.example.starwars.modules.filmography`.

!!! warning
    Viaduct validates topology package prefixes and suffixes as dotted identifier segments, but it does not reject every reserved word from every resolver implementation language. Service engineers should consider adding application-specific Gradle linting to ensure `modulePackagePrefix` and `modulePackageSuffix` values are valid package names for the languages their resolver teams use.

### Module tests

A module tests its own resolvers in its own test source set, so a team can run its resolver tests by building only its module. The tests use Viaduct's `ResolverTestBase` fixture, which a Kotlin module gets from `viaduct-test-fixtures` and a Java module from `viaduct-javaapi-test-fixtures`.

Viaduct puts the application's central schema on each module's test runtime classpath. The fixture loads it from there, so a module's tests run against the same schema the application serves and do not maintain a copy of it.

The remaining test dependencies in the scripts above are JUnit and the demos' choice of assertion and coroutine libraries. See [Testing](../../developers/testing/index.md) for how to write resolver tests.

## Common Setup Mistakes

### Module Not on the Runtime Classpath

If a module's metadata and resolver classes are missing at runtime, check that the project applies a module language plugin and is declared with `includeModule` in the [settings topology](#settings-topology). Viaduct puts only declared modules on the application's runtime classpath.

## Migrating from Viaduct 3.0

The Gradle build changed substantially between Viaduct 3.0 and 4.0. The application plugin and the metamodule plugin are gone: the settings topology now declares the application and its modules, and each module selects its resolver language with a module language plugin. To move a 3.0 build to 4.0:

1. Remove `com.airbnb.viaduct.application-gradle-plugin` from the application build script and `com.airbnb.viaduct.metamodule-gradle-plugin` from module build scripts. Declare the application and its modules in [settings](#settings-topology) so Viaduct can install the conventions.
2. Enable each resolver language the application uses with `usePlugin("com.airbnb.viaduct.kotlinapi")` or `usePlugin("com.airbnb.viaduct.javaapi")` in `includeViaductApplication`. An application with both Java and Kotlin modules needs both `usePlugin` calls. Keep a JVM plugin such as `java-library` or `org.jetbrains.kotlin.jvm` in the application build script.
3. Replace `com.airbnb.viaduct.module-gradle-plugin` with `com.airbnb.viaduct.module-kotlin-gradle-plugin` in Kotlin modules. Keep `com.airbnb.viaduct.module-java-gradle-plugin` in Java modules. Update any version catalog aliases to use these IDs and use the same Viaduct version throughout the build.
4. If a build script or plugin used the forwarding extensions, look up `ViaductApplicationConventions` in the application project or `ViaductModuleConventions` in a module with `extensions.getByType<...>()`.

## See Also

- [Getting Started: Gradle wiring](../../../getting_started/index.md#plugins-intro)
- [Multi-tenancy](../multi_tenancy/index.md)
- [Schema Extensions](../schema_extensions/index.md)
- [Scope Schemas](../scope_schemas/index.md)
- [Server Integration](../server_integration/index.md)
