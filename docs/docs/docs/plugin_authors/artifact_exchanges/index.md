---
title: Artifact Exchanges
description: Flowing a plugin's own artifacts between tenant modules and the application with ordinary Gradle configurations.
---

Viaduct transports schema files and execution manifests between projects for you. When your plugin needs to move something else, such as a file format of its own, it should use ordinary Gradle configurations.

The running example on this page is a fictitious SQL persistence plugin, `dev.example.persistence`. Its module plugin generates SQL DDL from each participating module's schema, and its application plugin aggregates that DDL during application assembly.

In an exchange like this:

- you define the file format and implement the tasks that produce and consume it;
- Viaduct supplies populated dependency buckets, `modules` on the application and `application` on each module; and
- ordinary Gradle configurations with attributes connect your producers to your consumers.

## Choose the contract and its kind

Viaduct defines one attribute, `viaduct.kind`, for identifying what a variant carries. Use one namespaced kind for each independently selectable artifact contract. Each kind belongs to exactly one flow:

| Flow | Example kind | What the producer may depend on |
| --- | --- | --- |
| Input to the central-schema stage | `dev.example.persistence.schema-input` | Nothing that requires module compilation or the central schema. |
| Input to the module stage | `dev.example.persistence.model` | The central-schema stage, but not module compilation. |
| Input to the application-assembly stage | `dev.example.persistence.ddl` | Anything, including module compilation. |

Document, for each kind, its contents, its layout, the stage that produces it, the stage that consumes it, and what its producers may depend on. A kind names that whole contract. Gradle's attributes select variants; they do not validate contents or enforce the dependency rules, so the documentation is the contract.

On both sides of the exchange, also set Gradle's `Usage` attribute to `viaduct-contribution`. Ordinary JVM variants do not declare `viaduct.kind`, and the distinct usage prevents your exchange from accidentally matching one of them.

Both values come from `ViaductArtifacts`:

- `ViaductArtifacts.KIND` is the `Attribute<String>` named `viaduct.kind`.
- `ViaductArtifacts.USAGE` is the string `viaduct-contribution`. Construct the `Usage` object Gradle expects with `project.objects.named(Usage::class.java, ViaductArtifacts.USAGE)`.

## Expose an artifact from a module

Start with a module stub plugin. It creates the outgoing configuration with no artifacts:

```kotlin
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.attributes.Usage
import viaduct.gradle.ViaductArtifacts

class PersistenceModuleStubPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.configurations.consumable("examplePersistenceDdlOut") {
            attributes {
                attribute(ViaductArtifacts.KIND, "dev.example.persistence.ddl")
                attribute(
                    Usage.USAGE_ATTRIBUTE,
                    project.objects.named(Usage::class.java, ViaductArtifacts.USAGE),
                )
            }
        }
    }
}
```

Viaduct installs the stub in every tenant module of an application that enabled your plugin, so your application plugin can rely on this configuration existing in every module. The next section explains why that matters.

Your real module plugin, the one tenant developers apply to opt in, attaches the output of its DDL task to that configuration:

```kotlin
val prepare = project.tasks.register<GenerateDdlTask>("generatePersistenceDdl") {
    schemaFiles.from(viaduct.schemaSources)
    moduleId.set(viaduct.layout.modulePackageSuffix)
    outputDirectory.set(project.layout.buildDirectory.dir("generated/persistence/ddl"))
}

project.configurations.named("examplePersistenceDdlOut") {
    outgoing.artifact(prepare.flatMap { it.outputDirectory })
}
```

`GenerateDdlTask` is your task. It declares schema-file and module-ID inputs and a directory output, and it writes `<module-id>/ddl.sql` beneath the output directory it exclusively owns. Putting the module ID inside the directory preserves module identity once the application collects several of these directories.

This layout is private to the plugin. It does not follow Viaduct's resource path scheme, and the DDL is neither a schema contribution nor an execution manifest.

## Collect the artifacts in the application

The application plugin creates a resolvable configuration that extends the `modules` bucket and requests the same attributes:

