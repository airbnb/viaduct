---
title: Extending the Central Schema
description: Supplying bundled or generated SDL to a Viaduct application's central schema, including restricted custom scalars.
---

The central schema is what tenant modules compile against. Anything your plugin wants modules to see, such as a directive they can apply or a type they can reference, has to be part of it. A plugin can supply SDL to the central schema in three ways:

| SDL | Supplied by | Registry |
| --- | --- | --- |
| Shipped inside your plugin | Application plugin | `pluginSchema.bundled(pluginId, name)` |
| Generated for the application | Application plugin | `pluginSchema.create(pluginId, name)` |
| Generated for one module | Module plugin | `project.viaductSchemaContributions.create(pluginId, name)` |

All three follow the [contribution pattern](../conventions/index.md#register-a-task-owned-contribution).

## Add bundled SDL

Use `pluginSchema.bundled(pluginId, name)`, as [Your First Plugin](../first_plugin/index.md#add-the-sdl-and-the-check) does. Copy the bundled resource with an ordinary `Sync` task into the supplied `outputDirectory`, then register that task's output:

```kotlin
val contribution = viaduct.pluginSchema.bundled("dev.example.labels", "directives")
val prepare = project.tasks.register<Sync>("prepareExampleLabels") {
    from(sdl) { rename { "labels.graphqls" } }
    into(contribution.outputDirectory)
}
contribution.from(project.files(prepare.map { it.destinationDir }))
```

Bundled SDL is recorded with a `source` origin, the same as hand-written SDL, because nothing in the build generated it.

## Add generated SDL

Use `pluginSchema.create(pluginId, name)` in an application plugin, or `project.viaductSchemaContributions.create(pluginId, name)` in a module plugin. Point your generator's output at the contribution's `outputDirectory` and register the task-output provider with `from(...)`:

```kotlin
val contribution = viaduct.pluginSchema.create("dev.example.labels", "generated-labels")
val generate = project.tasks.register<GenerateLabelTypes>("generateLabelTypes") {
    outputDirectory.set(contribution.outputDirectory)
}
contribution.from(project.files(generate.flatMap { it.outputDirectory }))
```

Write only relative `.graphqls` files into the directory. Each task owns a separate output directory, so give each generator its own contribution name.

Everything that feeds the central schema must be producible *without* the central schema. A generator registered here cannot read `centralSchemaFiles`, and it cannot depend on module compilation. SDL that is derived from the completed central schema belongs to the [final schema](../final_schema/index.md) instead.

## Ownership and provenance

Viaduct preserves the original text of your SDL, its relative file names, and the identity of its contributor through assembly. A module plugin's generated SDL is owned by the module it was generated for; an application plugin's SDL is owned by the plugin.

That provenance has consequences you should design for:

- Invalid SDL from your plugin is your plugin's defect, not the tenant's. Diagnostics name the contributing plugin.
- When your generated SDL conflicts with SDL a tenant wrote, a good diagnostic identifies both claims. See [Report useful schema errors](../schema_validation/index.md#report-useful-schema-errors).
- Plugins supply inputs to assembly. They do not write or modify the assembled schema.

## Custom scalars

Tenant SDL cannot define custom scalars, but a plugin can, with restrictions. A scalar defined in your plugin's SDL may be used only as the type of an argument, either a directive argument or a field argument, that is declared in SDL supplied by the same plugin. List and non-null wrappers are allowed.

```graphql
scalar ExampleLabelOptions

directive @exampleLabel(
    name: String!
    options: ExampleLabelOptions
) on OBJECT
```

A plugin scalar cannot be used as:

- a field's return type,
- an input-object field's type, or
- the type of any argument declared by a tenant or by another plugin.

Tenants can still apply your directives and supply values for those arguments; they just cannot name the scalar in their own type signatures. GraphQL's built-in scalars and Viaduct's standard scalars are unaffected.

Viaduct enforces this with a built-in validation rule that compares the plugin that supplied the scalar with the plugin that supplied each declaration using it. Ownership is the supplying plugin's identity. The definition and its uses need not be in the same file, and the rule applies equally to bundled and generated SDL.

### Values of custom scalars

Plugin scalars use a fixed JSON representation. In generated code, a plugin scalar is typed as Java `Object` or Kotlin `Any`, with list and nullability wrappers preserved. At runtime, values are coerced as JSON: primitives, objects, arrays, and nested nulls.

There is no SPI for mapping a scalar to a JVM type of your choosing. Your plugin remains responsible for checking the values of its scalars:

- Use [schema validation](../schema_validation/index.md) to check values that appear in SDL, including directive arguments and argument defaults.
- Check field-argument values supplied at request time in your plugin's runtime code.
