# How to run and use RFC-271 saved-suite results

Use this guide to record the saved test groups, read a new report, and decide what to change. A suite is a named group of saved test cases; a case is one test scenario. A resolver is the code that supplies a value for a GraphQL field.

The occurrence CSV format changed with coverage model version 14, which is recorded with the report; readers reject older headers. Its first three columns are `suite_id`, batch-local `batch_id`, and `query_id`; together they reproduce the saved test address `<suite>/<batch>/<query>`. The CSV omits run and execution IDs because each saved address identifies one query execution in the exported collection. The caller supplies a collection ID when importing, and the reader gets schema and registry IDs from each batch manifest. Each row identifies one activated field occurrence and its containing object. `occurrence_kind` is `FIELD`, `NODE`, or `PASSIVE_FIELD`; passive rows have no value resolver, so `resolver_name`, `resolution_role`, value-resolver inputs, and value-resolver fragment columns are blank. `has_*_check`, `*_check_invoked`, and `*_check_result` describe checker applicability, invocation, and outcome separately; invocation counts retain repeated calls. Checker groups retain declaration-derived shape even when the checker did not run. Each named fragment is measured separately before taking per-measurement maxima; failed resolver reads are blank if any required runtime input could not be measured. Type-check groups repeat for fields on the same containing object; count type-check observations once by `containing_object_occurrence_id`. Checker outcomes are `SUCCESS`, `ERROR`, or `EXCEPTION`; a blank result means no result was recorded for that checker. `output_kind` continues to describe the raw field value independently of either checker result. `NODE` rows use the concrete node type encoded in `Query.node` as their resolver name.

## Run the regular test

The regular test path fully replays three representative suites and checks their resolver behavior plus CSV and JSON round trips. It does not replay every saved case.

```shell
bazel test //projects/viaduct/oss/core/engine/runtime2/src/test/kotlin/viaduct/engine/runtime2/resolution:resolution --test_filter=viaduct.engine.runtime2.resolution.SavedSuiteCoverageExperimentTest --nocache_test_results --test_output=all
```

## Run the local experimental sample

The experimental mode is opt-in and local. It measures one deterministic case from each saved suite, checks the CSV and JSON round trips, and prints sample metrics. It is much cheaper than replaying every case, but its results are partial: do not use them as complete suite scores or to decide that a behavior is missing.

```shell
bazel test //projects/viaduct/oss/core/engine/runtime2/src/test/kotlin/viaduct/engine/runtime2/resolution:saved_suite_coverage --test_filter=viaduct.engine.runtime2.resolution.SavedSuiteCoverageExperimentTest --test_env=VIADUCT_RFC271_COVERAGE_EXPERIMENT=true --nocache_test_results --test_output=streamed
```

Without the environment variable, the experimental test is disabled. The `saved_suite_coverage` target is tagged `manual`, `local`, and `no_ci`; it is intended for a developer to run locally. No timeout is raised for the regular test suite or stored in `.bazelrc`.

The test code is in [SavedSuiteCoverageExperimentTest.kt](../../src/test/kotlin/viaduct/engine/runtime2/resolution/SavedSuiteCoverageExperimentTest.kt), and the local-only target is defined in [BUILD.bazel](../../src/test/kotlin/viaduct/engine/runtime2/resolution/BUILD.bazel).

## Compare generator settings across seeds

Use a paired seed sweep when deciding whether a generator setting changes D0. Each seed runs the complete variant list against the same generated-case count, so candidate differences are compared within seed. D0 is the score; resolver-fingerprint diversity is printed as a diagnostic only.

The checked-in manifests define two repeatable SOMETIMES_PASSIVE campaigns:

- [sometimes-passive-config-sweep.json](../../scripts/sometimes-passive-config-sweep.json) tests the baseline and the full candidate matrix.
- [sometimes-passive-object-field-confirmation.json](../../scripts/sometimes-passive-object-field-confirmation.json) compares the baseline directly with `objectFieldCount=1..16`, `1..20`, and `1..24`.

For an ordered multi-suite campaign, use the queue runner and its JSON task list. The example queues the two checked-in manifests:

