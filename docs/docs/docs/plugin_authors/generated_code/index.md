---
title: Generated Code
description: How Viaduct generates and delivers code, and how a plugin generates code of its own.
---

Viaduct has no code-generation helper API for plugins. Generated code uses ordinary Gradle mechanisms: generation tasks, source sets, compilation tasks, and JVM variants. The [contribution registries](../conventions/index.md) are for SDL and manifest files only.

Before choosing how to generate code, decide which project owns it and who consumes it. This page first describes how Viaduct's own generators answer those questions, because your plugin will sit alongside them, and then shows two fictitious plugins that generate code.

## Viaduct's generation flows

GraphQL Runtime Types (GRTs) represent the application's schema in a tenant API. Resolver bases are the module-specific classes that tenant resolvers extend. They have different owners:

| Generated output | Owning project | Generation and compilation | Delivery |
| --- | --- | --- | --- |
| Java GRTs | Application | Java sources generated from the central schema, compiled by a dedicated task. | A separate GRT library JAR. |
| Kotlin GRTs | Application | JVM bytecode generated directly from the central schema; there are no intermediate sources. | A separate GRT library JAR. |
| Java resolver bases | Module | Java sources generated from the central schema and the module's identity, added to the module's `main` source set. | Compiled with the tenant's resolvers into the module's ordinary JAR. |
| Kotlin resolver bases | Module | Kotlin sources generated the same way, added to the module's `main` source set. | Compiled with the tenant's resolvers into the module's ordinary JAR. |

GRT generation is application-level work. Every module of an application consumes the same language-specific library rather than generating the application's types again.

The module language plugins also extract resolver descriptors, through KSP for Kotlin and annotation processing for Java, and assemble them into an execution manifest. A manifest is a resource, not a library; see [Tenant APIs and Manifests](../tenant_apis/index.md).

### Why GRTs are separate libraries

The application project owns the complete central schema, so it is the natural place to generate GRTs. But modules need GRTs in order to compile, and the application's ordinary JAR depends on those modules. Depending on that JAR would be a cycle:

```text
module compilation → application JAR → module outputs → module compilation
```

A GRT library that is built independently of the application's regular sources cuts the cycle:

```text
validated central schema → GRT generation → GRT library
                                              → module compilation
                                              → application assembly
```

A separate library does not need a separate Gradle project or a Maven publication. The application project exposes the GRT JAR as an additional artifact, alongside its ordinary one.

Resolver bases need no such treatment. They belong to one module's compilation and can be generated before that module compiles, so adding their sources to the module's source set is enough.

### How variants deliver the libraries

A project dependency identifies a producer project; variant selection identifies which of its artifacts the consumer wants. Viaduct exposes each GRT JAR through standard JVM library variants:

| Variant | Attributes |
| --- | --- |
| Compile-time API | `Category=library`, `Usage=java-api`, `LibraryElements=jar` |
| Runtime | `Category=library`, `Usage=java-runtime`, `LibraryElements=jar` |

A capability distinguishes each GRT library from the application's ordinary artifact and from the other language's GRTs: `com.airbnb.viaduct:java-grt` and `com.airbnb.viaduct:kotlin-grt`. A module language plugin declares a dependency on its owning application and requires its language's capability. Gradle then selects the API or runtime variant for the classpath being resolved. The variants exist only when the application has enabled the corresponding settings plugin, `com.airbnb.viaduct.javaapi` or `com.airbnb.viaduct.kotlinapi`.

Use the same approach for a shared library your plugin generates: expose independently buildable JARs as JVM variants, identify them with a capability of your own, and let consumers request them through dependencies. Do not reconstruct build paths, look up another project's tasks, or depend on the full application JAR. The `viaduct-contribution` usage described in [Artifact Exchanges](../artifact_exchanges/index.md) is for data, not for executable libraries.

## Packages

A source root identifies a task's output. A package identifies a generated type to compilers, to other code, and to the class names recorded in manifests. Viaduct's own generators use these packages:

| Framework output | Generated package |
| --- | --- |
| Java GRTs | `viaduct.java.grts` |
| Kotlin GRTs | `viaduct.api.grts` |
| Java and Kotlin resolver bases | `<full-module-package>.resolverbases` |

These names are part of the tenant APIs and do not change.

For code your plugin generates, derive the package from the identity of the application or module that owns it:

| Owner | Package convention | Example |
| --- | --- | --- |
| Application | `<application-package-prefix>.generated.<plugin-short-name>` | `dev.example.shop.generated.directory` |
| Module | `<full-module-package>.generated.<plugin-short-name>` | `dev.example.shop.catalog.generated.persistence` |

The application prefix is `ViaductApplicationConventions.modulePackagePrefix`. A module's full package is `ViaductModuleConventions.layout.fullTenantPackage`, which combines the application prefix with the module's configured suffix. `layout.modulePackagePrefix` on its own omits the suffix and is not the module's package.

