---
title: Your First Plugin
description: Build an application-only Viaduct plugin that adds a directive and validates its use.
---

This page builds a small, fictitious plugin with the ID `dev.example.labels`. It adds an `@exampleLabel` directive to an application's schema and a check that rejects blank label names. It is application-only, so it needs a settings plugin and an application plugin, and no module plugins.

## Set up the plugin project

Create a JVM Gradle plugin project using Kotlin, with Gradle's `java-gradle-plugin` and `kotlin-dsl` plugins applied. The examples in this section use the receiver-style lambdas that `kotlin-dsl` enables.

Depend on Viaduct's conventions library, which exposes the plugin-development API, and on GraphQL Java for parsing SDL in your own tasks. Use the Viaduct version that the consuming applications use:

```kotlin
plugins {
    `kotlin-dsl`
}

dependencies {
    implementation("com.airbnb.viaduct.gradle:conventions:<viaduct-version>")
    implementation("com.graphql-java:graphql-java:<graphql-java-version>")
}

gradlePlugin {
    plugins {
        create("exampleLabels") {
            id = "dev.example.labels"
            implementationClass = "dev.example.labels.LabelsSettingsPlugin"
        }
    }
}
```

The plugin ID you publish is the ID of your *settings* plugin. The application plugin is a plain class that your settings plugin registers; it needs no plugin ID of its own.

## Register the application plugin

Your settings plugin registers the class implementing your application plugin:

```kotlin
package dev.example.labels

import org.gradle.api.Plugin
import org.gradle.api.initialization.Settings
import viaduct.gradle.registerViaductPlugin

class LabelsSettingsPlugin : Plugin<Settings> {
    override fun apply(settings: Settings) {
        settings.registerViaductPlugin(
            id = "dev.example.labels",
            applicationPlugin = LabelsApplicationPlugin::class.java,
        )
    }
}
```

Call `registerViaductPlugin` synchronously from `apply`, with the same ID as your settings plugin, and do nothing else there. Gradle applies your settings plugin to the whole build as soon as the service engineer declares it, whether or not any application selects it. Your settings plugin is not told which applications select it. Viaduct responds to that selection by installing your application plugin in each selecting application, **so everything your plugin actually does belongs in the application plugin.**

The service engineer puts your settings plugin on the settings classpath and selects it for an application, alongside the application's existing [settings topology](../../service_engineers/gradle_build/index.md#settings-topology):

```kotlin
plugins {
    id("com.airbnb.viaduct.settings-gradle-plugin")
    id("dev.example.labels") version "1.0.0"
}

includeViaductApplication {
    usePlugin("com.airbnb.viaduct.kotlinapi")
    usePlugin("dev.example.labels")

    project(":app")
    modulePackagePrefix("dev.example.shop")

    includeModule {
        project(":modules:catalog")
        modulePackageSuffix("catalog")
    }
}
```

`usePlugin` selects your plugin for one application. For each application that selects it, Viaduct applies your application plugin to that application's project before the project's build script runs. The line in the `plugins` block only makes your plugin available to the build; on its own it enables it for no application. `usePlugin` fails the build if your settings plugin did not call `registerViaductPlugin`.

