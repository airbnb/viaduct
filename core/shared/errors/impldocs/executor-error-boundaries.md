# Executor Error Boundaries

The Viaduct engine calls tenant-written resolvers through a set of Executor SPI implementations. The **invariant** this system enforces is: aside from coroutine cancellation (`CancellationException`) and `InterruptedException`, every exception that exits an executor entry point is *attributed*. At executor boundaries, tenant-attributed failures are normalized to `TenantResolverException`; framework-attributed failures exit as `FrameworkException`. No raw, unclassified failure crosses the executor/engine boundary.

`handleTenantErrorsSuspend` (and its synchronous equivalent) is used at direct call sites that cross from framework-owned executor code into tenant-written resolver code. Framework-owned code in these executors is not eagerly wrapped with `handleFrameworkErrors*`; later framework boundaries are expected to classify those failures.

This document describes the exception hierarchy, the handler functions and their semantics, the direct tenant-boundary pattern, and how attributed exceptions eventually surface in GraphQL error responses.

## Exception Hierarchy

There are two independent marker interfaces. They are **not** related by inheritance.

### `PassthroughException`

Marks exceptions that have already been classified and should propagate through error boundaries without handler-driven re-wrapping.

| Class | Description |
|---|---|
| `FrameworkException` | A bug in framework code; not attributable to tenant |
| `TenantResolverException` | Wraps an arbitrary exception thrown by a tenant resolver; carries the resolver name and a `resolversCallChain` for nested resolver calls. Error handlers pass it through unchanged, but framework code may explicitly construct a new `TenantResolverException` around an existing one when it needs to extend the resolver call chain. |
| `FieldFetchingException` | Wraps field-level data-fetcher exceptions in the hybrid engine interop path |

### `TenantException`

Exceptions that indicate a misuse of the Tenant API by tenant code, or a read of a field that is in an error state. These exceptions are **not** `PassthroughException`. Framework entry points preserve them as-is so tenant misuse is not mislabeled as a framework bug. Executor tenant boundaries, however, intentionally wrap them in `TenantResolverException` so executor outputs are normalized to framework-vs-tenant attribution.

| Class | Description |
|---|---|
| `TenantUsageException` | Invalid API usage by tenant, detected by the framework |
| `UnsetFieldException` | Tenant accessed a field not in the required selection set |
| `ErroneousFieldException` | Tenant accessed a field that is in an error state; carries `graphQLErrors: List<GraphQLError>` which must not be discarded |
| `FieldErrorsException` | Tenant strictly read a field whose resolver reported GraphQL errors; the message names the field |