```kotlin
import org.gradle.api.attributes.Usage
import viaduct.gradle.ViaductArtifacts

val persistenceInputs = project.configurations.resolvable("examplePersistenceDdlIn") {
    extendsFrom(viaduct.modules.get())
    isTransitive = false
    attributes {
        attribute(ViaductArtifacts.KIND, "dev.example.persistence.ddl")
        attribute(
            Usage.USAGE_ATTRIBUTE,
            project.objects.named(Usage::class.java, ViaductArtifacts.USAGE),
        )
    }
}

val generateModel = project.tasks.register<GeneratePersistenceModel>("generatePersistenceModel") {
    ddlDirectories.from(persistenceInputs)
    schemaFiles.from(viaduct.centralSchemaFiles)
    outputDirectory.set(project.layout.buildDirectory.dir("persistence/model"))
}
```

The pieces work together as follows:

- **`viaduct.modules`** is a handle for the application's `viaductModules` dependency bucket. Viaduct populates it with a project dependency on every tenant module declared for the application. A dependency bucket holds only dependency declarations: it cannot be resolved, and it exposes no variant of its own.
- **`extendsFrom(viaduct.modules.get())`** makes your configuration inherit those declarations. It does not inherit attributes, and it resolves nothing. The `.get()` realizes the bucket's configuration object so it can be passed to `extendsFrom`.
- **The attributes** are your consumer's own. When the configuration's files are resolved, Gradle selects, from each module, the outgoing variant with kind `dev.example.persistence.ddl` and usage `viaduct-contribution`.
- **`isTransitive = false`** limits the collection to the declared modules' own artifacts.

The selected artifacts carry their producing-task dependencies, through the output provider the module plugin attached. So the application plugin gets every module's DDL, and the tasks that produce it, without inspecting other projects or naming their tasks.

Pass the configuration to a task input during configuration, as `ddlDirectories.from(persistenceInputs)` does, and read the files during task execution. Accessing `.files` resolves the configuration, so never do that while configuring the build.

Other consumers can extend `viaduct.modules` again with different attributes to collect other kinds.

## Make module participation optional

Service engineers enable your plugin for an application. Tenant developers then opt their own module in by applying your module plugin:

```kotlin
plugins {
    id("dev.example.persistence.module")
}
```

The application, however, resolves your configuration against *every* module in `viaductModules`, including the ones that did not opt in. Gradle's variant selection is strict: a module with no matching variant is a resolution failure. So a module that does not participate must still offer a matching variant, with no files in it.

That is what the stub is for. Register it with your settings plugin:

```kotlin
settings.registerViaductPlugin(
    id = "dev.example.persistence",
    applicationPlugin = PersistenceApplicationPlugin::class.java,
    moduleStubPlugin = PersistenceModuleStubPlugin::class.java,
)
```

Viaduct installs the stub in every module of each application that enables the plugin. The real module plugin populates the same outgoing configuration when a tenant applies it.

| Module state | What the application resolves |
| --- | --- |
| Stub only | A matching variant with no artifacts. |
| Stub and real module plugin | The same variant, carrying the module's artifacts. |

Create no placeholder files or tasks to represent non-participation. If your plugin has several optional module-to-application kinds, its stub creates an empty variant for each.

This keeps Gradle's resolution strict. Dependency failures and variant ambiguities remain errors, and you never need to inspect which plugins another project applied, build buckets for subsets of modules, or use lenient resolution to hide missing variants.

## Exchanges in the other direction

A module plugin can consume an artifact that an application plugin produces. Create a resolvable configuration in the module that extends `viaduct.application.get()`, the module's `viaductApplication` bucket, and have your application plugin expose a consumable configuration with matching attributes. The same rules apply.

Remember the stage contract when you design such an exchange. An application artifact that modules consume must be producible without module compilation, or the build has a cycle.

## Keep JVM dependencies ordinary

The `viaduct-contribution` usage is for data. Executable libraries use Gradle's standard JVM API and runtime variants and ordinary dependency declarations. [Generated Code](../generated_code/index.md) describes how Viaduct delivers its own generated libraries that way, and how your plugin can do the same.
