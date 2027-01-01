# Engine API Integration

## Role And Boundary

Runtime2's main-source execution layer adapts validated GraphQL Java query, mutation, and single-result subscription execution and Engine API field, node, and checker dispatchers to production Resolution. It decodes source operations into the canonical model, constructs the request-local operation state, starts Resolution, and exposes the promise-backed result graph to GraphQL Java for ordinary and incremental completion.

The integration consists of [`Runtime2ExecutionStrategy`](../../src/main/kotlin/viaduct/engine/runtime2/execution/Runtime2ExecutionStrategy.kt), [`Runtime2WiringFactory`](../../src/main/kotlin/viaduct/engine/runtime2/execution/Runtime2WiringFactory.kt), [`RequestLifetimeInstrumentation`](../../src/main/kotlin/viaduct/engine/runtime2/execution/RequestLifetimeInstrumentation.kt), and the test-only [`runRuntime2FeatureTest`](../../src/test/kotlin/viaduct/engine/runtime2/execution/testing/Runtime2FeatureTest.kt) harness.

`Engine2` implements `Engine.execute` and handle-based `Engine.resolveSelectionSet` and is selected by `StandardViaduct` when `ENGINE2_ENABLED` is enabled. The existing engine remains the default. Direct `Engine.resolveRootFieldReference` calls are intentionally unsupported: Runtime2 instead interprets `RootFieldReference` values returned by resolvers inside Resolution. Production integration reuses the service-built `DispatcherRegistry`; field, node, and checker invocation remains dispatcher-backed and receives a request-owned `EngineExecutionContext`. The direct executor adapter remains for focused integration fixtures; copied feature tests use production service wiring.

`Engine2.execute` returns a complete `graphql.ExecutionResult` for both values of `incrementalExecution`, including operations containing `@defer`. It does not enable GraphQL Java's incremental support. Direct GraphQL Java integrations using the Runtime2 execution components support incremental delivery when incremental support is explicitly enabled for the execution.

Runtime2's incremental results implement `graphql.incremental.IncrementalExecutionResult` and use graphql-java's v0.1, path-based payload format. Deferred entries contain `path`, an optional `label`, and `data`, without an `id`. Consumers subscribe to `incrementalItemPublisher` for updates.

The `runtime` engine uses [`viaduct.engine.api.IncrementalExecutionResult`](../../../api/src/main/kotlin/viaduct/engine/api/IncrementalExecutionResult.kt), which models the v0.2, ID-based format. Its `pending` records associate IDs with response paths; later `incremental` and `completed` entries refer to those IDs. Consumers collect the `updates` Flow once or cancel the result. `Engine2` provides no translation between the two formats.

Interoperability between engine selections across `StandardViaduct.Builder.buildWithReusedSchemas` rebuilds is not part of the Runtime2 integration contract. A deployment must not rely on rebuilding a `StandardViaduct` using the [`runtime`](../../../runtime) engine as an `Engine2` instance, or the reverse, merely because the new instance reuses the previous instance's schema objects.

## Schema And Bootstrap Boundaries

Runtime2 retains two related schemas:

- The unchanged source `GraphQLSchema` owns public parsing, validation, field collection, input coercion, and response completion.
- The canonical lowered `ViaductSchema` owns Resolution fields, selections, registry entries, conformance, and subtype reasoning.

`ViaductAndGJSchema` pairs those schemas, and `SourceSchemaAdapter` resolves source field coordinates, source output type expressions, and root-field-reference paths against the lowered schema. Resolver outputs may contain object bodies or explicit node references and are not converted by this adapter. A request may use a scoped executable source schema while Resolution and resolver-required selections use the full source/lowered pair. Private fields required by resolvers therefore remain available to Resolution without becoming public operation fields.

`executorRegistryInputs` accepts an `EngineSchema`, its matching schema pair, explicit field and node executor registrations, an `EngineExecutionContext`, a field-selectivity provider, and the built-in-node option. It returns canonical field definitions, node functions, and variable declarations for `resolverRegistryOf`. All supplied registrations are checked for duplicate coordinates and unsupported batching. Fragment and variable-declaration validation applies to retained executors; the dependency metadata of discarded structural namespace executors is intentionally ignored. Structural mutation namespace fields used exclusively by mutation traversal have no value resolver: both supplied executors and namespace built-ins are omitted, independently of checker registrations. Namespace fields reachable through ordinary Query, Subscription, or mutation-payload resolution retain their value resolvers. Namespace and optional Query-node built-ins fill only unsupplied coordinates; ordinary missing resolvers are not synthesized by the main-source adapter. This direct adapter remains useful for tests.

Ordinary resolution starts at Query or Subscription, or at a mutation leaf's declared output type. Nested execution is restricted to Query and Mutation roots, and node and root-field references follow Query field paths; none provides an independent entry by object type. Reachability follows all source fields and expands interface and union outputs to their possible object types. Engine2 derives the source and lowered schemas from the same full schema, so scoped executable schemas and private fields do not remove types or fields from this analysis. `EngineFactory` is constructed with the full schema, lowers it at most once when it first creates an Engine2, and gives the same pair to every Engine2 it creates.

