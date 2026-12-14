@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.propertytest

import graphql.language.AstPrinter
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import viaduct.engine.runtime2.arbitrary.ArbitraryQuery
import viaduct.engine.runtime2.arbitrary.ArbitraryRegistry
import viaduct.engine.runtime2.arbitrary.ArbitrarySchema
import viaduct.engine.runtime2.arbitrary.FieldDefinitionSpec
import viaduct.engine.runtime2.arbitrary.GeneratorConfigData
import viaduct.engine.runtime2.arbitrary.MaxSelectionDepth
import viaduct.engine.runtime2.arbitrary.RESOLVER_TEST_CASE_ID_PROPERTY
import viaduct.engine.runtime2.arbitrary.RESOLVER_TEST_CASE_MARKER_PROPERTY
import viaduct.engine.runtime2.arbitrary.RESOLVER_TEST_CASE_PROPERTY
import viaduct.engine.runtime2.arbitrary.RESOLVER_TEST_SEED_PROPERTY
import viaduct.engine.runtime2.arbitrary.ResolverFragmentDepth
import viaduct.engine.runtime2.arbitrary.ResolverTestBatch
import viaduct.engine.runtime2.arbitrary.ResolverTestRun
import viaduct.engine.runtime2.arbitrary.SelectiveNodeResolversEnabled
import viaduct.engine.runtime2.arbitrary.TestCaseCount
import viaduct.engine.runtime2.arbitrary.generateResolverTestBatches
import viaduct.engine.runtime2.arbitrary.withResolverProperties
import viaduct.engine.runtime2.resolution.ResolutionBroadStressProfile
import viaduct.utils.string.sha256Hash

class ResolverTestSuiteTest {
    @Test
    fun `forProfile picks the configured variant and a selected case's own variant`(): Unit =
        runBlocking {
            val standard = ResolverTestSuiteDefinition.RESOLUTION_TYPE_CHECKER_SUCCESS
            val stress = ResolverTestSuiteDefinition.RESOLUTION_TYPE_CHECKER_SUCCESS_STRESS
            val node = ResolverTestSuiteDefinition.NODE

            fun lookup(definition: ResolverTestSuiteDefinition) = ResolverTestSuiteDefinition.forProfile(definition.profile, definition.config, definition.fieldCheckerMode, definition.typeCheckerMode)
            val stressCase = ResolverTestCaseId(stress.id, "b001", "000000").toString()

            assertEquals(standard, lookup(standard))
            withResolverProperties(RESOLVER_TEST_SUITE_VARIANT_PROPERTY to "stress") {
                assertEquals(stress, lookup(standard))
                assertFailsWith<IllegalArgumentException> { lookup(node) }
            }
            withResolverProperties(RESOLVER_TEST_CASE_ID_PROPERTY to stressCase) {
                assertEquals(stress, lookup(standard))
                assertEquals(node, lookup(node))
            }
            withResolverProperties(RESOLVER_TEST_SUITE_VARIANT_PROPERTY to "huge") {
                assertFailsWith<IllegalArgumentException> { lookup(standard) }
            }
        }

    @Test
    fun `a stored stress suite counts as stress-sized`(): Unit =
        runBlocking {
            suspend fun replayFirstCase(definition: ResolverTestSuiteDefinition): ResolverTestRun {
                val suite = ResolverTestSuite.load(definition)
                return suite.replay(suite.testCaseIds().first()) { _, _ -> }
            }

            assertTrue(replayFirstCase(ResolverTestSuiteDefinition.RESOLUTION_TYPE_CHECKER_MIXED_STRESS).stressSized)
            assertFalse(replayFirstCase(ResolverTestSuiteDefinition.RESOLUTION_TYPE_CHECKER_MIXED).stressSized)
            val live = ResolverTestRun(profile = "p", seed = 1L, attemptedCases = 1, counts = TestCaseCount(1, 1), selectedCase = null, sizeOverridden = true)
            assertTrue(live.stressSized)
            assertFalse(live.copy(sizeOverridden = false).stressSized)
        }