```shell
python3 projects/viaduct/oss/core/engine/runtime2/scripts/run_resolver_config_sweep_queue.py projects/viaduct/oss/core/engine/runtime2/scripts/run_resolver_config_sweep_queue.example.json --output-dir /tmp/resolver-config-sweep-queue
```

The queue runs one manifest task at a time and records its state under the output directory. Each task delegates to the per-seed runner, which gates each seed on free memory and system load. A failed task is recorded and the queue continues; rerunning the same command skips completed tasks and retries incomplete ones. Each seed runs `rfc271CoverageExperiments` through the Gradle build by default; pass `--runner-module <file>` to run it another way, as described in `scripts/resolver-config-sweep-campaign-plan.md`.

Run the full matrix for seeds 7–12:

```shell
python3 projects/viaduct/oss/core/engine/runtime2/scripts/run_resolver_config_sweep.py \
  projects/viaduct/oss/core/engine/runtime2/scripts/sometimes-passive-config-sweep.json \
  --seeds 7-12 \
  --output-dir /tmp/sometimes-passive-config-sweep
```

Run or extend the object-field confirmation through 30 paired seeds:

```shell
python3 projects/viaduct/oss/core/engine/runtime2/scripts/run_resolver_config_sweep.py \
  projects/viaduct/oss/core/engine/runtime2/scripts/sometimes-passive-object-field-confirmation.json \
  --seeds 7-36 \
  --output-dir /tmp/sometimes-passive-object-field-confirmation
```

Summarize either campaign after it completes:

```shell
python3 projects/viaduct/oss/core/engine/runtime2/scripts/summarize_resolver_config_sweep.py \
  /tmp/sometimes-passive-object-field-confirmation
```

The test requests the manifest's schema count and queries per schema for each seed. It reports the number of materialized cases, which can be lower than the request when generated inputs deduplicate. The runner starts one seed at a time, waits for available memory and system load to fall below the configured thresholds, and records start/end times, free-memory range, load average, process-tree RSS, test return code, and candidate failures in `task-state.json`. It writes one log per seed. The default memory floor is 1 GiB, the load ceiling is 2 times the CPU count, and the default per-seed Bazel timeout is 24 hours; these are configurable. A timeout of `0` leaves timeout selection to Bazel.

The queue resumes completed seeds from the same output directory. If one candidate fails but other variants complete, the failure is recorded and the next seed runs. If the Bazel task itself fails, the queue stops and preserves the failed seed log and state; rerun the same command to retry it.

The script finds the Treehouse root from its own path. Use `--repo-root <checkout>` when invoking it from a different checkout.

The summarizer writes:

- `per-seed-results.csv` with D0, materialized case count, obligations, and attribute support for each seed and variant.
- `paired-results.csv` with each variant’s D0 change from the baseline and whether it preserved every obligation supported by the paired baseline runs.
- `pairwise-results.csv` with direct paired D0 differences between every variant pair.
- `candidate-failures.txt` with candidate-level errors found in the logs.

The intervals are two-sided 95% paired-t intervals through 31 paired seeds, then use the normal 1.96 approximation. They are unadjusted for multiple comparisons. Predeclare a small set of pairwise contrasts and account for multiple testing before making confirmatory claims. Reusing the same seeds across variants is required for the paired comparison.

The seed override and per-candidate failure capture are implemented in [ResolverConfigSweepExperimentTest.kt](../../src/test/kotlin/viaduct/engine/runtime2/resolution/ResolverConfigSweepExperimentTest.kt) and [ResolverConfigSweep.kt](../../src/testFixtures/kotlin/viaduct/engine/runtime2/coverage/ResolverConfigSweep.kt). Both scripts use only the Python standard library and expect macOS `vm_stat`, `ps`, Bazel, and the repository lint configuration to be available.

## Compare two candidates and read the page

`compare_resolver_test_suites` replays two candidates and writes a text report and an HTML page. A candidate is a stored suite ID, or `<suite-id>@seed=<n>,size=<S:Q>,config=<name:value;...>` to regenerate the definition with overrides.

```shell
bazel run //projects/viaduct/oss/core/engine/runtime2:compare_resolver_test_suites -- object-fragment@size=30:5 object-fragment --html /tmp/object-fragment.html
```

Read the page in this order:

