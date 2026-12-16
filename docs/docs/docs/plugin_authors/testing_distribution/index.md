---
title: Testing and Distribution
description: Testing a Viaduct plugin against consumer builds and publishing it for service engineers and tenant developers.
---

## Testing

A plugin's behavior is mostly a matter of how it wires a build, so test it against real consumer builds. Use Gradle TestKit builds that install your published settings plugin and use only the public plugin-development API:

```kotlin
dependencies {
    testImplementation(gradleTestKit())
}
```

!!! warning "Unit tests with `ProjectBuilder`"

    In a real build, Viaduct's settings plugin applies the conventions to each declared project before your plugin runs, and your plugin relies on that when it calls `viaductApplicationConventions()` or `viaductModuleConventions()`. A `ProjectBuilder` test has no settings plugin, so applying your plugin class directly fails: first because the project is not declared in a settings topology, and then because the conventions extension is missing. TestKit builds do not have this problem. If you unit-test with `ProjectBuilder` anyway, the test has to stand in for the settings plugin, and the public plugin-development API does not provide a way to declare a topology from a test.

Unit-test a [rule library](../schema_validation/index.md#supply-integrated-validation-rules) directly. It compiles against the validation SPI with `compileOnly`, so add the same library for tests:

```kotlin
dependencies {
    compileOnly("com.airbnb.viaduct.gradle:common:<viaduct-version>")
    testImplementation("com.airbnb.viaduct.gradle:common:<viaduct-version>")
}
```

Runtime tests in a consumer application use Viaduct's ordinary artifacts, at the same version as its Gradle plugins:

```kotlin
val viaductVersion: String by project

dependencies {
    implementation("com.airbnb.viaduct:api:$viaductVersion")
    implementation("com.airbnb.viaduct:runtime:$viaductVersion")
    testImplementation("com.airbnb.viaduct:test-fixtures:$viaductVersion")
}
```

### Fixture builds

Viaduct's demonstration applications make good templates for multi-project fixture builds: the [Kotlin Star Wars application](https://github.com/airbnb/viaduct/tree/master/demoapps/starwars) and the [Java Star Wars application](https://github.com/airbnb/viaduct/tree/master/demoapps/starwars-java). Check out the tag that matches the Viaduct release under test, and resolve Viaduct's plugins and artifacts from that release. Your consumer tests should not rely on composite-build substitution of Viaduct's sources.

Compile and test against the Viaduct version you support. Viaduct's build-time and runtime artifacts are released together and must match. Support the same Gradle and JDK range as that Viaduct release, and document any narrower range your plugin needs.

### What to exercise

**Installation and scoping.** Enable the plugin for an application and check that the application plugin is installed. Include participating and non-participating modules. Put two applications in one build and verify that enabling the plugin for one does not affect the other. Combine your plugin with a primary tenant API and with other plugins.

**Build behavior.** Check that your inputs carry their producer dependencies without naming other projects' tasks. Run clean builds and repeated builds. Remove and rename inputs to verify that stale outputs are cleaned up. Verify that your tasks are reused from the configuration cache and the build cache.

**Schema contributions.** Verify that invalid SDL from your plugin, and conflicts between your SDL and a tenant's, produce diagnostics that name the right party.

**Resource contributions.** Inspect the entries of the production JARs. Then launch a test or the application from class directories, and verify that the same resources are found, with no duplicates and no missing generation step.

**Manifests.** Verify that duplicate `(tenantName, apiName)` pairs and colliding resource paths fail. Run your `NONE` manifests alongside a primary tenant API whose manifests use the service's injector, and confirm that the service's injector is not asked for your classes. Verify that your resolver classes and their runtime dependencies are on the runtime classpath, separately from verifying that the manifest is packaged.

## Distribution

Publish:

- the Gradle plugin marker for your public plugin ID, which is your settings plugin's ID;
- the plugin's implementation artifact;
- the plugin marker for your module plugin, if you have one; and
- any separate rule libraries and runtime libraries.

Your Gradle plugin's implementation classpath does not supply an application's runtime dependencies. Publish runtime support as its own library and document how it gets onto the application's classpath.

Document, for your users:

- **Settings installation**, for service engineers: the plugin ID to declare in the settings `plugins` block and to pass to `usePlugin`.
- **Module opt-in**, for tenant developers: the module plugin ID to apply. If your module plugin ships in the same artifact as your settings plugin, it is already on the build's plugin classpath, and modules apply it by ID without a version.
- **Versions**: the Viaduct, Gradle, and JDK versions each release of your plugin supports.
- **Migration**: what changes between your releases.

Keep your plugin ID stable across releases. It is recorded in the provenance of every file your plugin contributes and in the `apiName` of every manifest it produces, so changing it changes the identity of your contributions.
