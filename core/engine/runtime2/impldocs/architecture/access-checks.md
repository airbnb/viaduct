# Access-Check Semantics

This document defines Runtime2's access-check semantics. It specifies the obligations shared by the coroutine resolver families and identifies the deliberate capability boundaries of the depth-first family.

The examples below specify the schema, value resolvers, checker registrations, required selections, and returned values. Nothing about a field's ownership, value, or access policy is left implicit.

## Terminology

- A **field occurrence** is one selection of one field at one object-result occurrence, including its grounded arguments.
- The **base type** of a GraphQL type expression is the type left after removing all list and non-null wrappers.
- A **base cell** is the cell left after following all list wrappers in an engine result. An object-valued base cell points to an `ObjectEngineResult` occurrence.
- An **object occurrence** is one `ObjectEngineResult` identified by its rooted result-tree occurrence. Ordinary object-valued base cells receive fresh object occurrences; a structural backedge such as `@parent` points to an existing occurrence rather than creating another one.
- **Resolving a check** means running a checker and publishing its `CheckerResult`.
- **Enforcing a check** means allowing a `CheckerResult.Error` to prevent a consumer from reading the corresponding value. Resolution and enforcement are separate operations.
- An **unchecked read** reads the raw value without enforcing its checker results. It does not mark the value, resolver, or descendant work as permanently unchecked.

## Logical Access-Check Results

Access-check resolution produces two independently owned kinds of result:

1. A field-checker result belongs to one field-cell occurrence.
2. A type-checker result belongs to one concrete `ObjectEngineResult` occurrence.

A checker-result value of `null` means that no checker applies. Every field-cell occurrence and concrete OER occurrence has a checker-result promise; an unfinished promise denotes expected work, while a completed null is the terminal no-check result. Promise placement does not determine checker-application identity.

Field and type results remain distinct while they are resolved. A consumer enforcing a field access reads the field result from the containing cell and, when the selected base value is an object, the type result from the reached object occurrence. It combines the applicable results only at enforcement time. If a checker threw, the engine uses its error and does not call `combine`. If both threw, it uses the type checker's error. If both checkers returned errors, the shared Engine API `CheckerResult` contract determines how they combine; the engine must not invent another precedence rule for them.

### Failure Isolation And Waiting

