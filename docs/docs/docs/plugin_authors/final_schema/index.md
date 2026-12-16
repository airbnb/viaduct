---
title: Extending the Final Schema
description: Deriving additional SDL from a Viaduct application's validated central schema during application assembly.
---

Some SDL can only be written once the whole schema is known: a union of every type that carries a certain directive, for example, or a root field that returns such a union. That SDL cannot be part of the central schema, because it is derived from the central schema.

Viaduct handles this with a second schema, the **final schema**. It is assembled during application assembly from the unchanged central schema plus the additions that application plugins contribute. The final schema is the one packaged for runtime.

Final-schema additions:

- can depend on the validated central schema, and
- are not visible to module code generation or module compilation.

## Generate final-schema additions

Read the central schema with `centralSchemaFiles` and contribute through `pluginFinalSchema`. This fictitious plugin, `dev.example.directory`, generates a union of all labeled types and a root field that returns them:

```kotlin
val contribution = viaduct.pluginFinalSchema.create(
    pluginId = "dev.example.directory",
    name = "directory-schema",
)
val generate = project.tasks.register<GenerateDirectorySchema>("generateDirectorySchema") {
    schemaFiles.from(viaduct.centralSchemaFiles)
    outputDirectory.set(contribution.outputDirectory)
}
contribution.from(project.files(generate.flatMap { it.outputDirectory }))
```

`GenerateDirectorySchema` is your task. It declares `schemaFiles` as file inputs and `outputDirectory` as a directory output, and it writes relative `.graphqls` files into that directory, such as:

```graphql
union DirectoryEntry = Product | Category

extend type Query {
    directory: [DirectoryEntry!]!
}
```

Every generator reads the same validated central schema. A generator cannot read the completed final schema, and it should not depend on another plugin's final additions. This keeps the flow one-way: final additions never feed back into central-schema assembly, GRT generation, resolver-base generation, or module manifest assembly.

Tasks that run after assembly read the result through `finalSchemaFiles`.

!!! note "Fields need resolvers"
    A field you add to the final schema needs an implementation at runtime. Without one, the application fails Viaduct's missing-resolver check at startup. See [Produce application-owned manifests](../tenant_apis/index.md#produce-application-owned-manifests) for how an application plugin registers resolvers for the fields it adds.

## Validating the final schema

When it assembles the final schema, Viaduct validates the complete result again: GraphQL structural checks, its built-in rules, and every installed [integrated validation rule](../schema_validation/index.md#supply-integrated-validation-rules). Providers, rule sets, rules, and contexts are created fresh for this run. If the final schema is invalid, assembly fails, and `finalSchemaFiles` is not available to downstream consumers or to packaging.

Because the central schema has already passed validation, a new problem must have been introduced by a final-schema contribution. Viaduct's diagnostics for this stage name the plugins that contributed final SDL and present central-schema locations as context. Follow the same rule in your own messages: a final-stage diagnostic may cite a central definition to explain a conflict, but it should not blame a tenant or another plugin for input that was already valid.

Standalone validation tasks are not repeated automatically. To check both stages, register two instances of your task:

```kotlin
val validateCentral = project.tasks.register<ValidateExampleLabels>("validateExampleLabelsCentral") {
    schemaFiles.from(viaduct.centralSchemaFiles)
}
val validateFinal = project.tasks.register<ValidateExampleLabels>("validateExampleLabelsFinal") {
    schemaFiles.from(viaduct.finalSchemaFiles)
}
project.tasks.named("validateViaductSchema") {
    dependsOn(validateCentral, validateFinal)
}
```

Use integrated rules for checks that must gate the availability of either schema.
