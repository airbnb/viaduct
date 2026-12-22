---
title: Tenant APIs and Manifests
description: Registering resolvers with the Viaduct engine through execution manifests, and choosing how they are instantiated.
---

The Viaduct engine learns which code resolves which field from **execution manifests**: JSON resources, generated at build time, that list resolver registrations and name the factory that turns them into executors. Viaduct's Kotlin and Java tenant APIs produce manifests for the resolvers that tenant developers write. Your plugin produces a manifest when it supplies resolvers of its own, whether it is a supplemental plugin that generates a few resolvers or a complete tenant API with its own programming model.

A module uses one primary tenant API and can also use supplemental plugins such as the fictitious persistence plugin. Combining several primary tenant APIs within one module is not supported.

## Manifest contents

Each manifest is one JSON document that deserializes to `viaduct.bootstrap.ExecutionRegistryConfigFile`:

| Member | Meaning |
| --- | --- |
| `version` | The manifest format version. Use `ExecutionRegistryConfigFile.CURRENT_VERSION`. |
| `tenantName` | The module or application owner of the registrations. Required and non-blank. |
| `apiName` | The stable name of the tenant API or plugin that produced the manifest. Required and non-blank. |
| `executorFactory` | Fully qualified name of the class that turns this manifest's entries into executors. |
| `injectionStrategy` | `SE_DEFINED` or `NONE`. Defaults to `SE_DEFINED` when omitted. See [below](#choose-an-injection-strategy). |
| `bootstrapClass` | Optional class passed to the service's injector factory. Must be omitted or `null` with `NONE`. |
| `nodes`, `fields` | The node-resolver and field-resolver registrations. |
| `namedFragments` | Fragment definitions carried to runtime for subqueries. |

Each entry in `nodes` and `fields` names the schema element it resolves, carries flags for batching and selectivity, an `attribution` string used in metrics and logs, and a `tenantAPIData` map. The engine does not interpret `tenantAPIData`; it is the private contract between your generator and your executor factory. Field entries can also declare required selection sets.

Build manifests with the shared model rather than writing JSON by hand:

```kotlin
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.FieldEntryConfig
import viaduct.bootstrap.InjectionStrategy
import viaduct.gradle.ViaductExecutionManifests

val manifest = ExecutionRegistryConfigFile(
    executorFactory = "dev.example.persistence.runtime.PersistenceExecutorFactory",
    tenantName = ViaductExecutionManifests.moduleOwner(viaduct.layout),
    apiName = ViaductExecutionManifests.apiName("dev.example.persistence"),
    injectionStrategy = InjectionStrategy.NONE,
    fields = listOf(
        FieldEntryConfig(
            typeName = "Product",
            fieldName = "inventory",
            isBatching = false,
            isSelective = false,
            attribution = "dev.example.persistence:Product.inventory",
            tenantAPIData = mapOf("table" to "product_inventory"),
        )
    ),
)
outputFile.writeText(ExecutionRegistryConfigFile.toJson(manifest))
```

The model is on the classpath of a plugin that depends on `com.airbnb.viaduct.gradle:conventions`, and it is also part of the runtime artifact. Manifests are build metadata that is regenerated on every build. They are not a durable format, so always generate them with the same Viaduct version the application runs.

### Manifest identity

A manifest is identified by the pair `(tenantName, apiName)`. Each producer can contribute only one manifest per module or application owner; duplicates fail the build when the application's manifest index is generated, and again at startup. Different contribution names or JSON filenames do not create distinct manifest identities. Combine a producer's resolver entries for one owner into a single manifest. A module can carry several manifests from different producers, for example its primary tenant API and your plugin.

Use `ViaductExecutionManifests` from `com.airbnb.viaduct.gradle:conventions` to obtain the identity values. Compute the module owner while configuring your generator and pass it as a declared task input.

For `apiName`, `ViaductExecutionManifests.apiName(pluginId)` returns the third-party plugin's versionless plugin-marker coordinate:

```text
<plugin-id>:<plugin-id>.gradle.plugin
```

For example, `dev.example.persistence:dev.example.persistence.gradle.plugin`. Viaduct's own producers use short identifiers such as `kotlin` and `java`; do not reuse those.

For `tenantName`, use `ViaductExecutionManifests.moduleOwner(viaduct.layout)`, where `viaduct` is the module's `ViaductModuleConventions`. This returns the same owner as the primary tenant API: `catalog` for the suffix `catalog`, and `shop/catalog` for the suffix `shop.catalog`. It also handles a module with an empty suffix by using the application's package prefix, with dots replaced by slashes.

## Choose an injection strategy

Resolver classes are instantiated through a `CodeInjector`. The manifest's `injectionStrategy` selects which one its executor factory receives:

| Value | Behavior |
| --- | --- |
| `SE_DEFINED` | Use the `CodeInjector` returned by the service engineer's `TenantModuleInjectorFactory`. This is the default when the member is omitted. |
| `NONE` | Use `CodeInjector.Naive`, which instantiates classes through an accessible zero-argument constructor. Independent of anything the service configures. |

**Plugin-owned code should use `NONE`**, stated explicitly. Your generated resolvers are not part of the tenant's dependency-injection graph, and the service engineer's injector should not be asked to construct them. With `NONE`:

- `bootstrapClass` must be omitted or `null`. A non-null bootstrap class is rejected.
- The manifest must carry an explicit `version` equal to `CURRENT_VERSION`. The shared model writes one for you.
- Resolver classes need accessible zero-argument constructors.
- The manifest loads whether or not the service supplies a `TenantModuleInjectorFactory`.

A primary tenant API, which generates manifests for code that tenants write, uses `SE_DEFINED` so that tenant resolvers can take part in the service's dependency injection. For those manifests:

- Viaduct groups them by `tenantName` and calls `TenantModuleInjectorFactory.bootstrap(tenantName, tenantBootstrapClass)` once per tenant. All of a tenant's `SE_DEFINED` manifests share the returned injector.
- If several of a tenant's manifests name a bootstrap class, they must name the same one.
- After every tenant is bootstrapped, `onBootstrapComplete()` runs, and only then are executor factories constructed.
- If the service configures no injector factory, `SE_DEFINED` manifests found on the classpath are skipped with a warning.

The strategy is selected by this member alone. It is not inferred from the resource path, the `tenantName`, or the absence of a bootstrap class. Manifests with `NONE` and `SE_DEFINED` can share a `tenantName` without sharing an injector. Custom injectors supplied by plugins are not supported.

See [Dependency Injection](../../service_engineers/dependency_injection/index.md) for the service engineer's side of this contract.

## Contribute module manifests

In a module plugin, create a contribution in `moduleManifests`, point your generator at it, and register the output:

```kotlin
val contribution = viaduct.moduleManifests.create(
    pluginId = "dev.example.persistence",
    name = "execution-registry",
)
val generateManifest = project.tasks.register<GeneratePersistenceManifest>("generatePersistenceManifest") {
    outputDirectory.set(contribution.outputDirectory)
}
contribution.from(project.files(generateManifest.flatMap { it.outputDirectory }))
```

`GeneratePersistenceManifest` is your task, with declared inputs and outputs. It writes `.json` files, with relative names, into the supplied directory.

Name a module's manifest `<full-tenant-package>.json`, using `viaduct.layout.fullTenantPackage`; for example, `com.example.catalog.json`. Application assembly checks this name against the declared module layout, including modules with an empty package suffix. When a caller supplies a package prefix to runtime manifest discovery, that filename determines whether the module's manifest is selected. Prefixes match complete package boundaries: `com.example` includes `com.example.catalog`, but excludes `com.exampleish`.

Registering the contribution does three things:

- It transports the manifest to the application, where it is included in the application's manifest index.
- It packages the JSON into the module's JAR, under `META-INF/viaduct/`.
- It adds a resources-only JAR to the module's runtime classpaths, so tests and IDE launches that run from class directories see the same resource entries as production.

Register the manifest once. Do not also copy it into a source set's resources, and do not hardwire `META-INF/viaduct` paths.

Manifest contributions require the project to have a `main` JVM source set, because the manifest must be packaged with the code it names. Apply a JVM plugin.

Manifest generation can depend on the module's compiler outputs. If it does, depend on the compiler's outputs directly rather than on a lifecycle task such as `classes` or `jar`. Those tasks also package the manifest, and depending on them creates a cycle.

## Produce application-owned manifests

An application plugin uses `applicationManifests`, which works the same way:

```kotlin
val contribution = viaduct.applicationManifests.create(
    pluginId = "dev.example.directory",
    name = "execution-registry",
)
val generate = project.tasks.register<GenerateDirectoryManifest>("generateDirectoryManifest") {
    outputDirectory.set(contribution.outputDirectory)
}
contribution.from(project.files(generate.flatMap { it.outputDirectory }))
```

Viaduct includes these manifests in the application's manifest index and packages them in the application's JAR. No extra tenant module is needed.

Application-owned manifests are always included during indexed runtime discovery, even when a caller filters module manifests by package prefix. Their filenames can be any relative `.json` names; they do not represent tenant packages. Application-wide resolvers therefore remain available regardless of which module packages the caller selects.

Set `tenantName` to `ViaductExecutionManifests.APPLICATION_OWNER`, the reserved owner `viaduct.application`, and `apiName` to `ViaductExecutionManifests.apiName(pluginId)`. Use `InjectionStrategy.NONE` and no bootstrap class. Every application plugin uses that application owner; distinct producers have distinct `apiName`s. Each producer contributes one application manifest, combining all of its application-owned resolver entries.

This is how the fictitious directory plugin makes its `Query.directory` field executable: it [contributes the field](../final_schema/index.md) to the final schema, [generates a resolver](../generated_code/index.md#example-application-owned-resolvers) into the application's source set, and emits a manifest that registers the resolver.

## Register resolvers only for schema you own

Each field and each node type can have only one resolver. The engine rejects duplicate registrations when it builds its resolver registry at startup. File order does not establish precedence between manifests.

So that plugins compose, register resolvers only for schema elements your plugin or its module owns:

- A module manifest registers resolvers for fields defined in that module's SDL, including SDL your plugin generated for the module. A module that extends another module's type with a new field owns that field, and not the rest of the type.
- Adding a directive to an existing field does not make the field yours.
- A node resolver belongs with the definition of the node type.
- An application manifest registers resolvers for application-owned schema, such as fields an application plugin added to the final schema. It should not register resolvers for a module's fields or node types.

## Connect runtime support

A manifest names classes; it does not deliver them. Three kinds of code are involved, and each is delivered by ordinary JVM means:

- **Resolver implementations** named by a manifest must be compiled into the owning project's outputs: the module JAR for a module manifest, the application JAR for an application manifest.
- **The executor factory** usually lives in a runtime library that your plugin publishes separately. It need not be copied into each module.
- **Shared helpers** are ordinary runtime dependencies of the owning project.

Your Gradle plugin's own implementation dependencies do not become application runtime dependencies. If your generated code needs a runtime library, your plugin, or the build author, must add it to the owning project's configurations.

The executor factory implements `viaduct.engine.api.spi.ExecutorFactory`. The engine constructs it reflectively with two arguments, the selected `CodeInjector` and the manifest's `ExecutionRegistryConfigFile`, and then asks it for an executor for each entry:

```kotlin
class PersistenceExecutorFactory(
    private val injector: CodeInjector,
    private val config: ExecutionRegistryConfigFile,
) : ExecutorFactory {
    override fun createFieldResolverExecutor(
        configData: FieldEntryConfig,
        schema: EngineSchema,
    ): FieldResolverExecutor = TODO("interpret configData.tenantAPIData")

    override fun createNodeResolverExecutor(
        configData: NodeEntryConfig,
        schema: EngineSchema,
    ): NodeResolverExecutor = TODO("interpret configData.tenantAPIData")
}
```

Obtain resolver instances from the supplied injector with `injector.getProvider(resolverClass)`, whichever strategy the manifest selected.

Compile runtime libraries against `com.airbnb.viaduct:runtime:<viaduct-version>`, which supplies the engine and service interfaces, the default `CodeInjector`, and the manifest model. Use the same Viaduct version at build time and at runtime.
