---
title: Error Handling
description: Customizing error reporting and handling in Viaduct.
---


## Data Fetcher Error Handling

Viaduct provides two extension points for customizing error handling in resolvers. Both are optional for service architects.

### ResolverErrorBuilder

When a resolver throws an exception, Viaduct will catch it and return it as a GraphQL error. As a service architect, you can customize resolver exception handling by implementing your own {{ kdoc("viaduct.service.api.spi.ResolverErrorBuilder") }}.

`ResolverErrorBuilder` is a functional interface with a single method, `exceptionToGraphQLError`. This method takes the thrown exception and error metadata, and produces a list of {{ kdoc("viaduct.service.api.GraphQLError") }} objects. Return `null` to indicate that your builder does not handle this exception type, allowing the framework to use default handling.

===! "Kotlin"

    ```kotlin
    import viaduct.service.api.GraphQLError
    import viaduct.service.api.spi.ErrorBuilder
    import viaduct.service.api.spi.ErrorReporter
    import viaduct.service.api.spi.ResolverErrorBuilder

    class MyResolverErrorBuilder : ResolverErrorBuilder {
        override fun exceptionToGraphQLError(
            throwable: Throwable,
            errorMetadata: ErrorReporter.Metadata
        ): List<GraphQLError>? {
            return when (throwable) {
                is MyCustomException -> listOf(
                    ErrorBuilder.newError(errorMetadata)
                        .message("A custom error occurred: ${throwable.customMessage}")
                        .extension("errorType", "CUSTOM_ERROR")
                        .build()
                )
                is IllegalArgumentException -> listOf(
                    ErrorBuilder.newError(errorMetadata)
                        .message("Invalid argument: ${throwable.message}")
                        .extension("errorType", "INVALID_ARGUMENT")
                        .build()
                )
                else -> null // Return null for unhandled exceptions
            }
        }
    }
    ```

=== "Java"

    ```java
    public final class MyResolverErrorBuilder implements ResolverErrorBuilder {
        @Override
        public List<GraphQLError> exceptionToGraphQLError(
            Throwable throwable, ErrorReporter.Metadata metadata) {
            if (throwable instanceof IllegalArgumentException) {
                return List.of(ErrorBuilder.newError(metadata)
                    .message("Invalid argument")
                    .extension("errorType", "INVALID_ARGUMENT")
                    .build());
            }
            return null;
        }
    }
    ```

You can also use the functional interface syntax for simpler implementations. Shape client messages deliberately; the Java example keeps exception details out of the response:

===! "Kotlin"

    ```kotlin
    val myErrorBuilder = ResolverErrorBuilder { throwable, metadata ->
        listOf(
            ErrorBuilder.newError(metadata)
                .message("Error: ${throwable.message}")
                .extension("errorType", "INTERNAL_ERROR")
                .build()
        )
    }
    ```

=== "Java"

    ```java
    ResolverErrorBuilder myErrorBuilder = (throwable, metadata) ->
        List.of(ErrorBuilder.newError(metadata)
            .message("An internal error occurred")
            .extension("errorType", "INTERNAL_ERROR")
            .build());
    ```

The {{ kdoc("viaduct.service.api.spi.ErrorBuilder") }} helper class automatically populates the error's `path` and `locations` from the metadata, so you only need to set the message and any custom extensions.

### ErrorReporter

Use {{ kdoc("viaduct.service.api.spi.ErrorReporter") }} to record failures for diagnostics. Its single method, `reportResolverError`, receives an exception, a message, and metadata identifying the affected field.

If the resolver for `Query.result` throws, the report identifies `Query.result`. If it returns an object that omits a requested field it was responsible for supplying, the report identifies the missing field, for example `Result.value`. Viaduct attributes both failures to the tenant. Framework failures can occur on active or passive fields.

Report counts can differ from the number of errors in the GraphQL response. A resolver can recover from a failure in a required selection or subquery. Engine2 can also report a framework error independently when there is no field value to publish.

Engine2 reports explicit access denials as original failures. When a checker throws, Engine2 reports that exception and gives checked readers a synthesized access denial. The synthesized denial adds no report. A service can count expected denials separately from unexpected checker failures.

Reusing the same stored field error during resolution or completion adds no report. One underlying failure can still produce multiple reports. For example, if a resolver reads a failed field and a wrapper exception escapes the resolver, Engine2 can report the wrapper at the dependent field. If a checker lets an input failure escape, Engine2 also reports it as a checker exception, even when the input failure was already reported at its source.