1. **Not applicable by config.** An obligation shows `n/a` on a side whose generator config cannot produce its evidence. A, X and LOE need argument and object-field variable bindings; FO, FI, DA, LX, DD and NE need recorded provider reads, which only exist with `resolverVariablesEnabled` and an object-field or Query-field provider. A suite with variables off cannot exercise them whatever batches it keeps; pick a variables-enabled suite for those obligations instead of changing the suite's purpose. "Not exercised" means the config could produce the evidence but no case did.
2. **D0 is relative.** "N of M combinations" counts the combinations seen in either candidate, not every combination the obligations could form. For a suite with variables off, the core five can only form the empty signature and {B}, so its D0 comes from the candidate interactions.
3. **D1, D2 and singletons.** D0 ignores support; a suite can reach full D0 with one case per combination. The tiles show D1 and D2 beside D0 and count combinations carried by a single case, which one regenerated schema can drop.

## Select stored batches from a generated pool

A definition with `retainedBatches` stores only the batches that `StoredSuiteSelectionExperimentTest` chose from a larger pool generated with the definition's `counts`. Selection requires every catalog obligation and every attribute matching `selectionAttributePrefixes` with `selectionMinimumCases` distinct cases across `selectionMinimumBatches` batches, and keeps every obligation combination the pool produced with `selectionMinimumCombinationCases` cases. Requirements the pool cannot meet, including obligations the config cannot generate, stay at their attainable support rather than failing the run. A definition with `reselectedByDefault = false`, such as `property-test-benchmark` with its 5,000-case pool, is skipped unless named by `viaduct.runtime2.selection.suite`, because measuring its pool exceeds the default test heap; `ResolverTestSuiteTest` still checks its stored batches against live generation in every run.

```shell
bazel test //projects/viaduct/oss/core/engine/runtime2/src/test/kotlin/viaduct/engine/runtime2/resolution:saved_suite_coverage --test_filter=viaduct.engine.runtime2.resolution.StoredSuiteSelectionExperimentTest --nocache_test_results --test_output=all
```

The run prints, per suite, pool-versus-selected support for every requirement and every combination, with `n/a` on requirements the config cannot generate. The stored batches are authoritative, so the test does not require a fresh selection to repeat `retainedBatches`: a generator change can make selection prefer other, equally capable batches. For a suite whose archive still holds exactly its definition's pool selection, it checks that the archive covers every combination in the full pool and that topping it up from that pool, without the pool's copies of the archived batches, adds nothing. Close a reported gap with `ResolverTestSuiteMaintenance add`, or reselect with `materialize_resolver_test_suites --regenerate <suite-id>`. System properties `viaduct.runtime2.selection.poolSchemas`, `minimumCases`, `minimumCombinationCases` and `coverEveryCombination` try other settings without changing the definition, and `viaduct.runtime2.selection.suite` runs selection on a suite that has no retained batches yet, for example to see which core obligations a variables-enabled suite can keep. The test launcher takes them through `JVM_FLAGS`:

```shell
bazel test //projects/viaduct/oss/core/engine/runtime2/src/test/kotlin/viaduct/engine/runtime2/resolution:saved_suite_coverage --test_filter=viaduct.engine.runtime2.resolution.StoredSuiteSelectionExperimentTest --test_env='JVM_FLAGS=-Dviaduct.runtime2.selection.suite=resolution-object-fragment-from-object-field -Dviaduct.runtime2.selection.poolSchemas=200' --nocache_test_results --test_output=all
```

## Compare source lines across batches

The RFC-271 report measures resolver behavior. For source-line overlap, run the separate local tool below. It starts one Bazel coverage run per saved batch, so each output file contains lines reached by that batch's cases. The tool limits instrumentation to Runtime2 main sources and does not affect normal CI.

```shell
python3 projects/viaduct/oss/core/engine/runtime2/scripts/saved_suite_line_overlap.py construction-witness
```

The output directory is `/tmp/rfc271-line-overlap/<suite-id>` by default. Each `.info` file contains one batch's LCOV data. `batch-summary.csv` reports executed lines and lines unique among the measured batches; `batch-overlaps.json` lists shared `source-file:line` values and pairwise Jaccard similarity. Pass `--batch-id <id>` to measure one batch or repeat it to compare a subset. This run can take time because each batch is replayed separately.

