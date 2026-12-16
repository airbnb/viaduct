---
title: Validating Schemas
description: Adding standalone validation tasks and integrated validation rules to a Viaduct application's build.
---

A plugin can check an application's schema in two ways:

| Mechanism | Use it when | Effect of a failure |
| --- | --- | --- |
| A standalone task | You need custom inputs, your own processing, or a check that is selected independently. | Fails `check`, but does not block other consumers of the schema. |
| Integrated validation rules | The check must pass before anything can consume the schema. | Fails schema assembly, so no consumer sees an invalid schema. |

Integrated rules run as part of Viaduct's own validation of both the central schema and the final schema.

## Add your own task

[Your First Plugin](../first_plugin/index.md#write-the-validation-task) demonstrates the recipe:

1. Declare schema files as task inputs.
2. Connect `centralSchemaFiles` (in a module or application plugin) or `finalSchemaFiles` (in an application plugin).
3. Parse and validate during task execution.
4. For an application-level check, make `validateViaductSchema` depend on your task where that is appropriate.

`validateViaductSchema` is the application's aggregate validation task, and `check` depends on it. A task that consumes `centralSchemaFiles` runs after integrated central-schema validation has passed. Adding your task to the aggregate does not make every consumer of the schema run it.

Do not make schema assembly depend on a task that consumes the assembled output; that is a cycle. If a check must gate the schema, use integrated rules.

When you parse raw SDL, use GraphQL Java's `MultiSourceReader` so that parser locations keep their source names. Declare any additional settings as task inputs and any reports as task outputs.

## Supply integrated validation rules

!!! warning "Experimental API"
    The validation SPI is annotated `@ExperimentalApi`. Opt in where Kotlin requires it, compile against the Viaduct release your plugin targets, and expect that the SPI may change between releases.

Package your rules in a JVM library that is separate from your Gradle plugin. Compile it against Viaduct's plugin-development API with `compileOnly`:

```kotlin
dependencies {
    compileOnly("com.airbnb.viaduct.gradle:common:<viaduct-version>")
}
```

Viaduct supplies the SPI and schema classes when it runs your rules. Do not shade another copy of them into your rule JAR.

The SPI is two interfaces:

```kotlin
package viaduct.gradle.spi

interface ValidationRuleProvider {
    fun createRuleSet(schema: ViaductSchema): ViaductRuleSet
}

interface ViaductRuleSet {
    fun createContext(): ValidationContext?
    fun getRules(): List<ValidationRule>
}
```

`ViaductSchema` comes from `viaduct.graphql.schema`. `ValidationContext` and `ValidationRule` come from `viaduct.graphql.schema.validation`.

A rule is a subclass of `ValidationRule`. Its constructor takes a rule ID, and it overrides the visit callbacks it needs: `visitSchema`, `visitDirective`, `visitDirectiveArg`, `visitTypeDef`, `visitScalar`, `visitEnum`, `visitEnumValue`, `visitUnion`, `visitInput`, `visitInterface`, `visitObject`, `visitField`, and `visitFieldArg`. All of them default to doing nothing.

Here is the label check from the first plugin, rewritten as an integrated rule:

```kotlin
@file:OptIn(ExperimentalApi::class)

package dev.example.labels.validation

import viaduct.apiannotations.ExperimentalApi
import viaduct.gradle.spi.ValidationRuleProvider
import viaduct.gradle.spi.ViaductRuleSet
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.schema.validation.SchemaLocation
import viaduct.graphql.schema.validation.ValidationContext
import viaduct.graphql.schema.validation.ValidationRule

class LabelValidationRules : ValidationRuleProvider {
    override fun createRuleSet(schema: ViaductSchema): ViaductRuleSet =
        object : ViaductRuleSet {
            override fun createContext(): ValidationContext? = null

            override fun getRules(): List<ValidationRule> = listOf(NonBlankLabels())
        }
}

private class NonBlankLabels : ValidationRule("dev.example.labels.non-blank") {
    override fun visitObject(
        ctx: ValidationContext,
        obj: ViaductSchema.Object
    ) {
        if (hasBlankLabel(obj)) {
            ctx.reportError(
                code = "dev.example.labels.invalid-label",
                message = "${obj.name} @exampleLabel(name:) must be non-blank",
                location = SchemaLocation.ofType(obj.name).withSourceLocation(obj.sourceLocation),
            )
        }
    }
}
```

`hasBlankLabel` is your own function over the `ViaductSchema` model. The provider class must be public, concrete, and constructible without arguments.

## Register and install the rule library

Viaduct discovers providers with Java's `ServiceLoader`. Add this service descriptor to the rule library's resources:

```text
META-INF/services/viaduct.gradle.spi.ValidationRuleProvider
```

Its contents are one or more provider class names, one per line:

```text
dev.example.labels.validation.LabelValidationRules
```

If you assemble several libraries into one JAR, preserve and merge their service descriptors.

From your application plugin, add the library to the `schemaValidationPlugins` dependency bucket:

```kotlin
project.dependencies.add(
    viaduct.schemaValidationPlugins.name,
    "dev.example:labels-validation:1.0.0",
)
```

The coordinate here is your rule library's publication; a project dependency also works. Viaduct resolves the library and its runtime dependencies onto a dedicated validation classpath and discovers providers when the assembly task executes.

Being on your Gradle plugin's own classpath is not enough. A provider is found only through this bucket.

The rule library must be buildable without compiling tenant modules and without the central schema it helps validate.

## Choose shared or private validation state

What `createContext()` returns decides how your rules are run:

| `createContext()` result | Execution |
| --- | --- |
| `null` | The rules use Viaduct's context and join the same schema traversal as the built-in rules. |
| A context instance | The rule set runs in its own traversal, using that context. |

Supply your own context when your rules need to share state. Subclass `ValidationContext`, add the state, and downcast in your callbacks:

```kotlin
class LabelValidationContext(schema: ViaductSchema) : ValidationContext(schema) {
    val seenLabels = mutableSetOf<String>()
}
```

A context you supply must be constructed for the schema that was passed to `createRuleSet`; anything else is a contract error. Within one rule set, the applicable callbacks run in the order `getRules()` returned, at each schema element visited.

The other rules of the contract are:

- **Rule IDs must be non-blank and unique** across Viaduct's built-in rules and every installed provider. Namespace them with your plugin ID.
- **Keep no state between runs.** Providers, rule sets, rules, and contexts are created fresh for each validation run. Do not depend on the order in which different providers run.
- **Do not mutate the schema.** Rules inspect it and report diagnostics.
- **Do not throw.** An exception from a provider or a rule callback fails the build as a contract error that names your provider.

### Which schemas the rules see

Integrated rules run on the complete central schema, and again on the complete final schema during application assembly. They are not applied to individual schema partitions, to the partial schema checked by `validateViaductSchemaExtensions`, or to scoped projections of the schema. If you need to check one of those, register an ordinary task and supply it the schema you intend.

## Report diagnostics

Report problems with `ValidationContext.reportError(code, message, location, severity)`. Namespace your codes with your plugin ID. The severity defaults to `ERROR`; pass `SchemaValidationError.Severity.WARNING` for a diagnostic that should not fail the build.

Viaduct reports each diagnostic through Gradle's Problems API, labeled with your provider class and rule ID. Errors fail schema assembly, and warnings do not.

A `SchemaLocation` is a path of names, such as a type and field, with an optional `ViaductSchema.SourceLocation`. The source location is worth attaching when you have one, because Viaduct uses its source name to point the reported problem at the developer's original file. It is not required: a message such as "modules catalog and pricing define conflicting resolvers for Product.price" is useful without one.

## Report useful schema errors

The source name of every schema element records who contributed it. Use that to address the right person:

- **A tenant's SDL is wrong.** Identify the developer's source file and the GraphQL coordinate.
- **Your plugin's bundled or generated SDL is wrong.** That is a defect in your plugin. Say so, rather than directing a tenant to edit generated files.
- **Your generated SDL conflicts with a tenant's.** Identify both claims. For example, if a persistence plugin generates a default `@resolver` declaration for a node type that the tenant has also declared explicitly, the message should say that the plugin's generated declaration conflicts with the tenant's, and name the type or field.

A module plugin that generates SDL from [`schemaSources`](../conventions/index.md#read-local-module-schema-sources) sees only that module's own sources. It cannot see other plugins' contributions or other modules' SDL, so some conflicts can only be detected, and should be explained, at central-schema validation.

Problems introduced after the central schema has passed validation follow the attribution rules in [Validating the final schema](../final_schema/index.md#validating-the-final-schema).
