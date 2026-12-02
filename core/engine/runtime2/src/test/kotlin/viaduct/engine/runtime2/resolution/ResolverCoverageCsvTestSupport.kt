package viaduct.engine.runtime2.resolution

import viaduct.engine.runtime2.arbitrary.Config
import viaduct.engine.runtime2.arbitrary.GeneratedFieldCheckerMode
import viaduct.engine.runtime2.arbitrary.GeneratedTypeCheckerMode
import viaduct.engine.runtime2.arbitrary.GeneratorConfigData
import viaduct.engine.runtime2.arbitrary.TestCaseCount
import viaduct.engine.runtime2.coverage.ResolverCoverageRow
import viaduct.engine.runtime2.propertytest.RESOLVER_TEST_SUITE_FORMAT_VERSION
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteBatch
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteGeneration
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteManifest
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteSchema

internal fun resolverCoverageCsvManifests(rows: List<ResolverCoverageRow>): List<ResolverTestSuiteManifest> =
    rows.map { it.test.testCaseId }
        .distinct()
        .groupBy { it.suite }
        .map { (suiteId, testCaseIds) ->
            val batches =
                testCaseIds.groupBy { it.batch }.map { (batchId, batchCases) ->
                    val batchRows = rows.filter { row ->
                        row.test.testCaseId.suite == suiteId && row.test.testCaseId.batch == batchId
                    }
                    val contentIds = batchRows.map { it.schemaId to it.registryId }.distinct().single()
                    ResolverTestSuiteBatch(
                        id = batchId,
                        generation = "g001",
                        poolBatch = batchId,
                        schema = contentIds.first,
                        shardSha256 = "test",
                        registry = contentIds.second,
                        queries = batchCases.map { it.query }.distinct(),
                    )
                }
            val queriesPerSchema = batches.maxOfOrNull { it.queries.size } ?: 1
            val generationId = "g001"
            val counts = TestCaseCount(schemas = batches.size.coerceAtLeast(1), queriesPerSchema = queriesPerSchema.coerceAtLeast(1))
            ResolverTestSuiteManifest(
                formatVersion = RESOLVER_TEST_SUITE_FORMAT_VERSION,
                id = suiteId,
                fieldCheckerMode = GeneratedFieldCheckerMode.NONE,
                typeCheckerMode = GeneratedTypeCheckerMode.NONE,
                generations =
                    listOf(
                        ResolverTestSuiteGeneration(
                            id = generationId,
                            seed = 1L,
                            counts = counts,
                            generatorConfig = GeneratorConfigData.from(suiteId, Config.default),
                        ),
                    ),
                schemas = batches.map { it.schema }.distinct().map { ResolverTestSuiteSchema(it, "test") },
                batches = batches,
            )
        }
