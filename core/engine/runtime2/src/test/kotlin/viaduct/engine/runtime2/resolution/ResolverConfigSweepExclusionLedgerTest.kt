@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.runtime2.arbitrary.TestCaseCount
import viaduct.engine.runtime2.coverage.CoverageCandidate
import viaduct.engine.runtime2.coverage.coverageBatchId
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition

class ResolverConfigSweepExclusionLedgerTest {
    @Test
    fun `schema exclusions are deduplicated and persisted on disk`() {
        val path = Files.createTempDirectory("resolver-sweep-ledger-test").resolve("excluded-schemas.txt")
        val ledger = SweepFanoutExclusionLedger(path)

        assertTrue(ledger.record("suite/g1-b001", "schema-a"))
        assertFalse(ledger.record("suite/g1-b001", "schema-a"))
        assertTrue(ledger.record("suite/g1-b002", "schema-b"))

        assertEquals(setOf("suite/g1-b001", "suite/g1-b002"), SweepFanoutExclusionLedger(path).batchIds())
        assertEquals(
            listOf("suite/g1-b001\tschema-a", "suite/g1-b002\tschema-b"),
            Files.readAllLines(path),
        )
    }

    @Test
    fun `excluded schema batch is omitted from generated candidates`() =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val counts = TestCaseCount(schemas = 3, queriesPerSchema = 1)
            val baseline =
                CoverageCandidate.Generated(
                    definition = definition,
                    seed = 73,
                    counts = counts,
                ).batches()
            val excludedBatchId = coverageBatchId(definition.id, baseline.first().id)

            val filtered =
                CoverageCandidate.Generated(
                    definition = definition,
                    seed = 73,
                    counts = counts,
                    excludedBatchIds = setOf(excludedBatchId),
                ).batches()

            assertEquals(baseline.drop(1).map { it.id }, filtered.map { it.id })
        }
}
