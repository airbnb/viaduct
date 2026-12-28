package viaduct.engine.runtime2.benchmark

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import viaduct.engine.runtime2.arbitrary.SelectiveNodeResolversEnabled
import viaduct.engine.runtime2.arbitrary.SometimesPassiveFieldWeight
import viaduct.engine.runtime2.propertytest.ResolverTestSuite
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition

class StoredSuiteEngineComparisonTest {
    private val definition = ResolverTestSuiteDefinition.byId(SUITE)
    private val suite = ResolverTestSuite.load(definition)

    @Test
    fun `suite settings come from the suite definition`() {
        val settings = SuiteSettings.of(definition)

        assertEquals(definition.config[SelectiveNodeResolversEnabled], settings.selectiveNodeResolvers)
        assertEquals(definition.fieldCheckerMode, settings.fieldCheckerMode)
        assertEquals(definition.typeCheckerMode, settings.typeCheckerMode)
        assertEquals(definition.config[SometimesPassiveFieldWeight] > 0.0, settings.suppliedFieldsPossible)
    }

    @Test
    fun `comparing a stored query reports both engines' responses, calls and timings`() {
        val batch = suite.loadShard(suite.batches.first().id)
        val engines = StoredBatchEngines(batch, SuiteSettings.of(definition))

        val comparisons = batch.queries.map { query -> engines.compare(benchmarkOperation(query.source), repeats = 2) }

        val identical = comparisons.filter { it.outcome == Outcome.IDENTICAL }
        assertTrue(identical.any { !it.rejected() }, "$comparisons")
        identical.forEach { comparison ->
            assertEquals(comparison.old.response, comparison.new.response)
            assertTrue(comparison.differences.isEmpty())
            assertNotNull(comparison.old.medianMicros)
            assertNotNull(comparison.new.medianMicros)
            assertEquals(comparison.rejected(), comparison.old.calls.isEmpty() && comparison.new.calls.isEmpty(), "$comparison")
        }
        comparisons.filter { it.outcome != Outcome.IDENTICAL }.forEach { comparison ->
            assertTrue(comparison.signature.isNotEmpty() || comparison.differences.isNotEmpty(), "$comparison")
        }
    }

    @Test
    fun `skipping validation runs stored queries that GraphQL validation rejects`() {
        val (batch, operation) =
            suite.batches.asSequence().map { stored -> suite.loadShard(stored.id) }.flatMap { batch -> batch.queries.map { batch to benchmarkOperation(it.source) } }
                .first { (batch, operation) -> StoredBatchEngines(batch, SuiteSettings.of(definition)).compare(operation, repeats = 0).rejected() }

        val comparison = StoredBatchEngines(batch, SuiteSettings.of(definition), validation = Validation.SKIP).compare(operation, repeats = 0)

        assertFalse(comparison.rejected(), "$comparison")
        assertTrue(comparison.old.calls.isNotEmpty() && comparison.new.calls.isNotEmpty(), "$comparison")
    }

    @Test
    fun `comparing without repeats skips timing`() {
        val batch = suite.loadShard(suite.batches.first().id)

        val comparison = StoredBatchEngines(batch, SuiteSettings.of(definition)).compare(benchmarkOperation(batch.queries.first().source), repeats = 0)

        assertNull(comparison.old.medianMicros)
        assertNull(comparison.new.medianMicros)
    }

    @Test
    fun `a failure outside engine setup is described as shared`() {
        assertEquals("shared: IllegalStateException: boom", setupFailureSignature(IllegalStateException("boom")))
    }

    @Test
    fun `running a suite writes its summary and findings`(
        @TempDir output: Path,
    ) {
        StoredSuiteEngineComparison.main(arrayOf(output.toString(), "--repeats", "1", SUITE))

        val summary = ObjectMapper().readTree(output.resolve("summary.json").toFile()).single()
        assertEquals(SUITE, summary.path("suite").asText())
        assertEquals(suite.batches.sumOf { it.queries.size }, summary.path("cases").asInt())
        assertTrue(Files.readString(output.resolve("findings.md")).contains("| $SUITE |"))
        assertTrue(Files.exists(output.resolve("$SUITE-mismatches.json")))
    }

    private fun QueryComparison.rejected(): Boolean =
        listOf(old, new).any { run -> ((run.response as? Map<*, *>)?.get("errors") as? List<*>).orEmpty().any { error -> "ValidationError" in error.toString() } }

    private companion object {
        const val SUITE = "node"
    }
}
