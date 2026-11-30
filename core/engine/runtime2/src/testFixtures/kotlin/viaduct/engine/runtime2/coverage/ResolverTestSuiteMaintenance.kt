@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.coverage

import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import viaduct.engine.runtime2.arbitrary.GeneratorConfigData
import viaduct.engine.runtime2.arbitrary.generateResolverTestBatches
import viaduct.engine.runtime2.propertytest.ResolverTestSuite
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteGeneration
import viaduct.engine.runtime2.propertytest.StoredBatchFeature
import viaduct.engine.runtime2.propertytest.batchesUsing
import viaduct.engine.runtime2.propertytest.configDrift
import viaduct.engine.runtime2.propertytest.poolBatchOf
import viaduct.engine.runtime2.propertytest.workspaceRelativePath
import viaduct.engine.runtime2.resolution.ResolutionDispatcherFactory
import viaduct.engine.runtime2.resolution.configuredResolutionThreadCount

/** Changes a stored suite surgically: drops the batches that use a removed feature, or adds a generation holding only the batches its gaps need. */
object ResolverTestSuiteMaintenance {
    private const val USAGE =
        "Usage: ResolverTestSuiteMaintenance <resources-root> drop-using <feature> <suite-id>\n" +
            "       ResolverTestSuiteMaintenance <resources-root> add <suite-id> --seed <n> --schemas <S> [--without <feature>]"

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size >= 3) { USAGE }
        val resourcesRoot = workspaceRelativePath(args[0])
        when (args[1]) {
            "drop-using" -> {
                require(args.size == 4) { USAGE }
                dropUsing(resourcesRoot, StoredBatchFeature.byId(args[2]), ResolverTestSuiteDefinition.byId(args[3]))
            }
            "add" -> {
                val options = args.drop(3).chunkedOptions()
                require(options.getValue(null).isEmpty() && options.keys.all { it == null || it in setOf("--seed", "--schemas", "--without") }) { USAGE }

                fun single(option: String): String? = options[option]?.let { requireNotNull(it.singleOrNull()) { USAGE } }
                add(
                    resourcesRoot,
                    ResolverTestSuiteDefinition.byId(args[2]),
                    seed = requireNotNull(single("--seed")?.toLongOrNull()) { "--seed must be an integer" },
                    schemas = requireNotNull(single("--schemas")?.toIntOrNull()) { "--schemas must be an integer" },
                    without = single("--without")?.let(StoredBatchFeature::byId),
                )
            }
            else -> throw IllegalArgumentException(USAGE)
        }
    }

    fun dropUsing(
        resourcesRoot: Path,
        feature: StoredBatchFeature,
        definition: ResolverTestSuiteDefinition,
    ) {
        // Dropping reads only stored inputs, so it works on a suite whose definition already changed.
        val suite = ResolverTestSuite.load(definition, resourcesRoot, checkConfigDrift = false)
        val affected = suite.batchesUsing(feature)
        println("${definition.id}: ${affected.size} of ${suite.batches.size} batches use ${feature.id}: ${affected.ifEmpty { listOf("none") }.joinToString()}")
        if (affected.isEmpty()) return
        require(affected.size < suite.batches.size) {
            "Every ${definition.id} batch uses ${feature.id}, so no batch survives; choose a new suite from a fresh pool instead"
        }
        suite.retaining(suite.batches.map { it.id } - affected.toSet()).writeTo(resourcesRoot)
    }

    /** Writes the suite with a new generation holding the pool batches [selectCoverageBatches] adds, and returns that selection. */
    fun add(
        resourcesRoot: Path,
        definition: ResolverTestSuiteDefinition,
        seed: Long,
        schemas: Int,
        without: StoredBatchFeature? = null,
    ): ResolverCoverageBatchSelection =
        ResolutionDispatcherFactory.create(configuredResolutionThreadCount()).use { dispatcher ->
            val contract = ResolutionContract(dispatcher)
            val suite = ResolverTestSuite.load(definition, resourcesRoot, checkConfigDrift = false)
            suite.generations.firstOrNull { it.seed == seed }?.let { recorded ->
                throw IllegalArgumentException("${definition.id} generation ${recorded.id} already used seed $seed; pick a fresh seed so the pool holds new batches")
            }
            val generationId = suite.nextGenerationId()
            val counts = definition.counts.copy(schemas = schemas)
            // Excluded batches are never replayed, since the engine may no longer support the feature they use.
            val pool = CoverageCandidate.Generated(definition, seed = seed, counts = counts, generation = generationId, excluding = { batch -> without != null && without.uses(batch) })
            val storedMeasurement = runBlocking { contract.measureCoverage(CoverageCandidate.Stored(suite)) }
            val poolMeasurement = runBlocking { contract.measureCoverage(pool) }
            val excluded = schemas - runBlocking { pool.batches() }.size
            val storedReport = storedMeasurement.report()
            val poolReport = poolMeasurement.report()
            val criteria = ResolverCoverageScoringCriteria(definition.selectionCriteria(storedReport).requirements + definition.selectionCriteria(poolReport).requirements)
            val selection =
                selectCoverageBatches(
                    storedReport.analysis.signatures + poolReport.analysis.signatures,
                    criteria,
                    coverEveryCombination = true,
                    minimumBatches = definition.selectionMinimumBatches,
                    minimumCombinationCases = definition.selectionMinimumCombinationCases,
                    stored = suite.batches.mapTo(mutableSetOf()) { coverageBatchId(definition.id, it.id) },
                    newRequirementMinimumBatches = definition.selectionNewRequirementMinimumBatches,
                )
            val added = selection.addedBatchIds.mapTo(mutableSetOf(), ::suiteBatchIdOf)
            println("${definition.id}: $generationId adds ${added.size} of $schemas pool batches${without?.let { ", excluding $excluded that use ${it.id}" }.orEmpty()}")
            selection.unmetRequirements.forEach { println("  still short of its floor: ${it.kind} ${it.id}") }
            selection.batchFloorShortfalls.forEach { println("  in ${selection.batchSupport.getValue(it)} of ${selection.minimumBatchesFor(it)} batches its floor needs: ${it.kind} ${it.id}") }
            selection.loweredFloorRequirements.forEach { println("  no stored support, floor lowered to ${selection.newRequirementMinimumBatches} batches: ${it.kind} ${it.id}") }
            if (added.isEmpty()) {
                val drift = definition.configDrift(suite.latestStoredGeneration)
                check(drift.isEmpty()) {
                    "${definition.id} definition sets ${drift.joinToString()}, but no pool batch adds coverage, so there is no generation to record it in; " +
                        "rerun add with a larger --schemas or another --seed"
                }
                return@use selection
            }
            val generation = ResolverTestSuiteGeneration(generationId, seed, counts, GeneratorConfigData.from(definition.id, definition.config))
            val regenerated = runBlocking { generateResolverTestBatches(counts, definition.config, seed) }
            val updated = suite.appending(generation, regenerated, added.map(::poolBatchOf))
            // Reproducibility is checked once, when batches are added; afterwards the stored batches are the record.
            val measured = runBlocking { pool.batches() }.filter { it.id in added }.map { it.id to it.ids }
            check(updated.batches.drop(suite.batches.size).map { it.id to it.ids() } == measured) {
                "${definition.id} generated different batches from seed $seed on a second run; generation must be deterministic"
            }
            val afterMeasurement = runBlocking { contract.measureCoverage(CoverageCandidate.Stored(updated)) }
            val inapplicable = inapplicableObligationIds(definition.config)
            val inapplicableAttributes = inapplicableAttributeIds(definition.config)
            SuiteCoverageComparison(
                CandidateCoverage.of("before", 0, storedMeasurement, inapplicableObligations = inapplicable, inapplicableAttributes = inapplicableAttributes),
                CandidateCoverage.of("after", 0, afterMeasurement, inapplicableObligations = inapplicable, inapplicableAttributes = inapplicableAttributes),
            ).render(System.out)
            if (updated.caseCount > 2 * suite.caseCount || (selection.unmetRequirements + selection.batchFloorShortfalls).isNotEmpty()) {
                println("WARNING: ${definition.id} grew from ${suite.caseCount} to ${updated.caseCount} cases or left requirements short; ask a person before checking it in")
            }
            updated.writeTo(resourcesRoot)
            selection
        }
}