Line overlap is a separate signal from the RFC-271 score. Batches can execute the same line while checking different inputs or results, and a line being executed does not show that a test asserted its behavior.

## Read each result line

Read the named fields in each `RFC-271 suite=...` line this way:

| Output field | What to do with it |
| --- | --- |
| `cases` | In the regular test, check how many cases were replayed out of the suite's total. This is the amount tested, not a quality score. |
| `sampledCases` | In the local experiment, check how many cases were sampled out of the suite's total. One sampled case is not a full-suite score. |
| `rows` | Treat this as the number of field occurrences recorded, including some where no resolver ran. Use it to understand the size of the recording, not to rank suites. |
| `dependencies` | Treat this as the number of times one field used a value from another field. The FO and FI behavior counts show which cases had the important shapes. |
| `coreSupport` | Compare A, FO, FI, X, and B counts with the minimums you wrote down before the run. |
| `supplementalSupport` | Check only the extra behaviors you decided to require; do not assume all must appear in each suite. |
| `observedAttributes` | Use these recorded field and resolver features to see what kinds of tests ran. Make a feature a requirement only if the test plan says it must be present. |
| `D0`, `D1`, `D2`, `dominantShare` | Use these to decide whether the suite repeats the same behavior combinations or covers a wider mix. They are clues for inspection, not pass/fail scores. |
| `similarProfilePairs` | Use a high count as a reason to compare the underlying tests. This number does not identify which tests match. |
| `csvRoundTrip`, `reportRoundTrip` | Require both to be `true`. If the target fails or either value is false, fix the recording before using its numbers. |

## Check the run before interpreting it

1. Confirm the saved-suite test target passed; if it failed, do not use partial output to make decisions.
2. In experimental mode, confirm there is one sample line for every suite registered in `ResolverTestSuiteDefinition`; a missing line means the sample run is incomplete.
3. Confirm the CSV and JSON checks passed for every sampled case; a failed check means the recorded report cannot be trusted until the failure is fixed.
4. Use the behavior counts to describe what ran, not to claim that the tests are correct; the suite's ordinary correctness checks must pass separately.
5. Use the same saved-suite definitions and report version when comparing two sample runs; if either changed, record that difference before interpreting changes. Use a complete replay before making decisions about suite quality.

## Decide what the suite set must cover

Before editing tests, write down why each suite exists, including correctness checks and whether it tests allowing, rejecting, or mixed checker results. The measurement does not record all of those purposes, so protect them with explicit required suite IDs or other tests that prove the same thing.

For the full set of tests you plan to keep, declare a minimum number of different cases for each behavior that must remain. The report's complete obligation catalog is below: five core RFC-271 obligations and fourteen supplemental obligations. Require the five core obligations in the combined set and add supplemental obligations only when the test strategy needs them; do not require every obligation in every suite by default. These codes are features in each case's vector, and D0 counts distinct combinations of those features. Some evidence is local to one resolver occurrence; other evidence depends on a whole execution, a dependency relationship, or the result tree.

| Code | Level | Evidence counted |
| --- | --- | --- |
| A | Core | One invoked occurrence has both argument and object-field bindings. |
| FO | Core | One provider occurrence has recorded reads from at least two consumers. |
| FI | Core | One consumer occurrence has recorded reads from at least two providers. |
| X | Core | Argument and object-field bindings occur on invoked rows in one execution. |
| B | Core | One execution has invoked non-error and error outputs. |
| LOE | Supplemental | One invoked occurrence is in a list element, uses an object-field binding, and returns an error. |
| OD | Supplemental | One invoked resolver occurrence is an ancestor of another invoked resolver in the result tree. |
| DA | Supplemental | A provider's owning object is an ancestor of the resolver field that reads it. |
| LX | Supplemental | A recorded provider read connects occurrences with different list-ancestor depths. |
| DD | Supplemental | Recorded provider reads form a four-edge diamond from one provider through two consumers to one consumer. |
| NE | Supplemental | A recorded read delivers a null or error provider outcome to a consumer occurrence. |
| AVB | Supplemental | An invoked resolver or checker uses a variable bound from an argument. |
| AM | Supplemental | An invoked resolver or checker binds a variable through multiple input-object fields. |
| CRV | Supplemental | An invoked checker has a variable bound at runtime from an argument, field, or provider. |
| FCI | Supplemental | A field checker is invoked for a generated occurrence. |
| FRI | Supplemental | A field resolver is invoked for a generated occurrence. |
| FCWR | Supplemental | A field checker is invoked for an occurrence supplied without invoking its field resolver. |
| FL | Supplemental | An invoked resolver in a list element has an object fragment that selects a resolver-backed field. |
| FE | Supplemental | An invoked resolver's object fragment selects a resolver-backed field that completed as null or an error. |