The [tenant failure and progress policy](principles.md#isolate-tenant-failure-without-stranding-work) applies to checkers, their variables providers, and the value resolvers supplying their inputs. A slow or hanging callback may delay or hang the whole operation, even after another failure makes its output unnecessary. For example, if a checker's variables provider throws while a source resolver for a from-path variable is still running, execution may wait for that source even when this checker was its only demander. Prompt cancellation or retraction of that demand is not required. The failure must still be published at its owned checker/binding boundary and enforced by the existing consumer rules; aborting the whole request is not an acceptable fallback, and a failed or unfinished check cannot grant access. This policy does not change the combination of completed `CheckerResult.Error` values or excuse missing terminal publication after a producer exits or is bypassed.

## Field Checks

A field checker belongs to a field occurrence, not to a field resolver invocation. A checker therefore applies whether the checked value was produced actively by that field's registered resolver or supplied passively by an ancestor producer.

Selecting a passive checked field must still create enough demand to run its checker. Conversely, a checker required selection can create value demand: if the checker selects an active field, that field's value resolver must run so the checker can receive its raw value.

### Resolver-Family Boundary

Access checks are implemented only by the coroutine resolver families. [Resolver06–08](../../impldocs/architecture/resolver-families.md#comparison-grid) could execute the restricted case of a checker with no object- or Query-rooted required selections, but that capability would not extend to the intended semantics. Checker-required selections introduce unchecked value-demand edges, while any value resolver reached through such an edge evaluates its own dependencies as ordinary checked demand. Those edges can cross object occurrences and their associated Query OERs and need not fit the fixed local dependency order used by the queued depth-first family.

Supporting that general readiness graph in Resolver06–08 would require occurrence-aware suspension, promise readiness, or graph re-entry—the machinery that distinguishes the coroutine families. Runtime2 therefore keeps Resolver06–08 value-only rather than exposing a dead-end no-RSS access-check subset. Resolver21–23 are the maintained comparison models for the access-check design, and production Resolution implements the complete Runtime2 semantics. This is an intentional architecture boundary, not a claim that every restricted checker program is impossible to execute depth-first.

Resolver06–08 require a checker-free resolver registry as an input precondition: `fieldChecker(field)` returns null for every field in their reasoning world. Shared construction-demand closure may consult the registry directly; absent checker registrations contribute no checker demand, so no checker-capability flag or filtered registry view is needed. This defines the supported input domain; it does not require runtime validation of the precondition.

## Type Checks And Object Occurrences

A type checker executes once for each concrete object occurrence of the checked type. List wrappers are significant because their object-valued base cells normally point to distinct object occurrences. Equal schema types, values, node IDs, or selections do not merge those occurrences. Reaching an existing OER through a structural backedge does not create another type-checker application.

The type-based registry entry may define an `isApplicable(root, path)` predicate, which defaults to true. This pure, total predicate uses only stable occurrence metadata; it must not read result data or start execution. Exact construction closure evaluates it before instantiating checker fragments or adding their object- and Query-rooted input demand. An inapplicable occurrence has a terminal null type-checker result; its descendants and siblings retain their own applicability decisions. Coordinate-level validation and producer-facing lookahead remain conservative because they precede exact occurrence construction.

An `@parent` relationship cannot return to Query or a `@namespaceType`: its paired child producer must belong to an ordinary object type. In particular, checked parent demand cannot reach an orchestration's associated Query root. Resolver and checker Query fragments demand fields within that root without demanding its type check, so the associated Query OER has a null type-checker result. Type checkers on the schema Query, Mutation, and Subscription roots are rejected during registry construction; field checkers on their fields remain allowed within the supported operation domain. Field checkers on `@parent` fields are rejected when the checker is constructed, matching the default `ExecutorValidator`.

For example, consider this complete schema and execution world:

```graphql
type Query {
  users: [[User]]!
}

type User {
  id: ID!
}
```

The registered `Query.users` resolver has no required selections and returns:

```text
[
  [User { id: "1" }, User { id: "2" }],
  [User { id: "3" }]
]
```

No field checker is registered for `Query.users` or `User.id`. A type checker is registered for `User`; it requires the object-rooted selection `id` and grants access exactly when the ID is not `"2"`.

The client asks for:

```graphql
query {
  users {
    id
  }
}
```

There are three distinct `User` OER occurrences, one reached through each object-valued base cell, so the `User` type checker runs three times: once for each returned object, not once for `Query.users`, once per list wrapper, or once per selected `User` field. The checker for the second occurrence denies access only to that `User` occurrence; ordinary GraphQL null propagation then follows the declared nullable list and element wrappers.

This per-OER behavior is why type checks are first-class results rather than field checks copied onto every field of the type. Copying a type checker onto fields would repeat the same logical decision for every selected field and would fail to represent an object occurrence that must be checked even before choosing a particular child field.

## Checker Required Selections

A field or type checker declares a named map of input-fragment pairs. Each named input contains one materialization template rooted at the checked field's containing object, one rooted at `Query`, and the variable definitions and optional variables provider shared by those two templates. Either template may be empty. The checker receives both materialized values for every name, matching the object/Query input pair supplied to a field resolver. Variables derived from either root are therefore available to selections in either member of the pair.

Registry preparation qualifies each named pair's variables once and retains the lowered templates for construction and input materialization. Per-application instantiation introduces only occurrence-specific variable identities. Prepared registries also retain immutable typed empty inputs, keyed by canonical object type; materializers use these when a template is empty or when runtime inclusion and concrete-type collection select no fields. The latter shortcut still evaluates guards first. External or decorated registries without that cache use the ordinary typed-empty factory.

Construction unions the selections independently within each root: the containing occurrence is extended with the union of every named pair's object-rooted selections, and its orchestration's associated Query OER is extended with the union of every resolver and checker owner's nonempty Query-rooted selections. Materialization does not lose the owner or named-pair boundaries. Each pair is materialized independently, and the checker receives a name-to-pair map containing its separate object and Query projections. An empty Query template produces an empty Query-rooted value without demanding fields in the associated Query OER.

This paired contract is intentionally different from the existing `CheckerExecutor` SPI, whose named values are singular required selection sets. The production dispatcher adapter compiles normalized `FromArgument`, `FromObjectField`, `FromQueryField`, and no-RSS function-provider declarations into each pair. It recursively retains the nested selection templates needed by supported from-field declarations and represents execution conditions as provider-backed inclusion guards. It remembers whether the object or Query member was the outer RSS and passes only that materialized member back to the SPI checker. Arbitrary opaque variables providers with their own RSS cannot be converted by the dispatcher and remain unsupported. Runtime2 registry construction, demand closure, scheduling, and materialization use the paired model rather than preserve the outer-RSS distinction internally. [Engine API integration](../integration/engine-api.md#required-selection-variables) owns the current conversion boundary.

The associated Query OER is a logical occurrence boundary owned by the containing orchestration. Resolver and checker occurrences in that scope share it, including exact-key value production, but materialize owner-local projections. It does not require an implementation to forgo safe physical batching across scopes, but work from the primary operation's Query OER or another containing occurrence's Query OER must not be substituted as though it had the same occurrence identity.

Consider this complete world:

```graphql
type Query {
  viewerId: ID!
  records: [Record!]!
}

type Record {
  ownerId: ID!
  secret: String
}
```

The registered `Query.viewerId` resolver has no required selections and returns `"viewer"`. The registered `Query.records` resolver has no required selections and returns two passive records, `Record { ownerId: "viewer", secret: "first" }` and `Record { ownerId: "other", secret: "second" }`. A field checker is registered for `Record.secret`. Its named `accessInputs` pair contains the object-rooted selection `{ ownerId }` and the Query-rooted selection `{ viewerId }`. It grants access exactly when `accessInputs.object.ownerId` equals `accessInputs.query.viewerId`.

The client asks for:

```graphql
query {
  viewerId
  records {
    secret
  }
}
```

This execution has one primary Query OER for the client operation and two additional Query OERs, one associated with each passive `Record` occurrence's orchestration. Each `Record.secret` checker uses its containing record occurrence's associated Query OER; neither shares the primary Query OER or the other record occurrence's Query OER. Consequently, this semantic model contains three distinct `Query.viewerId` resolver occurrences even if a later execution layer can physically coalesce some underlying work. Multiple checker or resolver owners within either one record occurrence would instead share that occurrence's associated Query OER.

## Where Checks Are Enforced

The consumer of a value determines whether its checker results are enforced:

| Consumer | Enforces checks on its selected value? |
| --- | --- |
| GraphQL response completion | Yes |
| Ordinary value-resolver input materialization | Yes |
| Checker input materialization | No; it reads raw values |

For ordinary fields, resolving a value and resolving its field checker normally proceed concurrently. The field checker does not gate whether the value resolver starts. Type-checker resolution begins once the value produces a concrete OER and belongs to that OER's orchestration. At enforcement, a singular object access combines its containing cell's field result with that OER's type result; a list access enforces the field result on the containing field and the type result of each reached object occurrence. Mutation payload fields retain these ordinary semantics. Mutation namespace checks instead gate effects as described below; streaming subscriptions remain outside the current Runtime2 surface.

Resolution reports original field and type checker failures independently of raw value failures. An explicit denial carries the policy error. A thrown checker exception produces a denial with no underlying cause visible to checked readers. The exception is reported once at publication. Reading or propagating the denial produces no additional report.

Applicable checker denial takes precedence over a raw-value error at a checked consumer; the denied value is not exposed even when producing it also failed. Checker inputs still read the raw error because they do not enforce checks. Field-checker enforcement on reference target paths remains an [Engine API integration gap](../integration/engine-api.md#supported-alpha-surface); model contracts for those paths do not establish adapter support.

For an ordinary value resolver, a denial in an object- or Query-rooted input is represented like any other error-valued input. The denial does not suppress the resolver invocation or force its result to fail merely because the field was declared in a required selection set. Reading the denied selection propagates its policy error; a resolver that does not read that selection can still produce a value. The denied raw value is never exposed.

### When a Field Denial Can Return Early

A checked read decides on the combined field and type result, so its outcome does not depend on which slot completes first. A field denial therefore waits for the value and its type result when a type-checker result could combine with it. The type check cannot start sooner: it belongs to the concrete object that the value resolver produces, and it can read that object's fields.

The denial returns without reading the value when no type result can combine with the field result. This is fixed by the schema and the registry. It holds for a field that returns:

- a scalar or an enum;
- a list, because each element cell carries its own type check;
- an object type with no registered type checker;
- an interface or union where no possible object type has a registered type checker.

`ResolverRegistry.isFieldCheckerFinal` answers this for a field, and each checked read passes the answer in for the cell that it reads. The default answer is false, which makes the read wait. A list element has no field checker, so its read also passes false. Waiting has a cost: a denied field that could have a type check takes as long as its value resolver, and a resolver that never returns also holds back the denial until the request is cancelled.

### Mutation Checks Gate Effects

Resolver21–23 and production Resolution execute mutation namespace checks in the ordered namespace traversal. A namespace type check finishes before any descendant field check or effect. Each selected field check finishes before that field's resolver or structural namespace descent. Every `CheckerResult.Error` and checker exception suppresses the protected effect, independently of the error's resolver-input read predicate. Later sibling mutations still execute. A denied field publishes a null raw value and its checker outcome. A denied namespace retains its type outcome and completes its prepared local cells with null values and absent field checks; it neither invokes descendant checkers nor constructs descendant namespaces.

Mutation field checkers and namespace type checkers require empty object and Query RSSes. Named input pairs still receive correctly typed empty object and Query values. Type applicability is evaluated at the exact rooted namespace path; an inapplicable type checker publishes null and does not gate descendants. Field observations retain grounded arguments and response-key-qualified paths, so aliases are separate applications. Root Query, Mutation, and Subscription type checkers are rejected at registry construction. Resolver06–08 retain their checker-free registry boundary.

Mutation checkers run inline in their owning mutation-orchestration task. Production forwards the Engine API request context and supports independently rooted raw `ctx.query()` execution as structured child work of that task. Request cancellation stops the shared coroutine and leaves unfinished field and type promises pending. Callback-local cancellation while the request remains active is a local checker failure and does not cancel sibling mutations.

### Checkers Read Raw Values

Access-check executors are not themselves subject to access checks. Their required selections read value slots without enforcing field- or type-checker results. Checker-origin demand therefore requires the selected raw values and any active value resolvers needed to produce them, but it does not require checker execution for coordinates selected only on behalf of that checker.

This rule prevents a checker from waiting on itself directly or indirectly through the access slots of its inputs. It is a property of the checker's input-materialization edge, not a transitive execution mode.

Consider this complete world:

```graphql
type Query {
  record: Record!
}

type Record {
  protected: Int
  derived: Int
  dependency: Int
}
```

The registered `Query.record` resolver has no required selections and returns `Record { protected: 7, dependency: 40 }`; `protected` and `dependency` are therefore passive values in this occurrence. The registered `Record.derived` resolver requires the object-rooted selection `dependency` and, if it receives that value, returns `dependency + 1`.

Three field checkers are registered:

- The `Record.protected` checker requires the object-rooted selection `derived` and grants access exactly when `derived` is `41`.
- The `Record.derived` checker always denies access.
- The `Record.dependency` checker always denies access.

The client asks for:

```graphql
query {
  record {
    protected
  }
}
```

The `protected` checker creates checker-origin demand for `derived`. That demand launches the `derived` value resolver but does not enforce or, in the absence of any other demand, require resolution of the `derived` field checker. The `derived` resolver is nevertheless an ordinary value resolver: its own selection of `dependency` is resolver-origin demand, so the `dependency` checker is resolved and enforced. The denial on `dependency` prevents `derived` from producing `41`, and the `protected` checker cannot obtain its required value.

Thus a checker can directly read an unchecked active field, but the active field's resolver still reads its own dependencies under normal access checks. “Checker inputs are unchecked” is not transitive.

## Consumer-Specific Applicability

`CheckerResult.Error.isErrorForResolver(CheckerResultContext)` owns the decision whether a checker error applies to an ordinary resolver consumer. `CheckerResultContext.fieldDirectives` is a generic optional bridge for an execution integration to expose directives from the consuming field selection; neither the OSS checker API nor Runtime2 assigns built-in meaning to a particular directive name.

Runtime2 materialization selections retain the generic `FieldDirectives` context from each source field occurrence and pass it to `isErrorForResolver`; Runtime2 neither names nor interprets a policy directive. The test-fixture parser accepts no-argument custom directives declared only on `FIELD`, which is sufficient to model Airbnb's `@bypassPolicyCheck`: a service-defined checker error may recognize that spelling while an otherwise identical checker may ignore it. Co-applicable occurrences collected under one response key expose a directive only when every occurrence exposes it, preventing one annotated occurrence from weakening an unannotated occurrence. GraphQL response completion is a distinct consumer.

`CheckerResult.Error.isErrorForCompletion(CheckerResultContext)` owns the same decision for response completion and enforces the error by default. Completion applies it to the combined field and type error of the selected field, and to type errors on the field's list elements. It supplies directives from the operation's selection under the same every-occurrence rule. It also supplies the operation's local context, which the engine does not interpret, so a service can limit an exemption to operations that it started internally. Fields selected below that field, and other response keys that read the same cell, are decided separately. If either checker throws, access is denied for both consumers no matter what the other checker does. Runtime2 turns the exception into an error that applies to both consumers, and a checked read selects that error without calling `combine`. No service policy can override this. If both checkers throw, the type checker's error decides. If both return errors, the type error's `combine` decides, and its default returns the type error. If `combine` itself throws, the read fails and the value is withheld.

## Demand Provenance Is Semantically Relevant

The same selected coordinate can require different work depending on why it was selected:

- Resolver- or client-origin demand requires the raw value and applicable checker results because those consumers enforce access.
- Checker-origin demand requires the raw value but does not, by itself, require checker results for that selected coordinate.
- If an active value resolver is launched by checker-origin demand, the resolver's own required selections introduce new resolver-origin demand and therefore use normal checked semantics.

During demand closure, the implementation must distinguish unchecked checker demand from checked resolver or client demand. Once closure reaches a fixed point, it may discard the derivation history as long as its result separately records the required value and checker slots. Materialization independently preserves whether each consumer performs raw or checked reads.

### Type-Check Demand Is a Cached Occurrence Invariant

For each concrete object occurrence, demand closure maintains the following invariant:

```text
typeCheckDemanded(O) =
  O is an ordinary checked resolution root
  or some checked field occurrence demands O as an object-valued base result
```

This bit is a cached consequence of demand, not an independent access-policy decision. If it is true and the concrete type has an applicable registered checker, that checker must resolve exactly once for the occurrence; without an applicable checker, the demanded result is the terminal no-check result. Enforcement remains a separate operation performed only by checked consumers.

The bit cannot be derived from the checked selections rooted inside `O`. Those selections describe checked field reads *within* the occurrence, whereas `typeCheckDemanded` records checked demand for the occurrence *from outside* it. A checked parent field can demand `O`'s type check even when `O` has no applicable checked child selections. Conversely, a raw checker input can reach `O`, activate a value resolver, and cause that resolver's own inputs to appear as checked fields inside `O` without demanding `O`'s type check.

Ordinary checked resolution establishes the root bit at entry. Descending through a field establishes the child's bit from the checked provenance of that field. Combining demand for the same occurrence joins the bits with logical OR, so any checked incoming demand suffices. Local closure may add checked or unchecked fields within the occurrence but preserves the bit.

Resolution additionally retains `Demand.typeCheckCondition`, the disjunction of effective conditions on checked incoming edges. This condition controls checker execution independently of the selected fields inside the OER or the activation of any one containing cell. Raw and checked overlap can therefore construct an OER while leaving its type result null when every checked incoming edge is excluded. Grounded Resolver21–23 retain their existing producer-activation domain.

Selective successor-demand calculation retains the same provenance only while finding producer-facing values. A selected field contributes its checker inputs only when that occurrence is checked; any active value resolver reached from either checked or unchecked demand contributes its own inputs as checked demand. The final tenant-facing `SelectionForest` is the union of required values and contains no checker-slot concept. A structurally present or over-returned field is not thereby checked, and overlap between unchecked checker demand and independent checked demand produces one value and one applicable checker application for the occurrence.

## Exact Checker Applications

Access-result correctness and access-check execution exactness are complementary judgments. `correctResolution` requires registered checker results for checked client and resolver-input selections, follows applicable checker object fragments as unchecked value demand, validates each checker Query root as unchecked demand, reconstructs every named raw object/Query input pair, independently replays each named checker variables provider with its owning arguments (empty for type checkers) and compares every provided binding, and requires the replayed success/error variant to match the stored result; a checked occurrence at which no checker can run instead requires a null result. It also compares every recorded named checker input with its reconstructed raw projection, including response aliases and scalar values, and compares the object and Query values actually passed to field resolvers with replayed checked materializations, including the grant or denial at exact Engine value locations. Associated Query roots have no incoming type-check requirement. Independently executed reference-target Query roots also have null type-checker results because root type checkers are forbidden. Checker errors expose no tenant-independent equality, so replay compares whether access was denied, not which exception denied it. A field error that reaches a resolver in place of a combined denial therefore passes replay; `CheckedEngineResultTest` and `MaterializeResolverInputTest` check which error a read returns. `correctResolution` may still tolerate additional value structure and does not establish checker execution counts. Exact access evidence records each attempted checker call by checker kind, logical Query root, occurrence path, optional grounded field arguments, and checked field or concrete-type target; comparison is duplicate-preserving so both omitted and repeated applications fail. Observation occurs after checker inputs are ready and immediately before checker invocation; its separate input payload retains named projections without recording a result or policy outcome. Generated type-application expectations start from requested selections and follow registered fragments and replayed source ownership. Only independently demanded resolver occurrences contribute checked inputs; observed resolver invocations and checker-result slots cannot justify additional demand. The owner's effective inclusion condition gates input expansion, including when symbolic arguments become errors before invocation.
