---
title: Conventions and Contributions
description: Reading Viaduct schema files and registering task-owned contributions from a plugin.
---

Viaduct's conventions give your plugin two kinds of integration points: **readers**, which are lazy file collections you wire into task inputs, and **contribution registries**, which accept the outputs of your tasks. Your tasks use ordinary Gradle inputs and outputs. Viaduct owns how files move between projects, where they are staged, and how they are assembled.

## Obtain the conventions extension

In an application plugin:

```kotlin
val viaduct = project.viaductApplicationConventions()
```

In a module plugin:

```kotlin
val viaduct = project.viaductModuleConventions()
```

Both functions, from the `viaduct.gradle` package, begin with a precondition check: that your plugin is being applied to the correct kind of project. For `viaductApplicationConventions` that is a Viaduct application project, and for `viaductModuleConventions` a Viaduct module project, as declared in the [settings topology](../../service_engineers/gradle_build/index.md#settings-topology). If the project is the wrong kind, the function fails with an explanation. Otherwise it returns the extension, which Viaduct's settings plugin has already set up on every declared application and module project before your plugin runs.

The check matters most for a module plugin, because that is the one part of your plugin that a tenant developer applies by hand, so it is the part that can end up on the wrong project: a shared library, say, or a module that nobody declared in the settings script. The developer then sees an error like this one:

```text
Project :common applies a Viaduct module plugin but is not part of a Viaduct application.
Apply 'com.airbnb.viaduct.settings-gradle-plugin' in settings.gradle.kts and declare the
project with includeViaductApplication { ... }.
```

The later examples on this page assume `viaduct` is the extension obtained this way.

## Choose the mechanism for your task

| Work | Module plugin | Application plugin |
| --- | --- | --- |
| Read the module's own SDL sources | `schemaSources: SourceDirectorySet` | — |
| Read the validated central schema | `centralSchemaFiles: FileTree` | `centralSchemaFiles: FileTree` |
| Read the validated final schema | — | `finalSchemaFiles: FileTree` |
| Read the application's scope configuration | `schemaScopingManifestFiles: FileCollection` | `schemaScopingManifestFiles: FileCollection` |
| Contribute generated module SDL | `project.viaductSchemaContributions: ViaductSchemaContributions` | — |
| Contribute plugin-owned central SDL | — | `pluginSchema: ViaductPluginSchemaContributions` |
| Contribute final-schema additions | — | `pluginFinalSchema: ViaductResourceContributions` |
| Contribute execution manifests | `moduleManifests: ViaductResourceContributions` | `applicationManifests: ViaductResourceContributions` |

Readers contain actual files and retain their producer dependencies. Wire them directly into task inputs and do not resolve them during configuration. When the relative path of a file matters, walk the reader with `FileTree.visit`.

The directories Viaduct uses to stage partitions, collect manifests, and hold assembled schemas and indexes are internal. They are not a public reading API, and their locations may change.

## Register a task-owned contribution

Every contribution registry follows the same pattern. In a module plugin:

```kotlin
import viaduct.gradle.viaductSchemaContributions

val contribution = project.viaductSchemaContributions.create(
    pluginId = "dev.example.persistence",
    name = "resolver-defaults",
)
val generate = project.tasks.register<GeneratePersistenceDefaults>("generatePersistenceDefaults") {
    schemaFiles.from(viaduct.schemaSources)
    outputDirectory.set(contribution.outputDirectory)
}
contribution.from(project.files(generate.flatMap { it.outputDirectory }))
```

`GeneratePersistenceDefaults` is your task, with a declared file input and a `DirectoryProperty` output. It writes SDL files, using relative file names, into the supplied directory. Viaduct derives the module's ownership and your plugin's identity as the generator, stages the files, and transports them to central-schema assembly. You do not construct any of those paths yourself.

The rules for contributions are:

- **Use a stable plugin ID and contribution name.** Each `(pluginId, name)` pair owns one output directory, and declaring the same pair twice in a registry fails. A plugin with several generators gives each a different name.
- **Register the actual task output.** Declaring a contribution does not run a task. `from(...)` takes a `FileCollection` built from a task-output provider, which is what retains the task dependency.
- **Keep relative paths disjoint.** A directory input keeps its files' paths relative to that directory; an individual file keeps only its file name. Two files that land on the same path fail the build rather than one overwriting the other. Calling `from` more than once adds inputs to the same contribution.
- **Use the right file type.** Schema registries collect `**/*.graphqls`; manifest registries collect `**/*.json`. Other files are ignored.
- **Use portable identifiers.** Plugin IDs and contribution names may contain ASCII letters, digits, dots, underscores, and hyphens. The producer ID `viaduct.core` is reserved for the framework.

All five registries provide `create(pluginId, name)`. The application's `pluginSchema` registry additionally provides `bundled(pluginId, name)` for SDL that ships inside your plugin; see [Extending the Central Schema](../central_schema/index.md). Manifest registries additionally arrange for the JSON to be packaged; see [Tenant APIs and Manifests](../tenant_apis/index.md).

## Read local module schema sources

`schemaSources` is the module's configured local SDL, before any plugin contributions. It defaults to `src/main/viaduct/schema` with the pattern `**/*.graphqls`, and it is the same source set Viaduct itself uses to prepare the module's schema partition. Read the module's SDL through this source set instead of naming the default directory yourself, so that your plugin always sees exactly the files Viaduct does.

Consume the source set as a task input, as in the contribution example above, and parse during execution. For instance, a persistence plugin can inspect a module's local definitions and extensions before generating default `@resolver` additions for it.

This reader sees only the module's configured sources. It does not include other plugins' generated contributions or other modules' SDL. Conflicts between contributions are detected later, by central-schema validation.

Because `schemaSources` is an ordinary source set, Gradle's change tracking applies to it, including removals and renames. A task that wants incremental execution declares incremental file inputs and handles `InputChanges` as usual. A non-incremental task can simply regenerate the output directory it exclusively owns.

Keep the graph acyclic: local sources feed generated contributions, which feed central assembly. A generator that feeds central assembly cannot consume the completed central schema, generated resolver bases, or compiled module code.

## Read the scope configuration

Both extensions expose `schemaScopingManifestFiles`, which is available before central-schema assembly and before module compilation. Use it when your generated SDL depends on the application's [declared scopes](../../service_engineers/scope_schemas/index.md):

```kotlin
generate.configure {
    scopingManifestFiles.from(viaduct.schemaScopingManifestFiles)
}
```

Declare `scopingManifestFiles` on your task as an `@InputFiles` collection with relative path sensitivity. The collection contains no files when the application declares no scopes, and exactly one file otherwise. During execution, decode that file:

```kotlin
import viaduct.gradle.schema.SchemaScopingManifest

val scoping = scopingManifestFiles.files.singleOrNull()
    ?.let { SchemaScopingManifest.parse(it.readText(Charsets.UTF_8)) }
```

`parse` returns the shared `viaduct.scoping.SchemaScoping` model and fails on malformed input. The decoder is annotated `@ExperimentalApi`.

An empty collection means only that the application emitted no scope configuration. It does not establish that the application's SDL contains no `@scope` directives.

## How Viaduct names contributed files

You never construct Viaduct's resource paths, but you will see them in diagnostics and in the relative paths that readers report, so it helps to recognize them. Every Viaduct-format resource has the shape:

```text
viaduct/<artifact-type>/<scope>/<origin>/<relative-path>
```

The scope is `module/<module-id>`, `plugin/<plugin-id>`, or `application`. The origin is `source` for hand-written or bundled SDL and `generated/<generator-plugin-id>` for task output. For contributions, the relative path begins with the contribution name. For example, the bundled directive from [Your First Plugin](../first_plugin/index.md) appears in the central schema as:

```text
viaduct/central-schema/plugin/dev.example.labels/source/directives/labels.graphqls
```

Assembly changes only the artifact-type component as a file moves from one stage to the next; the owner, origin, and file name are preserved. When resources are packaged into a JAR, the path is placed under `META-INF/`.

Treat these paths as provenance to read, not as locations to write to or to hardwire into your plugin. A plugin that defines its own private file formats chooses its own layout; see [Artifact Exchanges](../artifact_exchanges/index.md).
