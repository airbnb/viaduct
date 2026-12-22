---
title: API Reference
description: The public plugin-development API for Viaduct Gradle plugins.
---

This page collects the public API that the rest of the section uses. Unless noted, these types are in the `viaduct.gradle` package and are annotated `@StableApi`.

## Libraries

| Coordinate | Use it for |
| --- | --- |
| `com.airbnb.viaduct.gradle:conventions:<viaduct-version>` | Settings, application, and module plugin implementations. Includes everything in `common` and the manifest model. |
| `com.airbnb.viaduct.gradle:common:<viaduct-version>` | Validation rule libraries, as a `compileOnly` dependency. |
| `com.airbnb.viaduct:runtime:<viaduct-version>` | Runtime libraries: executor factories and anything else that runs inside the service. |

## Installation

The service engineer calls `usePlugin(id: String)` inside `includeViaductApplication`. The ID names a settings plugin that is already on the settings classpath. Your settings plugin calls:

```kotlin
fun Settings.registerViaductPlugin(
    id: String,
    applicationPlugin: Class<out Plugin<Project>>,
    moduleStubPlugin: Class<out Plugin<Project>>? = null,
)
```

- Call it synchronously from your settings plugin's `apply`. `usePlugin` fails if the ID is not registered when `apply` returns.
- Do nothing else in `apply`. Declaring your plugin in the settings `plugins` block applies it to the whole build, so `apply` runs whether or not any application selects the plugin with `usePlugin`.
- The `id` must be non-blank and should be your settings plugin's ID.
- Repeating an identical registration is harmless. Registering the same ID with different classes fails.

For each application that selects the plugin, Viaduct applies, in order: the application and module conventions, the registered application plugins on the application project, and the registered module stub plugins on every module project. This happens before the projects' build scripts are evaluated.

## Dependency buckets

These extension members are `NamedDomainObjectProvider<Configuration>`. Each is a dependency bucket: it can hold dependency declarations, and it cannot be resolved or consumed.

| Extension | Member | Configuration name | Purpose |
| --- | --- | --- | --- |
| Module | `application` | `viaductApplication` | The owning application. Extend it for application-to-module exchanges. |
| Application | `modules` | `viaductModules` | The declared tenant modules. Extend it for module-to-application exchanges. |
| Application | `schemaValidationPlugins` | `viaductSchemaValidationPlugins` | Validation rule libraries and their runtime dependencies. |

## Extension members

`ViaductApplicationConventions` is registered on application projects and `ViaductModuleConventions` on module projects. Obtain them with `Project.viaductApplicationConventions()` and `Project.viaductModuleConventions()`, which check that the project is a declared application or module project before returning the extension.

| Extension | Member | Type | Purpose |
| --- | --- | --- | --- |
| Module | `schemaSources` | `SourceDirectorySet` | The module's configurable local SDL, before contributions. |
| Module and application | `centralSchemaFiles` | `FileTree` | The validated central SDL. |
| Application | `finalSchemaFiles` | `FileTree` | The validated final SDL. |
| Module and application | `schemaScopingManifestFiles` | `FileCollection` | Zero or one scoping manifest file. |
| Module | `moduleManifests` | `ViaductResourceContributions` | Module execution manifests. |
| Application | `pluginSchema` | `ViaductPluginSchemaContributions` | Bundled and generated plugin SDL for the central schema. |
| Application | `pluginFinalSchema` | `ViaductResourceContributions` | SDL additions for the final schema. |
| Application | `applicationManifests` | `ViaductResourceContributions` | Application execution manifests. |
| Module | `layout` | `ViaductModulePackageLayout` | The module's package identities. |
| Application | `modulePackagePrefix` | `String` | The application's package prefix. |

A module project also has the extension property `Project.viaductSchemaContributions`, of type `ViaductSchemaContributions`, for generated module SDL.

`ViaductModulePackageLayout` members:

| Member | Value |
| --- | --- |
| `modulePackagePrefix` | The application's package prefix. |
| `modulePackageSuffix` | The module's configured suffix. |
| `fullTenantPackage` | The prefix and suffix joined; the module's package. |
| `fullTenantPackagePath` | `fullTenantPackage` as a directory path. |
| `resolverBasePackage`, `resolverBasePackagePrefix` | Inputs to resolver-base generation. |
| `schemaPartitionPrefixPath` | The provenance path prefix of the module's SDL. |

