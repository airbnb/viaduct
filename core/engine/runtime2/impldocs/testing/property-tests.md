# Property Testing

Runtime2 property testing combines valid generated GraphQL worlds, replayable test-input profiles, independent correctness and exactness judgments, and directed multi-round campaigns. The arbitrary package in the `testFixtures` source set generates schemas, resolver registries, and Query selections for property tests, benchmarks, and standalone campaigns. It is pre-reasoning infrastructure: generated recipes may use ordinary implementation state, but every emitted world crosses the same canonical schema, registry, lowering, and validation boundaries used by static fixtures.

These generators and correctness replays exercise Query resolution, not stateful mutation effects. Query selection permutations cannot establish mutation ordering or alias identity. Deterministic cross-family effect traces, payload assertions, and service-backed nested execution tests supply the [mutation evidence](resolution.md#graphql-mutation-and-nested-execution-tests).

## JUnit Execution Shards

[`ResolverPropertyTestDescriptor.kt`](../../src/test/kotlin/viaduct/engine/runtime2/propertytest/ResolverPropertyTestDescriptor.kt) lists the ordinary implementation/suite pairs, grouped by implementation. Each descriptor assigns an explicit execution shard and retains the pair's oracle options. The implementation IDs are `resolver06`, `resolver07`, `resolver08`, `resolver21`, `resolver22`, `resolver23`, `resolver23-precomputed`, and `resolution`. Suite definitions and stored case IDs remain independent of execution shards.

Query-fragment suites require input-sensitive resolver activation and mutation failures across at least five cases and two batches. The separate mutation harness applies the same requirement to parent-reading inputs and deep parent demand in the Resolution parent-fields suite, including activation of at least five input-sensitive applications with three or more parent-demand steps.

Eight concrete classes, `ResolverPropertyShard0Test` through `ResolverPropertyShard7Test`, live directly in `src/test/kotlin/viaduct/engine/runtime2/propertytest` and inherit one JUnit test factory. Gradle can schedule these classes in parallel; Bazel runs them together with the selection and serialization tests in the single `propertytest:propertytest` target. A dynamic child executes one whole suite, including aggregate coverage guards, and is displayed as `<implementation>/<suite>`. Moving a descriptor changes its physical JUnit class and unique ID; it preserves its logical display name and stored replay coordinates. Initial shard assignments are explicit and can be changed in the catalogue without moving suite definitions.

The factory creates and closes resources inside each child because JUnit's method lifecycle callbacks do not surround individual dynamic tests. Mutation tests, directed stress harnesses, and the multithreaded stress class retain their own entry points and lifecycle.

Select a factory implementation with `-PresolverPropertyImplementation=<id>` on `test`, `resolverPropertyReplay`, or `resolverTestCase`. For a generated-only `test` invocation, also filter with `--tests 'viaduct.engine.runtime2.propertytest.ResolverPropertyShard*Test'`. Factory-backed suites use implementation/profile selection; `resolverPropertyClass` selects separate harnesses, and direct `--tests` filters select the shard classes. The checker-stress tasks select their implementation and profiles through the same descriptor catalogue.

## Composition

```kotlin
val counts = TestCaseCount(
    schemas = 60,
    queriesPerSchema = 5,
)
val config =
    Config.default +
        (ArgumentsEnabled to true) +
        (ResolverFragmentsEnabled to false)

checkResolverTestCases(counts, config) { testWorld, testCase ->
    // Run the resolver and judge the completed result.
}
```

`checkResolverTestCases` uses `S` as its outer Kotest iteration count. Each schema sample contains one generated registry and `Q` independently generated queries, and the runner evaluates every query against one canonical world per schema.

## Generated Worlds

`Arb.schema(config)` generates supported GraphQL SDL. `schema.registry(config)` chooses field-resolver coordinates and raw node resolvers, derives output paths and fixed object fragments, and produces deterministic resolver programs. `schema.query(config)` generates valid Query selections against the schema.

Resolver programs may be constant, input-sensitive, argument-sensitive, or sensitive to both. Structured outputs derive bounded occurrence-distinct values from canonical input and argument fingerprints, never from application order or mutable randomness.

Generated node implementations are fixture inputs. Composition retains the generated GraphQL-Java schema for source validation and derives a separate canonical lowered `ViaductSchema` in which Node-valued fields retain their source coordinates. Generated resolvers construct canonical root-field references targeting the built-in `Query.node` directly; their encoded IDs preserve the concrete object type and original resolver ID. These outputs satisfy `ResolverOutputData` without recursive production adaptation. Generated non-`Node` abstract types remain disjoint from node-resolved objects.

`SelectiveNodeResolversEnabled` makes those generated node resolvers selection-aware without changing their independent value relation. Each callback receives Resolution's node-owned demand and still materializes the complete deterministic `ObjectPlan`; the generated-case composition explicitly applies test-support `snipToDemand` to restrict that stable value to the supplied demand. The Resolution-only `selective-node` profile captures supplied-demand witnesses and requires an activated node resolver with nonempty demand, so it tests selective-node planning without treating fixture-specific selective output logic as the correctness oracle.

Resolver dependencies are generated in one acyclic rank order and then validated by canonical registry assembly. Each new from-field binding inserts a fresh provider path with literal arguments into the defining resolver's fixed fragment and replaces existing literal arguments with the new variable. Later bindings may replace literals in earlier provider paths, so variable dependencies follow binding creation order without imposing an order on structural branches. Providers and consumers can share a branch, use variables on that branch field's own arguments, and form independent flows in both directions between branches. Generator tests require all three shapes on both object and Query input roots and validate every sampled registry through canonical assembly; generation does not use that validation to filter candidates. Deterministic Engine API contracts also cover shared-branch variables reached through `@parent`.

`RootFieldReferencesEnabled` installs a fixed family for root-field-reference property testing instead of relying on random schema generation to discover its hard cases. The family has three nested namespace levels; targets at namespace depths two, three, and four; grounded arities zero, one, and four; fixed nested input objects; scalar, enum, object, interface, and union results; and result-object cycles of exactly two and four types. Target resolvers have empty object fragments, while directed Query fragments exercise ordinary namespace demand, `FromArgument`, and `FromQueryField`. Every concrete result object has a registered extension field so selections beneath a referenced object require successor and construction demand in the consumer OER. A fixed consumer returns direct references, a mixed list of a reference and passive value, a three-hop reference tail, and an omitted active-fallback field; its selected fields also have registered resolvers so source-supplied references exercise resolver override. When node resolvers are enabled, the family also installs a dedicated Node type whose node resolver returns a reference to a compatible non-Node interface target. Generated queries always select the ordinary consumer and the node consumer, including the node ID and resolver-backed extension. Reference-enabled stress profiles require runtime observation of both ordinary and node-resolver references.

`RootFieldReferenceWeight` independently decorates compatible ordinary resolver outputs and nested passive values with references into that fixed target family. A zero weight retains only the fixed references needed for deterministic coverage; positive weights make references occur in the middle of otherwise generated output trees. Engine-managed Node identity is not an ordinary decoration site.

Generated profiles for the [reference implementations](../architecture/resolver-families.md#comparison-grid) Resolver07/08 and Resolver22/23 exercise `FromArgument`, including paths through nullable input objects. Resolution profiles additionally execute `FromObjectField`, `FromQueryField`, and `FromProvider`. The isolated `FromProvider` profile generates one callback per owning resolver, returns every declared name together, and derives schema-compatible scalar or list values deterministically from the owning occurrence's grounded arguments. A separate query-fragment profile generates Query-rooted resolver inputs and is enabled only for resolver versions that implement them.

Resolver23's field-checker profiles materialize the generated resolver object and Query fragment plans as duplicate named checker pairs, add an empty pair, and add independently aliased object-only and Query-only `__typename` pairs that create checker-only demand without adding resolver dependencies. Generated checkers support `FromArgument`; coordinates using unsupported variable providers remain unchecked, and the mixed profile also deterministically leaves a subset of otherwise supported coordinates unchecked while alternating successful and denying checker outcomes. The checker mode is an execution-subject input rather than a serialized generator key, so ordinary resolver profiles remain checker-free. Resolution field-checker modes install the same paired checker shape with all four variable sources, including original response paths for from-field providers and deterministic argument-sensitive callback providers. Runtime profiles retain symbolic cells and require generated-versus-activated evidence for each variable source and symbolic checker keys; separate passive and root-reference profiles require those publication modes. Inclusion remains deterministic until arbitrary inclusion generation exists.

`GeneratedTypeCheckerMode` is a separate execution-profile input with `NONE`, `SUCCESS`, `DENIAL`, and `MIXED` modes plus corresponding production Resolution variants. Resolver23 type-checker profiles register grounded checkers on generated concrete non-Query types. Duplicate named raw object/Query pairs and an empty pair exercise projection. Object inputs select typename, up to two passive scalar fields, and up to two argumentless scalar value resolvers; Query inputs select typename and up to two argumentless scalar value resolvers. A candidate resolver is admitted only if every concrete type reached by its transitive object and Query input demand sorts before the checked type by name. This conservative type ordering extends the ordinary generated field dependency DAG, including composite selections with empty child forests, and avoids introducing type/value wait cycles. Resolver inputs restore checked semantics, so these worlds exercise nested field and type checks beyond the raw boundary. Mixed mode assigns success or denial by concrete type. The mode consumes no extra generator randomness and does not change serialized generator configuration. Deterministic contracts retain recursive, parent, reference, and lifecycle cases outside this bounded distribution.

Resolution's runtime type-checker modes additionally reuse up to two randomly generated resolver fragment/provider plans per concrete type, retargeting their variables to the type checker. Eligible plans select no `@parent` field, define from-path and/or callback-provider variables (never field-argument variables), and satisfy the same conservative transitive type order. Selection favors rarer path-bearing plans before filling the two-plan budget with callback-only plans. The runtime profile samples two or three arguments per argument-bearing field and one variable per source attempt, leaving argument positions for path assignment after callback assignment. Their object and Query fragments retain sampled paths, arguments, aliases, nullability, and variable uses; duplicate named pairs retain separate variable instances. The production Resolution type profiles enable `FromObjectField`, `FromQueryField`, and `FromProvider` generation and mixed runtime field checks in these same worlds. Generated registry fragments contain no erroneous argument tuples. `ResolverArgumentErrorWeight` defaults to zero and is reserved for negative bootstrap tests; runtime binding errors remain supported. Aggregate activation checks require type-owned completed bindings consumed on both input roots, both path-provider roots, callback-provider bindings consumed on both input roots, a nested provider path, and error-valued arguments reached in type-checker inputs. Callbacks reuse the sampled deterministic value plan with the type checker’s empty argument tuple; duplicate named pairs retain independent provider binding instances. Provider exceptions and inclusion/exclusion remain deterministic lifecycle/witness cases.

Queries and registries are independently generated from one schema. Query sources are bounded below GraphQL Java's parser limit, and oversized candidates are discarded before becoming test cases.

## Feature Controls

Configuration controls argument count and shape, resolver object and query fragments, variables by source, interfaces, unions, lists, node lowering, root-field references, selection depth, resolver density, and other size or weighting decisions. Argument-bearing fields may have multiple independently generated arguments. `ResolverVariableSingletonCoercionEnabled` lets list-target variables admit scalar and shallower-list providers through GraphQL singleton coercion, including nested list layers; it defaults off so resolver profiles opt in only after their implementation supports that grounding behavior. Resolution's generated and stress profiles enable it. Object- and Query-fragment shapes are generated independently through the same root-type-parameterized selection primitive, then variable assignment considers both fragments together so one binding can be consumed by multiple selections in either or both fragments. `ResolverFromProviderVariablesEnabled` independently admits callback-provided bindings; the isolated `from-provider` profile and every serialized Resolution broad-campaign profile enable it. `FromObjectField` provider paths are generated only in the object fragment, while `FromQueryField` provider paths are generated only in the Query fragment; the fragment consuming either variable does not change its source. `ResolverFromObjectFieldVariablesEnabled` and `ResolverFromQueryFieldVariablesEnabled` admit the respective sources, while both from-field sources share provider-path length, use-depth, passive-use, owner-use, provider-argument, and per-source owner-count controls. Both from-field sources can generate literal/symbolic convergence. `ResolverQueryFragmentsEnabled` admits ordinary Query-rooted resolver inputs, while `ResolverQueryFragmentWeight` independently bounds their density; enabling `FromQueryField` may add its required provider selection to an otherwise empty Query fragment. `ParentFieldsEnabled` adds the fixed great-grandparent spine used as a stable activation witness. Resolver value plans treat `@parent` like every other argumentless passive field, so parent-enabled profiles also exercise resolver-supplied parent values. `RandomParentFieldsEnabled` supplements that spine with two independently shaped parent chains of depth three or four, each rooted at an ordinary object below Query so no parent backedge targets the Query root, randomly choosing singular, list, and nested-list producers, nullable positions, concrete or union-valued parent targets, scalar siblings, and ordinary generated resolver fragments that may select those parent fields. Each random-parent object has at least one scalar field with two compatible argument positions so multiple variable sources can coexist in one generated resolver input. Its `value0` resolver receives a top-level parent requirement, an eligible lower-ranked ancestor resolver is selected beneath that requirement to compose deeper diagonals, and enabled variable generation directs two attempts across object and Query input locations without replacing the otherwise random fragments. When random parents and sometimes-passive generation are both enabled, each random-parent object also has an argumentless constant resolver with unused `parent { __typename }` input. Ancestor outputs may supply that active field, preserving value equivalence while forcing the resolver to speculate about its parent demand before learning that the standard invocation is unnecessary. Internal parent-target unions are not exposed through unrelated ordinary Query fields, so every parent-bearing occurrence has its validated producer ancestry. `SometimesPassiveFieldWeight` optionally lets generated resolver outputs supply argumentless fields that also have standard registered resolvers. It defaults to `0.0` and consumes no additional randomness at that value. The ordinary `sometimes-passive` profile, serialized broad-campaign profiles, and Resolution deep stress override it and require both generation and runtime activation evidence. Feature generation does not imply runtime activation; profiles that claim an interaction must record or require evidence that the relevant source-owned occurrence executed without its standard resolver application. Resolution's reference-enabled deep and broad stress profiles therefore fail unless references are both generated and observed at runtime; the focused profile additionally hard-requires every fixed interaction described above.

## Witnesses And Coverage

World construction only assembles deterministic model resolvers. To record execution, pass `registry.resolutionObserver(...)` to the operation or contract resolution helper. The observer consumes the shared `onResolverInvocation` event before ordinary and reference-target calls, including calls that later fail or cancel. It retains invocation IDs and Query/reference evidence, and can append full fingerprint witnesses or lightweight application counts to the registry's diagnostic logs. Supplied-demand capture is opt-in; `clearResolutionWitness()` and `clearResolutionApplicationCounts()` control log lifetime. The raw selective-node demand log remains separate because it measures demand actually delivered to the generated node callback. Correctness replay does not emit shared invocation events.

Generated witnesses identify applications by canonical post-lowering field, exact arguments, materialized-input fingerprint, and, where required, result occurrence. Focused selective-demand profiles may capture supplied-demand detail; ordinary stress profiles avoid unnecessary witness cost. Coverage obligations distinguish generation from activation: registry or query metadata can prove that a feature was available, while runtime observations prove that the subject actually exercised it. A profile that promises an interaction must require both forms where incidental nonactivation could otherwise produce a misleading green run.

`BoundedRecorder<Entry>` stores Runtime2 observations. `Entry` is the record type: `ResolverApplicationRecord` for field calls, `ResolverOccurrenceApplicationRecord` for exact occurrences, or `SelectiveNodeResolverApplicationRecord` for node calls. Each recorder keeps duplicates, rejects writes beyond its limit, and returns a copy of its list. Record construction and witness assertions stay with the caller.

Snapshot or clear after resolution completes. `withoutRecording` excludes comparison runs and restores recording after exceptions; nested pauses are supported, but overlapping pause blocks on different threads are not. Field recording checks `isRecording` before constructing fingerprints and checks again when storing the record.

## Serialized Generator Profiles

`GeneratorConfigData` is a versioned data-class representation of a fully resolved `Config`, built only from primitive maps and range data. It records every supported key, including defaults, so a later default change cannot reinterpret existing data. Conversion back to `Config` rejects unsupported versions, missing or unknown keys, keys in the wrong type group, and values rejected by their `ConfigKey`.

The arbitrary package does not serialize this data or load resources. The launcher layer under `src/testFixtures/kotlin/viaduct/engine/runtime2/propertytest` owns JSON, resource indexes, campaign and round files, and resource loading. Generator profile resources live under `src/test/resources/viaduct/engine/runtime2/property-tests/generator-configs`; their explicit `index.json` gives directory and jar execution the same discovery behavior. Broad campaign resources live under `src/test/resources/viaduct/engine/runtime2/property-tests/campaigns`.

Each generator document is a complete `GeneratorConfigData` value rather than a delta over current defaults. Query-fragment admission and density, root-field-reference admission and insertion weight, and selection-aware node construction therefore remain independently reproducible. Every persisted production Resolution broad profile enables the fixed root-reference family, and the broad subject requires both generated and activated references.

## Stored Suites

A stored suite checks in the generated cases themselves rather than a seed. `ResolverTestSuiteDefinition` names each suite's ID, seed, `S:Q` dimensions, `Config`, and checker modes; `materializeResolverTestSuites` (or `bazel run //projects/viaduct/oss/core/engine/runtime2:materialize_resolver_test_suites`) writes each suite as `src/testFixtures/resources/viaduct/engine/runtime2/property-tests/suites/<id>.zip`, continued in `<id>.part2.zip`, `<id>.part3.zip`, and so on when it exceeds 4.5 MB so every checked-in file stays under git.musta.ch's recommended 5 MB; the parts together hold a manifest plus one gzipped shard per batch and one gzipped SDL per distinct schema. A batch is one schema with its registry and queries; batches may share a schema, which is then stored once. Identical queries within a batch are the same test, so only the first copy is stored. Loading verifies every entry digest. The stored batches are authoritative, and seed and config are provenance: the manifest lists each generation that added batches, with that generation's seed, pool size, and complete `GeneratorConfigData`, and each batch names its generation. Replay uses the batch's own generation, so adding a `ConfigKey`, changing a default the definition does not set, or changing generator internals leaves stored suites loading and replaying unchanged. Loading rejects only a definition whose explicitly set keys or checker modes differ from the suite's latest generation that still holds batches; a generation whose batches were all dropped stays recorded as provenance and so that its ID is never reused. The materializer writes suites that have no archive and checks once, while writing, that generating twice gives the same batches; it replaces a stored suite only with `--regenerate <suite-id>`, which discards its batches and their IDs.

Every stored case has a test-case ID, `<suite>/<batch>/<query>` such as `node/g1-b004/77ab12`. Suite and batch IDs are stipulated: a batch ID is `<generation>-<pool position>`, such as `g1-b004`, where the pool position is the batch's ordinal in its generation's pool, so batches added by a later generation never collide with stored ones. IDs printed before generations existed, such as `node/b004/77ab12`, still select the matching `g1` batch. The query part is a prefix of the SHA-256 of its shard JSON. The manifest lists each schema once by the SHA-256 prefix of its SDL, and every batch with its ID, its schema's ID, its registry's content ID, and its query IDs; shards are named `batch-<id>`, SDL files `schema-<sha>`, and loading checks that content still hashes to its listed IDs. Deleting a batch or query renames nothing else and its ID can only fail as not found. Stored-case failures print the ID and its rerun command: `./gradlew :core:engine:runtime2:resolverTestCase -PresolverTestCase=<id>` runs the property factories and the separate mutation, witness, and stress test classes (or only `-PresolverPropertyImplementation=<id>` for factory-backed suites; `-PresolverPropertyClass=<fqcn>` remains available for separate harnesses) with `resolver.testCase` set, so the suite holding the case replays just that case and every other suite runs nothing. The task fails if no selected test class uses the case's suite. With Bazel, pass `--jvmopt=-Dresolver.testCase=<id>` to the execution shard's test target; Bazel has no such check, so a target whose family does not use the suite passes without running the case. Live generation keeps positional `S:Q` coordinates; a stored suite rejects them.

Each suite-backed run either replays stored cases or generates live ones:

```mermaid
flowchart TD
    family["Generated, witness, and mutation families<br/>(checkResolverTestSuite)"] --> configured{"Seed or size<br/>configured?"}
    stress["Deep, focused, and broad stress tests"] --> configured
    checker["Checker stress tasks<br/>(resolver.testSuite.variant=stress)"] --> variant["forProfile picks the 2,500-case -stress suite,<br/>or a selected case's own suite"]
    variant --> configured
    campaign["resolutionBroadStressCampaign"] --> campaignSuite{"Run's own seed, size, and config<br/>match a stored suite (round 1)<br/>and no S:Q coordinate selected?"}
    multithreaded["resolutionMultithreadedStress"] --> campaignSize{"Run has a stored suite (round 1)<br/>and runs at campaign size?"}
    configured -- no --> stored["Replay the stored suite<br/>coverage gaps fail"]
    configured -- yes --> live["Generate live cases from the seed<br/>coverage gaps warn"]
    campaignSuite -- yes --> stored
    campaignSuite -- no --> live
    campaignSize -- yes --> stored
    campaignSize -- no --> live
    stored --> selected{"resolver.testCase?"}
    selected -- unset --> all["Every stored case"]
    selected -- "in this suite" --> one["Only that case"]
    selected -- "in another suite" --> none["No cases"]
```

The stress tests store `resolution-stress`, `resolver23-stress`, `resolution-root-field-references`, `resolution-parent-fields`, and the five `resolution-broad-*` profiles; broad campaign round 1 stores `resolution-broad-campaign-v1-r001-<profile>`. The checker stress tasks (`resolutionFieldCheckerStress`, `resolutionTypeCheckerStress`, `resolver23FieldCheckerStress`, `resolver23AccessCheckerStress`, and the checker contracts in `resolutionMultithreadedStress`) replay each checker family's `-stress` suite instead of its 150-case suite. Because the campaign matches on the persisted run's own inputs, a configured `resolver.property.seed` or `resolver.property.size` cannot switch it to live generation; `resolverTestCase` reruns a round-1 case through the campaign test. Coverage obligations declared with `ResolverTestRun.requireCoverage` fail a complete stored replay, because its cases are fixed and a gap is a regression. The same obligations only warn during live generation, where an unlucky seed may miss a feature, and are skipped for single-coordinate replay. When an engine change removes a feature that stored batches use, drop those batches and add batches generated without it rather than weakening the obligation to a warning; regenerate a whole suite only when no stored batch survives. A generator change cannot make a stored batch wrong, because shards store only inputs and expected results are computed at replay.

`ResolverTestSuiteMaintenance` makes those changes without regenerating a suite (`./gradlew :core:engine:runtime2:resolverTestSuiteMaintenance -PresolverSuiteMaintenance="<command>"`, or `bazel run //projects/viaduct/oss/core/engine/runtime2:maintain_resolver_test_suites -- <command>`). `drop-using <feature> <suite-id>` reads each stored batch's schema and registry and drops the batches that use a `StoredBatchFeature`; it changes nothing when no batch uses the feature and refuses when every batch does, because that suite needs a new selection from a fresh pool. `drop-using <feature> --all [--dry-run]` does the same for every stored suite in one process, reading a few suites at a time; it prints each suite's affected batches and a total, writes nothing with `--dry-run` (which also lists the suites a drop would empty), and otherwise writes nothing at all when any suite would lose every batch. `add <suite-id> --seed <n> --schemas <S> [--without <feature>]` measures the stored suite and a pool generated from the definition's current config and the new seed, keeps every stored batch, and adds as the next generation only the pool batches that close a shortfall; `--without` leaves out pool batches that use a removed feature. To add a feature, enable it in the definition and run `add`: it loads the suite even though the definition is ahead of its latest generation, and records the new config as the next generation. A requirement no stored batch supports, such as one a new feature introduces, needs only `selectionNewRequirementMinimumBatches` batches. The suite keeps no history, so this includes a requirement whose supporting batches `drop-using` removed; `add` lists every requirement it gives the lower floor so a person can judge whether it should have the full one. The tool checks that the pool generates identically twice, prints coverage before and after, and warns when the suite more than doubles or a requirement stays short. Start with pools of 15 to 20 schemas: a pool exercising a new feature can make measurement slow. Contracts are matched to their suite by `ResolverTestSuiteDefinition.forProfile`, which compares the profile, checker modes, and fully resolved generator configuration, so a family whose configuration has no stored suite fails until one is added. Generator, mutation, and list-passive tests that sample from fixed `RandomSource` seeds assert their coverage directly; when a generator change removes it, choose another fixed seed. `add-batch <suite-id> --seed <n> [--batch <pool-batch>]` records a definition's new config by adding one batch of a pool generated from it, by default the one using the fewest droppable features, as a new generation. It measures no coverage, so a tuned definition whose stored suite already has full coverage passes the config-drift check without a generation that holds no batch.

When a validation change makes previously accepted resolver inputs invalid, update stored suites in this order instead of running the test suite to discover them or regenerating suites. First add a `StoredBatchFeature` whose predicate recognizes the newly invalid shape from the stored registry, and run `drop-using <feature> --all --dry-run` to see which suites and batches it affects. Then drop them with `drop-using <feature> --all`, constrain the generator so it no longer produces the shape, and run `add` only for suites whose replay then reports a shortfall. `add` measures `ResolutionContract` coverage, so it cannot close a field-checker or type-checker signature that a checker contract requires. When a field-checker signature is missing, its failure names any signature the checker mode withholds: each occurs only at generated checker coordinates the mode leaves without a checker, so the fix belongs in `ArbitraryRegistry.generatedFieldCheckerCoordinates` rather than in a larger pool.

`StoredSuiteEngineComparison` replays stored suites on both engines through `StandardViaduct`, wired to each batch's generated resolvers and checkers by `BenchmarkExecutorAdapter`. Generated error values throw, and denying checkers deny. For every case it compares the two responses and the resolver, node and checker calls each engine made, with the inputs each received. When both engines succeed it also records median timings over `--repeats` further runs. It then groups the differences by signature into `findings.md`, next to `summary.json`, `timings.json` and per-suite mismatch and failure files. Run it with `./gradlew :core:engine:runtime2:compareEnginesOnStoredSuites -PengineComparisonSuites=<suite-id>[,<suite-id>...]`, or `bazel run //projects/viaduct/oss/core/engine/runtime2:compare_engines_on_stored_suites -- <output-dir> [--repeats <n>] [<suite-id>...]`. With no suite IDs it runs every stored suite. Gradle writes to `build/engine-comparison` unless `-PengineComparisonOutput` names another directory, and `-PengineComparisonRepeats` sets the repeats. Operations are validated by default, so a stored query that violates `FieldsInSetCanMerge` fails validation on both engines and counts as identical. `--skip-validation` (`-PengineComparisonSkipValidation=true`) executes those queries as the property harness does. Each finding lists `--probe <suite> <batch> <query>` commands that print one case's schema, required selections, both responses and every call. `StoredBatchEngines.compare` runs a single operation on a batch's engine pair.

## Runs, Rounds, And Campaigns

A property-test run has two independent profile inputs. `testInputProfileId` selects a versioned, fully resolved generator configuration; `subjectProfileId` selects executable behavior and oracles. The run also fixes the seed, `S:Q` dimensions, and required coverage-signature IDs. A `PropertyTestRoundConfigFile` gives the round a versioned ID and an ordered list of runs.

`PropertyTestCampaignConfigFile` is the compact serialized form for a complete campaign. It names one subject profile, declares its test-input profiles and coverage obligations, defines reusable phases, and assigns consecutive seed ranges to those phases. For round `n`, the range's `baseSeed` advances from its first round and each profile receives `(baseSeed + n - first) * seedMultiplier + seedOffset`. Expanding a campaign therefore produces the same ordinary round configuration consumed by the runner.

`PropertyTestRoundRunner` resolves both profile IDs and calls `executeResolverTestCases`, the generated-product entry point that does not inspect process properties. It owns one production Resolution dispatcher for the round and closes it after the selected runs. `resolution-broad-correctness` is the maintained standalone subject profile, and each run supplies its required structural signatures.

Campaign JUnit tests deserialize and expand the same campaign resources before calling the same runner. Their runtime-only `PropertyTestRoundExecution` may select one input profile and one `S:Q` coordinate. This preserves the JUnit replay interface without adding ephemeral selection state to serialized campaign or round data.

## Running Campaigns

Install the direct launcher from the repository root:

```shell
./gradlew :core:engine:runtime2:installPropertyTestRoundLauncher
```

Run one checked-in campaign round, or supply a standalone external round configuration:

```shell
core/engine/runtime2/build/install/property-test-round/bin/property-test-round \
  --campaign classpath:/viaduct/engine/runtime2/property-tests/campaigns/resolution-broad-campaign-v1.json \
  --round 1

core/engine/runtime2/build/install/property-test-round/bin/property-test-round \
  /absolute/path/to/custom-round.json
```

Use the campaign driver for all configured rounds or an explicit subset:

```shell
core/engine/runtime2/run-property-test-campaign.sh \
  classpath:/viaduct/engine/runtime2/property-tests/campaigns/resolution-broad-campaign-v1.json

core/engine/runtime2/run-property-test-campaign.sh \
  classpath:/viaduct/engine/runtime2/property-tests/campaigns/resolution-broad-campaign-v1.json \
  1 21 46 81
```

The driver changes to the Runtime2 project directory, asks the launcher for configured round numbers when none are supplied, installs the launcher once, lets Gradle exit, and invokes one fresh launcher JVM per round. The shell does not parse campaign JSON or assume a round range. Per-round and total timing begin after installation and therefore exclude Gradle configuration, task execution, and JUnit startup. Logs default to `core/engine/runtime2/build/reports/<campaign-id>` and can be redirected with `PROPERTY_TEST_CAMPAIGN_REPORT_DIR`.

## Maintaining Campaign Resources

Campaign JSON is authored directly. Generator profiles originate as typed Kotlin `Config` values in the production Resolution broad-stress profile definitions. After adding, removing, or renaming a `ConfigKey`, changing its wire semantics, or changing a typed generator profile, regenerate the complete resources from the repository root:

```shell
./gradlew :core:engine:runtime2:materializeGeneratorConfigs
```

This rewrites only the generator JSON; stored resolver test suites keep their archives. Review and check in the resulting generator JSON with the schema or profile change, then run the affected campaign and inspect its exercised coverage. Adjust the typed profile and repeat as needed. Increment format versions deliberately when wire semantics change; never rely on a new default to reinterpret an existing serialized profile.

## Replay And Failure Reduction

Every semantic failure reports the profile, seed, one-based `S:Q` coordinate, schema, registry, and query. Replay the exact coordinate through `:core:engine:runtime2:resolverPropertyReplay` before changing generator or resolver code. [Testing strategy](strategy.md#generated-tests) defines the stable profile IDs and replay interface.

A persisted broad-campaign failure can be replayed through its recorded round, profile, and coordinate:

```shell
./gradlew :core:engine:runtime2:resolutionBroadStressCampaign \
  -PresolutionBroadStressCampaignRound=21 \
  -PresolutionBroadStressCampaignProfile=multiple-owners \
  -PresolverPropertyCase=18:1
```

Preserve the original `S:Q` dimensions when replaying a coordinate because query counts affect generation before the selected case. Coordinate replay suppresses aggregate coverage obligations; use a complete profile replay when the failure is itself a missing aggregate signature.

After exact replay is stable, classify the failure as resolver, generator, oracle, campaign, or resource-envelope behavior. First reduce execution to the one recorded coordinate. Then remove irrelevant selections, registry entries, schema types, and enabled features while retaining the same violated assertion; when possible, preserve the result as a deterministic feature contract or focused regression. Do not replace an exact application, binding, or occurrence failure with a timeout-only reproduction. A generated world that contains a feature but never activates it is a coverage defect, not evidence about that feature.

## Validation

From the repository root, run generator and serialization tests with:

```shell
./gradlew :core:engine:runtime2:test \
  --tests 'viaduct.engine.runtime2.arbitrary.*' \
  --tests 'viaduct.engine.runtime2.propertytest.*'
```

Generator tests and ordinary resolver properties live in Runtime2's `test` source set and are included in `./gradlew :core:engine:runtime2:check`. Deep stress, broad campaigns, and standalone multi-round campaigns are opt-in and require explicit or serialized seeds.