The returned direct-adapter resolver functions retain the supplied execution context. Neither those functions nor a registry built from them is service-wide metadata safe for unrelated request contexts. The production `dispatcherRegistryInputs` path instead compiles reusable dispatcher metadata and obtains the request context from each active `ResolutionExecutionContext`, so `Engine2` can safely retain its compiled world across requests.

## Request Execution

The Engine2 execution path is:

```text
GraphQL Java parsing, validation, and input coercion
  → StandardViaduct-selected Engine2
  → Runtime2ExecutionStrategy
  → source operation decoding into canonical selections
  → SharedOperationContext backed by immutable Assumptions
  → Resolution.startResolve in a request-owned coroutine scope
  → live ObjectEngineResult graph with frozen cell shape and possibly pending values
  → Runtime2WiringFactory immediate values or CompletionStage bridges
  → GraphQL Java completion
  → RequestLifetimeInstrumentation request-lifetime cleanup
  → complete graphql.ExecutionResult
```

`Engine2.execute` uses the service-configured `CoroutineInterop.scopedFuture` to capture the caller's coroutine context at the Java/coroutine boundary and passes that context to `Runtime2ExecutionStrategy`. The strategy preserves caller context elements, including framework request scope and thread-local coroutine bridging, while layering the borrowed Resolution dispatcher and an independently owned request job over them. The caller's job is not retained as the request parent, allowing direct GraphQL Java integrations with incremental support enabled to keep executing after the initial response. The strategy never closes the borrowed dispatcher. `ExecutionTestFixture` owns and closes its default dispatcher or borrows an explicitly supplied context; fixture construction also closes a newly created dispatcher if setup fails.

The strategy places a `Runtime2RequestLifetime` in the GraphQL context and starts Resolution once for the complete operation demand, including deferred selections. Query completion consumes the live result graph; mutation completion waits for ordered effects and payload resolution first. The operation context owns request-local bindings, cycle state, binding declarations, observer, and dispatcher references; immutable schema and registry configuration remains in `Assumptions`. `Engine2` supplies `Dispatchers.Default` to both strategies; the configurable fixed dispatcher used by focused test fixtures is not the service dispatcher.

The production execution strategies explicitly use eager cycle checking and have no built-in request deadline. Caller cancellation and incremental publisher termination release the independently owned request job. Long-running query, mutation, and incremental work can complete after any service-defined deadline unless the caller cancels it. The separately bounded blocking Resolution entry point retains its 15-second deadline and deferred cycle diagnosis; that bound does not configure Engine API execution.

`Runtime2WiringFactory` performs GraphQL completion rather than tenant resolution. Checked completion reads the containing field-checker result, follows raw list and object values, reads each reached OER's type-checker result, and combines applicable results at the consumer boundary. Completed values project immediately; pending value or checker promises use request-owned completion-stage bridges. List elements wait concurrently, and a terminal non-cancellation failure takes precedence over sibling cancellations.

A completed list field in a query or mutation also uses a request-owned completion-stage bridge if its elements are objects, interfaces, or unions and its outermost list has at least `COMPLETION_LIST_FAN_OUT_MIN_SIZE` elements. If GraphQL Java attaches its continuation before the stage finishes, completion continues on the request worker that completes the stage. This allows sibling lists to complete on separate workers. When the stage finishes first, GraphQL Java can consume the list inline on the fetching thread. The bridge is a task of the request scope, so a request-owned `NextTickDispatcher` counts it before flushing field batches. Mutation response completion uses this bridge after Resolution finishes all ordered mutation and payload work. Lists of scalars and enums, smaller lists, and subscriptions keep immediate projection.

`RequestLifetimeInstrumentation` is required because GraphQL Java creates the incremental publisher after the query strategy returns. The instrumentation keeps the Resolution request alive until the publisher completes, fails, or is cancelled. Cancelling either `StandardViaduct.executeAsync`'s public future or a coroutine running suspending `StandardViaduct.execute` cancels GraphQL completion, nested resolution, and the owning Resolution request job without cancelling concurrent requests.

### Operation Cancellation

Cancellation applies to a whole operation and to nothing smaller. An operation is cancelled by its initiator in exactly three ways: cancelling the coroutine that called suspending `StandardViaduct.execute`, cancelling the `CompletableFuture` returned by `StandardViaduct.executeAsync`, or cancelling the coroutine that collects the `StandardViaduct.reactiveExecute` flow. Each one cancels the Resolution request job, and that job is the only cancellation mechanism in the engine.