## Contributions

```kotlin
interface ViaductResourceContributions {
    fun create(pluginId: String, name: String): ViaductResourceContribution
}

interface ViaductPluginSchemaContributions : ViaductResourceContributions {
    fun bundled(pluginId: String, name: String): ViaductResourceContribution
}

interface ViaductResourceContribution {
    val outputDirectory: Provider<Directory>
    fun from(files: FileCollection)
}
```

- `create` declares a contribution whose files are generated by your plugin. `bundled` declares SDL that ships inside your plugin.
- A `(pluginId, name)` pair must be unique within a registry, across `create` and `bundled`.
- `outputDirectory` is a directory for one producer task to write into, using relative paths.
- `from` registers inputs, preserving their task dependencies. Directories keep their relative paths; individual files keep their file name. Repeated calls add to the same contribution.
- Schema registries collect `**/*.graphqls`. Manifest registries collect `**/*.json`.

Readers and contributions are lazy and retain producer dependencies. The tasks, directories, and configurations that back them are implementation details.

## Artifact attributes

`ViaductArtifacts` holds the attribute key and values for [artifact exchanges](../artifact_exchanges/index.md):

| Member | Value | Purpose |
| --- | --- | --- |
| `KIND` | `Attribute<String>` named `viaduct.kind` | Selects an artifact contract. Use a namespaced string for your own kinds. |
| `USAGE` | `"viaduct-contribution"` | The Gradle `Usage` value that separates data exchanges from JVM variants. |

`ViaductArtifacts` also defines the kinds Viaduct uses for its own transport: `schema-partition`, `central-schema`, `schema-scoping`, `schema-resources`, and `module-manifest`. Do not publish or collect those yourself; use the readers and contribution registries.

## Validation

| Element | Description |
| --- | --- |
| `validateViaductSchema` | The application's aggregate validation task. `check` depends on it. |
| `validateViaductSchemaExtensions` | Validates the application's own schema extensions in isolation. Integrated rules do not run here. |
| `viaduct.gradle.spi.ValidationRuleProvider` | Experimental. Creates a `ViaductRuleSet` for a schema. Discovered through `META-INF/services`. |
| `viaduct.gradle.spi.ViaductRuleSet` | Experimental. Supplies rules and, optionally, a private `ValidationContext`. |
| `viaduct.graphql.schema.validation.ValidationRule` | Base class for rules. |
| `viaduct.graphql.schema.validation.ValidationContext` | Carries the schema and `reportError`. |
| `viaduct.gradle.schema.SchemaScopingManifest.parse(text)` | Experimental. Decodes a scoping manifest into `viaduct.scoping.SchemaScoping`. |

Integrated rules run during assembly of both the central schema and the final schema. Standalone tasks run only on the inputs you connect.

## Manifests

| Element | Description |
| --- | --- |
| `viaduct.bootstrap.ExecutionRegistryConfigFile` | The manifest model, with `CURRENT_VERSION`, `parse`, and `toJson`. |
| `viaduct.bootstrap.NodeEntryConfig`, `FieldEntryConfig` | Node-resolver and field-resolver registrations. |
| `viaduct.bootstrap.InjectionStrategy` | `SE_DEFINED` or `NONE`. |
| `viaduct.gradle.ViaductExecutionManifests.moduleOwner(layout)` | Canonical module `tenantName` from `ViaductModulePackageLayout`, including empty suffixes. |
| `viaduct.gradle.ViaductExecutionManifests.APPLICATION_OWNER` | Reserved application `tenantName`: `viaduct.application`. |
| `viaduct.gradle.ViaductExecutionManifests.apiName(pluginId)` | Canonical `apiName` for a producer, including the reserved first-party producer identities. |
| `viaduct.engine.api.spi.ExecutorFactory` | Implemented by a runtime library to create executors from manifest entries. |
| `viaduct.service.api.spi.CodeInjector` | Supplies resolver instances. `CodeInjector.Naive` is used for `NONE`. |

The Gradle helpers are exported by `com.airbnb.viaduct.gradle:conventions`. Each producer can contribute only one manifest per module or application owner, even when it uses different contribution names. See [Manifest identity](../tenant_apis/index.md#manifest-identity).
