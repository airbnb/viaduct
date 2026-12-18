package viaduct.engine.runtime2.coverage

import kotlin.time.measureTimedValue
import viaduct.engine.runtime2.arbitrary.TestCaseCount
import viaduct.engine.runtime2.contract.ResolverContract
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition

/** A named set of generator-config overrides, in the `name:value;...` form [CoverageCandidate.Generated] accepts. */
data class ConfigSweepVariant(val name: String, val overrides: String) {
    init {
        require(name.isNotBlank()) { "Sweep variant name must not be blank" }
    }

    companion object {
        /** Parses `name=overrides|name=overrides`. */
        fun parseAll(spec: String): List<ConfigSweepVariant> =
            spec.split('|').map(String::trim).filter(String::isNotEmpty).map { entry ->
                val parts = entry.split('=', limit = 2)
                require(parts.size == 2) { "Sweep variant must be name=overrides: $entry" }
                ConfigSweepVariant(parts[0].trim(), parts[1].trim())
            }
    }
}

/** One variant's distinct-test support; a sweep keeps only these summaries, not the measurements. */
data class ConfigSweepResult(
    val variant: ConfigSweepVariant,
    val cases: Int,
    val vectorD0: Int,
    val resolverBatchDiversity: List<ResolverBatchDiversity>,
    val obligationTests: Map<String, Int>,
    val attributeTests: Map<String, Int>,
    val elapsedMillis: Long,
)

/** Coverage collection hit a per-schema resource bound. */
class CoverageTestResourceBoundException(
    val batchId: String,
    val schemaId: String,
    val bound: String,
    val maximum: Int,
    cause: Throwable,
) : IllegalStateException(
        "Coverage collection reached $bound bound $maximum for schema batch $batchId (schema $schemaId)",
        cause,
    )

/** Measures [definition] regenerated with each variant's config on a pool of [counts]. */
suspend fun ResolverContract.sweepConfigs(
    definition: ResolverTestSuiteDefinition,
    counts: TestCaseCount,
    variants: List<ConfigSweepVariant>,
    seed: Long = definition.seed,
    excludedBatchIds: Set<String> = emptySet(),
): List<ConfigSweepResult> {
    require(variants.isNotEmpty()) { "A config sweep needs at least one variant" }
    require(variants.map { it.name }.distinct().size == variants.size) { "Sweep variant names must be unique" }
    return variants.map { variant ->
        val candidate =
            CoverageCandidate.Generated(
                definition,
                seed = seed,
                counts = counts,
                configOverrides = variant.overrides,
                excludedBatchIds = excludedBatchIds,
            )
        val (measurement, elapsed) = measureTimedValue { measureCoverage(candidate) }
        val report = measurement.report()
        ConfigSweepResult(
            variant = variant,
            cases = report.executions.size,
            vectorD0 = measurement.interactionVectorObservations().mapTo(mutableSetOf()) { it.vector }.size,
            resolverBatchDiversity = report.analysis.batchDiversity,
            obligationTests = report.metrics.associate { it.id to it.support.tests },
            attributeTests = report.attributes.associate { it.id to it.support.tests },
            elapsedMillis = elapsed.inWholeMilliseconds,
        )
    }
}

/** One row per variant: cases, vector D0, distinct tests per obligation code, and attributes reached. */
fun List<ConfigSweepResult>.render(
    output: Appendable,
    attributePrefix: String = "object_fragment",
) {
    val codes = resolverCoverageMetricCodes.entries.map { it.toPair() }
    val prefixed = flatMapTo(sortedSetOf()) { result -> result.attributeTests.keys.filter { it.startsWith(attributePrefix) } }
    val nameWidth = maxOf(7, maxOf { it.variant.name.length })
    output.appendLine(
        "%-${nameWidth}s %6s %4s ".format("variant", "cases", "D0") + codes.joinToString(" ") { (_, code) -> "%4s".format(code) } +
            "  $attributePrefix*",
    )
    forEach { result ->
        val reached = prefixed.count { (result.attributeTests[it] ?: 0) > 0 }
        output.appendLine(
            "%-${nameWidth}s %6d %4d ".format(result.variant.name, result.cases, result.vectorD0) +
                codes.joinToString(" ") { (id, _) -> "%4d".format(result.obligationTests.getValue(id)) } +
                "  $reached/${prefixed.size}",
        )
    }
    output.appendLine()
    forEach { result ->
        val diversity = result.resolverBatchDiversity
        val diagnostic = if (diversity.isEmpty()) {
            "-"
        } else {
            "D0 %.2f / D1 %.2f / D2 %.2f".format(
                diversity.sumOf { it.d0.toDouble() } / diversity.size,
                diversity.sumOf { it.d1 } / diversity.size,
                diversity.sumOf { it.d2 } / diversity.size,
            )
        }
        output.appendLine("${result.variant.name} (${result.elapsedMillis}ms): ${result.variant.overrides.ifBlank { "(definition config)" }}")
        output.appendLine("  resolver-fingerprint diversity (diagnostic only; mean batch D0/D1/D2): $diagnostic")
    }
}
