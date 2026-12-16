# Viaduct plugins and the build process: a shared conceptual model

## Plugin overview

Viaduct's Gradle plugins organize an application's schema, tenant modules, and generated code into a build:

- **Settings plugins** declare the application's projects and make language bindings available. The topology supplies the application package prefix and each module's package suffix. Enable `com.airbnb.viaduct.kotlinapi` and/or `com.airbnb.viaduct.javaapi` through `usePlugin` in each application's settings declaration. This makes the matching GRT variants available.
- **Module language plugins** select a tenant module's language and wire its compilation and resolver generation. Apply `com.airbnb.viaduct.module-kotlin-gradle-plugin` or `com.airbnb.viaduct.module-java-gradle-plugin` in that module's build script.
- An **application extension plugin** provides optional application features such as federation. Extension plugins can also provide module features, such as persistence. The extension scope determines where its project plugin runs.

Settings installs the language-neutral application and module conventions on declared projects before the project build scripts run. The conventions coordinate schema, manifest transport and validation. An application may use separate Java and Kotlin modules or contain a tenant module in the application project itself.

For build-script changes, see [Migrating an Existing Build](../../docs/docs/docs/service_engineers/multi_tenancy/index.md#migrating-an-existing-build).

## Enabling tenant APIs

Apply the Viaduct settings plugin, then enable each capability inside its application declaration. The Kotlin and Java language plugins ship with the settings plugin, so they need no declaration of their own. An extension plugin published as a separate artifact must be declared in the settings `plugins` block, which puts it on the settings classpath and applies it to the build as a whole. A settings plugin therefore does nothing in `apply` beyond calling `registerViaductPlugin`; `usePlugin` alone decides which applications it affects:

```kotlin
pluginManagement {
    val viaductVersion: String by settings
    plugins {
        id("com.airbnb.viaduct.settings-gradle-plugin") version viaductVersion
    }
}
plugins {
    id("com.airbnb.viaduct.settings-gradle-plugin")
}
includeViaductApplication {
    usePlugin("com.airbnb.viaduct.kotlinapi")
    usePlugin("com.airbnb.viaduct.javaapi")
    project(":service")
    modulePackagePrefix("example.service")
    includeModule {
        project(":service:tenant")
        modulePackageSuffix("tenant")
    }
}
```

A module applies its module language plugin, along with the JVM and processor plugins it needs. The owning application must enable the corresponding settings plugin with `usePlugin`. A schema-only build can use the neutral conventions without choosing a language.

```kotlin
plugins {
    kotlin("jvm") version "<kotlin-version>"
    id("com.google.devtools.ksp") version "<ksp-version>"
    id("com.airbnb.viaduct.module-kotlin-gradle-plugin") version "<viaduct-version>"
}
```

The `conventions` artifact contains the language settings plugins, neutral conventions, and application-side generators. The module language plugins ship in separate artifacts so consumers can request their versions and the Kotlin module language plugin can use the consumer's Kotlin Gradle plugin.

An application still applies its hosting and JVM plugins and declares its runtime dependencies. The neutral conventions helper does not apply a language or hosting plugin.

## Public contracts and installation

The [public conventions](../common/src/main/kotlin/viaduct/gradle/ViaductConventions.kt) are available as typed extensions:

| Extension type | Providers and values |
| --- | --- |
| `ViaductApplicationConventions` | `modules`, `modulePackagePrefix`, `centralSchemaFiles`, `finalSchemaFiles`, `schemaScopingManifestFiles`, `pluginSchema`, `pluginFinalSchema`, `applicationManifests`, `schemaValidationPlugins` |
| `ViaductModuleConventions` | `application`, `schemaSources`, `centralSchemaFiles`, `schemaScopingManifestFiles`, `moduleManifests`, `layout` |

The `application`, `modules` and `schemaValidationPlugins` members are declarable dependency buckets exposed as `NamedDomainObjectProvider<Configuration>`. Plugins use ordinary attributed configurations for their private artifact exchanges without inspecting another project's mutable model.

`centralSchemaFiles` and `finalSchemaFiles` are lazy `FileTree` readers retaining canonical relative paths and validation-task dependencies. `schemaSources` is the configurable local `SourceDirectorySet` used by partition preparation; it defaults to `src/main/viaduct/schema` and `**/*.graphqls`, honors configured roots and filters, and excludes registered generated contributions. `schemaScopingManifestFiles` supplies zero or one file independently of schema assembly and compilation. Decode it during task execution with `viaduct.gradle.schema.SchemaScopingManifest.parse(text)`, which returns the shared `SchemaScoping` model.

All five contribution registries use `create(pluginId, name)` and return a contribution with an exclusive `outputDirectory: Provider<Directory>` and `from(files: FileCollection)`. The registries are `Project.viaductSchemaContributions`, application `pluginSchema`, application `pluginFinalSchema`, module `moduleManifests`, and application `applicationManifests`. The central `pluginSchema` registry also supports `bundled(pluginId, name)` for source-origin SDL.

```kotlin
val viaduct = extensions.getByType<ViaductApplicationConventions>()
val contribution = viaduct.pluginFinalSchema.create("dev.example.plugin", "additions")
val generate = tasks.register<GenerateAdditions>("generateAdditions") {
    schemaFiles.from(viaduct.centralSchemaFiles)
    outputDirectory.set(contribution.outputDirectory)
}
contribution.from(files(generate.flatMap { it.outputDirectory }))
```

Declaring a contribution does not run a producer. Register the actual task output to retain its dependencies. Directory inputs preserve relative paths; individual files retain their filename. Duplicate portable declarations and canonical output paths fail. Viaduct derives owner, origin and contribution-name subtrees and arranges category-specific transport and packaging.

A third-party settings plugin calls `Settings.registerViaductPlugin(id, applicationPlugin, moduleStubPlugin)` synchronously from its `apply` method. The required `applicationPlugin` parameter names the project plugin class that settings installs on the application project. The `moduleStubPlugin` parameter is optional. `usePlugin(id)` applies the settings plugin and verifies that registration completed before `apply` returned. Identical registrations and repeated use within an application are harmless. Conflicting registrations fail with the plugin ID.

After validating all declarations, the settings plugin uses Gradle's isolated project lifecycle callback to install conventions, the project plugins registered for the selected bindings and extensions, and optional module stubs. Each application chooses its own bindings and extensions. A stub can publish an empty contribution variant so applications can resolve that contribution from every declared module before any module opts into its real plugin.

## Three build stages

A Viaduct application build consists of three logical stages based on artifact dependencies:

```text
module schema partitions + application schema + built-in schema + plugin SDL
                              |
                              v
                    CENTRAL-SCHEMA STAGE
             validated central schema + GRT variants
                       |                  |
                       v                  |
                  MODULE STAGE            |
            compiled code + manifests     |
                       |                  |
                       +---------+--------+
                                 |
                                 v
                 APPLICATION ASSEMBLY STAGE <-- plugin final SDL
      manifest index + final-schema resources + runtime libraries
```

Gradle represents these dependencies through configurations and task-output providers. A producer exposes an artifact through a consumable configuration. A consumer declares a dependency and selects variants through a resolvable configuration. Providers carry the dependencies on producing tasks.

### 1. Central-schema stage

This stage combines module schema partitions, application-owned schema, Viaduct built-in definitions, and plugin SDL, then validates the result. Application-side plugins contribute SDL through `pluginSchema`; module-extension plugins can also supply SDL through the existing schema-contribution API. The central schema is a directory of SDL files preserving their source provenance so downstream tooling can identify tenant ownership and the plugin supplying a declaration.

The application conventions populate `modules` from settings declarations and collect private schema-partition variants. Modules consume the owning application's validated schema through `centralSchemaFiles`; prepared partitions and attributed transports remain private. Schema preparation runs before module compilation and must not depend on generated resolver bases or compiled module code.

Schema and manifest metadata use the public `ViaductArtifacts.KIND` attribute (`viaduct.kind`) and `Usage=viaduct-contribution`. Each incoming metadata configuration is non-transitive:

| Artifact | `viaduct.kind` |
| --- | --- |
| Module schema partition | `schema-partition` |
| Central schema directory | `central-schema` |
| Module manifest directory | `module-manifest` |
| Schema resource JAR | `schema-resources` |

Language generators consume the central schema and expose GRT JARs using ordinary JVM `java-api` and `java-runtime` variants with capabilities `com.airbnb.viaduct:kotlin-grt` and `com.airbnb.viaduct:java-grt`. Module plugins copy the public owning-application dependency and request their language capability. A module's `implementation` inherits that declaration, making the same GRT library available at compile time and runtime.

GRT JARs contain classes only. Application assembly packages the final schema and indexes in the application artifact, and supplies resources-only JARs for local execution.

#### Schema provenance and ownership

Viaduct-format resources use `viaduct/<artifact-type>/<scope>/<origin>/<relative-path>` beneath their declared task-owned directory artifact root. Scope is `module/<module-id>`, `plugin/<plugin-id>`, or `application`; origin is `source` or `generated/<generator-plugin-id>`.

| Resource | Canonical path beneath the artifact root |
| --- | --- |
| Prepared tenant SDL | `viaduct/schema/module/<module-id>/source/<relative-path>` |
| Prepared application base SDL | `viaduct/schema/application/source/schemabase/<relative-path>` |
| Prepared application common SDL | `viaduct/schema/application/source/common/<relative-path>` |
| Prepared bundled plugin SDL | `viaduct/schema/plugin/<plugin-id>/source/<relative-path>` |
| Prepared generated plugin SDL | `viaduct/schema/plugin/<plugin-id>/generated/<generator-plugin-id>/<relative-path>` |
| Final-schema additions | `viaduct/final-schema-contribution/plugin/<plugin-id>/generated/<generator-plugin-id>/<relative-path>` |
| Central SDL | `viaduct/central-schema/<scope>/<origin>/<relative-path>` |
| Final SDL | `viaduct/final-schema/<scope>/<origin>/<relative-path>` |
| Module execution manifest | `viaduct/execution-manifest/module/<module-id>/generated/<generator-plugin-id>/<full-tenant-package>.json` |
| Scoping manifest | `viaduct/schema-scoping-manifest/application/generated/viaduct.core/schema-scoping.json` |
| Schema index | `viaduct/resource-index/application/generated/viaduct.core/schema-v1.index` |
| Execution-registry index | `viaduct/resource-index/application/generated/viaduct.core/execution-registry-v1.index` |

The module ID is the configured module package suffix, with dots retained as literal characters. An empty suffix identifies the sole module by the application package prefix; settings reject a blank prefix and reject an empty suffix alongside sibling modules. Shared package-to-module identity is used by schema provenance, resolver generation, and manifest assembly. Generated SDL replaces `source` with `generated/<generator-plugin-id>` under the same owner. The reserved framework producer is `viaduct.core`; generated built-in SDL is `viaduct/central-schema/plugin/viaduct.core/generated/viaduct.core/BUILTIN_SCHEMA.graphqls`. Contributions cannot claim that producer identity. Plugin IDs remain literal components; a manifest's `apiName` is a separate identity.

Contribution objects supply exclusive writable leaf directories and register their actual task outputs. A stable contribution name begins each contributed relative path. Each task owns its staging root. Staging preserves original SDL bytes and meaningful relative directories and removes stale files. Central and final assembly translate only the artifact-type component, retaining owner, origin and filename. Checkout-specific source-location metadata travels separately for Problems reporting and is excluded from cached schema artifacts.

IDs use ASCII letters, digits, dots, underscores and hyphens and contain a letter or digit. Paths reject traversal, empty components, unsafe filenames, trailing dots/spaces and platform-reserved names. Collection rejects duplicate canonical paths after NFC normalization and case normalization, identifying both contributors. Directory collectors consume roots containing `viaduct/...`; JAR collectors remove exactly one `META-INF/` prefix before validating the same identity.

Generation and staging outputs contain no `META-INF/` directory. Archive packaging adds that prefix exactly once; indexes contain the complete archive entry names. Build-only prepared and central SDL are not runtime resources. Final SDL is authoritative at runtime, with generated built-ins excluded because runtime supplies them.

#### Restricted plugin scalars

A plugin can define a scalar for use in directive arguments and field arguments declared by that same plugin. This restriction follows the supplying plugin's provenance, including for generated SDL, and applies through list and non-null wrappers. Such a scalar cannot type a field's return value, an input-object field, or an argument declared by a tenant or another plugin. A tenant can still apply the supplying plugin's directives and provide values for those arguments.

Plugin scalars use a fixed JSON value representation: Java `Object` or Kotlin `Any`, with list and nullability wrappers preserved. Runtime coercion handles JSON primitives, objects, arrays, and nested nulls. These scalars do not introduce a general scalar-to-JVM-type mapping SPI; the plugin remains responsible for checks specific to its scalar's values.

### 2. Module stage

The Kotlin and Java module language plugins generate resolver bases and extract resolver descriptors through Kotlin Symbol Processing (KSP) or Java annotation processing. Manifest assembly uses the central schema to validate resolver selections, including required selection sets, and determine tenant-local field ownership.

The module language plugin registers its generated JSON through `moduleManifests.create(pluginId, "resolvers")`. The Kotlin and Java generators use producer IDs `com.airbnb.viaduct.module-gradle-plugin` and `com.airbnb.viaduct.module-java-gradle-plugin`. The Kotlin producer ID is fixed at the retired marker's value so existing manifest paths remain valid when the Gradle marker changes. The module JAR adds `META-INF/` when copying the manifest alongside compiled tenant code. Existing first-party local execution uses a resources-only JAR with the same entries on source-set runtime classpaths. The generated directory itself remains unprefixed.

Framework generators resolve these roots through `layout.buildDirectory`:

| Output | Root |
| --- | --- |
| Java GRT source | `generated/sources/viaduct/grt/java/main` |
| Java GRT bytecode | `classes/viaduct/grt/java/main` |
| Kotlin GRT bytecode | `classes/viaduct/grt/kotlin/main` |
| Java resolver-base source | `generated/sources/viaduct/resolver-bases/java/main` |
| Kotlin resolver-base source | `generated/sources/viaduct/resolver-bases/kotlin/main` |

Files beneath these roots follow package paths. GRT packages remain `viaduct.java.grts` and `viaduct.api.grts`; resolver bases remain `<full-module-package>.resolverbases`. Dedicated source and bytecode tasks own disjoint directories and remove stale output, including after package renames. Registered source roots and active JVM GRT variants retain their task dependencies, so module compilation does not depend on application classes or its JAR.

Generated resolver-base directories are added to the appropriate source sets. Task-output providers connect schema assembly, generation, compilation, descriptor extraction, and manifest assembly in dependency order. See [the KSP pipeline](../../impldocs/execution-registry-ksp-pipeline.md) for descriptor extraction and stale-output handling.

### 3. Application assembly stage

This stage assembles the final schema as well as the runtime artifacts. A plugin can derive additional SDL from `centralSchemaFiles` and contribute its output through `pluginFinalSchema`. `assembleViaductFinalSchema` combines those additions with the unchanged central SDL, validates the complete result, and exposes it through `finalSchemaFiles`. Final additions do not feed back into central-schema assembly, GRT generation, resolver-base generation, or module manifest assembly. They extend the schema packaged for runtime without introducing a schema-generation cycle.

Viaduct packages validated final SDL, scope definitions, resource indexes and application manifests in the owning application JAR. Module manifests remain with their owning module code. Private manifest transport feeds index generation without requiring the owning JAR, so compiler-dependent manifest generation does not create a packaging cycle. The collector retains the existing manifest model and duplicate-key validation; new identity and injection semantics are a separate change.

For local execution against class directories, source-set runtime classpaths include resources-only JARs with the same entry names. They are source-set additions, rather than exported runtime dependency declarations, so consuming a packaged project JAR does not also receive its local resource JAR. The `classes` lifecycle and IDEA sync/build task triggers generate resources before delegated IDE launches. Compiler-dependent producers must depend on compiler outputs rather than the `classes`, `jar`, test or run lifecycle they support. Module test classpaths obtain application schema resources without depending on application classes.

The application's `runtimeOnly` inherits its declared module dependencies. Each module exposes artifactless metadata identifying its required GRT languages. The application resolves that metadata non-transitively and combines it with any same-project module requirements to connect only the required local GRT task outputs to `api`. Application compilation therefore does not resolve module runtime dependencies or require compiled tenant code. Enabling an unused tenant API does not add its GRTs to either classpath.

The service engineer chooses the hosting framework, entry point, and distribution plugins that assemble the runnable service. See [bootstrap identity](../../impldocs/execution-registry-bootstrap.md) for runtime manifest loading.

## Apollo schema generation

The `com.airbnb.viaduct.apollo-schema` settings capability derives Apollo protocol SDL from the validated central schema and contributes it through `pluginFinalSchema`. It provides schema generation; executable subgraph support and runtime resolvers are supplied separately.

Only central-schema keys contribute entity membership. An object qualifies when any of its keys has `resolvable: true` or omits `resolvable`, whose declaration must default to `true`. A mixed-key object remains an entity even if another key sets `resolvable: false`. Interface keys, including keys on interface extensions, are validated but do not create union members.

In scoped applications, the synthetic `_Entity` union uses `@scope(to: ["*"])` so it can contain entities outside the query root's scopes. `_Service` and the generated root fields retain the root's scopes. Projection filters union members to the selected scopes and removes `_Entity` and `_entities` when no members remain.

Loading this final schema without companion runtime executors fails the service's default strict startup validation: `GraphQLBuildError` wraps `MissingResolversException` for `_Service.sdl`, the query root's `_service`, and `_entities` when present. The plugin installs no executors, and successful schema packaging does not establish runtime compatibility. Executable applications must supply the separate runtime integration; accepting final-schema types without tenant GRTs and implementing these fields belong to that integration's tests. See [missing-resolver validation](../../core/engine/runtime/src/main/kotlin/viaduct/engine/runtime/tenantloading/MissingResolverValidator.kt).

Applications supply the Apollo directive declarations through their central-schema inputs. The selected key directive must be declared even when no object uses it. For a namespaced or aliased key, configure the application task to match its declaration:

```kotlin
tasks.named<viaduct.gradle.apollo.GenerateApolloSchema>("generateApolloSchema") {
    keyDirectiveName.set("apollo__key")
}
```

## Schema validation

Central and final assembly both run structural schema checks, built-in Viaduct rules, plugin rules, and validation of declared scoped schemas. Validation is part of each assembly task, so consumers of that task's schema output depend on its successful validation. Final assembly revalidates the combined schema and attributes failures introduced by final additions to the contributing plugins, retaining central source locations as context.

Plugins add validation rule libraries to `schemaValidationPlugins`. Viaduct resolves those libraries and their transitive runtime dependencies for both assembly tasks and discovers providers through `META-INF/services/viaduct.gradle.spi.ValidationRuleProvider`. This is an experimental SPI: `ValidationRuleProvider.createRuleSet(schema)` returns the top-level `viaduct.gradle.spi.ViaductRuleSet`. A rule set supplies rules and can use the shared validation context or supply its own context for a separate traversal. Rule IDs must be nonblank and unique across built-in and plugin rules; invalid provider contracts fail the build with the provider's identity.

`validateViaductSchema` aggregates central and final assembly, and `check` depends on it. Plugins can attach standalone checks to this aggregate, but that does not make those checks dependencies of every schema consumer. Checks that gate schema consumption belong in the integrated validation SPI or require explicit task dependencies.

## Stage boundaries and the development loop

For an application that also contains tenant code in the same project, the conventions connect local schema, GRT, and manifest outputs through task-output providers instead of self-referential project dependencies.

The central- and final-schema assembly tasks declare their inputs and outputs and are cacheable. Gradle can skip them when inputs and outputs are unchanged, or restore a matching result from the build cache. When either executes, it assembles and validates its entire schema, even if only one input changed.

Editing only a resolver implementation does not rerun schema assembly unless a plugin derives changed SDL from that source. Changes to the central schema or GRTs can invalidate downstream generation and compilation in several modules.

Changes confined to final-schema inputs invalidate final assembly and runtime schema packaging without changing the central schema used by module generators. Plugins deriving final SDL from the central schema depend on the central output and contribute their own task-output providers, keeping this flow one-way.

The convention and registration contracts support plugin SDL, restricted plugin scalars, integrated validation, and final-schema assembly. Federation semantics and executable federation runtime behavior remain separate work built on these mechanisms.

## Migration from the former public boundary

These source and binary breaks ship together with matching build-time and runtime versions. Historical plugin publications remain available; new releases stop publishing the retired markers.

| Retired ID, type or member | Replacement |
| --- | --- |
| `com.airbnb.viaduct.application-gradle-plugin`, `ViaductApplicationPlugin` | Enable `com.airbnb.viaduct.kotlinapi` and/or `com.airbnb.viaduct.javaapi` through settings `usePlugin` |
| `com.airbnb.viaduct.metamodule-gradle-plugin`, `ViaductMetamodulePlugin` | Tenant API plugins apply `ViaductModuleConventionsPlugin` directly |
| `ViaductApplicationExtension` | Typed `ViaductApplicationConventions` under the retained `viaductApplication` name |
| `ViaductMetamoduleExtension`, `viaductMetamodule` | Typed `ViaductModuleConventions` under `viaductModule` |
| `ViaductModuleConventionsPlugin.ID`, `ViaductModuleConventionsPlugin.EXTENSION_NAME` | Settings installs module conventions; obtain `ViaductModuleConventions` by type |
| Metamodule `layout` | Module conventions `layout` |
| Metamodule `applicationProjectPath` | Module conventions `application` dependency bucket |
| Metamodule `centralSchemaConfiguration`, module `centralSchemaIn`, application `centralSchemaDirectory` | `centralSchemaFiles` |
| Application `finalSchemaDirectory` | `finalSchemaFiles` |
| Application `allSchemaPartitionsIn`, module `schemaPartition` | Private framework transport; local reads use `schemaSources`, generated SDL uses contribution objects |
| Application `centralSchema` | Framework-owned publication; consume `centralSchemaFiles` |
| Application `allModuleManifestsIn`, configuration-valued module `moduleManifests` | `moduleManifests.create(pluginId, name)` and automatic collection |
| `CopySpec`-valued `pluginSchema` and `pluginFinalSchema` | Named contribution objects; central bundled SDL uses `pluginSchema.bundled` |
| `ViaductSchemaContributions.register(pluginId, files)` | `create(pluginId, name).from(files)` |
| `viaductApplicationOutputs`, `VIADUCT_APPLICATION_OUTPUTS_EXTENSION_NAME`, `ViaductApplicationOutputProviders` | `centralSchemaFiles` for SDL; ordinary JVM GRT variants/capabilities for generated types |

Application and tenant projects retain their own Java/Kotlin, KSP and hosting plugins. Configuration and resource registration do not supply resolver code dependencies or compile third-party generated sources.
