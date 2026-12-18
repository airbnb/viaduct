# Resolver Config Sweep Campaign Plan

## Goal

Run a durable, resumable pool of per-seed resolver configuration sweeps locally or across remote workers. A failed seed must be recorded for diagnosis without stopping unrelated work. Workers do not share a database or need network access to one another. The `remote` backend uses one live Huey coordinator to dispatch work; the `autonomous` backend gives each worker a durable local assignment and worker process, so assigned work continues if the supervisor disconnects.

A worker is a name plus the absolute path of a checkout of this repository. How the coordinator runs commands there and reads files back is a `WorkerTransport` (`worker_transport.py`). The default `LocalTransport` runs workers on this machine, for example in one git worktree per worker. Other environments supply a Python file defining `create_transport()` and pass it with `--transport-module`; `--transport-module local` selects the built-in transport. Environment-specific transports, such as one for remote development workspaces, live outside OSS and document their own usage.

## Design

- Use Huey's `SqliteHuey` backend in a campaign directory. The SQLite file is a local queue/result store, not a database service. One coordinator owns it and starts an embedded Huey consumer.
- Treat the queue JSON as a live task pool. `add-task` appends tasks atomically while the coordinator is running; `--watch` keeps an idle coordinator alive to accept tasks after the original pool drains. Expand each manifest and seed range to deterministic seed tasks and de-duplicate by manifest contents and seed.
- For `--backend autonomous`, persist each worker's assignment, task journal, logs, and output beside its checkout under `.resolver-config-sweep-workers/<campaign>/<worker>`. A worker claims and records each task under a disk lock before running it, then continues through its current assignment without a live supervisor. The supervisor owns the global task pool and can append or rebalance assignments when connected. Reassignment removes a task from its source under the same lock used to claim it, and only confirmed queued tasks can move; a running task is never duplicated. After a worker or supervisor restart, the journals recover completed results and requeue an interrupted attempt while preserving its artifacts.
- Run one task per local worker slot or one task per healthy remote worker at a time. Require a single coordinator lock per campaign directory. Use the previous measured peak memory for that local host or worker as the next admission reservation, plus the configured free-memory floor; also gate on load. For remote workers, a watchdog checks each idle worker, asks the transport to reconnect or restart an unreachable one, and only dispatches tasks after the worker is reachable. Transport failures are requeued with backoff instead of being counted as suite failures. The existing per-seed runner samples free memory, load, and process-tree RSS on the machine doing the test. The campaign scheduler also gates local concurrency using observed task memory and host load.
- Accept workers at runtime through an append-only worker JSON file. `add-worker` registers a newly started worker and its checkout; the coordinator discovers it on its next poll, starts its watchdog, and makes it available to tasks already waiting in the pool. Workers must be dedicated to this campaign because recovery may restart them.
- Keep a durable JSON campaign ledger beside Huey's queue. Record task identity, assigned worker, queue/result IDs, attempts, timestamps, exit status, resource measurements, candidate failures, and diagnostic classification. Persist before dispatch and after collection so a restarted coordinator can reconstruct outstanding work.
- Continue dispatching unrun tasks after a failure. Record failed runs as `needs_triage`; classify clear resource/fan-out indicators when present, but do not automatically discard a case based on an ambiguous failure. After triage, append a corrected task to the pool and resume the same campaign.
- Run a separate triage watcher alongside the coordinator. It reads failed-task artifacts, identifies the exact failing variant and stored test case when possible, and appends follow-up tasks without changing the live queue ledger. Fan-out or coverage-expansion evidence queues a focused replay and, if the original run stopped before completing the other variants, a retry without the failed variant; suspected bugs queue a focused replay and preserve the reproducer; clear infrastructure failures queue a retry. Unknown failures remain in triage with their evidence intact. The sweep test records assertion failures per candidate and emits a bounded resolver-thread dump, so a pathological candidate does not prevent later variants in that seed from running. The triage watcher also processes completed runs that contain candidate failures.
- Optionally pause explicitly configured, dedicated workers after the campaign drains, for transports that support it (`--pause-idle-workers`). The coordinator never deletes workers. Pausing is opt-in because it interrupts any other user of that worker.
- Preserve raw per-seed logs and result JSON in the local campaign directory. Use the existing sweep summarizer for aggregate D0 and candidate comparisons. A tuning change is eligible for a commit only after its D0 improvement and required-obligation coverage have been checked; infrastructure and fan-out failures do not count as tuning outcomes.

