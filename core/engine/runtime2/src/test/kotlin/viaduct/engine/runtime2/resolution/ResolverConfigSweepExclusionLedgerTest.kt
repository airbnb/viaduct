@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
}
