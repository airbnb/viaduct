package viaduct.engine.runtime2.benchmark

import com.fasterxml.jackson.databind.ObjectMapper
import graphql.language.AstPrinter
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import viaduct.engine.api.RequiredSelectionSet
import viaduct.engine.runtime2.arbitrary.FieldCoordinate
import viaduct.engine.runtime2.benchmark.TimedExecution.await
import viaduct.engine.runtime2.propertytest.ResolverTestCaseId
import viaduct.engine.runtime2.propertytest.ResolverTestSuite
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition

/**
 * Replays stored resolver suite batches through StandardViaduct on both engines. It compares their responses, the resolver,
 * node and checker calls each engine makes with the inputs it supplies, per-case timing, repeated-run determinism and,
 * optionally, concurrent execution, then groups the differences into findings.
 */
object StoredSuiteEngineComparison {
    private val writer = ObjectMapper().writerWithDefaultPrettyPrinter()

    private const val USAGE = "Usage: StoredSuiteEngineComparison <output-dir> [--repeats <n>] [--parallel <n>] [--resolver-latency <ms>] [--skip-validation] [suite-id...]"

    data class CaseResult(
        val case: String,
        val probe: String,
        val outcome: Outcome,
        val signature: String,
        val operation: String,
        val old: Any?,
        val new: Any?,
        val callDifferences: List<String>,
    )

    data class CaseTiming(
        val case: String,
        val probe: String,
        val oldMicros: Long,
        val newMicros: Long,
        val newOverOld: Double,
        val oldCalls: Int,
        val newCalls: Int,
    )

    data class SuiteSummary(
        val suite: String,
        val resolverLatencyMillis: Long,
        val validation: Validation,
        val cases: Int,
        val setupFailures: Map<String, Int>,
        val outcomes: Map<Outcome, Int>,
        val concurrencyMismatches: Int,
        val oldCalls: Int,
        val newCalls: Int,
        val oldMillis: Long,
        val newMillis: Long,
        val newOverOld: Double?,
    )

    private class SuiteReport(
        val summary: SuiteSummary,
        val results: List<CaseResult>,
        val timings: List<CaseTiming>,
    )

    private class Options(args: List<String>) {
        val output: Path = Path.of(args.first()).toAbsolutePath()
        private val rest = args.drop(1).toMutableList()
        val repeats = option("--repeats")?.toInt() ?: 5
        val parallel = option("--parallel")?.toInt() ?: 0
        val resolverLatency: Duration = Duration.ofMillis(option("--resolver-latency")?.toLong() ?: 0)
        val validation = if (rest.remove("--skip-validation")) Validation.SKIP else Validation.VALIDATE
        val definitions = if (rest.isEmpty()) ResolverTestSuiteDefinition.entries.toList() else rest.map(ResolverTestSuiteDefinition::byId)

