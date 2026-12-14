---
title: "Testing"
description: "Resolver unit test examples using the Star Wars demo."
---


Both Star Wars demos test each resolver in the test source set of the module that defines it. The Kotlin tests extend `ResolverTestBase`. The Java tests hold a `viaduct.java.api.testing.ResolverTestBase` instance and pass it `FieldInputs` and `NodeInputs` instead of using Kotlin’s DSL. For setup, context construction, the full API reference, and the limitations of the Java fixture, see the [Testing guide](../../../docs/developers/testing/index.md).

=== "Kotlin"

    Run `./gradlew test` from your Kotlin demo checkout.

=== "Java"

    Run the tests from `demoapps/starwars-java`:

    ```shell
    USE_VIADUCT_SNAPSHOT_REPO=true ./gradlew test
    ```

    Besides the module unit tests shown below, the application project has `StarWarsJavaIntegrationTest`. It starts a Micronaut server on an available port, injects an HTTP client, and sends requests through the real `/graphql` controller. This exercises generated types, resolver discovery, dependency injection, scopes, and request context together.

    {{ codefile("demoapps/starwars-java/src/test/java/com/example/starwars/service/StarWarsJavaIntegrationTest.java", start=21, end=28, lang="java") | indent(4) }}

## Field resolver

`CharacterDisplayNameResolver` resolves `displayName` from the `Character` GRT. The Kotlin test uses `runFieldResolver` and builds the input object with `Character.of(context)`, setting only the fields the resolver reads.

=== "Kotlin"

    {{ codetag("demoapps/starwars/modules/filmography/src/test/kotlin/com/example/starwars/modules/filmography/CharacterResolverUnitTests.kt", "field_resolver_example", lang="kotlin") | indent(4) }}

=== "Java"

    The Java test builds the object value with `Character.builder(test.context())` and awaits the future that `runFieldResolver` returns.

    {{ codetag("demoapps/starwars-java/modules/filmography/src/test/java/com/example/starwars/modules/filmography/CharacterResolverUnitTests.java", "field_resolver_example", lang="java") | indent(4) }}

### With arguments

`CharacterFormattedDescriptionResolver` takes a `format` argument that controls the output shape. The Kotlin test builds the arguments object with `Character_FormattedDescription_Arguments.of(context)` and passes it alongside the object value.

=== "Kotlin"

    {{ codetag("demoapps/starwars/modules/filmography/src/test/kotlin/com/example/starwars/modules/filmography/CharacterResolverUnitTests.kt", "field_resolver_with_arguments_example", lang="kotlin") | indent(4) }}

=== "Java"

    The Java test builds the arguments with `Character_FormattedDescription_Arguments.builder(test.context())`. A field that declares arguments needs an explicit arguments object, even when every argument is optional.

    {{ codetag("demoapps/starwars-java/modules/filmography/src/test/java/com/example/starwars/modules/filmography/CharacterResolverUnitTests.java", "field_resolver_with_arguments_example", lang="java") | indent(4) }}

---

## Field batch resolver

`CharacterFilmCountResolver` is a batching resolver (`@resolver(isBatching: true)`) that counts how many films each character appears in. The Kotlin test uses `runFieldBatchResolver`, passing a list of `Character` objects as `objectValues`. Call `.get()` on each result to extract the value.

=== "Kotlin"

    {{ codetag("demoapps/starwars/modules/filmography/src/test/kotlin/com/example/starwars/modules/filmography/ResolverApiUnitTests.kt", "field_batch_resolver_example", lang="kotlin") | indent(4) }}

=== "Java"

    The Java test passes one `FieldInputs` per character and receives the `FieldValue` results in input order.

    {{ codetag("demoapps/starwars-java/modules/filmography/src/test/java/com/example/starwars/modules/filmography/ResolverApiUnitTests.java", "field_batch_resolver_example", lang="java") | indent(4) }}

---

## Node resolver

`FilmNodeResolver` fetches a `Film` by its `GlobalID`. The Kotlin test uses `runNodeResolver` and builds the ID with `globalIDFor(Film.Reflection, internalId)`. The `id` property on the spec is required.

=== "Kotlin"

    {{ codetag("demoapps/starwars/modules/filmography/src/test/kotlin/com/example/starwars/modules/filmography/QueryResolverUnitTests.kt", "test_node_resolver_example", lang="kotlin") | indent(4) }}

=== "Java"

    The Java test wraps the ID in `NodeInputs`.

    {{ codetag("demoapps/starwars-java/modules/filmography/src/test/java/com/example/starwars/modules/filmography/QueryResolverUnitTests.java", "test_node_resolver_example", lang="java") | indent(4) }}

---

## Node batch resolver

`CharacterNodeResolver` supports batch resolution. The Kotlin test uses `runNodeBatchResolver`, passing a list of `GlobalID`s as `ids`. Call `.get()` on each result to extract the resolved object.

=== "Kotlin"

    {{ codetag("demoapps/starwars/modules/filmography/src/test/kotlin/com/example/starwars/modules/filmography/CharacterResolverUnitTests.kt", "character_node_resolver_multiple_ids", lang="kotlin") | indent(4) }}

=== "Java"

    The Java test passes one `NodeInputs` per ID. Java batch resolvers must return an entry for each input context.

    {{ codetag("demoapps/starwars-java/modules/filmography/src/test/java/com/example/starwars/modules/filmography/CharacterResolverUnitTests.java", "character_node_resolver_multiple_ids", lang="java") | indent(4) }}

---

## Mutation resolver

`CreateCharacterMutation` creates a new character. The Kotlin test uses `runMutationFieldResolver`, building the input and arguments objects with `CreateCharacterInput.of(context)` and `Mutation_CreateCharacter_Arguments.of(context)`.

=== "Kotlin"

    {{ codetag("demoapps/starwars/modules/filmography/src/test/kotlin/com/example/starwars/modules/filmography/ResolverApiUnitTests.kt", "mutation_resolver_example", lang="kotlin") | indent(4) }}

=== "Java"

    The Java mutation reads the caller's access from the request context, so the test supplies an admin `SecurityAccessContext` through `requestContext`.

    {{ codetag("demoapps/starwars-java/modules/filmography/src/test/java/com/example/starwars/modules/filmography/ResolverApiUnitTests.java", "mutation_resolver_example", lang="java") | indent(4) }}