At the `Engine` API those three entry points reduce to two signals: cancelling the coroutine that calls `Engine.execute`, and cancelling the `IncrementalExecutionResult` that call returned. [`OperationCancellationContract`](../../../api/src/testFixtures/kotlin/viaduct/engine/runtime/execution/OperationCancellationContract.kt) states this section as tests against those two signals and is run against Runtime2 by `Engine2OperationCancellationContractTest` and against the [`runtime`](../../../runtime) engine by `OperationCancellationContractTest`. Only the `runtime` engine exercises the second signal there: `Engine2.supportsIncrementalExecution` is false, so the Runtime2 runner skips the contract's incremental-result rows. Runtime2's cancellation of incremental delivery is tested below the `Engine` API, against the GraphQL Java publisher, by `Runtime2DeferTest` (`cancelling the incremental subscription cancels runtime2 resolver work`) and `Engine2FieldBatchingTest` (`cancelling the subscription stops its pending field batch`). [`StandardViaductCancellationTest`](../../../../service/runtime/src/test/kotlin/viaduct/service/runtime/StandardViaductCancellationTest.kt) checks, with a mock engine, that each `StandardViaduct` entry point produces one of the two signals.

Cancellation covers all work the engine schedules on behalf of the operation: resolver, checker, and variables-provider callbacks, data-loader ticks and batch callbacks, nested `ctx.query()` and `ctx.mutation()` execution, GraphQL completion, and incremental delivery. A coroutine that tenant code launches into a scope of its own is outside the operation and is not cancelled.

Cancellation is cooperative. Suspended tenant code observes a `CancellationException` at its suspension point and work that has not started does not start, but code that is running without suspending is not interrupted. Cleanup such as `finally` blocks runs as cancellation propagates; the initiator is released without waiting for it.

Cancellation is not a GraphQL error. A cancelled operation produces no response and no field error, and it implies no rollback: effects of mutations that completed before cancellation remain.

The request job is also cancelled when the request fails as a whole and when the operation's response is complete, meaning after the result of a non-incremental operation is produced or after the incremental publisher completes, fails, or is cancelled. Engine-scheduled work that is still running at that point, such as work whose output the response no longer needed, is cancelled the same way.

A GraphQL execution can start inside another one, as Classic fragment loading does. Its request job is then cancelled when the outermost request ends, not when its own response completes. Request-scoped data loaders are shared by all these executions, and a load runs on the job of the execution that asked first, so another execution may still be waiting for it. The executions of a request find each other through the engine execution context that the host creates for it: `Engine2` keeps the outermost execution's job there, and a nested execution must receive that context in its `CompositeLocalContext`.

By default each of these executions has its own `NextTickDispatcher`, so a loader they share can flush while another execution is still about to load. With the system property `viaduct.engine.runtime2.shareDerivedDispatcher` set to `true`, all executions that carry the same request context use one dispatcher, and a shared loader then flushes only when all of them are idle. Each engine reads the property once, when it is built, so a change needs a process restart. The property is off by default. Turning it on carries the known deadlock risk described next.

**Known risk: a resolver that blocks can hang the request.** A `NextTickDispatcher` flushes only when none of its runnables is running, and a runnable whose thread is blocked counts as running. If a resolver waits synchronously, for example with `runBlocking` or `join()`, for a nested execution on its own dispatcher, and that execution needs a batch, neither can proceed: the resolver waits for the batch, and the batch waits for the resolver. Only a timeout or cancellation inside the blocked call ends the wait. With the property off this pattern completes, because the nested execution flushes its own dispatcher. Resolvers must suspend instead of blocking. This risk is accepted and tracked in VIADUCT-1485. The `runtime` engine has the same deadlock if the host gives both executions one dispatcher, but not if it gives them separate ones. A blocking call that needs no batch on the shared dispatcher does not hang, but it delays the batches of every execution.

The `runtime` engine does not add or merge dispatchers: each execution uses the one its host passes. Sharing matches it only if the host passes one dispatcher to all executions of a request. If the host passes several, for example one for each operation name, the `runtime` engine flushes them separately, while the shared dispatcher joins them all, so it batches more, waits longer, and can hang where the `runtime` engine does not. The shared dispatcher uses the worker pool of the first execution that joins and ends with the last execution that uses it. A top-level execution joins only if it receives the request context in its `CompositeLocalContext`: one started through `Viaduct.execute` keeps its own dispatcher, and the executions nested in it share another. Executions on the scoped and full schemas of one request share a dispatcher.

An ordinary exception from a batch reaches the callers waiting for that batch. A failure that escapes the batch, such as an `Error`, fails every execution on the shared dispatcher, because any of them may be waiting for the batch. It also fails every execution that joins later in the same request, because a request-scoped loader still caches the keys of the failed batch and would never answer them. One `TODO()` or `AssertionError` in a nested execution's batch can therefore fail the whole request instead of one field.

Tenant code MUST NOT try to cancel an operation. A `CancellationException` thrown by a resolver, checker, or variables provider while the request job is active is an ordinary tenant failure and is published as an error at that callback's boundary. The same holds when a callback cancels its own coroutine job: each callback runs in a child scope of the engine task that publishes for it, so the cancellation fails the callback and not the task. A service that needs tenant code to be able to stop an operation provides its own channel from tenant code to the initiator, for example through the request context, and the initiator cancels through one of the three entry points.

