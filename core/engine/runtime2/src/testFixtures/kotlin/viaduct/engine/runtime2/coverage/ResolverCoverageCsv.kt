package viaduct.engine.runtime2.coverage

import java.io.Reader
import org.apache.commons.csv.CSVFormat
import org.apache.commons.csv.CSVPrinter
import viaduct.engine.api.ResolverType
import viaduct.engine.runtime2.propertytest.ResolverTestCaseId
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteManifest

/** RFC-4180 quoting preserves structured paths, including embedded quotes and line breaks. */
object ResolverCoverageCsv {
    private val header = listOf(
        "suite_id",
        "batch_id",
        "query_id",
        "occurrence_id",
        "result_path",
        "field_coordinate",
        "resolver_name",
        "resolver_type",
        "resolution_role",
        "locus",
        "stamp_class",
        "list_ancestor_count",
        "binding_sources",
        "max_provider_path_depth",
        "max_argument_path_depth",
        "argument_state",
        "declared_output_shape",
        "output_kind",
    ) + ObjectFragmentShape.CSV_COLUMNS

    fun write(
        rows: List<ResolverCoverageRow>,
        output: Appendable
    ) {
        require(
            rows.groupBy { it.test.testCaseId }.values.all { caseRows ->
                caseRows.map { it.runId to it.executionId }.distinct().size == 1 &&
                    caseRows.map { it.schemaId to it.registryId }.distinct().size == 1 &&
                    caseRows.map { it.occurrenceId }.distinct().size == caseRows.size
            },
        ) { "Each saved test case must have one execution, one batch manifest, and unique occurrences in a coverage CSV export" }
        CSVPrinter(output, CSVFormat.RFC4180).apply {
            printRecord(header)
            rows.forEach { row ->
                val testCaseId = row.test.testCaseId
                printRecord(
                    listOf(
                        testCaseId.suite,
                        testCaseId.batch,
                        testCaseId.query,
                        row.occurrenceId,
                        row.resultPath,
                        row.fieldCoordinate,
                        row.resolverName,
                        row.resolverType.name,
                        row.resolutionRole.name,
                        row.locus.name,
                        row.stampClass.name,
                        row.listAncestorCount,
                        row.bindingSources.sortedBy { it.ordinal }.joinToString("|") { it.name },
                        row.maxProviderPathDepth ?: "",
                        row.maxArgumentPathDepth,
                        row.argumentState.name,
                        row.declaredOutputShape.name,
                        row.outputKind.name,
                    ) + row.objectFragment.csvValues()
                )
            }
            flush()
        }
    }

    /** Reads rows using the saved manifests for content IDs and one caller-supplied collection ID. */
    fun read(
        input: Reader,
        manifests: Collection<ResolverTestSuiteManifest>,
        collectionId: String,
    ): List<ResolverCoverageRow> =
        CSVFormat.RFC4180.parse(input).use { parser ->
            require(collectionId.isNotBlank()) { "Coverage CSV collection ID must not be blank" }
            val manifestsBySuite = manifests.associateBy { it.id }
            require(manifestsBySuite.size == manifests.size) { "Coverage CSV manifests contain duplicate suite IDs" }
            val records = parser.records
            require(records.isNotEmpty() && records.first().toList() == header) { "Unexpected resolver coverage CSV header" }
            records.drop(1).map { record ->
                require(record.size() == header.size) { "Unexpected resolver coverage CSV row width" }
                val testCaseId = ResolverTestCaseId(record[0], record[1], record[2])
                val suiteManifest = requireNotNull(manifestsBySuite[testCaseId.suite]) {
                    "Coverage CSV refers to suite ${testCaseId.suite} without a saved manifest"
                }
                val batch = requireNotNull(suiteManifest.batches.singleOrNull { it.id == testCaseId.batch }) {
                    "Coverage CSV refers to missing saved batch ${testCaseId.suite}/${testCaseId.batch}"
                }
                require(testCaseId.query in batch.queries) {
                    "Coverage CSV refers to query ${testCaseId.query} outside saved batch ${testCaseId.suite}/${testCaseId.batch}"
                }
                val test = CoverageTestId.from(testCaseId, batch.ids())
                ResolverCoverageRow(
                    runId = collectionId,
                    executionId = testCaseId.toString(),
                    batchId = test.batchId,
                    schemaId = test.schemaId,
                    registryId = test.registryId,
                    queryId = testCaseId.query,
                    occurrenceId = record[3],
                    resultPath = record[4],
                    fieldCoordinate = record[5],
                    resolverName = record[6],
                    resolverType = ResolverType.valueOf(record[7]),
                    resolutionRole = ResolutionRole.valueOf(record[8]),
                    locus = ResolverLocus.valueOf(record[9]),
                    stampClass = StampClass.valueOf(record[10]),
                    listAncestorCount = record[11].toInt(),
                    bindingSources = record[12]
                        .takeIf(String::isNotEmpty)
                        ?.split('|')
                        ?.map(ResolverBindingSource::valueOf)
                        ?.toSet()
                        ?: emptySet(),
                    maxProviderPathDepth = record[13].takeIf(String::isNotEmpty)?.toInt(),
                    maxArgumentPathDepth = record[14].toInt(),
                    argumentState = ArgumentState.valueOf(record[15]),
                    declaredOutputShape = DeclaredOutputShape.valueOf(record[16]),
                    outputKind = OutputKind.valueOf(record[17]),
                    objectFragment = ObjectFragmentShape.fromCsvValues((18 until header.size).map { record[it].toInt() }),
                )
            }
        }
}