Resolver features describe what the tests use, such as where a field runs, what kind of inputs it has, and what it returns. They are descriptive until you choose one as a requirement and set its minimum case count.

Object-fragment taxonomy attributes are also reported separately from obligations: `reads_resolver_field`, `reads_nested_resolver_field`, `crosses_list`, `type_conditioned`, and `traverses_parent`. They describe a resolver's fragment shape; they do not enter the obligation vector unless an explicit obligation above is satisfied.

## Check that saved tests catch feature removal

A generator setting or coverage count alone does not show that an ARB test checks a feature. A saved test must run the feature, use its result in an expected value, and fail when the feature is disabled. Keep several such tests in multiple batches so regenerating the suite is unlikely to remove all of them. If the report cannot show that a test actually uses the feature, add evidence rather than guessing from the suite name or settings.

| Feature being removed | What a saved test must do | What should fail when the feature is disabled | Current evidence |
| --- | --- | --- | --- |
| Parent-reading resolver inputs | A descendant resolver reads an ancestor resolver's value through its parent input, although the query does not request that ancestor field. The descendant's expected output uses that value. | The descendant's expected output changes or the test fails when the parent input is ignored. Merely selecting a parent field or `__typename` does not count. | The generation setting gives longer ancestor paths a 0.5 chance when they are available. In the saved 1,000-case suite, 602 cases include the path and reach the `result` resolver; 349 do not request `ancestorValue` in the query or child fragments. Ignoring parent inputs changes results in at least five cases across two batches. Disabling `InstallParentBackedgeFields.installParentBackedgeFields` failed at `b007/0bd2eb`. A change that disables only the helper that supplies ancestor fields to descendants still passed, so that narrower code path is not yet covered. |
| Variables in type-checker inputs | A type checker uses a variable in its object or Query input, and the variable gets its value at runtime from an argument, resolver field, or provider. | The checker's expected allow or deny result changes or the test fails when that input value is not supplied. | The `resolution-type-checker-success` suite has 101 qualifying cases across 28 batches. Ignoring checker inputs failed at `b001/e071e2`. |
| Query fragments | A resolver uses a nonempty Query fragment to read a value that the query does not provide elsewhere. Its expected result uses that value. | The expected result changes or the test fails when the fragment value is ignored. A nonempty fragment alone does not count. | Generated resolver outputs now use values read from their Query fragments. The `resolution-query-fragment` suite requires at least five cases where fragment values affect the result, across two batches. Disabling fragment handling failed at `b001/7b78ad`. |
| Nested `fromArgument` paths | A resolver or checker reads a `FromArgument` value through at least two nested input-object fields, then uses it. | The expected result changes or the test fails when nested path reading is disabled. | The `resolution-object-fragment-from-argument-mutation-sensitive` suite has 11 such cases across four batches. Disabling nested path reading failed at `b017/c74156`. |
| Root-field references | A selected field gets its value from a Query resolver through a root-field reference, and the consumer uses that value. | The consumer's expected result changes or the test fails when root-field references are not discovered. A source-provided value alone does not count. | The `resolution-field-checker-root-reference` suite replays 150 cases. Disabling reference discovery failed at `b001/52d978`. |
| Passive checked fields | A field checker runs on a value already supplied by its parent, without running a field resolver for that value. | The checker's expected result changes or the test fails when the checker is skipped for that value. | The `resolution-field-checker-passive` suite has 102 such cases across 26 batches. Skipping the checker failed the focused saved-suite test. |