## Seed runner

Each seed runs `ResolverConfigSweepExperimentTest` through the `rfc271CoverageExperiments` Gradle task, with the manifest passed as `VIADUCT_RUNTIME2_SWEEP_*` environment variables and the test output streamed into the seed log. `seed_runner.py` defines the `SeedRunner` interface behind this. To run seeds another way, for example with a different build system, pass a Python file defining `create_runner()` with `--runner-module`; `--runner-module gradle` selects the built-in runner.

A checkout can change these defaults without code changes. If `_infra/sweep/site-defaults.json` exists next to the scripts' parent directory, its `runner_module` and `transport_module` entries (paths relative to that file) replace the built-in defaults whenever the options are not given. The public export leaves `_infra/` out, so there the built-ins always apply. An explicit option always wins. The file must be inside the checkout so every worker finds its own copy. The queue passes the option to the worker agents, which pass it to `run_resolver_config_sweep.py`.

A runner that does not enforce `--test-timeout-seconds` itself leaves enforcement to `run_resolver_config_sweep.py`, which stops a seed that exceeds the limit.

## Run flow

Install the pinned Huey dependency once with `python3 -m pip install -r requirements.txt` for the `local` and `remote` backends. Start a local campaign with `python3 run_resolver_config_sweep_queue.py run_resolver_config_sweep_queue.example.json --output-dir /path/to/campaign --backend local --workers 3`. For supervisor-dispatched work on workers, use `--backend remote`. To keep workers productive across a supervisor disconnect, use `--backend autonomous`, dedicated workers and their checkouts, plus a worker registry and `--watch`.

To run workers on this machine, create one git worktree per worker at the coordinator's revision and use the default transport, for example `--backend autonomous --remote-worker local-a --remote-worker-root local-a=/path/to/worktree-a --remote-worker local-b --remote-worker-root local-b=/path/to/worktree-b`. For other environments add `--transport-module /path/to/transport.py`, for example `--backend autonomous --transport-module /path/to/transport.py --remote-worker rfc271-a --remote-worker-root rfc271-a=/path/to/checkout --worker-file /path/to/workers.json --watch`. The autonomous worker process and its assignment journal run on each worker's machine; the supervisor polls results and rebalances queued tasks whenever the transport can reach the worker. `--watch` keeps workers ready for later tasks and workers. Autonomous workers must have the exact coordinator Git revision, including the sweep scripts. Use `--pause-idle-workers` only in a finite `remote` campaign whose transport supports pausing; autonomous agents remain available to run later assignments. The triage watcher takes the same `--transport-module` and `--remote-worker-root` options.

While a watched campaign is running, append a task without editing the JSON by hand:

```bash
python3 run_resolver_config_sweep_queue.py add-task /path/to/tasks.json next-root-reference --manifest /path/to/checkout/scripts/resolver-config-sweep-full-matrix.json --suite resolution-root-field-references --seeds 13-18
```

Register a newly created worker while the coordinator is running:

```bash
python3 run_resolver_config_sweep_queue.py add-worker /path/to/workers.json rfc271-e --checkout /path/to/worker/checkout
```

The new worker must use the same revision as the coordinator. The watchdog starts or reconnects it before assigning queued tasks.

1. Load the current task pool and campaign ledger; add unseen manifest/seed combinations.
2. Admit tasks while a worker slot is available and the applicable resource gate permits it.
3. Execute locally, dispatch a task through the live worker watchdog (`remote`), or publish a durable task list to autonomous worker agents (`autonomous`). The autonomous agents keep running their assignments while the supervisor is disconnected.
4. Persist ownership and an attempt record before execution, then collect results by deterministic task key. A `--retry-needs-triage` replay creates a new attempt directory and retains previous evidence.
5. Continue through the remaining pool; leave ambiguous failures for triage instead of terminating the campaign.
6. For a confirmed high-fan-out candidate, record its stored case and variant, then enqueue a filtered retry for that seed excluding only that variant. Keep the original attempt and diagnostic evidence; the failed candidate contributes no tuning score, while successful variants for the same seed remain usable.
7. Summarize completed comparable results, select only a configuration that improves D0 while preserving required obligations, then create a separate tuning commit with the measured evidence.

