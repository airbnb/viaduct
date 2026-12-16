---
title: Multi-tenancy
description: Organizing a Viaduct application so multiple teams contribute independently owned schema partitions and resolvers to one composed schema.
---

Viaduct multi-tenancy lets multiple teams contribute independently owned GraphQL schema partitions and resolver code to one Viaduct application.

A *tenant* is a module project owned by one team. It contributes a schema partition and the resolver implementations for that partition. The application project builds the `Viaduct` runtime that serves the schema composed from all tenants.

This page covers the choices a service engineer makes when many teams share one application: how to lay out tenants, how their schemas compose, and what belongs where. The mechanics of the build, including the settings topology and the build scripts for application and module projects, are covered in [Gradle Build](../gradle_build/index.md). For resolver authoring patterns, see the [Developers](../../developers/index.md) section. For a worked example, see the [Star Wars tutorial](../../../getting_started/starwars/index.md).

## Recommended Project Shape

Use a Gradle multi-project build. One common shape is:

```text
settings.gradle.kts
build.gradle.kts                         # application project
common/build.gradle.kts                  # optional shared JVM code, not a Viaduct tenant
tenants/catalog/build.gradle.kts         # tenant project
tenants/orders/build.gradle.kts          # tenant project
tenants/users/build.gradle.kts           # tenant project
```

Each tenant project is declared as a module in the [settings topology](../gradle_build/index.md#settings-topology) and applies a module language plugin. Shared library projects do not apply Viaduct plugins.

## Schema Composition Across Tenants

Each tenant contributes SDL files. During the build, Viaduct assembles those schema partitions into one central schema, which is the schema the application serves. A type defined in one tenant can be referenced or extended by another tenant because all partitions contribute to the same central schema.

For example, one tenant can define a type:

```graphql title="tenants/catalog/src/main/viaduct/schema/Product.graphqls"
type Product @scope(to: ["default"]) {
  id: ID!
  title: String!
}
```

Another tenant can extend it:

```graphql title="tenants/orders/src/main/viaduct/schema/ProductOrderFields.graphqls"
extend type Product @scope(to: ["default"]) {
  recentOrders: [Order!]! @resolver
}
```

This is schema composition, not Gradle dependency resolution. GraphQL type visibility comes from central schema assembly, not from tenant-to-tenant Gradle dependencies. If tenant code needs to call Java or Kotlin classes from another project, model that as a normal Gradle dependency.

## Source Layout Choices

Choose a layout that makes ownership and build behavior obvious. Good layouts usually have these properties:

- Tenant projects are small enough that one team can own their schema and resolver code.
- Shared JVM code lives in ordinary library projects, separate from tenant schema partitions.
- Tenant project names and package suffixes are stable, because they shape generated code and resolver discovery.
- The settings topology lists every tenant served by the application.
- The application project is the only place that owns runtime integration decisions.

### Organizing Large Schemas by Domain

For large schemas, use ordinary source layout and package naming to group tenants by domain or subdomain. The intermediate directories do not need to be Gradle projects; they can simply create a readable namespace.

```text
tenants/
  finance/
    accountspayable/
    accountsreceivable/
```

In that layout, the tenant modules might use settings-topology package suffixes such as:

```kotlin
modulePackageSuffix("finance.accountspayable")
```

and:

```kotlin
modulePackageSuffix("finance.accountsreceivable")
```

This keeps generated code and resolver discovery aligned with the ownership structure without implying that every directory is a Gradle project.

## What Belongs in Each Project

Application project:

- web server or message consumer entry point
- `BasicViaductFactory` or `ViaductBuilder` configuration
- dependency injection integration (see [Dependency Injection](../dependency_injection/index.md) for sharing an injector across tenants)
- [schema extensions](../schema_extensions/index.md) shared by all tenants
- scope definitions in `src/main/viaduct/scopes.yaml` (see [Scope Schemas](../scope_schemas/index.md))
- observability, error handling, feature flag and deployment configuration

Tenant project:

- GraphQL SDL for one owned slice of the central schema
- resolvers for fields declared by that tenant
- tenant-local tests
- tenant-specific data loaders or adapters when they are not shared elsewhere

Shared library project:

- domain models shared by multiple tenants
- backend clients used by multiple tenants
- framework-neutral utilities
- no Viaduct plugin unless the project also contributes SDL and resolvers

## Common Mistake: Treating Schema Composition as a Gradle Dependency Graph

Tenant projects build independently as Gradle projects. Viaduct assembles their schema partitions into the central schema at the application level. Do not add tenant-to-tenant Gradle dependencies to make one tenant's GraphQL types visible to another.

Use normal Gradle dependencies only for ordinary JVM code dependencies.

## See Also

- [Gradle Build](../gradle_build/index.md)
- [Star Wars Architecture: Tenants](../../../getting_started/starwars/architecture/tenants.md)
- [Developers: Scopes](../../developers/scopes/index.md)
- [Scope Schemas](../scope_schemas/index.md)
- [Dependency Injection](../dependency_injection/index.md)
