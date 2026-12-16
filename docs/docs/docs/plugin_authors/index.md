---
title: Plugin Authors
description: Writing Gradle plugins that extend the build of a Viaduct application.
---

As a plugin author, you write Gradle plugins that extend Viaduct applications. Your plugin might introduce schema directives, validate an application's schema, generate tenant code, aggregate module metadata, or implement a whole new tenant API. [Service engineers](../service_engineers/index.md) enable your plugin for an application; [developers](../developers/index.md) can adopt its module-level features in their own tenant modules.

This section assumes you are familiar with Viaduct's [Gradle build process](../service_engineers/gradle_build/index.md). It also assumes you are familiar with Gradle tasks, lazy properties, configurations, and plugin development. The examples implement ordinary Gradle plugins in Kotlin and assume separate Gradle projects for the application and its tenant modules. The plugin names used in the examples, such as `dev.example.labels` and `dev.example.persistence`, are fictitious.

## How a plugin participates in the build

A Viaduct build has three stages, ordered by artifact dependencies:

![The three stages of a Viaduct build: inputs, including plugin SDL, feed the central-schema stage, whose output feeds the module stage and the application-assembly stage](build-stages.svg)

- The **central-schema stage** collects schema partitions and plugin SDL, assembles and validates the central schema, and makes it available to module builds.
- The **module stage** consumes that schema for generation, compilation, and local checks.
- The **application-assembly stage** consumes module outputs and the central schema to produce application-wide resources and the final application schema.

A plugin can contribute to any of these stages. The one rule that holds everywhere is that information flows downward: nothing produced by a later stage can become an input to an earlier one.

## The parts of a plugin

Your plugin can contain several Gradle plugin implementations:

| Component | What you implement | How it is installed |
| --- | --- | --- |
| Settings plugin | Registers the application plugin class and an optional module stub class. | The service engineer selects your settings-plugin ID with `usePlugin`. |
| Application plugin | Application-wide schema inputs, tasks, and validation. Consumes artifacts from modules and produces artifacts for them. | Viaduct installs it in the application project of each application that selected your settings plugin. |
| Module plugin, when needed | Tenant-facing configuration and module tasks. Produces artifacts for the application and can consume artifacts from it. | The tenant developer applies its plugin ID in the module's build file. |
| Module stub plugin, when needed | Empty producers: the same outgoing variants as the module plugin, with no artifacts, so the application can collect from modules that don't apply the module plugin. | Viaduct installs it in every module of a selecting application. |

An application-only plugin needs just the first two.

Viaduct provides two language-neutral foundations, `ViaductApplicationConventionsPlugin` and `ViaductModuleConventionsPlugin`. They register typed extension objects and a small set of dependency buckets. Your plugins build on them with ordinary Gradle abstractions: tasks, providers, configurations, source sets, and JVM dependencies.

The division of labor throughout this section is:

| Responsibility | Example |
| --- | --- |
| **You implement the functionality.** | Parse SQL, generate a model, validate a directive, or implement runtime behavior. |
| **Viaduct provides the integration point.** | Schema file readers, resource contribution objects, dependency buckets, and the validation SPI. |
| **You connect them with Gradle.** | Declare task inputs and outputs, register contributions, or publish private attributed variants. |

Each plugin configures only its own project. Viaduct transports schema and manifest resources across projects; your private exchanges use ordinary attributed configurations. Plugins consume declared inputs rather than inspecting another project's extensions or tasks, which keeps them compatible with Gradle's Isolated Projects model.

## What's in this section

- **[Your First Plugin](first_plugin/index.md)** — Build an application-only plugin that adds a directive and a check for it.
- **[Conventions and Contributions](conventions/index.md)** — Read Viaduct's schema files and register task-owned contributions.
- **[Extending the Central Schema](central_schema/index.md)** — Supply bundled or generated SDL, and define restricted custom scalars.
- **[Validating Schemas](schema_validation/index.md)** — Add standalone validation tasks or integrated validation rules.
- **[Extending the Final Schema](final_schema/index.md)** — Derive additional SDL from the validated central schema.
- **[Artifact Exchanges](artifact_exchanges/index.md)** — Flow your own artifacts between module and application plugins.
- **[Generated Code](generated_code/index.md)** — Generate code and understand how Viaduct delivers its own generated libraries.
- **[Tenant APIs and Manifests](tenant_apis/index.md)** — Register resolvers through execution manifests and choose an injection strategy.
- **[Testing and Distribution](testing_distribution/index.md)** — Test your plugin against consumer builds and publish it.
- **[API Reference](reference/index.md)** — The public plugin-development API in one place.

## API stability

The settings registration function, the conventions plugins and extensions, the contribution objects, and `ViaductArtifacts` are annotated `@StableApi`. The validation SPI and the scoping-manifest decoder are annotated `@ExperimentalApi` and may change between releases. Build your plugin against the same Viaduct release that the applications using it select; Viaduct's build-time and runtime artifacts are released together and are expected to match. See [API Stability](../developers/api_stability/index.md) for what these annotations promise.