`TenantException` is therefore preserved by framework boundaries but normalized by tenant boundaries (see [Handler Semantics](#handler-semantics) below). `TenantResolverException` itself remains passthrough, and may be explicitly re-wrapped at a framework call site when code intentionally wants to extend the resolver call chain.

## Error Handler Functions

The four handler functions in `core/errors/src/main/kotlin/viaduct/errors/Exceptions.kt` are the primary mechanism by which attribution is enforced. Each function wraps a block of code and guarantees that no unattributed exception can exit it:

| Function | Used by | On unattributed exception, wraps as |
|---|---|---|
| `handleFrameworkErrors` | Synchronous framework entry points | `FrameworkException` |
| `handleFrameworkErrorsSuspend` | Suspend framework entry points | `FrameworkException` |
| `handleTenantErrors` | Synchronous tenant call sites | `TenantResolverException` |
| `handleTenantErrorsSuspend` | Suspend tenant call sites | `TenantResolverException` |

In the executor layer, the key requirement is that direct framework-to-tenant call sites use `handleTenantErrors*`. Framework-side validation and result-shaping code may still throw raw framework exceptions or `TenantException`s and rely on later framework boundaries to classify them.

### Handler Semantics

Framework handlers and tenant handlers intentionally use different passthrough rules:

```kotlin
// Framework handlers
if (e is InterruptedException) throw e
if (e is PassthroughException || e is TenantException) throw e
throw FrameworkException("$message ($e)", e)

// Tenant handlers (catch any Throwable)
if (e is VirtualMachineError || e is InterruptedException || e.isThreadDeath()) throw e
if (e is PassthroughException) throw e
throw TenantResolverException(e, opName)
```

This means:

- `FrameworkException` passes through tenant boundaries — a framework bug inside a resolver does not get mislabeled as a tenant error.
- `TenantUsageException` (and subclasses) passes through framework boundaries — framework-detected API misuse does not get wrapped as a `FrameworkException`.
- `TenantUsageException` thrown while crossing a tenant boundary is wrapped as `TenantResolverException` so the executor exits with a normalized tenant-attributed wrapper.
- Tenant code can fail with any `Throwable`, so an `Error` such as `NotImplementedError` from `TODO()` or `AssertionError` is attributed to the tenant. `VirtualMachineError`, `ThreadDeath` and `InterruptedException` are JVM signals and propagate unchanged. `ThreadDeath` is matched by class name because JDK 20 deprecated it for removal.
- The suspend tenant handlers also call `ensureActive()` after any failure, so coroutine cancellation continues to propagate unchanged instead of being attributed. The suspend framework handler does so only for a `CancellationException`.
- Already-attributed passthrough exceptions (`TenantResolverException`, `FieldFetchingException`, etc.) are not re-wrapped by the handlers themselves.

## Direct Tenant Boundary Pattern

Kotlin resolver bases contain generated adapters that create the resolver-specific contexts and call
the tenant's `resolve` or `batchResolve` method directly. Executors call those adapters inside
`handleTenantErrorsSuspend`:

```kotlin
val results = handleTenantErrorsSuspend(resolverName) {
    resolver.invokeFieldBatchResolver(contexts)
}
```

The same pattern applies to single-item and batched Kotlin field and node resolvers, and to Java
batch adapters that return `CompletableFuture`. Kotlin resolver context construction and tenant
invocation do not use reflection.

The four executor implementations with this tenant boundary are:

| Executor | Resolver type |
|---|---|
| `FieldBatchResolverExecutorImpl` | Batched field resolvers |
| `FieldUnbatchedResolverExecutorImpl` | Single-invocation field resolvers |
| `NodeBatchResolverExecutorImpl` | Batched node resolvers |
| `NodeUnbatchedResolverExecutorImpl` | Single-invocation node resolvers |

`VariablesProviderExecutor` also uses `handleTenantErrorsSuspend` around its direct tenant call.

### Batch Result Unwrapping

The batch executors (`FieldBatchResolverExecutorImpl`, `NodeBatchResolverExecutorImpl`) call tenant code that returns `List<FieldValue<T>>`. Each `FieldValue` can hold either a success or an error. The `unwrap()` helper calls `fieldValue.get()` to extract the value or rethrow the stored exception. If that rethrows a `TenantException`, the executor wraps it as `TenantResolverException` before returning `Result.failure(...)`, preserving tenant attribution while normalizing the executor surface.

### Validating resolver output

Tenant API executors validate the number and kind of results and match each result to its input. For example, when a batch resolver returns nine results for ten distinct selectors, the executor must detect the mismatch and attribute it to tenant code before passing results to the engine.

The engine checks returned objects for missing requested fields on behalf of the tenant API. This avoids a separate walk of the output by every executor. When the resolver omits a field it was responsible for supplying, the engine attributes the omission to the tenant at the missing field. A field with its own resolver can still be supplied by that resolver.

## Exception Surface in GraphQL Responses

Attributed exceptions ultimately reach `ViaductDataFetcherExceptionHandler`, which maps them to GraphQL errors. The `isFrameworkError` metadata field is determined by inspecting the exception type:

```kotlin
val isFrameworkError = when (exception) {
    is FrameworkException -> true
    is TenantResolverException -> false
    is TenantException -> false
    else -> null  // e.g. FieldFetchingException — hybrid interop path
}
```

Note that field resolver errors are additionally wrapped by the engine in `FieldFetchingException` before reaching this handler. `FieldFetchingException` matches `else -> null`, so `isFrameworkError` will be `null` (not `"false"`) for errors originating in field resolvers even when the executor had already normalized the underlying cause to `TenantResolverException`. This is expected behavior for the current hybrid interop path and is **not** a sign of misattribution.

## Key Files

- `core/errors/src/main/kotlin/viaduct/errors/Exceptions.kt` — Exception hierarchy and handler functions
- `core/errors/api/errors.api` — BCV API dump; must be updated when `@StableApi` types in `Exceptions.kt` change
- `core/tenant/runtime/src/main/kotlin/viaduct/tenant/runtime/execution/FieldBatchResolverExecutorImpl.kt`
- `core/tenant/runtime/src/main/kotlin/viaduct/tenant/runtime/execution/FieldUnbatchedResolverExecutorImpl.kt`
- `core/tenant/runtime/src/main/kotlin/viaduct/tenant/runtime/execution/NodeBatchResolverExecutorImpl.kt`
- `core/tenant/runtime/src/main/kotlin/viaduct/tenant/runtime/execution/NodeUnbatchedResolverExecutorImpl.kt`
- `core/tenant/runtime/src/main/kotlin/viaduct/tenant/runtime/execution/VariablesProviderExecutor.kt`
- `core/engine/runtime/src/main/kotlin/viaduct/engine/runtime/execution/ViaductDataFetcherExceptionHandler.kt` — Maps attributed exceptions to GraphQL errors
- `core/tenant/api/src/main/kotlin/viaduct/api/internal/ObjectBase.kt` — Passthrough checks in `fetch()` / `get()` catch blocks

## Testing

- `core/tenant/runtime/src/testFixtures/kotlin/viaduct/tenant/runtime/fixtures/TenantExceptionWrappingContractTest.kt` — Contract coverage for normalizing node-batch `TenantUsageException` to `TenantResolverException`
- `core/tenant/runtime/src/test/kotlin/viaduct/tenant/runtime/execution/batchresolver/tenantexceptionpassthrough/KotlinTenantExceptionWrappingContractTest.kt` — Kotlin runtime implementation of that contract
- `core/tenant/api/src/test/kotlin/viaduct/api/TenantResolverExceptionTest` — Unit tests for `handleTenantErrorsSuspend` wrapping behavior
