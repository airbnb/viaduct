@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.arbitrary.TestCaseCount
import viaduct.engine.runtime2.contract.CorrectResolutionPostTestPolicy
import viaduct.engine.runtime2.coverage.ConfigSweepResult
import viaduct.engine.runtime2.coverage.ConfigSweepVariant
import viaduct.engine.runtime2.coverage.CoverageTestResourceBoundException
import viaduct.engine.runtime2.coverage.render
import viaduct.engine.runtime2.coverage.sweepConfigs
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext

@Tag("IntegrationTest")
@Tag("Rfc271CoverageExperiment")
class ResolverConfigSweepExperimentTest : CorrectResolutionPostTestPolicy, ResolutionDispatcherResource {
    override fun resolve(
        operation: SharedOperationContext<*>,
        root: EngineObjectData.Sync,
        selections: SelectionForest
    ): ObjectEngineResult = operation.resolveWithTestDispatcher(selections)

    @Test
    fun `sweeping generator configs shows which interactions each variant reaches`(): Unit =
        runBlocking {
            val schemas = System.getenv(SCHEMAS_ENV)?.toInt() ?: DEFAULT_SCHEMAS
            val queriesPerSchema =
                System.getenv(QUERIES_PER_SCHEMA_ENV)?.toInt() ?: DEFAULT_QUERIES_PER_SCHEMA
            val variants = System.getenv(VARIANTS_ENV)?.let(ConfigSweepVariant::parseAll) ?: DEFAULT_VARIANTS
            val suite =
                System.getenv(SUITE_ENV)?.let(ResolverTestSuiteDefinition::byId)
                    ?: ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val seed = System.getenv(SEED_ENV)?.toLong() ?: suite.seed
            val expectedBaseline = System.getenv(BASELINE_VARIANT_ENV)

            val ledger = SweepFanoutExclusionLedger.forCurrentTest()
            val excludedBatchIds = ledger.batchIds().toMutableSet()
            println("FANOUT_EXCLUSION_LEDGER path=${ledger.path}")
            var results: List<ConfigSweepResult>
            var failures: List<String>
            var pass = 0
            while (true) {
                pass += 1
                val exclusionsBeforePass = excludedBatchIds.size
                val passResults = mutableListOf<ConfigSweepResult>()
                val passFailures = mutableListOf<String>()
                for (variant in variants) {
                    println("START seed=$seed pass=$pass variant=${variant.name} excludedSchemas=${excludedBatchIds.size}")
                    try {
                        passResults +=
                            sweepConfigs(
                                suite,
                                TestCaseCount(schemas, queriesPerSchema),
                                listOf(variant),
                                seed,
                                excludedBatchIds,
                            )
                    } catch (fanout: CoverageTestResourceBoundException) {
                        excludeBoundedSchema(fanout, ledger, excludedBatchIds, seed, pass, variant.name)
                    } catch (failure: AssertionError) {
                        // Candidate checks rethrow any failure as an AssertionError, so a bound hit arrives wrapped.
                        val bound = failure.boundCause()
                        if (bound != null) {
                            excludeBoundedSchema(bound, ledger, excludedBatchIds, seed, pass, variant.name)
                            continue
                        }
                        dumpResolverThreadStacks()
                        val detail = candidateFailureDetail(failure)
                        passFailures += "seed=$seed variant=${variant.name}: $detail"
                        println("CANDIDATE_FAILED seed=$seed variant=${variant.name} reason=$detail")
                    } catch (failure: Exception) {
                        val bound = failure.boundCause()
                        if (bound != null) {
                            excludeBoundedSchema(bound, ledger, excludedBatchIds, seed, pass, variant.name)
                            continue
                        }
                        val detail = candidateFailureDetail(failure)
                        passFailures += "seed=$seed variant=${variant.name}: $detail"
                        println("CANDIDATE_FAILED seed=$seed variant=${variant.name} reason=$detail")
                    }
                }

                if (excludedBatchIds.size == exclusionsBeforePass) {
                    results = passResults
                    failures = passFailures
                    break
                }
                println(
                    "FANOUT_EXCLUSION_REPLAY seed=$seed pass=${pass + 1} " +
                        "excludedSchemas=${excludedBatchIds.size}",
                )
            }

            println(StringBuilder().also { results.render(it) })
            println("candidateFailures=${failures.size} ${failures.joinToString(" | ")}")
            assertTrue(results.isNotEmpty(), "No candidate completed for seed $seed")
            assertTrue(
                expectedBaseline == null || results.any { it.variant.name == expectedBaseline },
                "Baseline candidate $expectedBaseline failed for seed $seed",
            )
            assertTrue(results.all { it.cases > 0 })
        }