        private fun option(name: String): String? = rest.indexOf(name).takeIf { it >= 0 }?.let { index -> rest[index + 1].also { rest.subList(index, index + 2).clear() } }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "--probe") return probe(args[1], args[2], args[3].toInt(), args.getOrNull(4)?.let { Files.readString(Path.of(it)) })
        require(args.isNotEmpty()) { USAGE }
        val options = Options(args.toList())
        Files.createDirectories(options.output)
        val reports = options.definitions.mapNotNull { definition -> compareSuite(definition, options) }
        val findings = reports.flatMap { it.results }.filter { it.outcome != Outcome.IDENTICAL }.groupBy { "${it.outcome}: ${it.signature}" }
        val timings = reports.flatMap { it.timings }
        writer.writeValue(options.output.resolve("summary.json").toFile(), reports.map { it.summary })
        writer.writeValue(options.output.resolve("timings.json").toFile(), timings.sortedByDescending { it.newOverOld })
        Files.writeString(options.output.resolve("findings.md"), findingsReport(findings, timings, reports.map { it.summary }))
        println("Report: ${options.output.resolve("findings.md")}")
    }

    private fun compareSuite(
        definition: ResolverTestSuiteDefinition,
        options: Options,
    ): SuiteReport? {
        val suite =
            runCatching { ResolverTestSuite.load(definition) }.getOrElse { failure ->
                println("${definition.id}: skipped, not stored or unloadable (${failure.message})")
                return null
            }
        val results = mutableListOf<CaseResult>()
        val timings = mutableListOf<CaseTiming>()
        val setupFailures = mutableMapOf<String, Int>()
        var concurrencyMismatches = 0
        for (stored in suite.batches) {
            val batch = suite.loadShard(stored.id)
            val setup = runCatching { StoredBatchEngines(batch, SuiteSettings.of(definition), resolverLatency = options.resolverLatency, validation = options.validation) }
            val engines = setup.getOrNull()
            if (engines == null) {
                setupFailures.merge(setupFailureSignature(requireNotNull(setup.exceptionOrNull())), 1, Int::plus)
                continue
            }
            val operations = batch.queries.map { benchmarkOperation(it.source) }
            operations.forEachIndexed { index, operation ->
                val case = ResolverTestCaseId(definition.id, stored.id, stored.queries[index]).toString()
                val probe = "--probe ${definition.id} ${stored.id} ${index + 1}"
                val comparison = engines.compare(operation, options.repeats)
                results += CaseResult(case, probe, comparison.outcome, comparison.signature, operation, comparison.old.response, comparison.new.response, comparison.differences.take(20))
                caseTiming(case, probe, comparison)?.let { timings += it }
            }
            if (options.parallel > 0) concurrencyMismatches += concurrentMismatches(engines, operations, options.parallel)
        }
        val oldMillis = timings.sumOf { it.oldMicros } / 1_000
        val newMillis = timings.sumOf { it.newMicros } / 1_000
        val summary =
            SuiteSummary(
                suite = definition.id,
                resolverLatencyMillis = options.resolverLatency.toMillis(),
                validation = options.validation,
                cases = results.size,
                setupFailures = setupFailures,
                outcomes = results.groupingBy { it.outcome }.eachCount().toSortedMap(),
                concurrencyMismatches = concurrencyMismatches,
                oldCalls = timings.sumOf { it.oldCalls },
                newCalls = timings.sumOf { it.newCalls },
                oldMillis = oldMillis,
                newMillis = newMillis,
                newOverOld = if (oldMillis == 0L) null else newMillis.toDouble() / oldMillis,
            )
        println(
            "${definition.id}: ${summary.cases} cases, setup failures=${setupFailures.values.sum()}, ${summary.outcomes}, " +
                "concurrency mismatches=$concurrencyMismatches, old=${oldMillis}ms new=${newMillis}ms new/old=${summary.newOverOld?.let { "%.2f".format(it) }}",
        )
        writer.writeValue(options.output.resolve("${definition.id}-mismatches.json").toFile(), results.filter { it.outcome != Outcome.IDENTICAL })
        BenchmarkEngine.entries.forEach { engine ->
            Files.writeString(options.output.resolve("${definition.id}-failures-${engine.name.lowercase()}.txt"), ResolverFailures.drain(engine))
        }
        return SuiteReport(summary, results, timings)
    }

    private fun caseTiming(
        case: String,
        probe: String,
        comparison: QueryComparison,
    ): CaseTiming? {
        val oldMicros = comparison.old.medianMicros ?: return null
        val newMicros = comparison.new.medianMicros ?: return null
        return CaseTiming(case, probe, oldMicros, newMicros, newMicros.toDouble() / oldMicros.coerceAtLeast(1), comparison.old.calls.size, comparison.new.calls.size)
    }

    // Runs every operation of a batch concurrently on each engine and counts new-engine responses that differ from its own sequential run while the old engine's do not.
    private fun concurrentMismatches(
        engines: StoredBatchEngines,
        operations: List<String>,
        copies: Int,
    ): Int {
        fun concurrent(engine: BenchmarkEngine): List<Map<String, Any?>?> {
            val viaduct = engines.viaducts.getValue(engine)
            val sequential = operations.map { TimedExecution.execute(viaduct, it).getOrNull() }
            val parallel = (1..copies).flatMap { operations.map { operation -> TimedExecution.submit(viaduct, operation) } }.map { it.await().getOrNull() }
            return parallel.mapIndexed { index, response -> if (response == sequential[index % operations.size]) null else response }
        }
        val old = concurrent(BenchmarkEngine.OLD)
        val new = concurrent(BenchmarkEngine.NEW)
        return new.indices.count { new[it] != null && old[it] == null }
    }

    private fun probe(
        suiteId: String,
        batchId: String,
        queryIndex: Int,
        operationOverride: String? = null,
    ) {
        val definition = ResolverTestSuiteDefinition.byId(suiteId)
        val settings = SuiteSettings.of(definition)
        val batch = ResolverTestSuite.load(definition).loadShard(batchId)
        val setup = runCatching { StoredBatchEngines(batch, settings) }
        val modules = setup.fold({ it.modules }, { (it as? EngineSetupFailure)?.modules ?: throw it })
        val operation = operationOverride ?: benchmarkOperation(batch.queries[queryIndex - 1].source)
        println(operation)
        println("SDL:\n" + batch.schema.sdl)
        val module = modules.getValue(BenchmarkEngine.OLD)
        module.checkerExecutors.forEach { (coordinate, checker) ->
            val denies = batch.registry.generatedFieldCheckerDenies(FieldCoordinate(coordinate.first, coordinate.second), definition.fieldCheckerMode)
            println("checker ${coordinate.first}.${coordinate.second} denies=$denies")
            checker.requiredSelectionSets.forEach { (name, rss) -> println("  $name -> ${describe(rss)}") }
        }
        module.fieldResolverExecutors.forEach { (coordinate, executor) ->
            println("resolver ${coordinate.first}.${coordinate.second}\n  object: ${describe(executor.objectSelectionSet)}\n  query: ${describe(executor.querySelectionSet)}")
        }
        module.typeCheckerExecutors.forEach { (type, checker) ->
            println("type checker $type")
            checker.requiredSelectionSets.forEach { (name, rss) -> println("  $name -> ${describe(rss)}") }
        }
        val engines =
            setup.getOrElse { failure ->
                println("== setup failed: ${setupFailureSignature(failure)}")
                println("  root: ${generateSequence(failure) { it.cause }.last().message}")
                return
            }
        val runs = BenchmarkEngine.entries.associateWith { engine -> engines.run(engine, operation) }
        runs.forEach { (engine, run) ->
            println("== $engine response: ${run.first.describe()}")
            run.second.forEach { println("  call: $it") }
        }
        val (old, oldCalls) = runs.getValue(BenchmarkEngine.OLD)
        val (new, newCalls) = runs.getValue(BenchmarkEngine.NEW)
        val classification = classify(old, new, oldCalls, newCalls, settings.suppliedFieldsPossible)
        println("== outcome ${classification.outcome} ${classification.signature}")
        classification.differences.forEach { println("  $it") }
    }

    private fun describe(selections: RequiredSelectionSet?): String =
        if (selections == null) {
            "none"
        } else {
            "${selections.selections.typeName} ${AstPrinter.printAstCompact(selections.selections.selections)} vars=${selections.variablesResolvers.map { it.variableNames }}"
        }

    private fun findingsReport(
        findings: Map<String, List<CaseResult>>,
        timings: List<CaseTiming>,
        summaries: List<SuiteSummary>,
    ): String =
        buildString {
            appendLine("# Engine comparison findings")
            appendLine()
            appendLine("| Suite | Cases | Outcomes | Setup failures | Concurrency mismatches | Calls old/new | new/old time |")
            appendLine("| --- | --- | --- | --- | --- | --- | --- |")
            summaries.forEach {
                val ratio = it.newOverOld?.let { r -> "%.2f".format(r) }
                appendLine("| ${it.suite} | ${it.cases} | ${it.outcomes} | ${it.setupFailures} | ${it.concurrencyMismatches} | ${it.oldCalls}/${it.newCalls} | $ratio |")
            }
            appendLine()
            appendLine("## Differences by signature")
            findings.entries.sortedByDescending { it.value.size }.forEach { (signature, cases) ->
                appendLine()
                appendLine("### ${cases.size}x $signature")
                appendLine("Suites: ${cases.map { it.case.substringBefore('/') }.distinct().joinToString()}")
                cases.take(3).forEach { appendLine("- `${it.case}`: `bazel run //projects/viaduct/oss/core/engine/runtime2:compare_engines_on_stored_suites -- ${it.probe}`") }
            }
            appendLine()
            appendLine("## Slowest cases relative to the old engine (old median at least 200µs)")
            appendLine()
            appendLine("| Case | old µs | new µs | new/old | calls old/new | probe |")
            appendLine("| --- | --- | --- | --- | --- | --- |")
            timings.filter { it.oldMicros >= 200 }.sortedByDescending { it.newOverOld }.take(25).forEach {
                appendLine("| `${it.case}` | ${it.oldMicros} | ${it.newMicros} | ${"%.2f".format(it.newOverOld)} | ${it.oldCalls}/${it.newCalls} | `${it.probe}` |")
            }
        }
}
