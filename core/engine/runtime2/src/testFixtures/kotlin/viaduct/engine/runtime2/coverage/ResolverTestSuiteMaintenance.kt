@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.coverage

import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import viaduct.engine.runtime2.arbitrary.GeneratorConfigData
import viaduct.engine.runtime2.arbitrary.generateResolverTestBatches
import viaduct.engine.runtime2.propertytest.ResolverTestSuite
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteGeneration
import viaduct.engine.runtime2.propertytest.StoredBatchFeature
import viaduct.engine.runtime2.propertytest.batchesUsing
import viaduct.engine.runtime2.propertytest.configDrift
import viaduct.engine.runtime2.propertytest.isResolverTestSuiteStored
import viaduct.engine.runtime2.propertytest.numberBatches
import viaduct.engine.runtime2.propertytest.poolBatchOf
import viaduct.engine.runtime2.propertytest.workspaceRelativePath
import viaduct.engine.runtime2.resolution.ResolutionDispatcherFactory
import viaduct.engine.runtime2.resolution.configuredResolutionThreadCount

/**
 * Changes a stored suite surgically: drops the batches that use a removed feature, adds a generation holding only the batches its gaps need,
 * or adds a generation holding one batch generated from a definition's new config, chosen to use as few droppable features as it can.
 */