If the reporter itself throws an ordinary exception, Engine2 preserves the original error and response. Check your service’s SLF4J configuration for warnings at `WARN` level.

For instance, if you wanted to emit exceptions to <a href="https://sentry.io/welcome/" target="_blank" rel="noopener noreferrer">Sentry</a>, you could implement the interface like this:

===! "Kotlin"

    ```kotlin
    import viaduct.service.api.spi.ErrorReporter

    class MyErrorReporter : ErrorReporter {
        override fun reportResolverError(
            exception: Throwable,
            errorMessage: String,
            metadata: ErrorReporter.Metadata
        ) {
            Sentry.captureException(exception) {
                it.setExtra("fieldName", metadata.fieldName)
                it.setExtra("parentType", metadata.parentType)
                it.setExtra("operationName", metadata.operationName)
                it.setExtra("path", metadata.executionPath?.joinToString("/"))
                it.setExtra("errorMessage", errorMessage)
                it.setExtra("isFrameworkError", metadata.isFrameworkError)
                it.setExtra("componentName", metadata.componentName)
            }
        }
    }
    ```

=== "Java"

    ```java
    public final class MyErrorReporter implements ErrorReporter {
        @Override
        public void reportResolverError(
            Throwable exception, String errorMessage, ErrorReporter.Metadata metadata) {
            Sentry.captureException(exception, scope -> {
                scope.setExtra("fieldName", String.valueOf(metadata.getFieldName()));
                scope.setExtra("parentType", String.valueOf(metadata.getParentType()));
                scope.setExtra("operationName", String.valueOf(metadata.getOperationName()));
                scope.setExtra("path", String.valueOf(metadata.getExecutionPath()));
                scope.setExtra("errorMessage", errorMessage);
                scope.setExtra("isFrameworkError", String.valueOf(metadata.isFrameworkError()));
                scope.setExtra("componentName", String.valueOf(metadata.getComponentName()));
            });
        }
    }
    ```

The {{ kdoc("viaduct.service.api.spi.ErrorReporter.Metadata") }} class provides rich context about the error:

| Field | Description |
|-------|-------------|
| `fieldName` | The name of the field where the error occurred |
| `parentType` | The type of the parent object |
| `operationName` | The name of the GraphQL operation |
| `executionPath` | The execution path to the field (e.g., `["user", "profile", 0]`) |
| `sourceLocation` | Source location in the GraphQL query document |
| `isFrameworkError` | Whether the error is a framework error or tenant error |
| `resolvers` | List of resolver class names involved in the error |
| `requestContext` | The deployment-specific context supplied in `ExecutionInput` |
| `isSuboperation` | Whether the error occurred inside a suboperation |
| `componentName` | The component name associated with the field definition |

You can also use the functional interface syntax:

===! "Kotlin"

    ```kotlin
    val myErrorReporter = ErrorReporter { exception, errorMessage, metadata ->
        logger.error(
            "Error in field ${metadata.fieldName}: $errorMessage",
            exception
        )
    }
    ```

=== "Java"

    ```java
    ErrorReporter myErrorReporter = (exception, errorMessage, metadata) ->
        logger.error("Error in field {}: {}", metadata.getFieldName(), errorMessage, exception);
    ```

## Configuring Error Handlers

To use custom error handlers, provide them when building your Viaduct instance:

===! "Kotlin"

    ```kotlin
    val viaduct = ViaductBuilder()
        .withMeterRegistry(meterRegistry)
        .withDataFetcherErrorBuilder(MyResolverErrorBuilder())
        .withResolverErrorReporter(MyErrorReporter())
        .withTenantModuleInjectorFactory(myInjectorFactory)
        .build()
    ```

=== "Java"

    ```java
    Viaduct viaduct = new ViaductBuilder()
        .withMeterRegistry(meterRegistry)
        .withDataFetcherErrorBuilder(new MyResolverErrorBuilder())
        .withResolverErrorReporter(new MyErrorReporter())
        .withTenantModuleInjectorFactory(myInjectorFactory)
        .build();
    ```

Both error handlers are optional. If not provided, Viaduct uses sensible defaults:

- `ResolverErrorBuilder.NOOP` - Returns `null`, allowing framework default handling
- `ErrorReporter.NOOP` - Does nothing (no external reporting)

From Java, these Kotlin companion properties are available as `ResolverErrorBuilder.getNOOP()` and `ErrorReporter.getNOOP()`.