## Executor Adaptation

The production adapter discovers field, node, field-checker, and type-checker dispatchers by schema coordinate and converts their declarations into the canonical registry. Registration and field lookup require definitions from the same canonical lowered schema, including checker targets; the adapter supplies those definitions, and direct registry callers hold the same precondition. Field and node calls remain dispatcher-backed; selective dispatchers receive Resolution's closed successor demand converted to an `EngineSelectionSet`, while simple outputs receive no selection set. `EngineConfiguration.fieldSelectivityProvider` supplies selectivity when dispatcher metadata does not.

Runtime2 requires executor results to conform to `ResolverOutputData`: ordinary objects recursively use any compliant `EngineObjectData.Sync` implementation, scalar values already have the supported engine representations, and references are canonical descriptors or Runtime2-created compatibility handles carrying one. Conformance to the consuming output type is the executor's output obligation and a precondition for Resolution; EOD construction, passive resolution, and reference following rely on it without repeating invariant checks. The [construction contract](../architecture/model.md#construction) records these obligations, including abstract reference compatibility. Successful executor results pass directly to Resolution without recursive normalization, scalar coercion, or conversion into new EODs. Feature-test wrappers explicitly adapt legacy mock maps, noncompliant EOD values, and String, Boolean, Date, and DateTime representations; all other scalar values must already be canonical. Passive resolution obtains canonical types from the active schema and reads stored values without rebuilding the source object. Demand projection still constructs selected output where required, preserving absence, present nulls, and error identity.

The existing service bootstrap constructs the production dispatcher registry and preserves each executor's batching capability. One GraphQL execution retains a production `FieldDataLoader` per batching-capable field executor and a `NodeDataLoader` per batching-capable local node executor and Resolution execution scope. The existing `RuntimeDispatchStrategy` and a request-owned `NextTickDispatcher` collect compatible invocations. Each selector retains its complete demand, input getters, and invocation context. Tenant context construction restores the originating field's execution handle. Nested `ctx.query()` and `ctx.mutation()` retain the same logical operation and loader registry while owning independent result roots. Separate top-level GraphQL executions have separate loader registries, including direct GraphQL entry.

Non-selective node loads share fetched data by ID. Standard selective node loads share by ID and complete resolver demand, including explicit skip decisions. Keeping demands distinct matters when a node resolver can omit a field and leave it to a field resolver.

Runtime2 keeps separate node loaders for the top-level GraphQL execution and for each nested `ctx.query()` or `ctx.mutation()` call. This lets a query load a node while another query's load waits on a shared field batch. Reads within one query can still batch and reuse results. Node lookups from different `ctx.query()` calls use separate batches. For example, if a field batch runs one nested query per item and each query looks up one node, the node resolver receives one call per query. A child scope releases its loaders when the execution tasks it owns finish. Tenant node batching splits repeated internal IDs before each final tenant invocation, including requests with distinct selections.

During an ordered mutation, node lookups can batch within the same execution scope. This includes lookups for the mutation payload and lookups from queries that mutation resolvers or checkers run. Each batch fetches its own results. If a write happens between batches, the later batch goes back to the resolver.

Within a batch, repeated lookups for the same node can share a result. For a selective resolver, the selections also have to match. Two requests for `{ name }` on the same node share a result. A request for `{ name }` and one for `{ name sku }` stay separate.

When a nested mutation finishes, Runtime2 drops the shared node loaders for the whole GraphQL execution, even if the mutation fails. Later lookups fetch again.

Shared callbacks and queue workers belong to QPlan's request job, including its incremental publisher lifetime. Executors finish the work that produces their returned values before returning. A shared field or node batch delivers its results when the executor returns; coroutines the callback launched keep running under the request job and are not awaited first. Cancelling the operation cancels pending and running field and node batches with the tasks waiting on them; a batch has no smaller cancellation unit. A node batch callback that cancels its own coroutine fails every selector in the batch as an ordinary error. Nested mutation traversal explicitly uses its originating field task's scope even when called from a shared callback. Ordinary invocation-wide exceptions reach participating receivers through the loader's existing failure delivery; each receiver retains its own failure boundary. Fatal callback failures fail and cancel the request. The configured service dispatcher remains the underlying execution resource.

Non-batching executors and remote node executors use fresh immediate loaders with `Runtime2DispatchStrategy`. Remote node proxies use one callback context per RPC, so each call resolves a single node to give callbacks that node's invocation context. The explicit `executorRegistryInputs` adapter rejects batching executors and calls accepted executors directly. Physical batching uses the production dispatcher path. FER's associated Query OER sharing and per-occurrence projection and access checks remain part of semantic resolution, independently of physical batching.

### Resolver Contract

