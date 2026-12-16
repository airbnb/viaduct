@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.contract.CorrectResolutionPostTestPolicy
import viaduct.engine.runtime2.coverage.CoverageCandidate
import viaduct.engine.runtime2.coverage.measureCoverage
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.propertytest.ResolverTestSuite
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext

/**
 * Coverage extraction must stay linear in the result: it runs inside the test JVM's heap alongside the resolution it measures.
 *
 * A stored batch whose Query roots hold large result trees and whose provider reads are numerous used to hold the
 * signature of both roots inside every provider-read key, which is reads times tree size. One such batch needed 3.6 GB
 * to extract its coverage and ran out of memory under the 2 GB heap of the normal test task.
 */
class CoverageExtractionMemoryTest : CorrectResolutionPostTestPolicy, ResolutionDispatcherResource {
    override fun resolve(
        operation: SharedOperationContext<*>,
        root: EngineObjectData.Sync,
        selections: SelectionForest
    ): ObjectEngineResult = operation.resolveWithTestDispatcher(selections)

    @Test
    fun `extracting coverage for a batch with many provider reads over large roots fits the test heap`(): Unit =
        runTest {
            val suite = ResolverTestSuite.load(ResolverTestSuiteDefinition.byId(SUITE))

            val measurement = measureCoverage(CoverageCandidate.Stored(suite, selectedBatchId = BATCH))

            assertTrue(measurement.executions.isNotEmpty())
            assertTrue(measurement.dependencies.isNotEmpty(), "The batch is meant to exercise provider reads")
        }

    private companion object {
        const val SUITE = "resolution-mixed-variables"

        /** The stored batch whose coverage extraction ran out of memory before provider-read keys stopped copying root signatures. */
        const val BATCH = "g1-b114"
    }
}