object ResolverTestSuiteMaintenance {
    private const val USAGE =
        "Usage: ResolverTestSuiteMaintenance <resources-root> drop-using <feature> <suite-id>\n" +
            "       ResolverTestSuiteMaintenance <resources-root> drop-using <feature> --all [--dry-run]\n" +
            "       ResolverTestSuiteMaintenance <resources-root> add <suite-id> --seed <n> --schemas <S> [--without <feature>]\n" +
            "       ResolverTestSuiteMaintenance <resources-root> add-batch <suite-id> --seed <n> [--batch <pool-batch>]"

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size >= 3) { USAGE }
        val resourcesRoot = workspaceRelativePath(args[0])
        when (args[1]) {
            "drop-using" -> {
                val feature = StoredBatchFeature.byId(args[2])
                when (val rest = args.drop(3)) {
                    listOf("--all") -> dropUsingAll(resourcesRoot, feature)
                    listOf("--all", "--dry-run") -> dropUsingAll(resourcesRoot, feature, dryRun = true)
                    else -> {
                        require(rest.size == 1) { USAGE }
                        dropUsing(resourcesRoot, feature, ResolverTestSuiteDefinition.byId(rest.single()))
                    }
                }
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
            "add-batch" -> {
                val options = args.drop(3).chunkedOptions()
                require(options.getValue(null).isEmpty() && options.keys.all { it == null || it in setOf("--seed", "--batch") }) { USAGE }
                addBatch(
                    resourcesRoot,
                    ResolverTestSuiteDefinition.byId(args[2]),
                    seed = requireNotNull(options["--seed"]?.singleOrNull()?.toLongOrNull()) { "--seed must be an integer" },
                    poolBatch = options["--batch"]?.let { requireNotNull(it.singleOrNull()) { USAGE } },
                )
            }
            else -> throw IllegalArgumentException(USAGE)
        }
    }

    /**
     * Records [definition]'s config in a new generation that holds one batch generated from it, so the suite never records a config without a
     * batch generated from that config. Coverage is not measured, which keeps it usable for a suite too heavy to measure. Writes nothing when no
     * config drifts. [poolBatch] names the pool batch to add, for when the default choice does not replay.
     */
    fun addBatch(
        resourcesRoot: Path,
        definition: ResolverTestSuiteDefinition,
        seed: Long,
        poolBatch: String? = null,
    ): Boolean {
        val suite = ResolverTestSuite.load(definition, resourcesRoot, checkConfigDrift = false)
        val drift = definition.configDrift(suite.latestStoredGeneration)
        if (drift.isEmpty()) {
            println("${definition.id}: its definition sets no config its latest generation lacks; nothing to add")
            return false
        }
        require(suite.generations.none { it.seed == seed }) { "${definition.id} already used seed $seed; pick a fresh seed" }
        val generationId = suite.nextGenerationId()
        val generated = runBlocking { generateResolverTestBatches(definition.counts, definition.config, seed) }
        // The fewest features keep the batch that records the config from being dropped with a feature, which would move the drift baseline back.
        val pool = definition.numberBatches(generated)
        val batch =
            if (poolBatch != null) {
                requireNotNull(pool.firstOrNull { it.id == poolBatch }) { "${definition.id} pool holds no batch $poolBatch" }
            } else {
                pool.minBy { numbered -> StoredBatchFeature.entries.count { it.uses(numbered.batch) } }
            }
        println("${definition.id}: adding pool batch ${batch.id} as $generationId to record ${drift.joinToString()}")
        val generation = ResolverTestSuiteGeneration(generationId, seed, definition.counts, GeneratorConfigData.from(definition.id, definition.config))
        suite.appending(generation, generated, listOf(batch.id)).writeTo(resourcesRoot)
        return true
    }

    fun dropUsing(
        resourcesRoot: Path,
        feature: StoredBatchFeature,
        definition: ResolverTestSuiteDefinition,
    ) {
        val drop = planDrop(resourcesRoot, feature, definition)
        println(drop.summary)
        if (drop.affected.isEmpty()) return
        require(!drop.dropsEveryBatch) {
            "Every ${definition.id} batch uses ${feature.id}, so no batch survives; choose a new suite from a fresh pool instead"
        }
        drop.write(resourcesRoot)
    }

    /** Plans the drop in every stored suite before writing any, so a suite that would lose every batch leaves all suites unchanged. */
    fun dropUsingAll(
        resourcesRoot: Path,
        feature: StoredBatchFeature,
        dryRun: Boolean = false,
        definitions: List<ResolverTestSuiteDefinition> = ResolverTestSuiteDefinition.entries,
    ): List<SuiteDrop> {
        val stored = definitions.filter { isResolverTestSuiteStored(resourcesRoot, it) }
        val drops = inParallel(stored) { planDrop(resourcesRoot, feature, it) }
        drops.forEach { println(it.summary) }
        val affected = drops.filter { it.affected.isNotEmpty() }
        println("${feature.id}: ${affected.size} of ${drops.size} stored suites use it; ${affected.sumOf { it.affected.size }} of ${drops.sumOf { it.batchCount }} batches")
        val emptied = drops.filter(SuiteDrop::dropsEveryBatch)
        val emptiedMessage = "Every batch of ${emptied.joinToString { it.definition.id }} uses ${feature.id}, so no batch survives"
        if (dryRun) {
            if (emptied.isNotEmpty()) println("$emptiedMessage; a drop would change no suite")
            return drops
        }
        require(emptied.isEmpty()) {
            "$emptiedMessage; no suite was changed. Choose new suites from fresh pools for those, or pass the others one at a time"
        }
        inParallel(affected) { it.write(resourcesRoot) }
        return drops
    }

    /** The batches of one stored suite that use [feature]; it keeps only their IDs, so planning every suite holds no archive in memory. */
    data class SuiteDrop(
        val definition: ResolverTestSuiteDefinition,
        val feature: StoredBatchFeature,
        val batchCount: Int,
        val affected: List<String>,
    ) {
        val dropsEveryBatch: Boolean get() = affected.isNotEmpty() && affected.size == batchCount

        val summary: String get() = "${definition.id}: ${affected.size} of $batchCount batches use ${feature.id}: ${affected.ifEmpty { listOf("none") }.joinToString()}"

        internal fun write(resourcesRoot: Path) {
            val suite = loadStored(resourcesRoot, definition)
            suite.retaining(suite.batches.map { it.id } - affected.toSet()).writeTo(resourcesRoot)
        }
    }

    private fun planDrop(
        resourcesRoot: Path,
        feature: StoredBatchFeature,
        definition: ResolverTestSuiteDefinition,
    ): SuiteDrop {
        val suite = loadStored(resourcesRoot, definition)
        return SuiteDrop(definition, feature, suite.batches.size, suite.batchesUsing(feature))
    }

    // Dropping reads only stored inputs, so it works on a suite whose definition already changed.
    private fun loadStored(
        resourcesRoot: Path,
        definition: ResolverTestSuiteDefinition,
    ): ResolverTestSuite = ResolverTestSuite.load(definition, resourcesRoot, checkConfigDrift = false)

    // Each suite is read whole into memory, so a few at a time keep the 4 GB maintenance heap sufficient.
    private fun <T, R> inParallel(
        items: List<T>,
        action: (T) -> R,
    ): List<R> {
        val pool = Executors.newFixedThreadPool(MAX_PARALLEL_SUITES)
        return try {
            pool.invokeAll(items.map { item -> Callable { action(item) } }).map { future ->
                try {
                    future.get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private const val MAX_PARALLEL_SUITES = 4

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
