# Resolver Families And Alignment

## Purpose

Runtime2 maintains six numbered reference implementations under [`src/testFixtures/kotlin/viaduct/engine/runtime2/resolvers`](../../src/testFixtures/kotlin/viaduct/engine/runtime2/resolvers) alongside [production Resolution](../../src/main/kotlin/viaduct/engine/runtime2/resolution/Resolver.kt). `ResolverNN` identifies the `resolverNN/Resolver.kt` source file, not a production engine option or a continuous sequence of engine versions. The families are maintained for two reasons.

First, the families protect Resolution's architectural integrity. They express related semantics through explicit depth-first tasks and structured coroutines. Corresponding roles must remain recognizable across those execution structures, while differences required for readiness, identity, ownership, and progress remain explicit.

Second, the families are the feature-development ladder:

```text
Resolver06–08
    → Resolver21–23
    → production Resolution
```

A semantic change should become understandable and testable in the simplest applicable family before scheduling, suspension, runtime bindings, and production-only concerns are added. The numbered reference implementations are therefore maintained executable refinement and comparison models, not historical snapshots, project chronology, or alternative production engines.

This document owns the family boundaries, comparison grid, cross-family alignment policy, naming preferences, and feature-development workflow. [Architectural principles](principles.md) defines the durable semantic rules that every family follows. [Production Resolution](resolution.md) owns the complete production algorithm, and [access checks](access-checks.md) owns checker semantics.

## Source And Package Ownership

Production Resolution lives in `src/main/kotlin/viaduct/engine/runtime2/resolution`. Contracts and model operations required by both production and development families live in `src/main/kotlin/viaduct/engine/runtime2/resolution/framework`. Coroutine base classes shared by Resolver21–23 and Resolution remain in the production `resolution` package because they implement production scheduling and failure boundaries.

The numbered reference implementations and support used only by those families live in the unpublished `src/testFixtures/kotlin/viaduct/engine/runtime2/resolvers` tree. Correctness machinery, generators, benchmarks, and neutral development fixtures also belong to `testFixtures`; JUnit contracts and concrete tests belong to `test`. An architectural relationship across source sets does not make an earlier family a production dependency or justify a separate production integration for it.

Package placement follows semantic ownership, not the number of implementations that call a type. All-family roles belong in `resolution.framework`; earlier-family-only mechanisms belong in `resolvers`; production mechanisms and coroutine-family base machinery belong in `resolution`.

## Comparison Grid

The maintained versions form a refinement and comparison grid, not a chronology. Rows identify semantic stages; columns identify execution structures, allowing the same obligations to be examined independently of increasing scheduling complexity.

| Semantic stage | Explicit depth-first tasks | Structured coroutines | Capability |
| --- | --- | --- | --- |
| Base | [Resolver06](../../src/testFixtures/kotlin/viaduct/engine/runtime2/resolvers/resolver06/Resolver.kt) | [Resolver21](../../src/testFixtures/kotlin/viaduct/engine/runtime2/resolvers/resolver21/Resolver.kt) | Empty user object fragments, Query inputs with `FromArgument` and `FromProvider`, and complete output |
| Object fragments | [Resolver07](../../src/testFixtures/kotlin/viaduct/engine/runtime2/resolvers/resolver07/Resolver.kt) | [Resolver22](../../src/testFixtures/kotlin/viaduct/engine/runtime2/resolvers/resolver22/Resolver.kt) | Nonempty object fragments with the same argument and provider variable sources, and complete output |
| Selective resolution | [Resolver08](../../src/testFixtures/kotlin/viaduct/engine/runtime2/resolvers/resolver08/Resolver.kt) | [Resolver23](../../src/testFixtures/kotlin/viaduct/engine/runtime2/resolvers/resolver23/Resolver.kt) | The same fragment domain with selective output and full successor demand |

Generated cases for Resolver08, Resolver23, and production Resolution explicitly wrap their complete deterministic resolver relation with test-support demand projection. Resolver06–07 and Resolver21–22 keep complete outputs and reference-only passive retention. This family policy lives in unpublished fixtures; production configuration and invocation APIs carry no test-family mode. Ordinary hand-written fixtures and production factories preserve their output.