    private fun Throwable.boundCause(): CoverageTestResourceBoundException? =
        generateSequence(this) { it.cause }.take(MAX_CAUSE_DEPTH).filterIsInstance<CoverageTestResourceBoundException>().firstOrNull()

    private fun excludeBoundedSchema(
        fanout: CoverageTestResourceBoundException,
        ledger: SweepFanoutExclusionLedger,
        excludedBatchIds: MutableSet<String>,
        seed: Long,
        pass: Int,
        variantName: String,
    ) {
        check(ledger.record(fanout.batchId, fanout.schemaId)) {
            "Excluded schema batch ${fanout.batchId} hit the ${fanout.bound} bound again"
        }
        excludedBatchIds += fanout.batchId
        println(
            "FANOUT_SCHEMA_EXCLUDED seed=$seed pass=$pass variant=$variantName " +
                "batchId=${fanout.batchId} schemaId=${fanout.schemaId} " +
                "bound=${fanout.bound} maximum=${fanout.maximum}",
        )
    }

    private fun candidateFailureDetail(failure: Throwable): String {
        val causes = mutableListOf<String>()
        var current: Throwable? = failure
        while (current != null && causes.size < 8) {
            val cause = current
            val message = cause.message?.lineSequence()?.firstOrNull()
            causes += "${cause::class.java.name}${message?.let { ": $it" } ?: ""}"
            current = cause.cause
        }
        val testCase =
            Regex("Test case:\\s*([^\\s]+)")
                .find(failure.message.orEmpty())
                ?.groupValues
                ?.get(1)
        return causes.joinToString(" <- ") + (testCase?.let { "; Test case: $it" } ?: "")
    }

    private fun dumpResolverThreadStacks() {
        val resolverThreads =
            Thread.getAllStackTraces().entries
                .filter { (_, stack) ->
                    stack.any {
                        it.className.startsWith("viaduct.engine.runtime2.resolution.") ||
                            it.className.startsWith("viaduct.engine.runtime2.model.")
                    }
                }
                .sortedBy { (thread, _) -> thread.name }

        println("SWEEP_RESOLVER_THREAD_DUMP_BEGIN threads=${resolverThreads.size}")
        resolverThreads.take(32).forEach { (thread, stack) ->
            println("THREAD ${thread.name} state=${thread.state}")
            stack.take(64).forEach { frame -> println("  at $frame") }
        }
        println("SWEEP_RESOLVER_THREAD_DUMP_END")
    }

    companion object {
        const val SUITE_ENV = "VIADUCT_RUNTIME2_SWEEP_SUITE"
        const val SCHEMAS_ENV = "VIADUCT_RUNTIME2_SWEEP_SCHEMAS"
        const val QUERIES_PER_SCHEMA_ENV = "VIADUCT_RUNTIME2_SWEEP_QUERIES_PER_SCHEMA"
        const val VARIANTS_ENV = "VIADUCT_RUNTIME2_SWEEP_VARIANTS"
        const val SEED_ENV = "VIADUCT_RUNTIME2_SWEEP_SEED"
        const val BASELINE_VARIANT_ENV = "VIADUCT_RUNTIME2_SWEEP_BASELINE_VARIANT"
        private const val MAX_CAUSE_DEPTH = 16
        const val DEFAULT_SCHEMAS = 50
        const val DEFAULT_QUERIES_PER_SCHEMA = 5

        private const val VARIABLE_BINDINGS = "resolverVariablesEnabled:true;resolverFromArgumentVariablesEnabled:true;resolverVariableSingletonCoercionEnabled:true"
        private const val DENSE = "$VARIABLE_BINDINGS;resolverVariableWeight:1.0;resolverVariableCount:2..4"
        private const val MIXED_SHAPE = "$DENSE;schemaObjectCount:3..4;objectFieldCount:3..4;queryFieldCount:4..4;rootQueryFieldCount:10..10"
        private const val LISTS = "$MIXED_SHAPE;listTypeWeight:0.5;resolverNestedProviderPathWeight:1.0"
        private const val ERRORS = "$LISTS;errorValueWeight:0.25;nullValueWeight:0.25"
        private const val OWNERS = "$ERRORS;resolverFromFieldVariableOwnerUseWeight:0.5;resolverFromFieldProviderArgumentVariableWeight:0.5"

        val DEFAULT_VARIANTS =
            listOf(
                ConfigSweepVariant("base", ""),
                ConfigSweepVariant("variable-bindings", VARIABLE_BINDINGS),
                ConfigSweepVariant("dense", DENSE),
                ConfigSweepVariant("mixed-shape", MIXED_SHAPE),
                ConfigSweepVariant("lists", LISTS),
                ConfigSweepVariant("errors", ERRORS),
                ConfigSweepVariant("owners", OWNERS),
            )
    }
}
