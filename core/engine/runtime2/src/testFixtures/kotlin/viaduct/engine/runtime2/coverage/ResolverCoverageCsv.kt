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
        "occurrence_kind",
        "containing_object_occurrence_id",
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
        "has_field_check",
        "field_check_invoked",
        "field_check_invocation_count",
        "field_check_result",
        "has_type_check",
        "type_check_invoked",
        "type_check_invocation_count",
        "type_check_result",
    ) + checkerCoverageColumns("field_check", includeObjectCount = true) +
        checkerCoverageColumns("type_check", includeObjectCount = false) +
        ObjectFragmentShape.CSV_COLUMNS

    private val fieldCheckCoverageStart = 27
    private val typeCheckCoverageStart = fieldCheckCoverageStart + checkerCoverageColumns("field_check", includeObjectCount = true).size
    private val resolverFragmentStart = typeCheckCoverageStart + checkerCoverageColumns("type_check", includeObjectCount = false).size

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
                        row.occurrenceKind.name,
                        row.containingObjectOccurrenceId,
                        if (row.occurrenceKind == CoverageOccurrenceKind.PASSIVE_FIELD) "" else row.resolutionRole.name,
                        row.locus.name,
                        row.stampClass.name,
                        row.listAncestorCount,
                        if (row.occurrenceKind == CoverageOccurrenceKind.PASSIVE_FIELD) "" else row.variableBindingSources.sortedBy { it.ordinal }.joinToString("|") { it.name },
                        row.maxProviderPathDepth ?: "",
                        if (row.occurrenceKind == CoverageOccurrenceKind.PASSIVE_FIELD) "" else row.maxArgumentPathDepth,
                        row.argumentState.name,
                        row.declaredOutputShape.name,
                        row.outputKind.name,
                        row.hasFieldCheck,
                        row.fieldCheckInvoked,
                        row.fieldCheckInvocationCount,
                        row.fieldCheckResult?.name ?: "",
                        row.hasTypeCheck,
                        row.typeCheckInvoked,
                        row.typeCheckInvocationCount,
                        row.typeCheckResult?.name ?: "",
                    ) + checkerCoverageValues(row.fieldCheckCoverage, includeObjectCount = true) +
                        checkerCoverageValues(row.typeCheckCoverage, includeObjectCount = false) +
                        if (row.occurrenceKind == CoverageOccurrenceKind.PASSIVE_FIELD) {
                            List(ObjectFragmentShape.CSV_COLUMNS.size) { "" }
                        } else {
                            row.objectFragment.csvValues()
                        }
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
                val occurrenceKind = CoverageOccurrenceKind.valueOf(record[7])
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
                    resolverType = if (occurrenceKind == CoverageOccurrenceKind.NODE) ResolverType.NODE else ResolverType.FIELD,
                    occurrenceKind = occurrenceKind,
                    containingObjectOccurrenceId = record[8],
                    resolutionRole = record[9].takeIf(String::isNotEmpty)?.let(ResolutionRole::valueOf) ?: ResolutionRole.UNKNOWN,
                    locus = ResolverLocus.valueOf(record[10]),
                    stampClass = StampClass.valueOf(record[11]),
                    listAncestorCount = record[12].toInt(),
                    variableBindingSources = record[13]
                        .takeIf(String::isNotEmpty)
                        ?.split('|')
                        ?.map(ResolverVariableBindingSource::valueOf)
                        ?.toSet()
                        ?: emptySet(),
                    maxProviderPathDepth = record[14].takeIf(String::isNotEmpty)?.toInt(),
                    maxArgumentPathDepth = record[15].takeIf(String::isNotEmpty)?.toInt() ?: 0,
                    argumentState = ArgumentState.valueOf(record[16]),
                    declaredOutputShape = DeclaredOutputShape.valueOf(record[17]),
                    outputKind = OutputKind.valueOf(record[18]),
                    hasFieldCheck = record[19].toBooleanStrict(),
                    fieldCheckInvoked = record[20].toBooleanStrict(),
                    fieldCheckInvocationCount = record[21].toInt(),
                    fieldCheckResult = record[22].takeIf(String::isNotEmpty)?.let(CheckerResultKind::valueOf),
                    hasTypeCheck = record[23].toBooleanStrict(),
                    typeCheckInvoked = record[24].toBooleanStrict(),
                    typeCheckInvocationCount = record[25].toInt(),
                    typeCheckResult = record[26].takeIf(String::isNotEmpty)?.let(CheckerResultKind::valueOf),
                    fieldCheckCoverage = record[19].toBooleanStrict().let { if (it) readCheckerCoverage(record, fieldCheckCoverageStart, includeObjectCount = true) else null },
                    typeCheckCoverage = record[23].toBooleanStrict().let { if (it) readCheckerCoverage(record, typeCheckCoverageStart, includeObjectCount = false) else null },
                    objectFragment =
                        if (occurrenceKind == CoverageOccurrenceKind.PASSIVE_FIELD) {
                            ObjectFragmentShape.EMPTY
                        } else {
                            ObjectFragmentShape.fromCsvValues((resolverFragmentStart until header.size).map { record[it].toInt() })
                        },
                )
            }
        }

    private fun checkerCoverageColumns(
        prefix: String,
        includeObjectCount: Boolean
    ): List<String> =
        listOf("binding_sources", "max_provider_path_depth", "max_argument_path_depth")
            .map { "${prefix}_$it" } +
            (if (includeObjectCount) listOf("${prefix}_object_fragment_count") else emptyList()) +
            fragmentColumns("${prefix}_object_fragment") + fragmentColumns("${prefix}_query_fragment")

    private fun fragmentColumns(prefix: String): List<String> =
        listOf("selections", "depth", "resolver_fields", "nested_resolver_fields", "list_traversals", "type_conditioned_selections", "failed_resolver_reads")
            .map { "${prefix}_$it" }

    private fun checkerCoverageValues(
        coverage: CheckerFragmentCoverage?,
        includeObjectCount: Boolean
    ): List<Any> {
        if (coverage == null) return List(checkerCoverageColumns("checker", includeObjectCount).size) { "" }
        return listOf(
            coverage.variableBindingSources.sortedBy { it.ordinal }.joinToString("|") { it.name },
            coverage.maxProviderPathDepth ?: "",
            coverage.maxArgumentPathDepth ?: "",
        ) +
            (if (includeObjectCount) listOf(coverage.objectFragmentCount) else emptyList()) +
            fragmentValues(coverage.objectFragment, coverage.objectFragmentFailedResolverReads) +
            fragmentValues(coverage.queryFragment, coverage.queryFragmentFailedResolverReads)
    }

    private fun fragmentValues(
        shape: ObjectFragmentShape?,
        failedResolverReads: Int?
    ): List<Any> =
        shape?.let {
            listOf(it.selections, it.depth, it.resolverFields, it.nestedResolverFields, it.listTraversals, it.typeConditionedSelections, failedResolverReads ?: "")
        } ?: List(7) { "" }

    private fun readCheckerCoverage(
        record: org.apache.commons.csv.CSVRecord,
        start: Int,
        includeObjectCount: Boolean
    ): CheckerFragmentCoverage {
        var index = start
        val sources = record[index++].takeIf(String::isNotEmpty)?.split('|')?.map(ResolverVariableBindingSource::valueOf)?.toSet().orEmpty()
        val providerDepth = record[index++].takeIf(String::isNotEmpty)?.toInt()
        val argumentDepth = record[index++].takeIf(String::isNotEmpty)?.toInt()
        val objectFragmentCount = if (includeObjectCount) record[index++].toInt() else 0
        val objectStart = index
        val objectShape = readFragmentShape(record, objectStart).also { index += 7 }
        val queryStart = index
        val queryShape = readFragmentShape(record, queryStart)
        return CheckerFragmentCoverage(
            variableBindingSources = sources,
            maxProviderPathDepth = providerDepth,
            maxArgumentPathDepth = argumentDepth,
            objectFragmentCount = objectFragmentCount,
            objectFragment = objectShape,
            queryFragment = queryShape,
            objectFragmentFailedResolverReads = record[objectStart + 6].takeIf(String::isNotEmpty)?.toInt(),
            queryFragmentFailedResolverReads = record[queryStart + 6].takeIf(String::isNotEmpty)?.toInt(),
        )
    }

    private fun readFragmentShape(
        record: org.apache.commons.csv.CSVRecord,
        start: Int
    ): ObjectFragmentShape? {
        if (record[start].isEmpty()) return null
        return ObjectFragmentShape(
            selections = record[start].toInt(),
            depth = record[start + 1].toInt(),
            resolverFields = record[start + 2].toInt(),
            nestedResolverFields = record[start + 3].toInt(),
            listTraversals = record[start + 4].toInt(),
            typeConditionedSelections = record[start + 5].toInt(),
            parentTraversals = 0,
            failedResolverReads = record[start + 6].takeIf(String::isNotEmpty)?.toInt() ?: 0,
        )
    }
}