Moving down a column adds semantic capability while holding execution structure roughly constant. Moving across a row changes execution structure while holding semantic capability roughly constant. Resolver08 and Resolver23 are the usual comparison points for production Resolution because both expose selective demand at increasing levels of scheduling sophistication.

The grid deliberately does not pretend that every family supports the same domain:

- Resolver06–08 require a schema with no `@parent` fields. Resolver21 has the same precondition at its base capability; Resolver22 and Resolver23 support `@parent`.
- Resolver06–08 are value-only and require a checker-free registry. Resolver21 establishes grounded field- and type-checker publication with fragment-free checker inputs; Resolver22 and Resolver23 add fragment-bearing checker inputs, and Resolver23 adds selective checked and unchecked demand.
- The numbered reference implementations substitute available bindings before grouping exact keys. Resolution retains variable-bearing selections as symbolic keys and treats grounding as readiness and invocation data rather than as rekeying.
- All maintained families support root-field references in resolver output. A demanded reference invokes its target with grounded arguments and an empty object input, follows direct reference tails, and publishes the eventual value at the original consumer occurrence. The depth-first family invokes targets inline; coroutine families retain structured ownership and promise readiness.
- All maintained families support primary ordered mutations through the shared mutation orchestration task. Nested `ctx.query()` and `ctx.mutation()` execution is a production Resolution capability; the numbered reference implementations pass `ResolutionExecutionContext.Unsupported` to resolver functions.
- All maintained families use source-sensitive ownership for argumentless registered fields: an ancestor output may supply such a field passively, while an omitted field uses its standard resolver. Fields with arguments remain active.
- The numbered reference implementations retain inclusion conditions while materializing resolver inputs but do not consistently use them to gate producer and checker activation. Production Resolution evaluates occurrence-local conditions before tenant invocation. The earlier-family activation gap is a maintained alpha boundary, not evidence that inclusion conditions are merely projection metadata.

The parent-free precondition applies to the whole schema, including fields the operation does not select. Those families do not define a fallback execution for a schema outside their domain. Shared demand closure may still contain parent-lifting structure; with an empty parent relation it contributes no work and does not require a capability flag.

## Architectural Alignment

Treat different names for the same role, arbitrary helper decomposition, and inconsistent ownership of equivalent work as accidental differences to remove. Treat differences required by a family's capability, identity rules, readiness protocol, or progress guarantees as essential differences to preserve and explain.

| Element | Common structure to expose | Essential differences to preserve |
| --- | --- | --- |
| Construction-demand closure | Close one object/associated-Query pair: discover resolver and checker expansion work, collect and route input demand, lift parent demand, and repeat to a fixed point while retaining checked and unchecked provenance. | Grounded closure substitutes available bindings. Resolution's symbolic closure tracks key-inclusion alternatives and produces occurrence and provider descriptions needed by preparation. |
| Successor demand | Separate recursively requested output from fixed resolver and checker input contributions. Make expansion boundaries and their state explicit. | Grounded families retain argument-sensitive keys. Resolution uses schema-field boundaries for fixed-template analysis, symbolic producer projection, and recursion-cut-aware memoization. |
| Parent lifting | Keep parent-induced demand analysis identifiable and distinguish construction lookahead from successor transposition. | Preserve each family's lift schedule, grounding, and cache rules. Shared analysis does not imply that every family supports parent backedges. |
| Task roles | Orchestration closes demand and prepares publications. Field-resolver tasks invoke resolvers, resolve passive output, and discover descendant orchestration. | The depth-first family obtains readiness from dependency order. Coroutine families claim publications before dispatch and suspend on promises. Resolution additionally defers activation until runtime bindings and inclusion conditions are ready. |
| Publication and invocation identity | Keep publication at the consumer occurrence distinct from the resolver invocation that produces it. A reference tail may change invocation while retaining publication ownership. | Grounded and symbolic publications have different identity contracts; asynchronous passive publications and runtime provider reads are Resolution mechanisms. |
| Query ownership | Distinguish the orchestration's associated Query OER, shared by its ordinary owners, from independently rooted reference targets and production Resolution's nested execution. | The depth-first family completes Query inputs through depth-ordered tasks and independent reference queues; coroutine producers have explicit structured ownership and readiness. |