    @Test
    fun `shard codec reproduces broad generated batches exactly`(): Unit =
        runBlocking {
            ResolutionBroadStressProfile.entries.forEach { profile ->
                val batch = generateResolverTestBatches(TestCaseCount(1, 2), profile.config, seed = 7L).single()

                val shard = ResolverTestShardCodec.encode("b001", batch)
                val decoded = ResolverTestShardCodec.decode("b001", shard.sdl, shard.json)

                assertEquals(batch.snapshot(), decoded.snapshot(), "profile ${profile.id}")
                assertTrue(ResolverTestShardCodec.encode("b001", decoded).json.contentEquals(shard.json), "profile ${profile.id}")
                assertEquals(ResolverTestShardCodec.ids(batch), ResolverTestShardCodec.ids(decoded), "profile ${profile.id}")
            }
        }

    @Test
    fun `shard codec drops identical queries and keeps the first copies in order`(): Unit =
        runBlocking {
            val batch = generateResolverTestBatches(TestCaseCount(1, 2), ResolutionBroadStressProfile.entries.first().config, seed = 7L).single()
            val repeated = batch.copy(queries = listOf(batch.queries[1], batch.queries[1], batch.queries[0]))

            val unique = ResolverTestShardCodec.withoutDuplicates(repeated)

            assertEquals(listOf(batch.queries[1], batch.queries[0]).map(ArbitraryQuery::snapshot), unique.queries.map(ArbitraryQuery::snapshot))
            val ids = ResolverTestShardCodec.ids(repeated)
            assertEquals(ids.queries[0], ids.queries[1])
        }

    @Test
    fun `materializer keeps every batch that shares a schema and stores the schema once`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val batch = generateResolverTestBatches(TestCaseCount(1, 2), ResolutionBroadStressProfile.entries.first().config, seed = 7L).single()
            val first = batch.copy(queries = listOf(batch.queries[0]))
            val second = batch.copy(queries = listOf(batch.queries[1]))
            val root = Files.createTempDirectory("resolver-test-suite")

            ResolverTestSuiteMaterializer.write(root, definition, listOf(first, second))