All six feature-disable checks have a saved test that fails: parent-reading resolver inputs (`b007/0bd2eb` when ancestor-value installation is disabled), type-checker inputs (`b001/e071e2`), query fragments (`b001/7b78ad`), nested `fromArgument` paths (`b017/c74156`), root-field references (`b001/52d978`), and passive checked fields (`b001/cd5171`). The parent profile makes longer ancestor paths likely across the suite without requiring them in every query. Disabling ancestor-value installation makes a saved test fail; disabling only the helper that makes ancestor fields available to descendants still passes, so that specific code path is not protected yet.

## Compare a proposed change

The experimental command above reports one sampled case from each registered saved suite. It does not decide whether a proposed suite change meets your requirements. For a comparison, add or update a test that calls `compareSavedSuiteCandidate` for one suite, or `compareSavedSuiteSetCandidate` for a change to the full set. Both functions replay the saved suites with the same correctness checks before comparing them. `ResolverTestSuite.load` reads and unzips the saved suite archives, so the test can load separate saved versions and compare their measurements.

For a single-suite comparison, give the test the old and proposed versions of that suite and the list of behaviors or features it must keep, with a minimum case count for each. For a full-set comparison, also list suite IDs that must remain because their purpose is required. Read the comparison result only after the proposed version passes every requirement; missing required suites or insufficient case counts make it unacceptable regardless of gains elsewhere.

There is no separate command-line option for choosing the baseline and proposed suites; the comparison is called from a test. The example test compares the saved `construction-witness` suite with the saved `empty-object-fragment` suite and checks that the latter is rejected when it lacks a required behavior. Run it with:

```shell
bazel test //projects/viaduct/oss/core/engine/runtime2/src/test/kotlin/viaduct/engine/runtime2/resolution:resolution \
  --test_filter=viaduct.engine.runtime2.resolution.StoredSuiteCoverageExampleTest \
  --nocache_test_results \
  --test_output=all
```

The comparison functions are in [SavedSuiteCoverage.kt](../../src/testFixtures/kotlin/viaduct/engine/runtime2/coverage/SavedSuiteCoverage.kt). [StoredSuiteCoverageExampleTest.kt](../../src/test/kotlin/viaduct/engine/runtime2/resolution/StoredSuiteCoverageExampleTest.kt) shows how to load and compare two saved suite archives.

## Interpret each new report

1. **Check required behaviors first.** For each required behavior, count the cases that show it in the combined set you plan to keep. If a count is below its minimum, reject the proposed set or add or change tests until it meets the minimum.
2. **Compare the right things.** When changing cases inside one suite, compare that suite with its previous version. When adding or removing a suite, compare the whole current set with the whole proposed set; another suite may already cover the same behavior.
3. **Inspect case-level changes.** Look at which test cases were added, removed, or changed, which behaviors each case shows, and where the behavior occurred. A matching case ID or count alone does not show that two tests check the same thing.
4. **Use D0, D1, D2, the most-common share, and similarity only to find cases to inspect.** They describe whether cases repeat the same behavior combinations. Higher variety is not automatically better, and lower variety is not automatically a reason to remove a test.
5. **Inspect combinations that appear or disappear.** If D0 rises, check whether the new combinations test behaviors the suite is meant to cover. If D0 falls, inspect the lost combinations and verify that no requirement or test purpose disappeared. Use D1 and D2 to see whether the overall mix changed or whether most cases still repeat the same combinations.
6. **Treat high similarity as a prompt to compare tests.** It compares behavior combinations within one suite, not whole suites. Read the test cases and compare what they prove; do not remove a test based on a similarity value alone.
7. **Compare size only after all requirements pass.** Compare the number of kept suites, test cases, and schemas. A proposed set is smaller by these measures when none goes up and at least one goes down. If one count drops while another rises, decide from the protected test purposes and correctness needs.
8. **Update the comparison point after accepting a change.** Record what you expected, which tests or suites changed, which requirements passed, and what remains missing. Use that accepted version as the starting point for the next experiment.

If a required behavior has no cases, first create a known example and confirm the measurement recognizes it. If a behavior appears in nearly every case, inspect examples and narrow its definition if it cannot distinguish useful tests. Do not treat a surprising count as proof that a test is missing or redundant until the measured examples make sense.