The closure/preparation boundary deserves particular care. Grounded closure returns demand ready for its preparation helpers. Resolution's symbolic closure also retains the occurrence and provider-read descriptions those helpers need. Producing those descriptions belongs to closure; claiming cells and promises belongs to publication preparation; dispatching their owners belongs to execution scheduling. Align these responsibilities without requiring identical return types or moving runtime execution into closure.

Resolver06–08 obtain readiness from synchronous depth-first execution whose order follows resolver dependencies: a consumer runs after the predecessors whose values it reads. Resolver21–23 and Resolution decouple task execution order from value readiness by installing promises and allowing coroutine tasks to suspend. A common abstraction is useful only when this difference stays visible. Do not add coroutine-style promise installation or preparation machinery to a synchronous family merely to make lifecycle code uniform.

Shared contracts may exist solely to enforce architectural consistency. `SharedFieldResolverTask<P>` requires each field-resolver-task implementation to retain a concretely typed publication occurrence even though callers currently use concrete task types. The absence of a polymorphic consumer is not, by itself, a reason to remove a contract that makes an important role explicit.

Tasks consume contexts through composition: orchestration tasks expose their owning operation, and field-resolver tasks expose their publication occurrence. A task is not a subtype of the context it uses. Publication occurrences may delegate the operation interface where that relationship is part of their identity and dispatch contract.

When one implementation must be shared between execution families, prefer aligning Resolver21–23 with production Resolution over forcing coroutine behavior through Resolver06–08. Preserve the depth-first family as the simpler structural reference.

## Lifecycle Comparison

`OrchestrationConstructionDemand` and `closeOrchestrationConstructionDemand` name the paired object/Query closure role in every family. `closedConstructionDemand` retains provenance; `closedValueSelections` is its merged value projection.

| Phase | Resolver06–08 | Resolver21–23 | Resolution |
| --- | --- | --- | --- |
| Orchestration preparation | Close grounded paired demand, bind argument and provider variables, and establish dependency order. | Close grounded paired demand, bind argument and provider variables, and establish parent backedges where supported. | Close symbolic paired demand, retain occurrence and provider descriptions, declare pending bindings, and establish parent backedges. |
| Publication preparation | `DepthFirstFieldResolverTask.prepare` claims and activates one publication and returns its executable task at dispatch. | `prepareAll` claims ordinary value and checker publications on both roots during `prepareAndDispatchFieldWork`. | Prepare checker slots before passive descent, record executable checkers and delayed absence, register asynchronous passive-list publications, and prepare ordinary values. |
| Dispatch | Enqueue the prepared task in dependency order. | Orchestration dispatches prepared value and checker publications. | Orchestration dispatches unconditional passive lists during descent, then ordinary and conditional passive-list publications with executable checkers. |
| Task launch | The reactor dequeues the task according to depth and dependency order. | The dispatcher launches a request-root coroutine and constructs the running task inside it. | The same coroutine boundary applies. |
| Activation | Activation occurs during field-resolver-task preparation. | Activation occurs during ordinary value-publication preparation. | Activation occurs after argument, binding, and condition readiness; negative activation leaves the reserved cell logically absent. |
| Publication | Publish after dependency-ordered execution and passive value resolution. | Publish value and checker slots independently; absent checker entries complete during orchestration. | Publish after runtime binding and activation; absent checker slots complete through passive materialization or resolver activation. |

The coroutine prepare-all boundary covers ordinary fields on one orchestration pair, including Resolution's conditional passive lists. Unconditional passive lists dispatch during passive descent. List-element references discovered during passive value resolution retain a combined preparation and dispatch boundary because their cells are list positions rather than object keys and may be discovered after the containing OER freezes. Descendant orchestration may dispatch during passive descent. These boundaries preserve the recursive semantic structure without imposing coroutine readiness machinery on depth-first implementations.

Coroutine families validate prepared publication metadata at field-task entry, inside the field-error boundary and before helper coroutines start. Invalid metadata therefore becomes an error in the owned field without aborting sibling execution; Resolution also terminates bindings whose producers will not start. The depth-first family retains synchronous preparation preconditions and fail-fast behavior. This difference is part of their failure model and must not be hidden by moving coroutine validation into orchestration preparation.

## Family Roles

### Resolver06–08: Explicit Depth-First Work