            val entries = readResolverTestSuiteArchive(Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id))))
            val manifest = PropertyTestJson.read<ResolverTestSuiteManifest>(entries.getValue(MANIFEST_ENTRY).inputStream())
            val schemaId = ResolverTestShardCodec.ids(batch).schema
            assertEquals(listOf(ResolverTestSuiteSchema(schemaId, ResolverTestShardCodec.encode("b001", batch).sdl.sha256Hash())), manifest.schemas)
            assertEquals(listOf("g1-b001", "g1-b002"), manifest.batches.map(ResolverTestSuiteBatch::id))
            assertEquals(listOf("b001", "b002"), manifest.batches.map(ResolverTestSuiteBatch::poolBatch))
            assertEquals(listOf(ResolverTestSuiteGeneration.of(definition, FIRST_GENERATION_ID)), manifest.generations)
            assertEquals(listOf(ResolverTestShardCodec.ids(first), ResolverTestShardCodec.ids(second)), manifest.batches.map(ResolverTestSuiteBatch::ids))
            assertTrue(manifest.batches[0].queries != manifest.batches[1].queries)
            assertEquals(listOf("batch-g1-b001.json.gz", "batch-g1-b002.json.gz", "manifest.json", "schema-$schemaId.graphqls.gz"), entries.keys.sorted())
            val archive = Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id)))
            ResolverTestSuiteMaterializer.write(root, definition, listOf(first, second))
            assertTrue(archive.contentEquals(Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id)))), "rewriting a suite changed its archive bytes")
        }

    @Test
    fun `materializer splits a large suite into parts that merge back and removes stale parts`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val batches = generateResolverTestBatches(TestCaseCount(4, 2), ResolutionBroadStressProfile.entries.first().config, seed = 7L)
            val root = Files.createTempDirectory("resolver-test-suite-parts")
            val readPart = { resource: String -> root.resolve(resource).takeIf(Files::exists)?.let(Files::readAllBytes) }
            ResolverTestSuiteMaterializer.write(root, definition, batches)
            val whole = readResolverTestSuiteArchive(Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id))))
            val partBytes = whole.values.maxOf(ByteArray::size) * 2 + 1_000

            ResolverTestSuiteMaterializer.write(root, definition, batches, partBytes)

            val parts = generateSequence(1) { part -> part + 1 }.map { part -> root.resolve(suiteArchiveResource(definition.id, part)) }.takeWhile(Files::exists).toList()
            assertTrue(parts.size > 1, "expected several parts, found ${parts.size}")
            assertTrue(parts.all { part -> Files.size(part) <= partBytes })
            val merged = readResolverTestSuiteParts(definition.id, readPart)
            assertEquals(whole.keys, merged.keys)
            assertTrue(whole.all { (name, bytes) -> merged.getValue(name).contentEquals(bytes) })

            ResolverTestSuiteMaterializer.write(root, definition, batches)

            assertFalse(Files.exists(root.resolve(suiteArchiveResource(definition.id, 2))), "rewriting as one part left a stale part 2")
            Files.copy(root.resolve(suiteArchiveResource(definition.id)), root.resolve(suiteArchiveResource(definition.id, 2)))
            assertContains(assertFailsWith<IllegalStateException> { readResolverTestSuiteParts(definition.id, readPart) }.message.orEmpty(), "more than one part")
        }

    @Test
    fun `retaining batches keeps their IDs and only the schemas they use`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val pool = generatedSuite(definition, 3)
            val kept = pool.batches[2]

            val pruned = pool.retaining(listOf(kept.id))
            val root = Files.createTempDirectory("resolver-test-suite")
            pruned.writeTo(root)

            assertEquals(listOf(kept), pruned.batches)
            assertEquals(pool.generations, pruned.generations)
            assertEquals(pruned.caseCount, pruned.testCaseIds().size)
            assertEquals(ResolverTestShardCodec.ids(pool.loadShard(kept.id)), ResolverTestShardCodec.ids(pruned.loadShard(kept.id)))
            val entries = readResolverTestSuiteArchive(Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id))))
            assertEquals(setOf(MANIFEST_ENTRY, sdlEntry(kept.schema), shardEntry(kept.id)), entries.keys)
            assertContains(assertFailsWith<IllegalArgumentException> { pool.retaining(listOf("b999")) }.message.orEmpty(), "b999")
            assertFailsWith<IllegalArgumentException> { pool.retaining(emptyList()) }
        }

    @Test
    fun `retaining keeps a schema a dropped batch shared with a kept one and removes a schema only dropped batches used`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val (shared, other) = generateResolverTestBatches(TestCaseCount(2, 2), ResolutionBroadStressProfile.entries.first().config, seed = 7L)
            val suite = ResolverTestSuite.fromGenerated(definition, listOf(shared.copy(queries = listOf(shared.queries[0])), shared.copy(queries = listOf(shared.queries[1])), other))
            val (dropped, kept, orphaning) = suite.batches
            assertEquals(dropped.schema, kept.schema)
            assertTrue(orphaning.schema != kept.schema)

            val entries = readResolverTestSuiteArchive(suite.retaining(listOf(kept.id)).parts().single())

            assertEquals(setOf(MANIFEST_ENTRY, sdlEntry(kept.schema), shardEntry(kept.id)), entries.keys)
        }

    @Test
    fun `a generation whose batches were all dropped stays recorded and generations must be listed in order`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val entries = generatedSuite(definition, schemas = 3, queriesPerSchema = 2).parts().single().let(::readResolverTestSuiteArchive)

            fun withGenerations(ids: List<String>): Map<String, ByteArray> {
                val manifest = PropertyTestJson.read<ResolverTestSuiteManifest>(entries.getValue(MANIFEST_ENTRY).inputStream())
                val first = manifest.generations.single()
                return entries + (MANIFEST_ENTRY to PropertyTestJson.write(manifest.copy(generations = ids.map { id -> first.copy(id = id) })).toByteArray())
            }

            val emptied = ResolverTestSuite.fromEntries(definition, withGenerations(listOf("g1", "g2")))

            assertEquals(listOf("g1", "g2"), emptied.retaining(emptied.batches.map(ResolverTestSuiteBatch::id).take(1)).generations.map(ResolverTestSuiteGeneration::id))
            assertContains(assertFailsWith<IllegalArgumentException> { ResolverTestSuite.fromEntries(definition, withGenerations(listOf("g2", "g1"))) }.message.orEmpty(), "in order")
            assertContains(assertFailsWith<IllegalArgumentException> { ResolverTestSuite.fromEntries(definition, withGenerations(listOf("g1", "g3"))) }.message.orEmpty(), "in order")
        }

    @ParameterizedTest
    @EnumSource(ResolverTestSuiteDefinition::class)
    fun `stored suite loads every shard`(definition: ResolverTestSuiteDefinition) {
        val suite = ResolverTestSuite.load(definition)

        val batches = suite.batches.map { batch -> suite.loadShard(batch.id) }

        assertEquals(suite.caseCount, batches.sumOf { batch -> batch.queries.size })
        assertEquals(suite.caseCount, suite.testCaseIds().toSet().size)
    }

    @Test
    fun `a legacy test case ID selects its first-generation batch`(): Unit =
        runBlocking {
            val suite = ResolverTestSuite.load(ResolverTestSuiteDefinition.OBJECT_FRAGMENT)
            val batch = suite.batches[3]
            val legacy = ResolverTestCaseId(suite.definition.id, batch.poolBatch, batch.queries[2])
            val visited = mutableListOf<String?>()

            val run = suite.replay(legacy) { _, testCase -> visited += testCase.testCaseId }

            assertEquals(1, run.attemptedCases)
            assertEquals(listOf<String?>(ResolverTestCaseId(suite.definition.id, batch.id, batch.queries[2]).toString()), visited)
            assertEquals(ResolverTestShardCodec.ids(suite.loadShard(batch.id)), ResolverTestShardCodec.ids(suite.loadShard(batch.poolBatch)))
        }

    @Test
    fun `a stored suite outlives config keys its definition leaves at their defaults`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val suite = generatedSuite(definition, schemas = 3, queriesPerSchema = 2)
            val entries = suite.parts().single().let(::readResolverTestSuiteArchive)

            val predatesKey = entries.withGenerationConfig { config -> config.copy(booleans = config.booleans - SelectiveNodeResolversEnabled.wireName) }
            val otherDefault = entries.withGenerationConfig { config -> config.copy(integers = config.integers + (MaxSelectionDepth.wireName to 7)) }
            val drifted = entries.withGenerationConfig { config -> config.copy(integers = config.integers + (ResolverFragmentDepth.wireName to 1)) }
            val missingExplicit = entries.withGenerationConfig { config -> config.copy(integers = config.integers - ResolverFragmentDepth.wireName) }

            assertEquals(suite.batches, ResolverTestSuite.fromEntries(definition, predatesKey).batches)
            assertEquals(suite.batches, ResolverTestSuite.fromEntries(definition, otherDefault).batches)
            val driftFailure = assertFailsWith<IllegalArgumentException> { ResolverTestSuite.fromEntries(definition, drifted) }.message.orEmpty()
            assertContains(driftFailure, "resolverFragmentDepth=3 (recorded 1)")
            assertContains(driftFailure, "latest generation with batches, g1")
            assertContains(driftFailure, "ResolverTestSuiteMaintenance add")
            // The maintenance tool loads a drifted suite so it can record the definition's config as a new generation, after which it loads normally.
            val behind = ResolverTestSuite.fromEntries(definition, drifted, checkConfigDrift = false)
            val counts = TestCaseCount(schemas = 1, queriesPerSchema = 2)
            val caughtUp = behind.appending(
                ResolverTestSuiteGeneration.of(definition, behind.nextGenerationId()).copy(seed = 7L, counts = counts),
                generateResolverTestBatches(counts, definition.config, 7L),
                listOf("b001")
            )
            assertEquals(suite.batches.size + 1, ResolverTestSuite.fromEntries(definition, readResolverTestSuiteArchive(caughtUp.parts().single())).batches.size)
            // A record that predates a key the definition sets reads as the key's default, so the definition's value is drift.
            assertContains(assertFailsWith<IllegalArgumentException> { ResolverTestSuite.fromEntries(definition, missingExplicit) }.message.orEmpty(), "resolverFragmentDepth=3 (recorded 2)")
        }

    @Test
    fun `config drift compares against the newest generation that still holds batches`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val suite = generatedSuite(definition, schemas = 3, queriesPerSchema = 2)
            val counts = TestCaseCount(schemas = 1, queriesPerSchema = 2)
            val recorded = GeneratorConfigData.from(definition.id, definition.config).let { config -> config.copy(integers = config.integers + (ResolverFragmentDepth.wireName to 1)) }
            val drifted = suite.appending(ResolverTestSuiteGeneration(suite.nextGenerationId(), 7L, counts, recorded), generateResolverTestBatches(counts, definition.config, 7L), listOf("b001"))

            val driftFailure = assertFailsWith<IllegalArgumentException> { ResolverTestSuite.fromEntries(definition, readResolverTestSuiteArchive(drifted.parts().single())) }.message.orEmpty()
            val orphaned = ResolverTestSuite.fromEntries(definition, readResolverTestSuiteArchive(drifted.retaining(suite.batches.map(ResolverTestSuiteBatch::id)).parts().single()))

            assertContains(driftFailure, "latest generation with batches, g2")
            assertEquals(listOf("g1", "g2"), orphaned.generations.map(ResolverTestSuiteGeneration::id))
            assertEquals("g1", orphaned.latestStoredGeneration.id)
        }

    @Test
    fun `a stored suite derives from its definition's pool until a batch is dropped or a generation added`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.EMPTY_OBJECT_FRAGMENT
            val stored = generatedSuite(definition, schemas = definition.counts.schemas).retainingDefinitionBatches()
            val counts = TestCaseCount(schemas = 1, queriesPerSchema = 2)
            val generation = ResolverTestSuiteGeneration(stored.nextGenerationId(), 7L, counts, GeneratorConfigData.from(definition.id, definition.config))

            val appended = stored.appending(generation, generateResolverTestBatches(counts, definition.config, 7L), listOf("b001"))

            assertTrue(stored.derivesFromDefinitionPool())
            assertFalse(stored.retaining(stored.batches.drop(1).map(ResolverTestSuiteBatch::id)).derivesFromDefinitionPool())
            assertFalse(appended.derivesFromDefinitionPool())
        }

    @Test
    fun `loading rejects an archive in another format`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val entries = generatedSuite(definition, schemas = 3, queriesPerSchema = 2).parts().single().let(::readResolverTestSuiteArchive)
            val version3 = entries + (MANIFEST_ENTRY to """{"formatVersion":3,"id":"${definition.id}"}""".toByteArray())

            val failure = assertFailsWith<IllegalArgumentException> { ResolverTestSuite.fromEntries(definition, version3) }.message.orEmpty()

            assertContains(failure, "formatVersion 3; expected $RESOLVER_TEST_SUITE_FORMAT_VERSION")
        }

    @Test
    fun `appending a generation keeps every stored entry byte for byte and names its batches by generation`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val suite = generatedSuite(definition, schemas = 3, queriesPerSchema = 2)
            val counts = TestCaseCount(schemas = 2, queriesPerSchema = 2)
            val generated = generateResolverTestBatches(counts, definition.config, 7L)
            val generation = ResolverTestSuiteGeneration(suite.nextGenerationId(), 7L, counts, GeneratorConfigData.from(definition.id, definition.config))

            val appended = suite.appending(generation, generated, listOf("b001", "b002"))

            assertEquals("g2", generation.id)
            assertEquals(suite.batches, appended.batches.take(suite.batches.size))
            assertEquals(listOf("g2-b001", "g2-b002"), appended.batches.drop(suite.batches.size).map(ResolverTestSuiteBatch::id))
            assertEquals(suite.generations + generation, appended.generations)
            val before = readResolverTestSuiteArchive(suite.parts().single())
            val after = readResolverTestSuiteArchive(appended.parts().single())
            before.filterKeys { it != MANIFEST_ENTRY }.forEach { (name, bytes) -> assertTrue(bytes.contentEquals(after.getValue(name)), name) }
            val reloaded = ResolverTestSuite.fromEntries(definition, after)
            generated.forEachIndexed { offset, batch ->
                assertEquals(ResolverTestShardCodec.ids(ResolverTestShardCodec.withoutDuplicates(batch)), ResolverTestShardCodec.ids(reloaded.loadShard("g2-b00${offset + 1}")))
            }
            val appendedCase = ResolverTestCaseId(definition.id, "g2-b002", reloaded.batches.last().queries.last())
            val coordinates = mutableListOf<String>()
            reloaded.replay(appendedCase) { _, testCase -> coordinates += testCase.coordinates?.summary().orEmpty() }
            // An appended case replays at its own pool coordinates, not its archive position, so growing a suite never puts it out of bounds.
            assertEquals(listOf<String>("profile=object-fragment seed=7 S=2 Q=2"), coordinates)
            // A first-generation case in the same suite still replays with its own generation's seed.
            val storedCase = ResolverTestCaseId(definition.id, "g1-b003", reloaded.batches[2].queries.first())
            val storedCoordinates = mutableListOf<String>()
            reloaded.replay(storedCase) { _, testCase -> storedCoordinates += testCase.coordinates?.summary().orEmpty() }
            assertEquals(listOf<String>("profile=object-fragment seed=${definition.seed} S=3 Q=1"), storedCoordinates)
            assertEquals("g3", reloaded.nextGenerationId())
            val withoutG2 = reloaded.retaining(suite.batches.map(ResolverTestSuiteBatch::id))
            assertEquals(suite.batches, withoutG2.batches)
            assertEquals(appended.generations, withoutG2.generations)
            assertEquals("g3", withoutG2.nextGenerationId(), "a generation whose batches were all dropped must not be reused")
            assertContains(assertFailsWith<IllegalArgumentException> { appended.appending(generation, generated, listOf("b001")) }.message.orEmpty(), "already holds generation g2")
        }

    @Test
    fun `the feature index reads from the stored shards the features their generated batches use`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val generated = generateResolverTestBatches(TestCaseCount(8, 1), definition.config, definition.seed)
            val suite = ResolverTestSuite.fromGenerated(definition, generated)

            val expected = StoredBatchFeature.entries.associateWith { feature -> suite.batches.zip(generated).filter { (_, batch) -> feature.uses(batch) }.map { (stored, _) -> stored.id } }

            assertEquals(generated.size, suite.batches.size)
            assertEquals(expected, StoredBatchFeature.entries.associateWith { feature -> suite.batchesUsing(feature) })
            assertTrue(expected.values.any { it.isNotEmpty() && it.size < suite.batches.size }, "the fixture must have a feature some batches use and others do not")
        }

    @Test
    fun `materializer keeps a stored suite unless asked to regenerate it`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.EMPTY_OBJECT_FRAGMENT
            val root = Files.createTempDirectory("resolver-test-suite")
            generatedSuite(definition, schemas = 3, queriesPerSchema = 2).writeTo(root)
            val stored = Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id)))

            val kept = assertFailsWith<IllegalArgumentException> { ResolverTestSuiteMaterializer.main(arrayOf(root.toString(), definition.id)) }.message.orEmpty()
            val unscoped = assertFailsWith<IllegalArgumentException> { ResolverTestSuiteMaterializer.main(arrayOf(root.toString(), "--regenerate")) }.message.orEmpty()

            assertContains(kept, "already stored; pass --regenerate")
            assertContains(unscoped, "requires the suite IDs")
            assertTrue(stored.contentEquals(Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id)))))

            ResolverTestSuiteMaterializer.main(arrayOf(root.toString(), "--regenerate", definition.id))

            val regenerated = ResolverTestSuite.fromEntries(definition, readResolverTestSuiteArchive(Files.readAllBytes(root.resolve(suiteArchiveResource(definition.id)))))
            assertEquals(definition.retainedBatches.size.takeIf { it > 0 } ?: definition.counts.schemas, regenerated.batches.size)
            assertEquals(listOf(ResolverTestSuiteGeneration.of(definition, FIRST_GENERATION_ID)), regenerated.generations)
        }

    @Test
    fun `stored suite replays one case by ID without earlier shards`(): Unit =
        runBlocking {
            val suite = ResolverTestSuite.load(ResolverTestSuiteDefinition.OBJECT_FRAGMENT)
            val batch = suite.batches[3]
            val selected = ResolverTestCaseId(suite.definition.id, batch.id, batch.queries[2])
            val expectedQuery = suite.loadShard(batch.id).queries[2].source
            val visited = mutableListOf<String>()

            val run =
                suite.replay(selected) { _, testCase ->
                    visited += "${testCase.testCaseId} ${testCase.coordinates?.summary()} ${testCase.query.source == expectedQuery}"
                }

            assertEquals(1, run.attemptedCases)
            assertEquals(listOf("$selected profile=object-fragment seed=1 S=56 Q=3 true"), visited)
            assertEquals(selected.toString(), run.selectedTestCase)
            assertTrue(run.stored && run.singleCase)
        }

    @Test
    fun `configured test case runs only in its suite`(): Unit =
        runBlocking {
            val selected = ResolverTestSuite.load(ResolverTestSuiteDefinition.OBJECT_FRAGMENT).testCaseIds().last()
            val visited = mutableListOf<String?>()

            withResolverProperties(RESOLVER_TEST_CASE_ID_PROPERTY to selected.toString()) {
                val run = checkResolverTestSuite(ResolverTestSuiteDefinition.OBJECT_FRAGMENT) { _, testCase -> visited += testCase.testCaseId }
                val unselected = checkResolverTestSuite(ResolverTestSuiteDefinition.NODE) { _, testCase -> visited += testCase.testCaseId }

                assertEquals(1, run.attemptedCases)
                assertEquals(0, unselected.attemptedCases)
                unselected.requireCoverage(false, "A suite that does not hold the selected case checks no coverage")
            }

            assertEquals(listOf<String?>(selected.toString()), visited)
        }

    @Test
    fun `only the suite that runs the selected case writes the run marker`(): Unit =
        runBlocking {
            val selected = ResolverTestSuite.load(ResolverTestSuiteDefinition.OBJECT_FRAGMENT).testCaseIds().first()
            val marker = Files.createTempDirectory("resolver-test-case").resolve("ran.txt")

            withResolverProperties(RESOLVER_TEST_CASE_ID_PROPERTY to selected.toString(), RESOLVER_TEST_CASE_MARKER_PROPERTY to marker.toString()) {
                checkResolverTestSuite(ResolverTestSuiteDefinition.NODE) { _, _ -> }
                assertFalse(Files.exists(marker))

                checkResolverTestSuite(ResolverTestSuiteDefinition.OBJECT_FRAGMENT) { _, _ -> }
            }

            assertEquals("$selected\n", Files.readString(marker))
        }

    @Test
    fun `configured test case rejects unknown suites and removed cases`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val existing = ResolverTestSuite.load(definition).testCaseIds().first()
            val failures =
                listOf(
                    existing.copy(suite = "no-such-suite"),
                    existing.copy(batch = "b999"),
                    existing.copy(query = "000000"),
                ).map { selected ->
                    withResolverProperties(RESOLVER_TEST_CASE_ID_PROPERTY to selected.toString()) {
                        assertFailsWith<IllegalArgumentException> { checkResolverTestSuite(definition) { _, _ -> } }.message.orEmpty()
                    }
                }

            assertContains(failures[0], "unknown resolver test suite no-such-suite")
            assertContains(failures[1], "holds no batch b999")
            assertContains(failures[2], "holds no query 000000")
            failures.drop(1).forEach { failure -> assertContains(failure, "removed or never existed") }
        }

    @Test
    fun `stored suite rejects positional case selection and test cases on live runs`(): Unit =
        runBlocking {
            val definition = ResolverTestSuiteDefinition.OBJECT_FRAGMENT
            val positional =
                withResolverProperties(RESOLVER_TEST_CASE_PROPERTY to "1:1") {
                    assertFailsWith<IllegalArgumentException> { checkResolverTestSuite(definition) { _, _ -> } }
                }
            val live =
                withResolverProperties(RESOLVER_TEST_SEED_PROPERTY to "1", RESOLVER_TEST_CASE_ID_PROPERTY to ResolverTestSuite.load(definition).testCaseIds().first().toString()) {
                    assertFailsWith<IllegalArgumentException> { checkResolverTestSuite(definition) { _, _ -> } }
                }

            assertContains(positional.message.orEmpty(), RESOLVER_TEST_CASE_ID_PROPERTY)
            assertContains(live.message.orEmpty(), "unset the configured seed and size")
        }

    @Test
    fun `stored case failure names its test case and rerun command`(): Unit =
        runBlocking {
            val suite = ResolverTestSuite.load(ResolverTestSuiteDefinition.OBJECT_FRAGMENT)
            val selected = suite.testCaseIds()[1]

            val failure = assertFailsWith<AssertionError> { suite.replay(selected) { _, _ -> throw AssertionError("deliberate failure") } }

            assertContains(failure.message.orEmpty(), "Test case: $selected")
            assertContains(failure.message.orEmpty(), "-PresolverTestCase=$selected")
            assertFalse(failure.message.orEmpty().contains("-PresolverPropertySize"))
        }

    @Test
    fun `test case IDs round-trip and reject malformed values`() {
        val id = ResolverTestCaseId("node", "b004", "77ab12")

        assertEquals("node/b004/77ab12", id.toString())
        assertEquals(id, ResolverTestCaseId.parse(id.toString()))
        listOf("node/b004", "node/b004/9c1e03/77ab12", "node//77ab12", "1:2").forEach { value ->
            assertFailsWith<IllegalArgumentException>(value) { ResolverTestCaseId.parse(value) }
        }
    }

    @Test
    fun `stored suite fails when its cases miss a required feature`(): Unit =
        runBlocking {
            val suite = ResolverTestSuite.load(ResolverTestSuiteDefinition.OBJECT_FRAGMENT)
            var generatedNodeResolvers = 0

            val run =
                suite.replay { _, testCase ->
                    generatedNodeResolvers += testCase.registry.nodeResolverTypes.size
                }

            assertTrue(run.stored)
            assertEquals(suite.caseCount, run.attemptedCases)
            assertEquals(run.expectedCases, run.attemptedCases)
            assertFailsWith<AssertionError> {
                run.requireCoverage(generatedNodeResolvers > 0, "Object-fragment suite disables node resolvers")
            }
        }

    @Test
    fun `shard codec rejects unsupported versions and mismatched batches`() {
        val config = ResolutionBroadStressProfile.entries.first().config
        val batch = runBlocking { generateResolverTestBatches(TestCaseCount(1, 1), config, seed = 3L) }.single()
        val shard = ResolverTestShardCodec.encode("b001", batch)

        val wrongBatch = assertFailsWith<IllegalArgumentException> { ResolverTestShardCodec.decode("b002", shard.sdl, shard.json) }
        assertContains(wrongBatch.message.orEmpty(), "holds batch b001; expected b002")

        val futureVersion = gzip("""{"formatVersion":99,"batchId":"b001"}""")
        val unsupported = assertFailsWith<IllegalArgumentException> { ResolverTestShardCodec.decode("b001", shard.sdl, futureVersion) }
        assertEquals("Unsupported resolver test shard formatVersion 99", unsupported.message)
    }
}