## What the diversity numbers mean

A **behavior combination** is the set of RFC-271 behaviors seen in one test case. The diversity numbers count these combinations; they do not measure code coverage, test correctness, or resolver features.

**D0** counts how many different combinations appear. **D1** estimates how many equally common combinations would give about the same spread as the observed cases. **D2** gives more weight to combinations that appear often, so rare combinations affect it less. Higher values mean more variety or a more even mix, not better tests.

The **most-common share** is the fraction of cases with the most frequent combination. A lower share means fewer tests repeat that one combination; it does not show whether the other combinations are useful.

**Jaccard similarity** compares two combinations by dividing the number of behaviors they share by the total number of behaviors in either combination. A high value means the combinations are alike; it does not show that the tests are duplicates.

The case counts for different behaviors overlap because one test can show several behaviors. Do not add the counts from different behavior rows to estimate the number of unique tests.

## Run multi-suite campaigns on multiple workers

Use this workflow when a sweep takes long enough to split across several workers. A worker is a checkout on this machine (for example one git worktree per worker) or one reached through a transport module; see `scripts/resolver-config-sweep-campaign-plan.md`. The sweep scripts run in the checkout selected by `--repo-root` or the checkout containing the script, and each seed runs through that checkout's Gradle build unless `--runner-module` selects another runner.

1. **Choose the question and suites first.** For each suite, state the behavior it is meant to exercise and list its required obligations. Select generator settings that could affect that purpose. Keep each suite’s experiment separate so every result answers a suite-specific question.
2. **Freeze the comparison.** Use the same generated schema count, queries per schema, and candidate list for every seed in one manifest. Include the current configuration as the baseline, change one parameter family at a time, and use identical seeds for every candidate. D0, the number of distinct obligation vectors, is the primary score. Treat resolver-fingerprint diversity as diagnostic output only. Verify that every candidate preserves the suite’s required obligations before recommending it.
3. **Split work without overlapping seeds.** Give each worker the same branch/revision and manifest, assign disjoint seed ranges, and use a separate output directory per worker. The checked-in queue serializes tasks and resumes state only within its own output directory; it does not coordinate a shared seed pool between workers. Track assigned ranges across workers to avoid duplicate work. Do not run multiple sweeps concurrently in one checkout.
4. **Run and keep the evidence.** Run the queue command on each worker with its assigned manifest and seeds. Keep `queue-state.json`, per-seed `task-state.json`, and all seed logs. Resource gating waits for available memory and system load to fall below configured limits. The runner records free-memory samples, load, process-tree RSS, elapsed time, return code, and candidate failures. The default test timeout is 24 hours because duration depends on the suite and configuration; use a measured timeout or `0` for Bazel’s timeout selection instead of an arbitrary five-minute cap.
5. **Use completed paired results only.** A seed is usable only when its log contains complete candidate results. Do not count a queue entry marked “running” as complete unless its log proves completion; do not treat timeouts or runner errors as low D0. Preserve failed logs, record the cause, and rerun incomplete work with the same seed and output directory. Check actual materialized case counts and required obligations before comparing candidates.
6. **Summarize and decide.** Run the summarizer for each output directory and combine per-seed CSV rows for the same manifest before calculating campaign totals. Compare candidates within each seed, inspect paired D0 deltas and intervals, and report completed-pair counts. Do not compare raw D0 across different suites; compare each candidate with that suite’s own baseline. Increase the paired seed count when the direction or interval is unclear, and keep failures and excluded seeds visible.

The [sweep manifest](../../scripts/sometimes-passive-config-sweep.json) defines the suite ID, schema count, queries per schema, baseline, and candidate variants. [The per-seed runner](../../scripts/run_resolver_config_sweep.py) runs every variant for each assigned seed and waits for local resources. [The queue runner](../../scripts/run_resolver_config_sweep_queue.py) runs an ordered list of manifest tasks and resumes completed tasks in its output directory. [The summarizer](../../scripts/summarize_resolver_config_sweep.py) converts completed logs into per-seed, paired, and pairwise CSVs. Start from the checked-in example manifest and queue; copy and adjust them for another suite, and record the manifest revision and seed allocation with the results.