Resolver06 is the base depth-first constructor: it supports Query-fragment inputs with `FromArgument` and tenant callback `FromProvider` variables while requiring empty user object fragments. Resolver07 adds object-fragment closure with the same variable sources. Resolver08 adds selective projection and complete successor demand. Resolver08 is the principal compact reference for demand closure, exact-key publication, passive deepening, argument grounding, and completed-result correctness, expressed through explicit orchestration and field tasks.

The shared DFS infrastructure belongs to `resolvers.resolver06`. `DepthFirstReactor` implements the shared dispatcher contract directly and owns the work queue; `DepthFirstOperationContext` carries its operation state and demand policy. Orchestration prepares and queues field work without entering it recursively. Queue priority is descending Query-OER depth, descending task-path depth (a field task uses its containing object's path), field tasks before orchestration at equal depth, then insertion order. Sibling dependency ordering supplies the insertion order for consumers on one OER. Passive traversal may discover children before their parents; the reactor holds their orchestration until the parent has orchestrated, then gives deeper work priority before a dependent outer sibling can materialize it.

Reference targets invoke their grounded resolvers inline. A target with nonempty Query input resolves that input using a separate reactor with a fresh root, the same demand policy, and shared observation and variable-binding state. The independent queue completes before input materialization and does not consume the enclosing reactor's pending tasks. Passive value construction and shared mutation namespace traversal retain their recursive structure; active DFS work is scheduled by the reactor.

The family excludes `@parent` because a parent backedge can require an ancestor resolver to re-enter the same open child occurrence. Making the queue suspend, revisit ancestors, and re-enter open descendants would erase its simple dependency-ordered structure. [Examples](examples.md#why-the-depth-first-resolvers-do-not-support-parent) gives a concrete case. The supported domain also requires a checker-free registry.

### Resolver21–23: Structured Suspension

Resolver21–23 use the same task roles and coroutine phase boundaries as Resolution. They share `CoroutineTaskDispatcher`, `CoroutineOrchestrationTaskBase`, and `CoroutineFieldResolverTaskBase` with production while retaining grounded demand, grounded publication identities, and family-specific preparation and resolution logic.

Resolver21 is the base coroutine and access-check plumbing reference, including Query-fragment inputs with `FromArgument` and `FromProvider`. Resolver22 adds object fragments with those sources, fragment-bearing checker inputs, and parent support. Resolver23 adds selective checked and unchecked successor demand, exact resolver and checker applications, and per-OER correctness replay. Together they isolate structured ownership, promise readiness, cancellation, and field-error publication from Resolution's symbolic-key and resolved-field variable machinery.

Mutation publication preparation claims values without activating members. Across every maintained family, the shared mutation traversal activates each namespace or leaf cell and publishes its absent field-checker result immediately before preparing the child namespace or dispatching the leaf field. Ordinary query and payload activation retains the family-specific boundaries above.

All numbered families bind argument and tenant-provider values for each newly discovered grounded resolver occurrence before expanding its input fragments. The provider receives resolved arguments, runs once per active occurrence, and shares its bindings across the object and Query inputs. Source-supplied passive fields bypass the provider. Providers may suspend through the grounded closure's synchronous coroutine bridge; the coroutine family retains the request Job during primary preparation and the invoking field task's Job for reference-target preparation while using the bridge's event loop. Failure, including a callback-local `CancellationException` while the owner is active, or an invalid returned name set completes the provider bindings as errors and suppresses the owning resolver body. Request cancellation cancels a suspended provider and propagates. Provider callbacks do not acquire nested-query execution capabilities. `FromField` values still require Resolution's runtime field-read readiness; their exclusion from the numbered families does not apply to callback providers.

With `usePrecomputedConstructionDemand` enabled, numbered-family construction closure consumes the production registry's direct object and Query demand partitions. Each input forest is partitioned recursively: variable-free selections and ancestor spines form reusable demand, while variable-bearing keys and conditional selections remain in a residual forest owned by the defining resolver. The fixture `referenceConstructionDemand` lazily enriches these direct templates with dependency links, reusable checker keys, and variable flags. A synchronized per-registry cache preserves shared dependency identities and Query-root aliases; production neither builds nor retains this enrichment.

Reference closure follows a dependency link only when the source does not supply its field, retaining the requested selection even when resolver inputs are suppressed. Associated Query sources are empty, so their inputs expand on the Query root. Closure adds each field's reusable contribution once per root, binds newly discovered argument/provider variables, instantiates residuals, and continues through newly activated resolvers and checkers. Exact keys deduplicate independently on the object and Query roots, while checked and unchecked provenance remains separate. From-field variable evaluation remains specific to production Resolution.

Resolver22 and Resolver23 also support parent fields. Production registry construction prepares immutable parent summaries for fixed resolver/checker fragments and direct demand partitions. Runtime lifts initial selections and instantiated residuals by composing those summaries at producer edges; reusable contributions use their prepared forest summaries. Fixed fragments are not traversed again during precomputed parent analysis. Each runtime computation owns its own context, and newly demanded keys activate templates on the appropriate root. The dynamic closure path remains an independent implementation.

### Production Resolution

Resolution is the production field-resolution implementation. It retains variable-bearing resolver-fragment selections as symbolic OER keys, instantiates variables once per resolver occurrence, closes symbolic demand before local installation, and treats grounding as readiness rather than rekeying. It supports parent lifting, condition-aware activation, all maintained variable sources, access checks, root-field-reference tails, exact observations, and request-owned structured concurrency.

Resolution shares the architectural roles exposed by the earlier families but owns production-only mechanisms. Fragment-capable families use one associated Query OER per orchestration for ordinary declared Query fragments; every maintained family gives reference targets fresh invocation roots. Resolution additionally supplies explicit invocation-local capabilities for independently rooted `ctx.query()` and `ctx.mutation()` calls. Coroutine implementations prepare ordinary object- and Query-side publications before dispatch and rely on promise readiness rather than depth-first dependency order.

## Code Naming Preferences

Use names that expose a common role and qualifiers that reveal an essential difference.

- Prefer **`orchestration` over `orchestrator`** for the coordination activity, its task role, and its demand. Use `OrchestrationTask`, `OrchestrationConstructionDemand`, and `closeOrchestrationConstructionDemand`.
- Use lifecycle verbs for their actual boundary: **`prepare`** claims publications and makes work ready, **`dispatch`** hands work to a dispatcher, **`launch`** starts asynchronous execution, and **`publish`** completes the owned result. A dispatch guard named `dispatched` does not mean the task has started.
- Use **`closedConstructionDemand`** for provenance-preserving demand and **`closedValueSelections`** for its merged value projection. Use `checked` and `unchecked` for construction provenance, and `checked` and `raw` for reads or materialization.
- Use **`requestedSuccessorDemand`** and **`fixedSuccessorInputDemand`** for the two successor-expansion contributions. Qualify the fixed contribution as `fixedResolverInputDemand` or `fixedCheckerInputDemand` where their sources matter.
- Use **`hasRegisteredResolver`** for registry membership and reserve activation terms for the decision to execute an occurrence. Use **`producerSuppliableOnly`** when analysis admits both passive fields and resolver-bearing fields that an ancestor producer may supply.
- Use **`fieldResolver`** and **`fieldChecker`** for the canonical task roles. Retain **`Grounded`** and **`Symbolic`** publication qualifiers where they distinguish identity and binding contracts.
- Use **`prepareRootFieldReferenceInvocation`** and **`invokeRootFieldResolver`** for reference-target work. Preserve the distinction between depth-first `produceAndMaterializeIndependentQueryFragment` and coroutine `launchIndependentQueryFragmentProducer`.
- Use **`invocationRoot`**, **`invocationPath`**, and **`invocationKey`** for a reference target's changing invocation identity. These names distinguish it from the stable consumer publication.
- Use **`Base`** on shared coroutine task base classes. Resolver21–23 retain concrete `Coroutine...Task` names, while production retains `OrchestrationTask` and `FieldResolverTask`.
- Prefer semantic role names such as `operation`, `publication`, `variableBindings`, `fieldValue`, `authoritativeNodeIdentity`, and `passiveValue` over mechanically repeating a type's `Context` or `State` suffix. Preserve distinct terms such as `newResolverKeys` and `newResolverKeyInclusions` when they denote different work.
- Apply the canonical **`Occurrence`**, **`Task`**, **`Logic`**, **`Context`**, **`State`**, and **`Observer`** suffixes consistently. Give helpers at different receiver levels distinct names so a call site reveals the operation and scope.
- Reserve **`Context`** for an immutable bundle of configuration and state references with a stated organizing principle. Use **`Occurrence`** for a concrete semantic identity or location, and **`Task`** or **`Logic`** for executable behavior. The presence of operation or state references does not by itself turn an occurrence into a generic context.

When a helper has a counterpart in a simpler family, match its name and boundary if the responsibility is the same. When it differs, make the semantic reason visible in the name or nearby documentation.

## Feature-Development Workflow

Implement a new semantic feature through the ladder unless its documented family domain makes a rung inapplicable:

1. Establish the behavior in Resolver06–08. Begin at the lowest applicable row and establish construction, demand, result correctness, preparation, ordering, task identity, and publication.
2. Carry it into Resolver21–23. Establish promise readiness, structured ownership, cancellation, and local failure behavior.
3. Implement it in production Resolution. Add symbolic identities, runtime providers, conditions, access checks, and production integration only where the feature requires them.

If a capability is intentionally excluded from a family, retain an explicit precondition or the closest applicable semantic contract at that rung and explain why the execution structure cannot support the full behavior. Do not silently skip a family because production code is the immediate target.

For debugging, reduce in the same order: Resolver08 for compact selective semantics and explicit work, Resolver23 for structured suspension, and Resolution for symbolic identity and runtime bindings. Reduce further to the base or fragment row when selective output is not required.

Cross-family agreement localizes a disagreement but is not independent proof. The families share carriers, fixtures, generators, and parts of the correctness machinery. Confirm the relevant application, binding, lifecycle, and occurrence-aware properties independently.

## Refactoring Policy

Shared carrier and API migrations update every maintained family. Prefer one shared model operation or adapter boundary over family-specific compatibility code, but preserve meaningful readiness and ownership differences. Earlier families gain behavior through shared contracts and remain free of separate production integrations.

Bespoke tests remain appropriate for Resolution's symbolic-key policy, runtime variable sources, inclusion behavior, and implementation-specific lifecycle or concurrency guarantees. Shared contracts should state cross-family facts without weakening production-only requirements.

## Mutation Alignment

All maintained families accept ordered mutation forests at their primary execution entry points and prepare them through `resolution.framework.MutationOrchestrationTask.createRoot`. The factory validates the Mutation root and constructs its result, occurrence, and prepared task; each family retains its launch or queue dispatch. The shared task owns local cell installation and ordered depth-first namespace traversal. Null values and field errors never suppress later mutation effects, regardless of nullability. Existing field-task factories prepare mutation publications through `prepareMutation`; the shared task hands active fields to `SharedTaskDispatcher.dispatchMutationField`, which returns after the field's ordinary payload resolution finishes. Resolver06–08 enqueue the field and drain their normal reactor queue. Their `DepthFirstMutationTask` is only a synchronous driver/queue entry for the shared task. Resolver21–23 and Resolution launch ordinary field tasks and wait for their structured field scopes and payload promises. Grounded and symbolic publication preparation and namespace-readiness hooks remain family-specific; namespace recursion has no family-specific implementation. Namespace OER/key carriers and pre-resolution response-key collection are shared, while `MutationResolutionTest` independently asserts exact mutation effects, response values, depth-first selection order, and continued effects after failures across every family.

The Query-only correct-resolution replay judgment and arbitrary Query generators do not reapply stateful mutation effects. Deterministic mutation tests provide the mutation ordering, alias identity, payload completion, and lifecycle evidence. Mutation namespace resolver and checker input fragments remain outside the maintained mutation domain. Resolver21–23 and Resolution enable the shared traversal's checker path: namespace type checks precede descendants, and field checks precede field effects or structural descent. Denials and checker failures suppress protected effects while allowing later siblings. Resolver06–08 retain the checker-free precondition. Production additionally supplies request context and raw nested Query execution to mutation checkers.

## Appendix: Historical Recursive DFS Family

Resolver01–03 provided the same base, object-fragment, and selective-resolution stages using call-stack recursion to effect DFS traversal. Maintaining both DFS families became redundant. Resolver06–08 were retained because their explicit task structure better parallels the coroutine family while preserving a simple synchronous reference algorithm.
