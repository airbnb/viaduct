@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.runtime2.arbitrary.ResolverFragmentDepth
import viaduct.engine.runtime2.coverage.CoverageCandidate
import viaduct.engine.runtime2.coverage.ResolverCoverageRequirement
import viaduct.engine.runtime2.coverage.ResolverTestSuiteMaintenance
import viaduct.engine.runtime2.coverage.suiteBatchIdOf
import viaduct.engine.runtime2.propertytest.MANIFEST_ENTRY
import viaduct.engine.runtime2.propertytest.ResolverTestSuite
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition
import viaduct.engine.runtime2.propertytest.StoredBatchFeature
import viaduct.engine.runtime2.propertytest.batchesUsing
import viaduct.engine.runtime2.propertytest.readResolverTestSuiteParts
import viaduct.engine.runtime2.propertytest.sdlEntry
import viaduct.engine.runtime2.propertytest.shardEntry
import viaduct.engine.runtime2.propertytest.suiteArchiveResource
import viaduct.engine.runtime2.propertytest.withGenerationConfig

class ResolverTestSuiteMaintenanceTest {
    private val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
    private val suites = listOf(definition, ResolverTestSuiteDefinition.NODE)

    @Test
    fun `dropping a feature removes only the batches that use it and refuses to remove every batch`() {
        val root = storedCopy()
        val archive = Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id)))

        ResolverTestSuiteMaintenance.dropUsing(root, StoredBatchFeature.PARENT_READING_INPUTS, definition)
        val everyBatch = assertThrows(IllegalArgumentException::class.java) { ResolverTestSuiteMaintenance.dropUsing(root, StoredBatchFeature.LIST_OUTPUTS, definition) }

        assertTrue(archive.contentEquals(Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id)))), "dropping an unused feature rewrote the suite")
        assertTrue(everyBatch.message.orEmpty().contains("no batch survives"), everyBatch.message)

        ResolverTestSuiteMaintenance.dropUsing(root, StoredBatchFeature.ABSTRACT_TYPE_RESOLVER_FRAGMENTS, definition)

        val stored = ResolverTestSuite.load(definition)
        val survivors = stored.batches.map { it.id } - stored.batchesUsing(StoredBatchFeature.ABSTRACT_TYPE_RESOLVER_FRAGMENTS).toSet()
        val dropped = ResolverTestSuite.load(definition, root)
        assertEquals(survivors, dropped.batches.map { it.id })
        val keptEntries = setOf(MANIFEST_ENTRY) + dropped.batches.map { sdlEntry(it.schema) } + dropped.batches.map { shardEntry(it.id) }
        assertEquals(keptEntries, root.archiveEntries().keys, "the written archive must hold only the surviving shards and the schemas they use")
    }

    @Test
    fun `dropping across suites writes nothing on a dry run or when a suite would lose every batch`() {
        val root = storedCopy(definitions = suites)
        val before = root.archiveEntries(suites)

        val dryRun = ResolverTestSuiteMaintenance.dropUsingAll(root, StoredBatchFeature.LIST_OUTPUTS, dryRun = true, definitions = suites)
        val afterDryRun = root.archiveEntries(suites)
        val refused = assertThrows(IllegalArgumentException::class.java) { ResolverTestSuiteMaintenance.dropUsingAll(root, StoredBatchFeature.LIST_OUTPUTS, definitions = suites) }

        assertTrue(dryRun.single { it.definition == definition }.dropsEveryBatch, "a dry run must report a suite that would lose every batch")
        assertEquals(before, afterDryRun, "a dry run rewrote a suite")
        assertTrue(refused.message.orEmpty().contains(definition.id), refused.message)
        assertTrue(refused.message.orEmpty().contains("no suite was changed"), refused.message)
        assertEquals(before, root.archiveEntries(suites), "a refused drop rewrote a suite")
    }

    @Test
    fun `dropping across suites skips unstored suites and removes the batches each stored suite uses`() {
        val root = storedCopy(definitions = suites)
        val feature = StoredBatchFeature.ABSTRACT_TYPE_RESOLVER_FRAGMENTS
        val originals = suites.associateWith { ResolverTestSuite.load(it) }

        val drops = ResolverTestSuiteMaintenance.dropUsingAll(root, feature, definitions = suites + ResolverTestSuiteDefinition.EMPTY_OBJECT_FRAGMENT)

        assertEquals(suites, drops.map { it.definition })
        assertEquals(suites.map { originals.getValue(it).batchesUsing(feature) }, drops.map { it.affected })
        assertTrue(drops.any { it.affected.isNotEmpty() }, "a suite must use ${feature.id} for this test to check the drop")
        drops.forEach { drop ->
            assertEquals(originals.getValue(drop.definition).batches.map { it.id } - drop.affected.toSet(), ResolverTestSuite.load(drop.definition, root).batches.map { it.id })
        }
    }

    @Test
    fun `topping up after a removal keeps the surviving batches and adds a generation without the feature`() {
        val root = storedCopy()
        ResolverTestSuiteMaintenance.dropUsing(root, StoredBatchFeature.ABSTRACT_TYPE_RESOLVER_FRAGMENTS, definition)
        val dropped = ResolverTestSuite.load(definition, root)
        val survivors = dropped.batches

        val selection = ResolverTestSuiteMaintenance.add(root, definition, seed = 2026111901L, schemas = 20, without = StoredBatchFeature.ABSTRACT_TYPE_RESOLVER_FRAGMENTS)

        val topped = ResolverTestSuite.load(definition, root)
        val added = topped.batches.drop(survivors.size)
        assertTrue(added.isNotEmpty(), "the top-up must add a generation for this test to check it")
        assertEquals(survivors, topped.batches.take(survivors.size))
        assertEquals(selection.addedBatchIds.map(::suiteBatchIdOf), added.map { it.id })
        assertTrue(added.all { it.generation == dropped.nextGenerationId() })
        assertEquals(emptyList<String>(), topped.batchesUsing(StoredBatchFeature.ABSTRACT_TYPE_RESOLVER_FRAGMENTS))
        assertEquals(selection.infeasibleRequirements, selection.unmetRequirements)
        assertEquals(emptySet<ResolverCoverageRequirement>(), selection.underspreadRequirements)
    }

    @Test
    fun `adding a pool that closes no shortfall writes nothing, unless the definition has config no generation records`() {
        // A two-batch suite keeps the stored measurement cheap; excluding list outputs empties the pool, since every object-fragment batch has them.
        val root = storedCopy(batches = 2)
        val archive = root.archiveEntries()
        val generations = ResolverTestSuite.load(definition, root).generations

        fun addFromEmptyPool() = ResolverTestSuiteMaintenance.add(root, definition, seed = 2026112501L, schemas = 2, without = StoredBatchFeature.LIST_OUTPUTS)

        val nothingAdded = addFromEmptyPool()
        val afterNothingAdded = root.archiveEntries()
        ResolverTestSuite.fromEntries(definition, archive.withGenerationConfig { it.copy(integers = it.integers + (ResolverFragmentDepth.wireName to 1)) }, checkConfigDrift = false).writeTo(root)
        val drifted = assertThrows(IllegalStateException::class.java) { addFromEmptyPool() }.message.orEmpty()

        assertEquals(emptyList<String>(), nothingAdded.addedBatchIds)
        assertEquals(archive.keys, afterNothingAdded.keys)
        assertTrue(archive.all { (name, bytes) -> bytes.contentEquals(afterNothingAdded.getValue(name)) }, "adding nothing rewrote the suite")
        assertTrue(drifted.contains("resolverFragmentDepth=3 (recorded 1)"), drifted)
        assertTrue(drifted.contains("no pool batch adds coverage"), drifted)
        assertEquals(generations.map { it.id }, ResolverTestSuite.load(definition, root, checkConfigDrift = false).generations.map { it.id })
    }

    @Test
    fun `a pool without a feature never replays the batches that use it and keeps the others at their pool positions`(): Unit =
        runBlocking {
            val feature = StoredBatchFeature.ABSTRACT_TYPE_RESOLVER_FRAGMENTS
            val counts = definition.counts.copy(schemas = 8)
            val full = CoverageCandidate.Generated(definition, seed = 2026112502L, counts = counts, generation = "g2").batches()
            val pool = CoverageCandidate.Generated(definition, seed = 2026112502L, counts = counts, generation = "g2", excluding = feature.uses)
            val replayed = linkedSetOf<String>()

            pool.replay { _, _, id -> replayed += suiteBatchIdOf(id.batchId) }

            val kept = full.filterNot { feature.uses(it.batch) }.map { it.id }
            assertTrue(kept.isNotEmpty() && kept.size < full.size, "the pool must hold batches with and without ${feature.id}")
            assertEquals(kept, pool.batches().map { it.id })
            assertEquals(kept, replayed.toList())
        }

    @Test
    fun `adding refuses a seed a generation already used, since its pool would repeat stored batches`() {
        val root = storedCopy()
        val seed = ResolverTestSuite.load(definition).generations.first().seed

        val reused = assertThrows(IllegalArgumentException::class.java) { ResolverTestSuiteMaintenance.add(root, definition, seed = seed, schemas = 1) }

        assertTrue(reused.message.orEmpty().contains("generation g1 already used seed $seed"), reused.message)
    }

    private fun storedCopy(
        batches: Int? = null,
        definitions: List<ResolverTestSuiteDefinition> = listOf(definition),
    ): Path =
        Files.createTempDirectory("resolver-test-suite-maintenance").also { root ->
            definitions.forEach { suite ->
                val stored = ResolverTestSuite.load(suite)
                // The newest batch stays, since it is the one that records the definition's current config.
                (if (batches == null) stored else stored.retaining((stored.batches.take(batches - 1) + stored.batches.last()).map { it.id })).writeTo(root)
            }
        }

    private fun Path.archiveEntries(): Map<String, ByteArray> = readResolverTestSuiteParts(definition.id, this)

    // Lists compare by content where ByteArrays would compare by identity.
    private fun Path.archiveEntries(definitions: List<ResolverTestSuiteDefinition>): Map<String, Map<String, List<Byte>>> =
        definitions.associate { suite -> suite.id to readResolverTestSuiteParts(suite.id, this).mapValues { it.value.toList() } }
}