The developer documentation's [resolver contract](../../../../../docs/docs/docs/developers/resolvers/resolver_contract.md) states what Runtime2 may assume about resolver results. It is deliberately forward-looking and applies only to Runtime2, which that documentation calls Engine2. Within one top-level operation, a resolver's result is a deterministic function of its arguments or node ID, its object and Query values, and data that is constant for the operation. The selections a selective resolver receives decide which fields its result includes and must not influence the content of those fields. Runtime2 does not verify these assumptions.

The determinism assumption does not extend to mutation fields or across writes. Runtime2 collects mutation fields by response key and executes each collected key once, in order; distinct aliases execute separately even when their arguments are equal. [Mutation Orchestration](../architecture/resolution.md#mutation-orchestration) describes that identity. A resolver that reads after a write can return a different result than it did before the write, so a result read before a write must not answer a read that follows it. [Executor Adaptation](#executor-adaptation) describes how node loads observe this boundary.

A resolver can supply a value for a field that has its own field resolver, such as `Listing.manager`. This is a passively provided active field. When the field takes no arguments, Runtime2 uses the supplied value, including a present null, and does not call the field resolver. An omitted field uses its own resolver. A field that declares arguments always uses its own resolver, even when the operation omits optional ones; a supplied value for one is reported as an error and ignored. [Attribute Demand To Its Owner](../architecture/principles.md#attribute-demand-to-its-owner) gives the reason for the distinction.

These ownership rules decide which resolver runs. They do not establish that the supplied value agrees with the one the field's own resolver would produce. The contract [expects that agreement](../../../../../docs/docs/docs/developers/resolvers/resolver_contract.md#passively-provided-active-fields) of the ancestor resolver, and nothing enforces it. A non-selective ancestor owes the full output selection set of the resolver it replaces, and a selective ancestor owes the part requested by its [successor demand](../architecture/resolution.md#successor-demand), including transitive dependencies.

The `runtime` engine, which the developer documentation calls Engine1, ignores the supplied value and calls the field resolver unless the containing resolver wraps its result in `ParentManagedValue`. Runtime2 does not unwrap `ParentManagedValue`. [`PassivelyProvidedActiveFieldContract`](../../../api/src/testFixtures/kotlin/viaduct/engine/runtime/execution/PassivelyProvidedActiveFieldContract.kt) checks Runtime2's behavior for field and node resolvers, and its cases are disabled for the `runtime` engine. [Intentional Semantic Differences](feature-tests.md#intentional-semantic-differences) records the difference under passive field ownership.

### EOD Contract And Migration

`additionalContextForResolver` is reserved exclusively for Airbnb internal API compatibility. Code unrelated to that compatibility layer must neither populate nor consume it; other resolvers must use their declared inputs and execution context. The engine preserves and forwards this opaque context separately from GraphQL fields. `NodeResolverContext` is an Airbnb-only carrier for its retained payload and authoritative node identity.

An integration registry can opt grounded argument-bearing fields into fixed successor demand with `preservesArgumentSelections` when a producer needs those selections as fetch metadata. Their values still require field resolvers and cannot be supplied as passive EOD fields. [Classic delegation and argument-bearing fields](#classic-delegation-and-argument-bearing-fields) explains why Classic needs this. The Airbnb adapter retains already loaded delegated node responses within one GraphQL execution and reuses them only for query operations when every requested field and argument variant is present.

[The FER EOD contract](../architecture/model.md#fer-contract-for-engineobjectdata) defines immutable stores of materialized values, synchronous reads, absence, public erroneous-field exceptions, raw error-marker reads, and composition through behavioral subtypes. This is the intended migration contract; the shared Engine API still exposes asynchronous getters, and Runtime2's `outputValue` is currently a helper rather than a shared interface operation. Public Runtime2 reads still use `EngineErrorDataReadException` pending the transition to `ErroneousFieldException` and a settled causal-information contract.

`EngineErrorDataReadException` retains the stored error data and cause. Its classified subtype is passthrough for tenant failures, framework failures, and cancellation; an unclassified or absent cause remains subject to framework attribution at accessor boundaries. `EngineErrorData.of(Throwable)` reuses the stored error carried by a read failure, so resolver, variables-provider, checker, and fragment failures preserve the same error through repeated publication. It preserves other exception wrappers and their attribution. Soft accessors use the shared data-failure classifier, while synchronous accessor boundaries and the suspend EOD compatibility reads preserve cancellation identity.

Runtime2 accepts any Sync EOD implementation as resolver output when it exposes materialized, recursively compliant values. Tenant resolver EODs must contain no field-error markers, either `EngineErrorData` or exceptions, including within lists and nested objects; getters must not throw to model field errors. Runtime2's `outputValue` helper uses a direct raw read for Runtime2-owned objects and `get` for all other Sync objects, without catching or translating getter exceptions. The external `get` path needs no erroneous-field handling because those values are error-free. Tenant `toBuilder()` overlays are supported when their delegates obey this output contract; present nulls mask the base. Runtime2-owned raw reads remain useful for internal error-bearing data and algorithmic validation, and preserve a path to future fine-grained tenant error reporting.

Configured resolver instrumentation currently uses `InstrumentedEngineObjectData.Sync` around object and Query inputs and nested-selection results. That compatibility behavior extends EOD reads and needs an observability replacement outside EODs. It is separate from `RequestLifetimeInstrumentation`'s GraphQL request-lifetime management and from Resolution's explicit observer events. The synchronous value contract does not permit hidden instrumentation callbacks as a permanent EOD feature.

#### Classic delegation and argument-bearing fields

An object can hold a different value of an argument-bearing field for each set of arguments, but resolver output is keyed by field name alone. Engine2 therefore expects every argument-bearing field to have its own resolver, and the parent's output must not supply the field's value.

Classic delegation fetches such a field with its parent. One request to the service that owns a node can load all of the node's delegated fields, including those with arguments. The field resolver that the interop layer registers with Engine2 reads the value from that response, so the parent's request must have selected the field with the same arguments.

`preservesArgumentSelections` covers this need for resolvers' required selection sets (RSSs). When Engine2 computes what to request from a parent, it normally drops argument-bearing selections that come from the RSSs of downstream resolvers. With the option on, it keeps those whose arguments are already bound, such as literals. The kept selection is fetch metadata: it tells the parent's producer what to load. The field's own resolver still supplies the value.

A variable in an RSS can bind too late for this. Engine2 requests the node before it binds the variables of the resolvers that run on the node, even variables copied from a resolver's own arguments. The selection has no bound arguments at that point, so the option cannot keep it and the initial load leaves it out.

For example, suppose `echo` is delegated and returns its argument, and the resolver for `echoSummary` requires `echo(value: $value)`, with `$value` taken from its own argument:

```graphql
{
  node(id: "1") {
    ... on Item {
      echo(value: "client")
      echoSummary(value: "resolver")
    }
  }
}
```

The initial load requests only `echo(value: "client")`. `echoSummary` needs `echo(value: "resolver")`, which is not in the response. Classic looks the field up by name, so reading the loaded node would return `"client"`.

The interop layer prevents this by comparing the field and its bound arguments with the selections requested for the node, ignoring selections excluded by `@skip` or `@include`. If there is no match, it gives Classic a fresh proxy for the same node and a selection of only the missing field with its bound arguments. The fresh proxy holds no loaded response, so Classic must load the field and cannot return another argument variant. The node's other fields are not requested again. Here `echo` returns `"client"` and `echoSummary` returns `"resolver"`.

A reload can add one service request for each missing argument variant. Nodes that need the same variant can share a request. The reload covers only fields that come from the same service as the node and have no Classic directive that runs in Viaduct. The comparison ignores subfields, so a requested selection with the same arguments but fewer subfields does not trigger a reload.

### Required-Selection Variables

`ExecutorVariableDeclarations` consumes argument, object-field, Query-field, and function-provider declarations from a field executor. It compiles `FromArgument`, `FromObjectField`, `FromQueryField`, and `FromProvider` definitions through the same main-source fragment and path construction used by Runtime2 registries. Object and Query provider identity remains explicit even when both fragments contain identical paths.

Every variable used by either fragment requires exactly one declaration. Missing, unused, overlapping, or duplicate declarations fail registry construction. A function variables provider runs once per active resolver occurrence, must return exactly its declared names, and may supply variables consumed by either fragment. Engine2 infers a canonicalization type for each provider variable from its usages in the declaring selection sets. Provider values use the same canonicalization as bound `ctx.query` variables, including parsing non-canonical scalar leaves with the registered coercer. Usages with the same leaf type and list depth are combined, preserving nullability allowed by either use because a stricter use may be skipped. Argument grounding validates each active use against its own type. Variables with different shapes keep their raw values for per-use grounding. Function providers with their own additional required selections remain outside the supported declarative SPI.

Lossy abstract-type traversal in a provider path is rejected through the production-facing `InvalidVariableException`. Runtime inclusion conditions remain attached to compiled path elements so an excluded path binds null without reading its OER cell.

Production checker dispatchers expose the same normalized variable-definition categories. Runtime2 compiles each named checker input into paired object and Query fragments, preserving dispatcher execution conditions as provider-backed inclusion guards. Statically excluded selections stay in those fragments as materialization metadata, so a checker reads them as null like other conditionally excluded selections; a variable used only by such selections is bound to null without evaluating its dispatcher definition. Legacy opaque variables resolvers that carry their own required selection set cannot be represented by this conversion and fail when the dispatcher definitions are compiled.

### Mutation Execution

`Engine2` installs `Runtime2ExecutionStrategy` for both query and mutation operations. Mutation operation decoding grounds arguments and conditions, collects fields by response key in source order, and constructs ordered mutation forests through structural namespace edges. Completion reads response-key-qualified mutation cells from `MutationObjectEngineResult`; payload completion uses ordinary OERs and wiring. Every authorized selected mutation executes regardless of earlier failures or nullability. The strategy calls `StartedResolution.await()` for mutation operations before ordinary asynchronous GraphQL completion; null propagation changes response shape without suppressing later effects. Mutation resolvers cannot declare object or Query required selections and use `ctx.query()` for dependent reads. Mutation field and namespace type checkers finish before their protected effects and require empty object and Query required selections. Denials and checker failures suppress protected effects while later siblings continue. Root Query, Mutation, and Subscription type checkers are rejected; payload checkers retain ordinary semantics.

### Subscription-Root Execution

When the service enables subscriptions, `Engine2` installs `Runtime2ExecutionStrategy` for subscription operations. The parser decodes selections against the source Subscription type, and Resolution constructs a Subscription-rooted result with an empty initial source. Resolver Query required selections still resolve against Query. Completion produces one ordinary `ExecutionResult`, allowing resolver-level subscription guards to reject the invocation. This path does not consume event publishers or provide streaming subscription lifecycle semantics.

### Nested Query And Mutation Execution

Resolution passes the concrete `FieldResolverTask` to each registry function as its `ResolutionExecutionContext`. The adapter wraps that explicit capability in an invocation-local `Runtime2EngineExecutionContext`; it does not discover the current task through coroutine context. Concurrent tenant work uses structured Kotlin coroutines. Production `StandardViaduct` execution also preserves the thread-local context established by its configured `CoroutineInterop`, allowing `scopedAsync` helpers to inherit the active resolver's context and job. Direct GraphQL execution fixtures use their explicitly supplied Resolution context and do not establish that service bridge.

`EngineExecutionContext.resolveSelectionSet`, `ctx.query()`, and `ctx.mutation()` convert the requested root selection into canonical selections and delegate to the owning field-resolver task. The task creates a fresh root OER under a child dispatcher scope while sharing the logical operation's immutable world, variable bindings, cycle checker, binding declarations, and observer. Nested work is therefore a structured child of the invoking field task rather than another top-level request.

A nested selection has no resolver that could supply a variable later, so a variable missing from the caller's map is treated as left out by the caller, as in the `runtime` engine. One case differs on purpose: a left-out variable used as an element of a list of non-null elements fails the call, where the `runtime` engine passes the resolver a null. `SubqueryExecutionContract` pins the full rules.

Nested mutation execution uses the same ordered, depth-first namespace traversal as a primary mutation operation. Each call waits for its task children and payload resolution before materializing response-key-qualified cells. Later effects still execute after earlier errors or null values. Explicitly concurrent calls own independent roots and may overlap; each call preserves its own selection order. Nested execution shares request cancellation and is available through handles owned by the active field task.

A nested query is distinct from a declared Query required selection. Nested execution owns an independent Query root and returns response-keyed projected values. A declared Query fragment contributes to the containing orchestration's singular associated Query OER and supplies an owner-local resolver-input projection from that shared scope.

### Root References And Nodes

Runtime2's Engine API contexts create `NodeReference` and `RootFieldReference` compatibility handles with a canonical `RootFieldReferenceData` descriptor immediately. Construction validates the canonical target and coerces its arguments; node descriptors retain the concrete type and authoritative original ID. These handles preserve the Engine API object shape for tenant and mock constructors without using the `runtime` engine's lazy reference implementations. Resolver invocation and passive resolution unwrap existing descriptors as they encounter handles, including references inside objects and lists. Handles from other implementations are outside the resolver-output contract. Resolution gives every reference occurrence and direct-result tail hop a fresh empty Query-rooted invocation identity while retaining publication at the original consumer occurrence. Equivalent descriptors are not semantically deduplicated.

The handles are a migration accommodation, not FER EODs: they implement the asynchronous Engine API object surface but are not `EngineObjectData.Sync`, and their getters do not execute resolution. After migration, Tenant APIs will return `RootFieldReferenceData` directly and retire `NodeReference` and `RootFieldReference`; the descriptor itself is not an EOD subtype and never appears in materialized resolver inputs.

Reference targets must have empty object required selections and no `FromObjectField` variables. Namespace-relative dependencies are expressed as Query required selections with the Query-to-namespace path prefixed. Target Query fragments and `FromQueryField` variables retain their ordinary independently rooted lifecycle.

Node-valued fields retain their source coordinates. A Runtime2-created `NodeReference` carries a reference to the built-in `Query.node`; its internal identity preserves the concrete type and authoritative original ID. `Query.node` dispatches to the corresponding node executor, while `Query.nodes` returns a list of independent `Query.node` references. Selective node executors receive one-shot node-owned demand. Their output is consumed only at demanded fields. As with other producers, a supplied argumentless registered field is passive for that occurrence; an omitted field uses its standard resolver. An omitted demanded nullable field without a standard resolver is represented as null by the feature-test wrapper. The authoritative ID is restored when demanded even if the executor payload omits or contradicts it.

### Caller Attribution

`fieldScope.caller` is best-effort attribution along one execution path, not the resolver that demanded a field. Several resolvers can demand one field and share its result, and Runtime2 does not record them. When tenant code reads `caller`, Runtime2 follows the creators of the field's task and returns the nearest registered resolver that produced the object the field runs on, or an object that encloses it. Nothing is computed until then. Producers without a registered resolver are skipped. The result is an identity for diagnostics and accounting, and must not be used for authorization.

`caller` is null for client root fields, for checkers and variables providers, and when no registered resolver is found. It is also null when a chain of references ends at a field other than `Query.node` that returns a node type, because Runtime2 does not retain whether a node resolver returned that reference. A reference target's `caller` is the resolver that published the first reference, even when another target returned the next one. A field selected by `ctx.query()` or `ctx.mutation()` reports the resolver that ran the selection.

## Supported Alpha Surface

The execution layer supports:

- `StandardViaduct` selection through `ENGINE2_ENABLED`, using its production dispatcher registry and generated tenant-module bootstrap;
- `Engine.execute` and handle-based `Engine.resolveSelectionSet`, with handles confined to their owning `Engine2` instance;
- query operations with selective and non-selective field and node dispatchers, and ordered mutation operations through structural namespaces;
- opt-in physical batching for batching-capable fields and local nodes through production dispatcher wiring;
- single-result execution of subscription-root selections when enabled by the service, without streaming subscription support;
- field- and type-checker dispatchers, including named inputs, supported variable definitions, execution conditions, denial, and errors;
- object- and Query-rooted required selections, aliases, arguments, fragments, transitive demand, and occurrence-local variables;
- `FromArgument`, supported singular `FromObjectField` and `FromQueryField` paths, and no-RSS function providers;
- synchronous scalar, enum, list, object, error, node-reference, and root-field-reference outputs, including `Byte`, `Short`, `Long`, `BigInteger`, `BigDecimal`, `Date`, `DateTime`, `Time`, `JSON`, and opaque internal `BackingData`;
- namespace traversal, built-in `Query.node` and `Query.nodes`, and canonical `__typename` lowering;
- scoped public schemas with full-schema resolver inputs;
- nested `ctx.query()` and `ctx.mutation()` execution;
- GraphQL Java 26 `@defer`, conditional defer, nested deferred values, deferred errors, and incremental publisher lifetime ownership in direct GraphQL Java integrations with incremental support explicitly enabled; `Engine2.execute` completes deferred selections in one result;
- generic field-directive context for checker applicability, without built-in policy-specific directive meaning.

The execution layer rejects or does not provide:

- checker variables resolvers with their own required selection sets and other legacy checker input graphs that cannot be losslessly converted to Runtime2's variable definitions;
- field-checker enforcement along `RootFieldReference` target paths;
- type checkers on schema roots, and object or Query required selections on mutation resolvers or mutation namespace checkers;
- inline object materialization for Node-valued fields;
- object required selections or `FromObjectField` variables on reference targets;
- function variables providers with their own required selections;
- streaming subscriptions, application-defined custom scalars, `@stream`, EOD aliases, asynchronous EOD variants, `EngineExecutionContext.completeSelectionSet`, and direct `Engine.resolveRootFieldReference` calls.

Unsupported input fails explicitly during registry construction, operation decoding, or execution. Runtime2 does not retry an operation on the `runtime` engine after Resolution begins.

## Feature-Test Boundary

`EngineTestModule.runRuntime2FeatureTest` is a test-only wrapper in `src/test/kotlin` that runs through production `StandardViaduct` wiring with `ENGINE2_ENABLED`. It bootstraps the mock module's field, node, and checker executors through module configs and the production dispatcher registry, and executes against an optionally scoped GraphQL schema. The wrapper converts legacy mock concrete-object maps, synchronous EOD implementations, and String, Boolean, Date, and DateTime representations into `ResolvedEngineObjectData` and compliant scalar values before returning executor results; Runtime2-owned EODs pass through unchanged. It fails the test when a fixture returns any other noncanonical scalar value, even if the test expects GraphQL errors. The check runs when the block completes, so a rejection recorded afterward, such as by a resolver still running after `runQueryWithTimeout` times out, is not reported. It also supplies fixture conveniences such as missing Query defaults, nullable-node completion, and synthetic inline Node IDs.

Shared `runtime` engine behavior lives in contracts under `engine/api/src/testFixtures`, with Runtime2 runners under `src/test/kotlin/viaduct/engine/runtime2/execution`. [Feature tests](feature-tests.md) defines how those tests are preserved and how intentional differences are recorded. Adapter-specific tests cover execution strategy, completion, cancellation, defer, schema scoping, registry construction, selection conversion, and variable declaration compilation.

## Resolver Observation

`Runtime2ExecutionStrategy` accepts an optional `ResolutionObserver` under the `ResolutionObserver::class.java` GraphQL-context key; the default is a no-op. The observer follows resolver invocation and declared Query-fragment preparation through nested execution without attaching callbacks to model resolver values. Observation is diagnostics and test evidence, not part of the resolver relation or a source of demand.