The triage watcher is started with `triage_resolver_config_sweep_queue.py` using the same campaign queue, ledger, repository root, and configured worker checkout mappings. It writes a separate `triage-report.json`; it does not erase the failed candidate. A focused replay that reproduces a resolver/coverage failure remains available for review even when the sweep also shows fan-out symptoms. When the original run already completed its successful variants, the watcher does not rerun them; if execution stopped early, a filtered retry omits the suspected variant and keeps the original case ID and omitted variant visible. In particular, a saved case that times out while passive values repeatedly reserve result cells is classified as suspected fan-out; the baseline and other variants continue to run and remain eligible for D0/obligation comparisons.

## Recovery and ownership

The coordinator is the sole task producer and owns the local queue and global ledger. A nonblocking lock prevents two coordinators from claiming the same campaign directory. With `local` or `remote`, its process must remain running during execution. With `autonomous`, workers continue through their persisted assignments when it exits or loses VPN; the supervisor must reconnect to collect results, add work, or rebalance queued tasks. On restart, it resumes the same output directory and worker journals, reuses completed results, and does not reassign work whose remote state cannot be inspected. The campaign directory is the recovery artifact and should be retained until results are integrated.

Worker names and checkout roots are explicit inputs. Workers must contain the same revision and sweep scripts as the coordinator. The coordinator can ask the transport to restart an existing registered worker, but does not create or delete workers. Register newly created workers with `add-worker` while a watched campaign is running.

## Initial implementation boundary

The Huey-backed campaign runner provides the persistent task pool, live per-worker dispatch through a pluggable transport, dynamic task/worker registration, worker watchdog and recovery, result collection, non-fail-fast execution, and opt-in pause. The autonomous backend adds worker-local durable assignments and worker journals, plus supervisor-driven collection and safe reassignment of queued tasks after reconnection. Use `--watch` when more work may arrive after the initial pool drains. The companion triage watcher adds evidence-based classification and focused/filtered follow-up runs. It does not delete stored cases or patch production code automatically; a confirmed bug keeps its exact reproducer, while a suspected fan-out variant is omitted only from the filtered sweep retry. Tuning commits remain a separate result-integration action because the chosen settings must be judged against the suite's required obligations, not D0 alone.

## Result integration and remaining queue

The December 2 Slate results are being integrated using D0 as the score and the recorded required-obligation checks as a hard constraint. A higher range is selected when its highest observed D0 improves on the suite default; close runner-up comparisons remain queued for new paired seeds. The diversity metric is descriptive only.

The full-suite report contains 22 complete suites, two partial suites, seven stored-case timeout suites, and 26 suites with no completed seeds. The queue in `resolver-config-sweep-remaining.json` expands those gaps without repeating completed seed/config pairs:

- 26 unstarted suites: seeds 7–12.
- Seven timeout suites: retry seeds 7–12 so each failure is isolated and recorded.
- Partial suites: `resolution-broad-symbolic-identity` seeds 8–12 and `resolution-broad-campaign-v1-r001-descendant-variables` seed 12.
- Eleven completed suites with a close best-candidate comparison: paired follow-up seeds 13–18.
- `sometimes-passive`: seeds 13–18 compare query max 15, object max 16, and their combination; seed 7 separately retries the incomplete nested-scalar-0.25 candidate that hit the query-ID collision.

The three manifests are reusable templates. Each queue row supplies its suite ID, so task inputs remain small and the worker still runs the exact per-seed manifest from its checkout. The queue does not start automatically; run the Huey coordinator after the campaign branch is deployed to each selected workspace.

Two analysis tasks remain alongside the experiment queue: investigate the sometimes-passive seed-7 query-ID collision before treating that row as evidence, and audit the generator settings that the six-seed manifest did not vary to identify any applicable untested knobs. Report completed, incomplete, and failed rows separately when the queue drains; never convert a task failure into a tuning result.
