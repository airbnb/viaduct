---
title: Service Engineers
description: Operating a Viaduct instance.
---

As a service engineer, you manage the Viaduct service itself: integrating it into your organization's web-serving stack, configuring how tenant modules are composed, extending the schema with shared types and directives, integrating with your organization's standard dependency-injection framework, and setting up monitoring and alerting. You bridge the gap between individual tenant teams and the underlying platform, ensuring the GraphQL API performs reliably at scale. This section documents how to perform these functions. If you're looking for material on how to write application logic using the Viaduct framework, turn to the [Developers](../developers/index.md) section instead.

## What's in this section

- **[Server Integration](server_integration/index.md)** — Embed Viaduct into an HTTP framework, message consumer, or other entry point.
- **[Gradle Build](gradle_build/index.md)** — Understand the stages of a Viaduct build and set up its settings, application project and module projects.
- **[Schema Extensions](schema_extensions/index.md)** — Define application-wide custom directives and shared types available to all tenants.
- **[Dependency Injection](dependency_injection/index.md)** — Wire a DI framework (e.g., Guice, Koin, Spring) into Viaduct so resolver classes can declare constructor dependencies.
- **[Observability](observability/index.md)** — Configure metrics, error reporting, and monitoring.
- **[Multi-tenancy](multi_tenancy/index.md)** — Organize an application so multiple teams contribute independently owned tenant modules to a single unified schema.
- **[Scope Schemas](scope_schemas/index.md)** — Declare the scope IDs and scoped schemas an application can build in `scopes.yaml`.
- **[Feature Flags](feature_flags/index.md)** — Configure Viaduct feature flags.

The service API is shared by Kotlin and Java applications. Select your language in the examples; Java integration uses `CompletableFuture` for operation execution and Java adapters for coroutine-based SPIs. Build-script examples use Gradle's Kotlin DSL even when tenant code is Java.

When reading this material, click through to the linked API documentation for more details on individual classes.