The owner's package keeps applications and modules apart, `generated` keeps generated code apart from hand-written code, and the short name keeps your generator apart from others. Choose a stable short name that is a valid Java and Kotlin package segment, using underscores rather than hyphens, such as `pg_persistence`. Your plugin ID is not a package name, and its last component may not be unique, so pick a more specific short name if you need one.

Make the package an ordinary `@Input` of your generation task, emit matching `package` declarations and package-relative files, and use the resulting class names in any manifest you produce.

## Output directories

Viaduct's generators write to these directories, relative to the owning project's build directory:

| Framework output | Directory |
| --- | --- |
| Java GRT sources | `generated/sources/viaduct/grt/java/main` |
| Java GRT bytecode | `classes/viaduct/grt/java/main` |
| Kotlin GRT bytecode | `classes/viaduct/grt/kotlin/main` |
| Java resolver-base sources | `generated/sources/viaduct/resolver-bases/java/main` |
| Kotlin resolver-base sources | `generated/sources/viaduct/resolver-bases/kotlin/main` |

The general patterns are:

```text
generated/sources/<namespace>/<purpose>/<language>/<source-set>/
classes/<namespace>/<purpose>/<language>/<source-set>/
```

The `viaduct` namespace is reserved for the framework. For your own generators, use your plugin ID as the namespace, keeping its dots and hyphens. The second pattern is for bytecode that is produced independently of a source set, as GRTs are; sources compiled with the owning project's normal source set end up in that compiler's normal class directory.

A few rules keep generated outputs well-behaved:

- Resolve directories through `project.layout.buildDirectory`; the build directory is configurable.
- Each task owns and cleans only its own output directory. Give separate generators disjoint directories.
- Never write into a compiler's class output directory.
- Register task-backed source roots and artifacts, so that Gradle keeps the producer dependency, and remove stale files when inputs disappear.

These directories are defaults, not an integration API. Consumers use the registered outputs, never the paths.

## Example: module-owned resolvers

The fictitious persistence module plugin generates resolver implementations for each module that applies it. Those resolvers belong to the **module**, alongside its hand-written code, and need no library of their own.

```kotlin
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

val generate = project.tasks.register<GeneratePersistenceResolvers>("generatePersistenceResolvers") {
    schemaFiles.from(viaduct.centralSchemaFiles)
    outputPackage.set("${viaduct.layout.fullTenantPackage}.generated.persistence")
    outputDirectory.set(
        project.layout.buildDirectory.dir(
            "generated/sources/dev.example.persistence/resolvers/kotlin/main"
        )
    )
}
project.pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
    project.extensions.getByType<KotlinJvmProjectExtension>()
        .sourceSets.named("main") {
            kotlin.srcDir(generate.flatMap { it.outputDirectory })
        }
}
```

`GeneratePersistenceResolvers` is the plugin's task, with declared schema inputs, an `@Input` property `outputPackage: Property<String>`, and a `DirectoryProperty` output. For a module whose full package is `dev.example.shop.catalog`, it emits `package dev.example.shop.catalog.generated.persistence`, so a generated `ProductResolver.kt` lives at `dev/example/shop/catalog/generated/persistence/ProductResolver.kt` beneath the source root.

Registering the task-output provider as a source directory connects generation to the module's normal Kotlin compilation. The compiled resolvers go into the module's ordinary JAR. A separate [module manifest contribution](../tenant_apis/index.md#contribute-module-manifests) registers them with the engine. Database helpers that the generated code calls are ordinary runtime dependencies.

Note the staging. This generator reads the central schema, so its output cannot feed SDL back into the central schema. If the same plugin also generates SDL for the central schema, that is a separate, earlier task that reads only [`schemaSources`](../conventions/index.md#read-local-module-schema-sources).

## Example: application-owned resolvers

The fictitious directory plugin from [Extending the Final Schema](../final_schema/index.md) adds a `Query.directory` field. The resolver for it belongs to the **application**, because it implements an application-level capability rather than any tenant module's schema.

```kotlin
val generate = project.tasks.register<GenerateDirectoryResolvers>("generateDirectoryResolvers") {
    schemaFiles.from(viaduct.centralSchemaFiles)
    outputPackage.set("${viaduct.modulePackagePrefix}.generated.directory")
    outputDirectory.set(
        project.layout.buildDirectory.dir(
            "generated/sources/dev.example.directory/resolvers/kotlin/main"
        )
    )
}
project.pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
    project.extensions.getByType<KotlinJvmProjectExtension>()
        .sourceSets.named("main") {
            kotlin.srcDir(generate.flatMap { it.outputDirectory })
        }
}
```

With the application prefix `dev.example.shop`, the task emits `package dev.example.shop.generated.directory`. The application's normal Kotlin compilation produces the classes, and the application's ordinary JAR contains them. The final-schema SDL and the [application manifest](../tenant_apis/index.md#produce-application-owned-manifests) are registered separately, through their contribution registries.

No extra tenant module, resolver library, or resource JAR is needed. This generation and compilation is part of application assembly, so it must not become an input to module compilation or to central-schema assembly. And because it derives from the central schema rather than from its own final-schema output, there is no cycle.