private fun gzip(json: String): ByteArray =
    ByteArrayOutputStream().use { bytes ->
        GZIPOutputStream(bytes).use { gzip -> gzip.write(json.toByteArray()) }
        bytes.toByteArray()
    }

private fun ResolverTestBatch.snapshot(): List<Any?> = listOf(schema.snapshot(), registry.snapshot(), queries.map(ArbitraryQuery::snapshot))

// graphql-java Values lack structural equality, so argument defaults are compared as printed literals.
private fun ArbitrarySchema.snapshot(): List<Any?> =
    listOf(
        sdl,
        (objects + query + hashType).map { definition -> definition.copy(fields = emptyList()) to definition.fields.map(FieldDefinitionSpec::snapshot) },
        interfaces.map { definition -> listOf(definition.name, definition.members.toList(), definition.fields.map(FieldDefinitionSpec::snapshot)) },
        unions.map { union -> union.name to union.members.toList() },
        enums,
        inputObjects,
        deepFields.toList(),
        rootFieldReferenceFamily,
        features,
    )

private fun FieldDefinitionSpec.snapshot(): List<Any?> =
    listOf(
        copy(arguments = arguments.map { argument -> argument.copy(defaultValue = null) }),
        arguments.map { argument -> argument.defaultValue?.let(AstPrinter::printAst) },
    )

private fun ArbitraryRegistry.snapshot(): List<Any?> =
    listOf(
        fieldResolverCoordinates.toList(),
        nodeResolverTypes.toList(),
        outputSelectionSets.toList(),
        objectFragmentSources.toList(),
        queryFragmentSources.toList(),
        variableProviderSources.toList(),
        fieldValues.toList(),
        nodeValues.toList(),
        objectFragments.toList(),
        queryFragments.toList(),
        variableProviders,
        resolverPrograms.toList(),
        parentDemandOwnerFields.toList(),
        schemaRootFieldReferenceFamily,
        features,
    )

private fun ArbitraryQuery.snapshot(): List<Any?> = listOf(source, permutationEquivalentSource, selectionDepth, features)

private suspend fun generatedSuite(
    definition: ResolverTestSuiteDefinition,
    schemas: Int,
    queriesPerSchema: Int = definition.counts.queriesPerSchema,
): ResolverTestSuite = ResolverTestSuite.fromGenerated(definition, generateResolverTestBatches(TestCaseCount(schemas, queriesPerSchema), definition.config, definition.seed))