Installing from settings is what keeps plugins compatible with Isolated Projects: your plugin never needs to reach into another project to configure it. The optional `moduleStubPlugin` argument to `registerViaductPlugin` registers a stub that Viaduct installs in every tenant module of the application; see [Make module participation optional](../artifact_exchanges/index.md#make-module-participation-optional).

## Add the SDL and the check

The plugin ships the directive's SDL as a resource. Create the UTF-8 resource `src/main/resources/schema/labels.graphqls`:

```graphql
directive @exampleLabel(name: String!) on OBJECT
```

The resource location is your choice; `schema/` has no special meaning. Nothing picks this file up automatically: the application plugin adds it to the application's schema explicitly.

The application plugin declares a bundled schema contribution, copies the resource into the directory the contribution supplies, and registers the copy task's output. It also registers a validation task:

```kotlin
package dev.example.labels

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.Sync
import org.gradle.kotlin.dsl.register
import viaduct.gradle.viaductApplicationConventions

class LabelsApplicationPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val viaduct = project.viaductApplicationConventions()

        val contribution = viaduct.pluginSchema.bundled(
            pluginId = "dev.example.labels",
            name = "directives",
        )
        val resource = requireNotNull(javaClass.getResource("/schema/labels.graphqls")) {
            "Missing bundled labels SDL"
        }
        val sdl = project.resources.text.fromUri(resource)
        val prepare = project.tasks.register<Sync>("prepareExampleLabels") {
            from(sdl) { rename { "labels.graphqls" } }
            into(contribution.outputDirectory)
        }
        contribution.from(project.files(prepare.map { it.destinationDir }))

        val validate = project.tasks.register<ValidateExampleLabels>("validateExampleLabels") {
            group = "verification"
            schemaFiles.from(viaduct.centralSchemaFiles)
        }
        project.tasks.named("validateViaductSchema") {
            dependsOn(validate)
        }
    }
}
```

A few things are worth noticing:

- `viaductApplicationConventions()` returns the `ViaductApplicationConventions` extension. It already exists when your application plugin runs, because Viaduct's settings plugin applies the application conventions to the project first.
- `pluginSchema.bundled(pluginId, name)` returns a contribution whose `outputDirectory` is yours alone. `Sync` owns that directory and removes stale files from earlier runs.
- Gradle's text-resource API reads the resource from a development directory or from the plugin JAR. It materializes the text under a generated file name, so rename it explicitly to the `.graphqls` name you intend.
- Declaring a contribution does not run anything. `contribution.from(...)` registers the task's actual output, which is what carries the task dependency into schema assembly.

Viaduct assembles and validates the central schema from all its inputs. Plugins supply inputs; they never write into the assembled output.

With the contribution in place, tenants of an application that selects the plugin can use the directive in their own SDL:

```graphql
type Product @exampleLabel(name: "catalog") {
    name: String
}
```

## Write the validation task

Declare the schema files as task inputs. Parse them during task execution, keeping the relative source names that the file tree supplies:

```kotlin
package dev.example.labels

import graphql.language.ObjectTypeDefinition
import graphql.language.StringValue
import graphql.parser.MultiSourceReader
import graphql.schema.idl.SchemaParser
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

abstract class ValidateExampleLabels : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val schemaFiles: ConfigurableFileCollection

    @TaskAction
    fun validate() {
        val inputs = mutableListOf<Pair<String, File>>()
        schemaFiles.asFileTree.visit {
            if (!isDirectory) inputs += relativePath.pathString to file
        }
        val sources = MultiSourceReader.newMultiSourceReader()
        inputs.sortedBy { it.first }.forEach { (path, file) ->
            sources.reader(file.reader(Charsets.UTF_8), path)
        }
        val registry = sources.build().use { SchemaParser().parse(it) }

        val definitions = registry.types().values.filterIsInstance<ObjectTypeDefinition>()
        val extensions = registry.objectTypeExtensions().values.flatten()
        for (type in definitions + extensions) {
            for (directive in type.getDirectives("exampleLabel")) {
                val name = (directive.getArgument("name")?.value as? StringValue)?.value
                if (name.isNullOrBlank()) {
                    val location = directive.sourceLocation ?: type.sourceLocation
                    val source = location?.sourceName ?: "<unknown schema source>"
                    val position = location?.let { ":${it.line}:${it.column}" }.orEmpty()
                    throw GradleException(
                        "dev.example.labels.invalid-label: $source$position: " +
                            "${type.name} @exampleLabel(name:) must be non-blank"
                    )
                }
            }
        }
    }
}
```

The diagnostic names the plugin doing the check, the type, and the parser location. The source name is the file's path relative to the central schema, and that path records who contributed the file: a module, the application, or a plugin. See [Report useful schema errors](../schema_validation/index.md#report-useful-schema-errors) for what to do with that information.

This is an example of using a standalone task to validate the schema. [Validating Schemas](../schema_validation/index.md) presents an alternative approach, [integrated validation rules](../schema_validation/index.md#supply-integrated-validation-rules).

## How the check fits into the build

`centralSchemaFiles` carries a dependency on central-schema assembly, and assembly includes Viaduct's own validation. So this task runs only after a valid central schema exists.

Making `validateViaductSchema` depend on the task makes it part of `check`. It does not make the task a gate for everything else that consumes the schema: code generation and module compilation can still proceed without it. A check that must pass before anyone can consume the schema belongs in an [integrated validation rule](../schema_validation/index.md#supply-integrated-validation-rules) instead.

The task declares no outputs, so Gradle runs it whenever it is selected.

## Next steps

- [Conventions and Contributions](../conventions/index.md) describes every reader and contribution registry available to your plugins.
- [Validating Schemas](../schema_validation/index.md) shows how to turn this check into an integrated rule.
