package viaduct.engine.runtime2.coverage

import com.fasterxml.jackson.annotation.JsonIgnore
import java.io.Reader
import viaduct.engine.api.ResolverType
import viaduct.engine.runtime2.arbitrary.Config
import viaduct.engine.runtime2.arbitrary.InputObjectsEnabled
import viaduct.engine.runtime2.arbitrary.ListsEnabled
import viaduct.engine.runtime2.arbitrary.ResolverFragmentsEnabled
import viaduct.engine.runtime2.arbitrary.ResolverFromArgumentNestedPathWeight
import viaduct.engine.runtime2.arbitrary.ResolverFromArgumentVariablesEnabled
import viaduct.engine.runtime2.arbitrary.ResolverFromObjectFieldVariablesEnabled
import viaduct.engine.runtime2.arbitrary.ResolverFromQueryFieldVariablesEnabled
import viaduct.engine.runtime2.arbitrary.ResolverVariablesEnabled
import viaduct.engine.runtime2.propertytest.PropertyTestJson
import viaduct.engine.runtime2.propertytest.ResolverTestCaseId
import viaduct.engine.runtime2.propertytest.ResolverTestShardIds
import viaduct.engine.runtime2.resolution.framework.CheckerKind
import viaduct.engine.runtime2.resolution.framework.ProviderCellOutcome

/** Version of the RFC-271 coverage data and companion report, independent of saved-suite storage versions. */
const val RESOLVER_COVERAGE_MODEL_VERSION = 14

/** The kind of activated field represented by a saved occurrence row. */
enum class CoverageOccurrenceKind { FIELD, NODE, PASSIVE_FIELD }

enum class CheckerResultKind { SUCCESS, ERROR, EXCEPTION }

enum class ResolutionRole { INVOKED, SOURCE_SUPPLIED, ARGUMENT_ERROR_NOT_INVOKED, UNKNOWN }

enum class ResolverLocus { QUERY_ROOT, LIST_ELEMENT_OBJECT, OTHER_OBJECT }

enum class StampClass { VARIABLE_FREE, OCCURRENCE_STAMPED }

/** Variable binding mechanisms used by a resolver. */
enum class ResolverVariableBindingSource { PROVIDER, ARGUMENT, OBJECT_FIELD, QUERY_FIELD }

enum class ArgumentState { NONE, RESOLVED, CONTAINS_NULL, ERROR }

enum class DeclaredOutputShape { SCALAR, OBJECT, LIST }

enum class OutputKind { SCALAR, OBJECT, LIST, NULL, ERROR }

fun coverageBatchId(
    suite: String,
    batch: String,
): String = "$suite/$batch"

fun suiteBatchIdOf(coverageBatchId: String): String =
    coverageBatchId.substringAfter('/', missingDelimiterValue = "").also { batch -> require(batch.isNotEmpty()) { "Coverage batch ID $coverageBatchId is not <suite>/<batch>" } }

/** Saved batch identity is suite-scoped; query IDs are batch-local, and each batch holds one registry. */
data class CoverageTestId(val batchId: String, val schemaId: String, val registryId: String, val queryId: String) {
    /** The stable saved-case address; content IDs remain available separately for manifest-based analysis. */
    @get:JsonIgnore
    val testCaseId: ResolverTestCaseId
        get() {
            val separator = batchId.indexOf('/')
            require(separator > 0 && separator == batchId.lastIndexOf('/') && separator < batchId.lastIndex) {
                "Coverage batch ID must include suite and batch: $batchId"
            }
            return ResolverTestCaseId(batchId.substring(0, separator), batchId.substring(separator + 1), queryId)
        }

    companion object {
        fun from(
            testCaseId: ResolverTestCaseId,
            batch: ResolverTestShardIds,
        ): CoverageTestId =
            CoverageTestId(
                batchId = coverageBatchId(testCaseId.suite, testCaseId.batch),
                schemaId = batch.schema,
                registryId = batch.registry,
                queryId = testCaseId.query,
            )
    }
}

/** A completed execution, including reruns and executions with no resolver-bearing fields. */
data class CoverageExecution(val runId: String, val executionId: String, val test: CoverageTestId)

/** One exact occurrence, before any aggregation or bucketing. Paths are structured JSON. */
data class ResolverCoverageRow(
    val runId: String,
    val executionId: String,
    val batchId: String,
    val schemaId: String,
    val registryId: String,
    val queryId: String,
    val occurrenceId: String,
    val resultPath: String,
    val fieldCoordinate: String,
    val resolutionRole: ResolutionRole,
    val locus: ResolverLocus,
    val stampClass: StampClass,
    val listAncestorCount: Int,
    val variableBindingSources: Set<ResolverVariableBindingSource>,
    val maxProviderPathDepth: Int?,
    val maxArgumentPathDepth: Int = 0,
    val argumentState: ArgumentState,
    val declaredOutputShape: DeclaredOutputShape,
    val outputKind: OutputKind,
    val objectFragment: ObjectFragmentShape = ObjectFragmentShape.EMPTY,
    val resolverName: String = fieldCoordinate,
    val resolverType: ResolverType = ResolverType.FIELD,
    val occurrenceKind: CoverageOccurrenceKind = CoverageOccurrenceKind.FIELD,
    val containingObjectOccurrenceId: String = occurrenceId,
    val hasFieldCheck: Boolean = false,
    val fieldCheckInvoked: Boolean = false,
    val fieldCheckInvocationCount: Int = if (fieldCheckInvoked) 1 else 0,
    val fieldCheckResult: CheckerResultKind? = null,
    val hasTypeCheck: Boolean = false,
    val typeCheckInvoked: Boolean = false,
    val typeCheckInvocationCount: Int = if (typeCheckInvoked) 1 else 0,
    val typeCheckResult: CheckerResultKind? = null,
    val fieldCheckCoverage: CheckerFragmentCoverage? = null,
    val typeCheckCoverage: CheckerFragmentCoverage? = null,
) {
    val test: CoverageTestId get() = CoverageTestId(batchId, schemaId, registryId, queryId)
    val execution: CoverageExecution get() = CoverageExecution(runId, executionId, test)

    init {
        require(listOf(runId, executionId, batchId, schemaId, registryId, queryId, occurrenceId, resultPath, fieldCoordinate, containingObjectOccurrenceId).none(String::isBlank))
        require(occurrenceKind == CoverageOccurrenceKind.PASSIVE_FIELD || resolverName.isNotBlank())
        require(listAncestorCount >= 0 && (maxProviderPathDepth == null || maxProviderPathDepth > 0) && maxArgumentPathDepth >= 0)
        require(!fieldCheckInvoked || hasFieldCheck)
        require(!typeCheckInvoked || hasTypeCheck)
        require(fieldCheckInvocationCount >= 0 && typeCheckInvocationCount >= 0)
        require(fieldCheckInvoked == (fieldCheckInvocationCount > 0) && typeCheckInvoked == (typeCheckInvocationCount > 0))
    }
}

/** One observed read of a terminal provider cell by one resolver occurrence. */
data class ResolverDependencyRow(
    val execution: CoverageExecution,
    val provider: ResolverDependencyOccurrence,
    val providerSource: ResolverVariableBindingSource,
    val providerOutcome: ProviderCellOutcome,
    val consumer: ResolverDependencyOccurrence,
    val variableName: String,
) {
    val runId: String get() = execution.runId
    val executionId: String get() = execution.executionId
    val batchId: String get() = execution.test.batchId
    val schemaId: String get() = execution.test.schemaId
    val registryId: String get() = execution.test.registryId
    val queryId: String get() = execution.test.queryId
    val providerOccurrenceId: String get() = provider.occurrenceId
    val providerFieldCoordinate: String get() = provider.fieldCoordinate
    val consumerOccurrenceId: String get() = consumer.occurrenceId
    val consumerFieldCoordinate: String get() = consumer.fieldCoordinate

    init {
        require(
            listOf(
                execution.runId,
                execution.executionId,
                execution.test.batchId,
                execution.test.schemaId,
                execution.test.registryId,
                execution.test.queryId,
                variableName,
            ).none(String::isBlank)
        )
        require(providerSource == ResolverVariableBindingSource.OBJECT_FIELD || providerSource == ResolverVariableBindingSource.QUERY_FIELD)
    }
}

/** One endpoint of a provider-to-consumer dependency. */
data class ResolverDependencyOccurrence(
    val occurrenceId: String,
    val fieldCoordinate: String,
    val occurrenceCoordinate: String? = null,
) {
    init {
        require(listOf(occurrenceId, fieldCoordinate).none(String::isBlank))
        require(occurrenceCoordinate == null || occurrenceCoordinate.isNotBlank())
    }
}

data class ResolverCoverageRecords(
    val occurrences: List<ResolverCoverageRow>,
    val dependencies: List<ResolverDependencyRow>,
    val checkerOccurrences: List<CheckerCoverageOccurrence> = emptyList(),
    /** All activated field occurrences, including checker-only fields, for the occurrence CSV. */
    val csvOccurrences: List<ResolverCoverageRow> = occurrences,
    /** Resolves each owner digest embedded in a coordinate back to the full coordinate it identifies. */
    val ownerCoordinates: Map<String, String> = emptyMap(),
)

/** One checker call, with runtime variable binding sources and any matching field-resolver role. */
data class CheckerCoverageOccurrence(
    val execution: CoverageExecution,
    val occurrenceId: String,
    val occurrencePath: String,
    val checkerKind: CheckerKind,
    val checkedCoordinate: String,
    val variableBindingSources: Set<ResolverVariableBindingSource>,
    val maxArgumentPathDepth: Int,
    val correspondingResolverRole: ResolutionRole?,
    val result: CheckerResultKind? = null,
) {
    init {
        require(listOf(execution.runId, execution.executionId, occurrenceId, occurrencePath, checkedCoordinate).none(String::isBlank))
        require(maxArgumentPathDepth >= 0)
    }
}

/** Inputs and selected fragment shape for one applicable checker on an occurrence. */
data class CheckerFragmentCoverage(
    val variableBindingSources: Set<ResolverVariableBindingSource>,
    val maxProviderPathDepth: Int?,
    val maxArgumentPathDepth: Int?,
    val objectFragmentCount: Int,
    val objectFragment: ObjectFragmentShape?,
    val queryFragment: ObjectFragmentShape?,
    val objectFragmentFailedResolverReads: Int? = objectFragment?.failedResolverReads,
    val queryFragmentFailedResolverReads: Int? = queryFragment?.failedResolverReads,
) {
    init {
        require(maxProviderPathDepth == null || maxProviderPathDepth > 0)
        require(maxArgumentPathDepth == null || maxArgumentPathDepth >= 0)
        require(objectFragmentCount >= 0)
        require(objectFragmentFailedResolverReads == null || objectFragmentFailedResolverReads >= 0)
        require(queryFragmentFailedResolverReads == null || queryFragmentFailedResolverReads >= 0)
    }
}

/** Counts support at occurrence and saved-suite levels. */
data class CoverageSupport(
    val occurrences: Int,
    val executions: Int,
    val tests: Int,
    val registries: Int,
    val batches: Int,
    val schemas: Int,
)

enum class CoverageEvidenceKind { LOCAL_COMBINATION, RESULT_TREE_PATH, DEPENDENCY_RELATIONSHIP, EXECUTION_COEXISTENCE }

/** Rows or provider reads that demonstrate an obligation; metric support and signatures derive from this. */
internal data class ResolverCoverageEvidence(
    val rows: Set<ResolverCoverageRow> = emptySet(),
    val dependencyGroups: List<List<ResolverDependencyRow>> = emptyList(),
    val checkerOccurrences: Set<CheckerCoverageOccurrence> = emptySet(),
) {
    val isEmpty: Boolean get() = rows.isEmpty() && dependencyGroups.isEmpty() && checkerOccurrences.isEmpty()

    fun support(): CoverageSupport =
        when {
            dependencyGroups.isNotEmpty() -> dependencyGroups.dependencySupport()
            checkerOccurrences.isEmpty() -> rows.toList().support()
            else -> {
                val executionIds = rows.map { it.runId to it.executionId } + checkerOccurrences.map { it.execution.runId to it.execution.executionId }
                val tests = rows.map { it.test } + checkerOccurrences.map { it.execution.test }
                val registries = rows.map { it.batchId to it.registryId } + checkerOccurrences.map { it.execution.test.batchId to it.execution.test.registryId }
                val batches = rows.map { it.batchId } + checkerOccurrences.map { it.execution.test.batchId }
                val schemas = rows.map { it.schemaId } + checkerOccurrences.map { it.execution.test.schemaId }
                CoverageSupport(rows.size + checkerOccurrences.size, executionIds.distinct().size, tests.distinct().size, registries.distinct().size, batches.distinct().size, schemas.distinct().size)
            }
        }
}

enum class ResolverCoverageRequirementKind { OBLIGATION, ATTRIBUTE }

/** A behavior or resolver feature that a revised suite must keep demonstrating. */
data class ResolverCoverageRequirement(
    val kind: ResolverCoverageRequirementKind,
    val id: String,
    val minimumDistinctCases: Int,
) {
    init {
        require(id.isNotBlank())
        require(minimumDistinctCases > 0)
    }
}

/** Explicit per-suite requirements; no obligation set is assumed to apply to every suite. */
data class ResolverCoverageScoringCriteria(
    val requirements: Set<ResolverCoverageRequirement>,
) {
    init {
        require(requirements.isNotEmpty()) { "Scoring criteria must declare at least one suite requirement" }
        require(requirements.map { it.kind to it.id }.distinct().size == requirements.size) {
            "Scoring criteria contain duplicate requirements"
        }
    }
}

/** One named RFC-271 obligation and the support for its defining evidence. */
data class ResolverCoverageMetric(
    val id: String,
    val evidenceKind: CoverageEvidenceKind,
    val description: String,
    val support: CoverageSupport,
) {
    init {
        require(id.isNotBlank() && description.isNotBlank())
    }
}

/** A resolver attribute is descriptive data; it is not an obligation to preserve by itself. */
data class ResolverCoverageAttribute(
    val id: String,
    val description: String,
    val support: CoverageSupport,
) {
    init {
        require(id.isNotBlank() && description.isNotBlank())
    }
}

/**
 * [code] is the short label RFC-271 results use, such as A, FO, FI, X and B for the core obligations. [applicableTo] names the
 * generator switches whose evidence this obligation needs; with them off, zero support is a property of the config, not a gap.
 */
internal class ResolverCoverageMetricDefinition(
    val id: String,
    val code: String,
    val evidenceKind: CoverageEvidenceKind,
    val description: String,
    val core: Boolean = false,
    val applicableTo: (Config) -> Boolean = { true },
    val evidence: (ResolverCoverageMeasurement) -> ResolverCoverageEvidence,
) {
    fun measure(measurement: ResolverCoverageMeasurement): ResolverCoverageMetric = ResolverCoverageMetric(id, evidenceKind, description, evidence(measurement).support())
}

private fun Config.generatesArgumentVariableBindings(): Boolean = this[ResolverFromArgumentVariablesEnabled]

private fun Config.generatesObjectFieldVariableBindings(): Boolean = this[ResolverVariablesEnabled] && this[ResolverFromObjectFieldVariablesEnabled]

private fun Config.generatesProviderReads(): Boolean = this[ResolverVariablesEnabled] && (this[ResolverFromObjectFieldVariablesEnabled] || this[ResolverFromQueryFieldVariablesEnabled])

private fun Config.generatesBothSources(): Boolean = generatesArgumentVariableBindings() && generatesObjectFieldVariableBindings()

private fun Config.generatesNestedArgumentPaths(): Boolean =
    this[ResolverFragmentsEnabled] && this[ResolverFromArgumentVariablesEnabled] && this[InputObjectsEnabled] && this[ResolverFromArgumentNestedPathWeight] > 0.0

/** Obligations whose evidence [config] cannot generate, so a suite built from it reports them as not applicable rather than not exercised. */
fun inapplicableObligationIds(config: Config): Set<String> = resolverCoverageMetricCatalog.filterNot { it.applicableTo(config) }.mapTo(sortedSetOf()) { it.id }

/** Resolver attributes [config] cannot produce, so selection never requires them and comparisons report them as not applicable. */
fun inapplicableAttributeIds(config: Config): Set<String> = resolverCoverageAttributeDefinitions.filterNot { it.applicableTo(config) }.mapTo(sortedSetOf()) { it.id }

internal class ResolverCoverageAttributeDefinition(
    val id: String,
    val description: String,
    val applicableTo: (Config) -> Boolean = { true },
    val support: (ResolverCoverageMeasurement) -> CoverageSupport,
) {
    fun measure(measurement: ResolverCoverageMeasurement): ResolverCoverageAttribute = ResolverCoverageAttribute(id, description, support(measurement))
}

private fun resolverAttribute(
    id: String,
    description: String,
    applicableTo: (Config) -> Boolean = { true },
    matches: (ResolverCoverageRow) -> Boolean,
) = ResolverCoverageAttributeDefinition(
    id = id,
    description = description,
    applicableTo = applicableTo,
    support = { measurement -> measurement.rows.filter { it.resolutionRole == ResolutionRole.INVOKED && matches(it) }.support() },
)

/** Resolver attributes are reported separately and do not enter obligation signatures or scores. */
internal val resolverCoverageAttributeDefinitions =
    buildList {
        ResolutionRole.values().forEach { role ->
            add(
                ResolverCoverageAttributeDefinition(
                    "resolution_role:${role.name.lowercase()}",
                    "A resolver occurrence has the ${role.name.lowercase().replace('_', ' ')} role.",
                ) { measurement -> measurement.rows.filter { it.resolutionRole == role }.support() }
            )
        }
        ResolverLocus.values().forEach { locus ->
            add(resolverAttribute("resolver_locus:${locus.name.lowercase()}", "An invoked resolver occurs at ${locus.name.lowercase().replace('_', ' ')}.") { it.locus == locus })
        }
        StampClass.values().forEach { stampClass ->
            add(
                resolverAttribute(
                    "stamp_class:${stampClass.name.lowercase()}",
                    "An invoked resolver uses the ${stampClass.name.lowercase().replace('_', ' ')} stamp class."
                ) { it.stampClass == stampClass }
            )
        }
        add(resolverAttribute("provider_path_depth:none", "An invoked resolver has no FromField provider path.") { it.maxProviderPathDepth == null })
        val variableBindingSourceValues = ResolverVariableBindingSource.values().toList()
        for (mask in 0 until (1 shl variableBindingSourceValues.size)) {
            val sources = variableBindingSourceValues.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet()
            val sourceLabel = variableBindingSourcesLabel(sources)
            add(
                resolverAttribute(
                    "binding_sources:$sourceLabel",
                    if (sources.isEmpty()) {
                        "An invoked resolver has no variable binding sources."
                    } else {
                        "An invoked resolver uses exactly these variable binding sources: $sourceLabel."
                    },
                ) { it.variableBindingSources == sources }
            )
        }
        ArgumentState.values().forEach { state ->
            add(resolverAttribute("argument_state:${state.name.lowercase()}", "An invoked resolver has ${state.name.lowercase().replace('_', ' ')} arguments.") { it.argumentState == state })
        }
        DeclaredOutputShape.values().forEach { shape ->
            add(resolverAttribute("declared_output_shape:${shape.name.lowercase()}", "An invoked resolver declares a ${shape.name.lowercase()} output.") { it.declaredOutputShape == shape })
        }
        OutputKind.values().forEach { kind ->
            add(resolverAttribute("output_kind:${kind.name.lowercase()}", "An invoked resolver returns a ${kind.name.lowercase()} result.") { it.outputKind == kind })
        }
        objectFragmentTraits.forEach { trait -> add(resolverAttribute(trait.id, trait.description, trait.applicableTo) { trait.matches(it.objectFragment) }) }
    }

internal val resolverCoverageMetricCatalog =
    listOf(
        ResolverCoverageMetricDefinition(
            id = "both_sources_on_one_occurrence",
            code = "A",
            applicableTo = Config::generatesBothSources,
            evidenceKind = CoverageEvidenceKind.LOCAL_COMBINATION,
            description = "One invoked occurrence has both ARGUMENT and OBJECT_FIELD variable bindings.",
            core = true,
            evidence = ResolverCoverageMeasurement::bothSourcesOnOneOccurrenceEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "shared_provider_fan_out",
            code = "FO",
            applicableTo = Config::generatesProviderReads,
            evidenceKind = CoverageEvidenceKind.DEPENDENCY_RELATIONSHIP,
            description = "One provider occurrence has recorded reads from at least two consumers.",
            core = true,
            evidence = ResolverCoverageMeasurement::sharedProviderFanOutEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "multiple_provider_fan_in",
            code = "FI",
            applicableTo = Config::generatesProviderReads,
            evidenceKind = CoverageEvidenceKind.DEPENDENCY_RELATIONSHIP,
            description = "One consumer occurrence has recorded reads from at least two providers.",
            core = true,
            evidence = ResolverCoverageMeasurement::multipleProviderFanInEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "both_sources_within_one_execution",
            code = "X",
            applicableTo = Config::generatesBothSources,
            evidenceKind = CoverageEvidenceKind.EXECUTION_COEXISTENCE,
            description = "Argument and object-field variable bindings occur on invoked rows in one execution.",
            core = true,
            evidence = ResolverCoverageMeasurement::bothSourcesWithinOneExecutionEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "successful_and_failing_branches_within_one_execution",
            code = "B",
            evidenceKind = CoverageEvidenceKind.EXECUTION_COEXISTENCE,
            description = "One execution has invoked non-error and error outputs.",
            core = true,
            evidence = ResolverCoverageMeasurement::successfulAndFailingBranchesWithinOneExecutionEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "list_object_field_error",
            code = "LOE",
            applicableTo = { it.generatesObjectFieldVariableBindings() && it[ListsEnabled] },
            evidenceKind = CoverageEvidenceKind.LOCAL_COMBINATION,
            description = "One invoked occurrence is in a list element, uses an object-field variable binding, and returns an error.",
            evidence = ResolverCoverageMeasurement::listObjectFieldErrorEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "resolver_output_contains_descendant",
            code = "OD",
            evidenceKind = CoverageEvidenceKind.RESULT_TREE_PATH,
            description = "An invoked resolver occurrence is an ancestor of another invoked resolver in the result tree.",
            evidence = ResolverCoverageMeasurement::resolverOutputContainsDescendantEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "descendant_reads_ancestor",
            code = "DA",
            applicableTo = Config::generatesProviderReads,
            evidenceKind = CoverageEvidenceKind.DEPENDENCY_RELATIONSHIP,
            description = "A provider's owning object is an ancestor of the resolver field that reads it.",
            evidence = ResolverCoverageMeasurement::descendantReadsAncestorEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "provider_read_crosses_list_boundary",
            code = "LX",
            applicableTo = { it.generatesProviderReads() && it[ListsEnabled] },
            evidenceKind = CoverageEvidenceKind.DEPENDENCY_RELATIONSHIP,
            description = "A recorded provider read connects occurrences with different list-ancestor depths.",
            evidence = ResolverCoverageMeasurement::providerReadCrossesListBoundaryEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "provider_dependency_diamond",
            code = "DD",
            applicableTo = Config::generatesProviderReads,
            evidenceKind = CoverageEvidenceKind.DEPENDENCY_RELATIONSHIP,
            description = "Recorded provider reads form a four-edge diamond from one provider through two consumers to one consumer.",
            evidence = ResolverCoverageMeasurement::providerDependencyDiamondEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "provider_null_or_error_reaches_consumer",
            code = "NE",
            applicableTo = Config::generatesProviderReads,
            evidenceKind = CoverageEvidenceKind.DEPENDENCY_RELATIONSHIP,
            description = "A recorded read delivers a null or error provider outcome to a consumer occurrence.",
            evidence = ResolverCoverageMeasurement::providerNullOrErrorReachesConsumerEvidence,
        ),
        ResolverCoverageMetricDefinition(
            id = "argument_backed_variable_bound",
            code = "AVB",
            applicableTo = { it[ResolverFragmentsEnabled] && it[ResolverFromArgumentVariablesEnabled] },
            evidenceKind = CoverageEvidenceKind.LOCAL_COMBINATION,
            description = "An invoked resolver or checker uses a variable bound from an argument.",
            evidence = { measurement -> measurement.argumentBackedVariableEvidence() },
        ),
        ResolverCoverageMetricDefinition(
            id = "argument_binding_path_has_multiple_steps",
            code = "AM",
            applicableTo = Config::generatesNestedArgumentPaths,
            evidenceKind = CoverageEvidenceKind.LOCAL_COMBINATION,
            description = "An invoked resolver or checker binds a variable through multiple input-object fields.",
            evidence = { measurement -> measurement.multiStepArgumentPathEvidence() },
        ),
        ResolverCoverageMetricDefinition(
            id = "checker_uses_runtime_bound_variable",
            code = "CRV",
            applicableTo = { it[ResolverFragmentsEnabled] && (it[ResolverVariablesEnabled] || it[ResolverFromArgumentVariablesEnabled]) },
            evidenceKind = CoverageEvidenceKind.LOCAL_COMBINATION,
            description = "An invoked checker has a variable bound at runtime from an argument, field, or provider.",
            evidence = { measurement -> measurement.checkerRuntimeVariableEvidence() },
        ),
        ResolverCoverageMetricDefinition(
            id = "field_checker_invoked",
            code = "FCI",
            evidenceKind = CoverageEvidenceKind.LOCAL_COMBINATION,
            description = "A field checker is invoked for a generated occurrence.",
            evidence = { measurement -> measurement.checkerEvidence { it.checkerKind == CheckerKind.FIELD } },
        ),
        ResolverCoverageMetricDefinition(
            id = "field_resolver_invoked",
            code = "FRI",
            evidenceKind = CoverageEvidenceKind.LOCAL_COMBINATION,
            description = "A field resolver is invoked for a generated occurrence.",
            evidence = { measurement -> ResolverCoverageEvidence(rows = measurement.rows.filter { it.resolutionRole == ResolutionRole.INVOKED }.toSet()) },
        ),
        ResolverCoverageMetricDefinition(
            id = "field_checker_without_resolver",
            code = "FCWR",
            evidenceKind = CoverageEvidenceKind.LOCAL_COMBINATION,
            description = "A field checker is invoked for an occurrence supplied without invoking its field resolver.",
            evidence = { measurement -> measurement.checkerEvidence { it.checkerKind == CheckerKind.FIELD && it.correspondingResolverRole == ResolutionRole.SOURCE_SUPPLIED } },
        ),
    ) +
        objectFragmentObligations.map { obligation ->
            ResolverCoverageMetricDefinition(
                id = obligation.id,
                code = obligation.code,
                evidenceKind = CoverageEvidenceKind.LOCAL_COMBINATION,
                description = obligation.description,
                applicableTo = obligation.applicableTo,
                evidence = { measurement -> measurement.occurrenceEvidence(obligation) },
            )
        }

/** RFC-271's initial interaction obligations, identified by their catalog entries. */
val RFC_271_CORE_OBLIGATION_IDS: Set<String> =
    resolverCoverageMetricCatalog.filter { it.core }.mapTo(sortedSetOf()) { it.id }

/** Each catalog obligation's short code, such as A or FO, by metric ID. */
val resolverCoverageMetricCodes: Map<String, String> = resolverCoverageMetricCatalog.associate { it.id to it.code }

/** Versioned companion report for occurrence rows, obligations, resolver attributes, and analysis. */
data class ResolverCoverageReport(
    val modelVersion: Int,
    val executions: List<CoverageExecution>,
    val metrics: List<ResolverCoverageMetric>,
    val attributes: List<ResolverCoverageAttribute>,
    val analysis: ResolverCoverageAnalysis,
) {
    init {
        require(modelVersion == RESOLVER_COVERAGE_MODEL_VERSION) { "Incompatible coverage model" }
        require(executions.distinctBy { it.runId to it.executionId }.size == executions.size) { "Duplicate execution ID" }
        val catalog = resolverCoverageMetricCatalog.map { Triple(it.id, it.evidenceKind, it.description) }
        val reported = metrics.map { Triple(it.id, it.evidenceKind, it.description) }
        require(reported == catalog) { "Coverage metrics do not match the RFC-271 catalog" }
        val attributeIds = attributes.map { it.id }
        require(attributeIds.distinct().size == attributeIds.size) { "Duplicate resolver attribute" }
        require(resolverCoverageAttributeDefinitions.map { it.id }.all { it in attributeIds }) { "Coverage attributes omit a resolver attribute category" }
        require(attributes.filter { it.isOpenEnded() }.all { it.support.occurrences > 0 }) {
            "Open-ended resolver attributes must have observed support"
        }
        require(analysis.modelVersion == modelVersion) { "Coverage analysis uses a different model version" }
    }
}

private val openEndedAttributeId = Regex("(?:list_ancestor_count|object_fragment_depth|provider_path_depth):[0-9]+")

private fun ResolverCoverageAttribute.isOpenEnded(): Boolean = id.isOpenEndedResolverAttribute()

/** Support changes for one RFC obligation when comparing a candidate with a baseline. */
data class CoverageSupportChange(
    val occurrences: Int,
    val executions: Int,
    val tests: Int,
    val registries: Int,
    val batches: Int,
    val schemas: Int,
)

data class ResolverCoverageMetricComparison(
    val id: String,
    val evidenceKind: CoverageEvidenceKind,
    val description: String,
    val baselineSupport: CoverageSupport,
    val candidateSupport: CoverageSupport,
    val supportChange: CoverageSupportChange,
) {
    val newlySupported: Boolean
        get() = baselineSupport.tests == 0 && candidateSupport.tests > 0

    val noLongerSupported: Boolean
        get() = baselineSupport.tests > 0 && candidateSupport.tests == 0
}

data class ResolverCoverageAttributeComparison(
    val id: String,
    val description: String,
    val baselineSupport: CoverageSupport,
    val candidateSupport: CoverageSupport,
    val supportChange: CoverageSupportChange,
) {
    val newlySupported: Boolean
        get() = baselineSupport.tests == 0 && candidateSupport.tests > 0

    val noLongerSupported: Boolean
        get() = baselineSupport.tests > 0 && candidateSupport.tests == 0
}

/** Distinct-case support for explicit suite requirements; no sum or hidden weight. */
data class ResolverCoverageCandidateScore(
    val obligationTestSupport: Map<String, Int>,
    val attributeTestSupport: Map<String, Int>,
    val scoringCriteria: ResolverCoverageScoringCriteria,
) {
    init {
        require(obligationTestSupport.all { (id, tests) -> id.isNotBlank() && tests >= 0 })
        require(attributeTestSupport.all { (id, tests) -> id.isNotBlank() && tests >= 0 })
    }

    val supportedObligations: Set<String>
        get() = obligationTestSupport.filterValues { it > 0 }.keys

    val unmetRequirements: Set<ResolverCoverageRequirement>
        get() =
            scoringCriteria.requirements.filterTo(linkedSetOf()) { requirement ->
                supportFor(requirement) < requirement.minimumDistinctCases
            }

    val meetsRequirements: Boolean
        get() = unmetRequirements.isEmpty()

    /** An infeasible candidate cannot win through gains in another requirement. */
    fun relationTo(other: ResolverCoverageCandidateScore): ResolverCoverageScoreRelation {
        require(scoringCriteria == other.scoringCriteria) { "Cannot compare different scoring criteria" }
        if (!meetsRequirements) return ResolverCoverageScoreRelation.INFEASIBLE
        if (!other.meetsRequirements) return ResolverCoverageScoreRelation.DOMINATES
        val noWorse = scoringCriteria.requirements.all { supportFor(it) >= other.supportFor(it) }
        val noBetter = scoringCriteria.requirements.all { supportFor(it) <= other.supportFor(it) }
        return when {
            noWorse && noBetter -> ResolverCoverageScoreRelation.EQUIVALENT
            noWorse -> ResolverCoverageScoreRelation.DOMINATES
            noBetter -> ResolverCoverageScoreRelation.DOMINATED
            else -> ResolverCoverageScoreRelation.INCOMPARABLE
        }
    }

    companion object {
        fun from(
            metrics: List<ResolverCoverageMetricComparison>,
            attributes: List<ResolverCoverageAttributeComparison>,
            criteria: ResolverCoverageScoringCriteria,
        ): ResolverCoverageCandidateScore {
            val obligationSupport = metrics.associate { it.id to it.candidateSupport.tests }
            val attributeSupport = attributes.associate { it.id to it.candidateSupport.tests }
            return ResolverCoverageCandidateScore(
                obligationTestSupport = criteria.requirements
                    .filter { it.kind == ResolverCoverageRequirementKind.OBLIGATION }
                    .map { it.id }
                    .distinct()
                    .sorted()
                    .associateWith { obligationSupport[it] ?: 0 },
                attributeTestSupport = criteria.requirements
                    .filter { it.kind == ResolverCoverageRequirementKind.ATTRIBUTE }
                    .map { it.id }
                    .distinct()
                    .sorted()
                    .associateWith { attributeSupport[it] ?: 0 },
                scoringCriteria = criteria,
            )
        }
    }

    fun supportFor(requirement: ResolverCoverageRequirement): Int =
        when (requirement.kind) {
            ResolverCoverageRequirementKind.OBLIGATION -> obligationTestSupport[requirement.id] ?: 0
            ResolverCoverageRequirementKind.ATTRIBUTE -> attributeTestSupport[requirement.id] ?: 0
        }
}

enum class ResolverCoverageScoreRelation { INFEASIBLE, DOMINATES, DOMINATED, EQUIVALENT, INCOMPARABLE }

/** Per-obligation score reasons and case changes for suite builders. */
data class ResolverCoverageCandidateComparison(
    val modelVersion: Int,
    val scoringCriteria: ResolverCoverageScoringCriteria,
    val metrics: List<ResolverCoverageMetricComparison>,
    val attributes: List<ResolverCoverageAttributeComparison>,
    val analysis: ResolverCoverageAnalysisComparison,
) {
    val baselineScore: ResolverCoverageCandidateScore
        get() = ResolverCoverageCandidateScore.from(
            metrics.map { it.copy(candidateSupport = it.baselineSupport) },
            attributes.map { it.copy(candidateSupport = it.baselineSupport) },
            scoringCriteria,
        )

    val candidateScore: ResolverCoverageCandidateScore
        get() = ResolverCoverageCandidateScore.from(metrics, attributes, scoringCriteria)

    val scoreChange: ResolverCoverageScoreChange
        get() {
            val before = baselineScore
            val after = candidateScore
            return ResolverCoverageScoreChange(
                obligationTestSupport =
                    scoringCriteria.requirements
                        .filter { it.kind == ResolverCoverageRequirementKind.OBLIGATION }
                        .map { it.id }
                        .distinct()
                        .sorted()
                        .associateWith { id ->
                            after.obligationTestSupport.getValue(id) - before.obligationTestSupport.getValue(id)
                        },
                attributeTestSupport =
                    scoringCriteria.requirements
                        .filter { it.kind == ResolverCoverageRequirementKind.ATTRIBUTE }
                        .map { it.id }
                        .distinct()
                        .sorted()
                        .associateWith { id ->
                            after.attributeTestSupport.getValue(id) - before.attributeTestSupport.getValue(id)
                        },
                relation = after.relationTo(before),
                unmetRequirements = after.unmetRequirements,
            )
        }
}

data class ResolverCoverageScoreChange(
    val obligationTestSupport: Map<String, Int>,
    val attributeTestSupport: Map<String, Int>,
    val relation: ResolverCoverageScoreRelation,
    val unmetRequirements: Set<ResolverCoverageRequirement>,
)

/** Requirements and purposes that must survive when comparing a retained set of suites. */
data class ResolverCoverageSuiteSetCriteria(
    val requiredSuiteIds: Set<String>,
    val coverage: ResolverCoverageScoringCriteria,
) {
    init {
        require(requiredSuiteIds.none(String::isBlank)) { "Required suite IDs must not be blank" }
    }
}

data class ResolverCoverageSuiteSetSize(
    val suites: Int,
    val cases: Int,
    val schemas: Int,
)

enum class ResolverCoverageSuiteSetRelation {
    INFEASIBLE,
    BECOMES_FEASIBLE,
    SMALLER,
    LARGER,
    EQUIVALENT,
    TRADEOFF,
}

/** Checks suite-set requirements first, then compares the size of the retained sets. */
data class ResolverCoverageSuiteSetComparison(
    val baselineSuiteIds: Set<String>,
    val candidateSuiteIds: Set<String>,
    val criteria: ResolverCoverageSuiteSetCriteria,
    val coverage: ResolverCoverageCandidateComparison,
) {
    val addedSuiteIds: Set<String> get() = candidateSuiteIds - baselineSuiteIds
    val removedSuiteIds: Set<String> get() = baselineSuiteIds - candidateSuiteIds
    val missingRequiredSuiteIds: Set<String> get() = criteria.requiredSuiteIds - candidateSuiteIds

    val baselineSize: ResolverCoverageSuiteSetSize
        get() = size(coverage.analysis.suite.baselineTestCases, baselineSuiteIds.size, coverage.analysis.schemas.count { it.baselineTestCases > 0 })

    val candidateSize: ResolverCoverageSuiteSetSize
        get() = size(coverage.analysis.suite.candidateTestCases, candidateSuiteIds.size, coverage.analysis.schemas.count { it.candidateTestCases > 0 })

    val candidateFeasible: Boolean
        get() = missingRequiredSuiteIds.isEmpty() && coverage.candidateScore.meetsRequirements

    val baselineFeasible: Boolean
        get() = (criteria.requiredSuiteIds - baselineSuiteIds).isEmpty() && coverage.baselineScore.meetsRequirements

    val relation: ResolverCoverageSuiteSetRelation
        get() {
            if (!candidateFeasible) return ResolverCoverageSuiteSetRelation.INFEASIBLE
            if (!baselineFeasible) return ResolverCoverageSuiteSetRelation.BECOMES_FEASIBLE
            val before = baselineSize
            val after = candidateSize
            val noLarger = after.suites <= before.suites && after.cases <= before.cases && after.schemas <= before.schemas
            val noSmaller = after.suites >= before.suites && after.cases >= before.cases && after.schemas >= before.schemas
            return when {
                noLarger && after != before -> ResolverCoverageSuiteSetRelation.SMALLER
                noSmaller && after != before -> ResolverCoverageSuiteSetRelation.LARGER
                after == before -> ResolverCoverageSuiteSetRelation.EQUIVALENT
                else -> ResolverCoverageSuiteSetRelation.TRADEOFF
            }
        }

    private fun size(
        cases: Int,
        suiteCount: Int,
        schemaCount: Int,
    ) = ResolverCoverageSuiteSetSize(suites = suiteCount, cases = cases, schemas = schemaCount)
}

/** Compare aggregate reports when adding or removing saved suites from the retained set. */
fun ResolverCoverageReport.compareSuiteSetCandidate(
    candidate: ResolverCoverageReport,
    baselineSuiteIds: Set<String>,
    candidateSuiteIds: Set<String>,
    criteria: ResolverCoverageSuiteSetCriteria,
): ResolverCoverageSuiteSetComparison {
    require(baselineSuiteIds.none(String::isBlank) && candidateSuiteIds.none(String::isBlank)) { "Suite IDs must not be blank" }
    require(criteria.requiredSuiteIds.all { it in baselineSuiteIds + candidateSuiteIds }) { "Criteria name an unknown required suite" }
    require(baselineSuiteIds == analysis.suiteIds()) { "Baseline suite IDs do not match the measured cases" }
    require(candidateSuiteIds == candidate.analysis.suiteIds()) { "Candidate suite IDs do not match the measured cases" }
    return ResolverCoverageSuiteSetComparison(
        baselineSuiteIds = baselineSuiteIds,
        candidateSuiteIds = candidateSuiteIds,
        criteria = criteria,
        coverage = compareCandidate(candidate, criteria.coverage),
    )
}

private fun ResolverCoverageAnalysis.suiteIds(): Set<String> = signatures.mapTo(mutableSetOf()) { it.test.batchId.substringBefore('/') }

/** Compares complete suite snapshots; the candidate replaces or edits the baseline suite. */
fun ResolverCoverageReport.compareCandidate(
    candidate: ResolverCoverageReport,
    scoringCriteria: ResolverCoverageScoringCriteria,
): ResolverCoverageCandidateComparison {
    require(modelVersion == candidate.modelVersion) { "Cannot compare different coverage model versions" }
    val baselineCatalog = metrics.map { Triple(it.id, it.evidenceKind, it.description) }
    val candidateCatalog = candidate.metrics.map { Triple(it.id, it.evidenceKind, it.description) }
    require(baselineCatalog == candidateCatalog) { "Cannot compare different coverage metric catalogs" }
    val obligationIds = metrics.mapTo(mutableSetOf()) { it.id }
    val attributeIds = (attributes + candidate.attributes).mapTo(mutableSetOf()) { it.id }
    require(
        scoringCriteria.requirements
            .filter { it.kind == ResolverCoverageRequirementKind.OBLIGATION }
            .all { it.id in obligationIds }
    ) { "Scoring criteria name an unknown obligation" }
    require(
        scoringCriteria.requirements
            .filter { it.kind == ResolverCoverageRequirementKind.ATTRIBUTE }
            .all { it.id in attributeIds || it.id.isOpenEndedResolverAttribute() }
    ) { "Scoring criteria name an unknown resolver attribute" }
    return ResolverCoverageCandidateComparison(
        modelVersion = modelVersion,
        scoringCriteria = scoringCriteria,
        metrics = metrics.zip(candidate.metrics).map { (baselineMetric, candidateMetric) ->
            val baseline = baselineMetric.support
            val candidateSupport = candidateMetric.support
            ResolverCoverageMetricComparison(
                id = baselineMetric.id,
                evidenceKind = baselineMetric.evidenceKind,
                description = baselineMetric.description,
                baselineSupport = baseline,
                candidateSupport = candidateSupport,
                supportChange = baseline.supportChangeTo(candidateSupport),
            )
        },
        attributes = compareAttributes(attributes, candidate.attributes),
        analysis = analysis.compareCandidate(candidate.analysis),
    )
}

private fun String.isOpenEndedResolverAttribute(): Boolean = openEndedAttributeId.matches(this)

private fun compareAttributes(
    baseline: List<ResolverCoverageAttribute>,
    candidate: List<ResolverCoverageAttribute>,
): List<ResolverCoverageAttributeComparison> {
    val baselineById = baseline.associateBy { it.id }
    val candidateById = candidate.associateBy { it.id }
    return (baselineById.keys + candidateById.keys).distinct().sorted().map { id ->
        val before = baselineById[id]
        val after = candidateById[id]
        val baselineSupport = before?.support ?: ZERO_COVERAGE_SUPPORT
        val candidateSupport = after?.support ?: ZERO_COVERAGE_SUPPORT
        ResolverCoverageAttributeComparison(
            id = id,
            description = after?.description ?: requireNotNull(before).description,
            baselineSupport = baselineSupport,
            candidateSupport = candidateSupport,
            supportChange = baselineSupport.supportChangeTo(candidateSupport),
        )
    }
}

private val ZERO_COVERAGE_SUPPORT = CoverageSupport(0, 0, 0, 0, 0, 0)

private fun CoverageSupport.supportChangeTo(candidate: CoverageSupport) =
    CoverageSupportChange(
        occurrences = candidate.occurrences - occurrences,
        executions = candidate.executions - executions,
        tests = candidate.tests - tests,
        registries = candidate.registries - registries,
        batches = candidate.batches - batches,
        schemas = candidate.schemas - schemas,
    )

/** JSON encoding for the versioned resolver-coverage.json companion artifact. */
object ResolverCoverageReportJson {
    fun write(
        report: ResolverCoverageReport,
        output: Appendable,
    ) {
        output.append(PropertyTestJson.write(report))
    }

    fun read(input: Reader): ResolverCoverageReport = PropertyTestJson.read(input.readText())
}

/** Explicit local obligations can include any number of attributes; absent obligations return zero. */
class OccurrenceCoverageObligation(
    val id: String,
    val description: String = id,
    val code: String = id,
    val applicableTo: (Config) -> Boolean = { true },
    val matches: (ResolverCoverageRow) -> Boolean,
)

/** Only complete, correctness-checked campaigns should construct a measurement. */
data class ResolverCoverageMeasurement(
    val executions: List<CoverageExecution>,
    val rows: List<ResolverCoverageRow>,
    val modelVersion: Int = RESOLVER_COVERAGE_MODEL_VERSION,
    val dependencies: List<ResolverDependencyRow> = emptyList(),
    val checkerOccurrences: List<CheckerCoverageOccurrence> = emptyList(),
    val csvOccurrences: List<ResolverCoverageRow> = rows,
) {
    init {
        require(modelVersion == RESOLVER_COVERAGE_MODEL_VERSION) { "Incompatible coverage model" }
        require(executions.distinctBy { it.runId to it.executionId }.size == executions.size) { "Duplicate execution ID" }
        val completedExecutions = executions.toSet()
        require(rows.all { it.execution in completedExecutions }) { "Occurrence does not belong to a completed execution" }
        require(rows.distinctBy { Triple(it.runId, it.executionId, it.occurrenceId) }.size == rows.size) { "Duplicate occurrence ID" }
        require(csvOccurrences.all { it.execution in completedExecutions }) { "CSV occurrence does not belong to a completed execution" }
        require(csvOccurrences.distinctBy { Triple(it.runId, it.executionId, it.occurrenceId) }.size == csvOccurrences.size) { "Duplicate CSV occurrence ID" }
        require(dependencies.all { it.execution in completedExecutions }) { "Dependency does not belong to a completed execution" }
        require(checkerOccurrences.all { it.execution in completedExecutions }) { "Checker occurrence does not belong to a completed execution" }
        val occurrencesById = rows.associateBy { Triple(it.runId, it.executionId, it.occurrenceId) }
        require(
            dependencies.all { dependency ->
                val provider = occurrencesById[Triple(dependency.runId, dependency.executionId, dependency.providerOccurrenceId)]
                val consumer = occurrencesById[Triple(dependency.runId, dependency.executionId, dependency.consumerOccurrenceId)]
                // Dependency observations are direct evidence. A result row may be absent for either endpoint,
                // but when it exists its coordinate must agree with the observed edge.
                (provider == null || provider.fieldCoordinate == dependency.providerFieldCoordinate) &&
                    (consumer == null || consumer.fieldCoordinate == dependency.consumerFieldCoordinate)
            }
        ) { "Dependency coordinates conflict with recorded occurrences" }
    }

    fun support(obligation: OccurrenceCoverageObligation): CoverageSupport = occurrenceEvidence(obligation).support()

    internal fun checkerEvidence(matches: (CheckerCoverageOccurrence) -> Boolean) = ResolverCoverageEvidence(checkerOccurrences = checkerOccurrences.filter(matches).toSet())

    internal fun argumentBackedVariableEvidence(): ResolverCoverageEvidence =
        ResolverCoverageEvidence(
            rows = rows.filter { it.resolutionRole == ResolutionRole.INVOKED && ResolverVariableBindingSource.ARGUMENT in it.variableBindingSources }.toSet(),
            checkerOccurrences = checkerOccurrences.filter { ResolverVariableBindingSource.ARGUMENT in it.variableBindingSources }.toSet(),
        )

    internal fun multiStepArgumentPathEvidence(): ResolverCoverageEvidence =
        ResolverCoverageEvidence(
            rows = rows.filter { it.resolutionRole == ResolutionRole.INVOKED && it.maxArgumentPathDepth > 1 }.toSet(),
            checkerOccurrences = checkerOccurrences.filter { it.maxArgumentPathDepth > 1 }.toSet(),
        )

    internal fun checkerRuntimeVariableEvidence(): ResolverCoverageEvidence = checkerEvidence { it.variableBindingSources.isNotEmpty() }

    internal fun occurrenceEvidence(obligation: OccurrenceCoverageObligation) = rowsEvidence { it.resolutionRole == ResolutionRole.INVOKED && obligation.matches(it) }

    fun bothSourcesOnOneOccurrence(): CoverageSupport = bothSourcesOnOneOccurrenceEvidence().support()

    /** Coexistence alone establishes no provider/consumer relationship. */
    fun bothSourcesWithinOneExecution(): CoverageSupport = bothSourcesWithinOneExecutionEvidence().support()

    /** Counts executions with both a successful resolver result and a resolver error. */
    fun successfulAndFailingBranchesWithinOneExecution(): CoverageSupport = successfulAndFailingBranchesWithinOneExecutionEvidence().support()

    /** Counts terminal provider cells with recorded edges to at least two consumer occurrences. */
    fun sharedProviderFanOut(): CoverageSupport = sharedProviderFanOutEvidence().support()

    /** A terminal provider cell is identified by its occurrence path, not its field coordinate. */
    fun multipleProviderFanIn(): CoverageSupport = multipleProviderFanInEvidence().support()

    /** All three conditions belong to one invoked occurrence. */
    fun listObjectFieldError(): CoverageSupport = listObjectFieldErrorEvidence().support()

    /** A result-tree path from one invoked resolver occurrence reaches another. */
    fun resolverOutputContainsDescendant(): CoverageSupport = resolverOutputContainsDescendantEvidence().support()

    /** A provider's owning object is an ancestor of the consumer field occurrence. */
    fun descendantReadsAncestor(): CoverageSupport = descendantReadsAncestorEvidence().support()

    /** List depth comes from the resolver endpoint rows; absent endpoints do not count. */
    fun providerReadCrossesListBoundary(): CoverageSupport = providerReadCrossesListBoundaryEvidence().support()

    /** A diamond is P->A, P->B, A->C, and B->C in one execution. */
    fun providerDependencyDiamond(): CoverageSupport = providerDependencyDiamondEvidence().support()

    /** The recorded edge proves the consumer read a provider cell with a null or error outcome. */
    fun providerNullOrErrorReachesConsumer(): CoverageSupport = providerNullOrErrorReachesConsumerEvidence().support()

    internal fun bothSourcesOnOneOccurrenceEvidence() =
        rowsEvidence {
            it.resolutionRole == ResolutionRole.INVOKED && it.variableBindingSources.containsAll(argumentAndObjectFieldSources)
        }

    internal fun bothSourcesWithinOneExecutionEvidence(): ResolverCoverageEvidence {
        val qualifying = rows.filter { it.resolutionRole == ResolutionRole.INVOKED }
            .groupBy { it.execution }
            .filterValues { group ->
                group.any { ResolverVariableBindingSource.ARGUMENT in it.variableBindingSources } &&
                    group.any { ResolverVariableBindingSource.OBJECT_FIELD in it.variableBindingSources }
            }.values.flatten()
            .filter { ResolverVariableBindingSource.ARGUMENT in it.variableBindingSources || ResolverVariableBindingSource.OBJECT_FIELD in it.variableBindingSources }
        return ResolverCoverageEvidence(rows = qualifying.toSet())
    }

    internal fun successfulAndFailingBranchesWithinOneExecutionEvidence(): ResolverCoverageEvidence {
        val qualifying = rows.filter { it.resolutionRole == ResolutionRole.INVOKED }
            .groupBy { it.execution }
            .filterValues { group ->
                group.any { it.outputKind == OutputKind.ERROR } && group.any { it.outputKind != OutputKind.ERROR }
            }.values.flatten()
        return ResolverCoverageEvidence(rows = qualifying.toSet())
    }

    internal fun sharedProviderFanOutEvidence() =
        dependencyEvidenceGroups(
            qualifies = { edges -> edges.map { it.consumerOccurrenceId }.distinct().size > 1 },
            key = { Triple(it.runId, it.executionId, it.providerOccurrenceId) },
        )

    internal fun multipleProviderFanInEvidence() =
        dependencyEvidenceGroups(
            qualifies = { edges -> edges.map { it.providerOccurrenceId }.distinct().size > 1 },
            key = { Triple(it.runId, it.executionId, it.consumerOccurrenceId) },
        )

    internal fun listObjectFieldErrorEvidence() =
        rowsEvidence {
            it.resolutionRole == ResolutionRole.INVOKED && it.locus == ResolverLocus.LIST_ELEMENT_OBJECT &&
                ResolverVariableBindingSource.OBJECT_FIELD in it.variableBindingSources && it.outputKind == OutputKind.ERROR
        }

    internal fun resolverOutputContainsDescendantEvidence(): ResolverCoverageEvidence = ResolverCoverageEvidence(rows = resultTreeDescendantPairs.flatMap { listOf(it.first, it.second) }.toSet())

    internal fun descendantReadsAncestorEvidence(): ResolverCoverageEvidence = dependencyEvidence(descendantReadEdges())

    internal fun providerReadCrossesListBoundaryEvidence(): ResolverCoverageEvidence = dependencyEvidence(listBoundaryReadEdges())

    internal fun providerDependencyDiamondEvidence(): ResolverCoverageEvidence = ResolverCoverageEvidence(dependencyGroups = dependencies.diamondGroups())

    internal fun providerNullOrErrorReachesConsumerEvidence(): ResolverCoverageEvidence = dependencyEvidence(providerOutcomeEdges())

    private fun rowsEvidence(matches: (ResolverCoverageRow) -> Boolean) = ResolverCoverageEvidence(rows = rows.filter(matches).toSet())

    private fun dependencyEvidence(edges: List<ResolverDependencyRow>) = ResolverCoverageEvidence(dependencyGroups = edges.map(::listOf))

    private fun dependencyEvidenceGroups(
        qualifies: (List<ResolverDependencyRow>) -> Boolean,
        key: (ResolverDependencyRow) -> Any,
    ) = ResolverCoverageEvidence(
        dependencyGroups = dependencies.groupBy(key).values.filter(qualifies),
    )

    // Each row looks up only the rows at its own ancestor paths, instead of comparing every pair of rows in an execution.
    internal val resultTreeDescendantPairs: List<Pair<ResolverCoverageRow, ResolverCoverageRow>> by lazy {
        val byExecution = rows.filter { it.resolutionRole == ResolutionRole.INVOKED }.groupBy { it.runId to it.executionId }
        buildList {
            byExecution.values.forEach { executionRows ->
                val paths = executionRows.map(ResolverCoverageRow::parsedResultPath)
                val indicesByPath = paths.withIndex().groupBy({ it.value }, { it.index })
                executionRows.indices
                    .flatMap { descendant ->
                        val path = paths[descendant]
                        (0 until path.components.size).flatMap { length ->
                            indicesByPath[path.copy(components = path.components.take(length))].orEmpty().map { ancestor -> ancestor to descendant }
                        }
                    }
                    .filter { (ancestor, descendant) -> executionRows[ancestor] != executionRows[descendant] }
                    .sortedWith(compareBy({ it.first }, { it.second }))
                    .forEach { (ancestor, descendant) -> add(executionRows[ancestor] to executionRows[descendant]) }
            }
        }
    }

    internal fun descendantReadEdges(): List<ResolverDependencyRow> =
        dependencies.filter { edge ->
            val providerOwner = edge.provider.occurrenceCoordinate?.let(::parsedResolverResultPath)?.ownerPath()
            val consumerPath = edge.consumer.occurrenceCoordinate?.let(::parsedResolverResultPath)
            providerOwner != null && consumerPath != null && providerOwner.isStrictAncestorOf(consumerPath)
        }

    internal fun listBoundaryReadEdges(): List<ResolverDependencyRow> {
        val rowsByOccurrence = rows.associateBy { Triple(it.runId, it.executionId, it.occurrenceId) }
        return dependencies.filter { edge ->
            val provider = rowsByOccurrence[Triple(edge.runId, edge.executionId, edge.providerOccurrenceId)]
            val consumer = rowsByOccurrence[Triple(edge.runId, edge.executionId, edge.consumerOccurrenceId)]
            provider != null && consumer != null && provider.listAncestorCount != consumer.listAncestorCount
        }
    }

    internal fun providerOutcomeEdges(): List<ResolverDependencyRow> = dependencies.filter { it.providerOutcome != ProviderCellOutcome.VALUE }

    /** Reports each RFC obligation separately, including obligations with zero support. */
    fun report(): ResolverCoverageReport =
        ResolverCoverageReport(
            modelVersion = modelVersion,
            executions = executions,
            metrics = resolverCoverageMetricCatalog.map { it.measure(this) },
            attributes = resolverCoverageAttributes(this),
            analysis = analyze(),
        )
}

/** One category-qualified interaction pattern, without resolver or test identity in its key. */
data class ResolverInteractionVector(
    val categoryId: String,
    val participants: List<ResolverInteractionParticipant>,
    val relationships: List<ResolverInteractionRelationship> = emptyList(),
) {
    init {
        require(categoryId.isNotBlank())
        require(participants.isNotEmpty() || relationships.isNotEmpty())
    }
}

/** A resolver's taxonomy values in its role within an interaction. */
data class ResolverInteractionParticipant(
    val role: String,
    val taxonomy: ResolverOccurrenceSignature?,
    val checkerTaxonomy: CheckerOccurrenceSignature? = null,
) {
    init {
        require(role.isNotBlank())
    }
}

/** Taxonomy for a checker call, kept separate from field-resolver signatures. */
data class CheckerOccurrenceSignature(
    val checkerKind: CheckerKind,
    val variableBindingSources: Set<ResolverVariableBindingSource>,
    val maxArgumentPathDepth: Int,
    val correspondingResolverRole: ResolutionRole?,
)

/** Existing provider-read properties that describe a relationship between participants. */
data class ResolverInteractionRelationship(
    val providerTaxonomy: ResolverOccurrenceSignature?,
    val consumerTaxonomy: ResolverOccurrenceSignature?,
    val providerSource: ResolverVariableBindingSource,
    val providerOutcome: ProviderCellOutcome,
)

/** One observed vector with its resolver, test, schema, and batch provenance. */
data class ResolverInteractionVectorObservation(
    val vector: ResolverInteractionVector,
    val runId: String,
    val executionId: String,
    val test: CoverageTestId,
    val resolverNames: Set<String>,
    val fieldCoordinates: Set<String>,
)

/** Extracts vectors for every category in RFC-271's existing resolver coverage catalog. */
fun ResolverCoverageMeasurement.interactionVectorObservations(): List<ResolverInteractionVectorObservation> {
    val rowsByOccurrence = rows.associateBy { Triple(it.runId, it.executionId, it.occurrenceId) }
    val observations = mutableListOf<ResolverInteractionVectorObservation>()

    fun append(
        vector: ResolverInteractionVector,
        execution: CoverageExecution,
        endpointRows: Collection<ResolverCoverageRow>,
        edges: Collection<ResolverDependencyRow> = emptyList(),
        checkerOccurrences: Collection<CheckerCoverageOccurrence> = emptyList(),
    ) {
        observations += ResolverInteractionVectorObservation(
            vector = vector,
            runId = execution.runId,
            executionId = execution.executionId,
            test = execution.test,
            resolverNames = endpointRows.mapTo(sortedSetOf(), ResolverCoverageRow::resolverName) +
                checkerOccurrences.mapTo(sortedSetOf()) { it.checkedCoordinate } +
                edges.flatMapTo(sortedSetOf()) { listOf(it.providerFieldCoordinate, it.consumerFieldCoordinate) },
            fieldCoordinates = endpointRows.mapTo(sortedSetOf(), ResolverCoverageRow::fieldCoordinate) +
                checkerOccurrences.mapTo(sortedSetOf()) { it.checkedCoordinate } +
                edges.flatMapTo(sortedSetOf()) { listOf(it.providerFieldCoordinate, it.consumerFieldCoordinate) },
        )
    }

    resolverCoverageMetricCatalog.forEach { definition ->
        val evidence = definition.evidence(this)
        when (definition.evidenceKind) {
            CoverageEvidenceKind.LOCAL_COMBINATION -> {
                evidence.rows.forEach { row ->
                    append(
                        ResolverInteractionVector(
                            categoryId = definition.id,
                            participants = listOf(ResolverInteractionParticipant("occurrence", row.interactionTaxonomy())),
                        ),
                        row.execution,
                        listOf(row),
                    )
                }
                evidence.checkerOccurrences.forEach { checker ->
                    append(
                        ResolverInteractionVector(
                            categoryId = definition.id,
                            participants = listOf(
                                ResolverInteractionParticipant(
                                    role = "checker",
                                    taxonomy = null,
                                    checkerTaxonomy = checker.interactionTaxonomy(),
                                ),
                            ),
                        ),
                        checker.execution,
                        emptyList(),
                        checkerOccurrences = listOf(checker),
                    )
                }
            }

            CoverageEvidenceKind.EXECUTION_COEXISTENCE -> evidence.rows.groupBy { it.execution }.forEach { (execution, groupRows) ->
                val participants = groupRows.map { ResolverInteractionParticipant("member", it.interactionTaxonomy()) }
                    .sortedWith(compareBy<ResolverInteractionParticipant> { it.role }.thenBy { it.taxonomy?.interactionTaxonomyKey().orEmpty() })
                append(ResolverInteractionVector(definition.id, participants), execution, groupRows)
            }

            CoverageEvidenceKind.RESULT_TREE_PATH -> {
                val evidenceRows = evidence.rows
                resultTreeDescendantPairs.filter { (ancestor, descendant) -> ancestor in evidenceRows && descendant in evidenceRows }
                    .forEach { (ancestor, descendant) ->
                        append(
                            ResolverInteractionVector(
                                categoryId = definition.id,
                                participants = listOf(
                                    ResolverInteractionParticipant("ancestor", ancestor.interactionTaxonomy()),
                                    ResolverInteractionParticipant("descendant", descendant.interactionTaxonomy()),
                                ),
                            ),
                            ancestor.execution,
                            listOf(ancestor, descendant),
                        )
                    }
            }

            CoverageEvidenceKind.DEPENDENCY_RELATIONSHIP -> evidence.dependencyGroups.forEach { group ->
                val sortedEdges = group.map { edge ->
                    val provider = rowsByOccurrence[Triple(edge.runId, edge.executionId, edge.providerOccurrenceId)]
                    val consumer = rowsByOccurrence[Triple(edge.runId, edge.executionId, edge.consumerOccurrenceId)]
                    Triple(edge, provider, consumer)
                }.sortedBy { (edge, provider, consumer) ->
                    listOf(
                        provider?.interactionTaxonomy()?.interactionTaxonomyKey().orEmpty(),
                        consumer?.interactionTaxonomy()?.interactionTaxonomyKey().orEmpty(),
                        edge.providerSource.name,
                        edge.providerOutcome.name,
                    ).joinToString("\u0000")
                }
                val relationships = sortedEdges.map { (edge, provider, consumer) ->
                    ResolverInteractionRelationship(
                        providerTaxonomy = provider?.interactionTaxonomy(),
                        consumerTaxonomy = consumer?.interactionTaxonomy(),
                        providerSource = edge.providerSource,
                        providerOutcome = edge.providerOutcome,
                    )
                }
                val edges = sortedEdges.map { it.first }
                val endpointRows = sortedEdges.flatMap { listOfNotNull(it.second, it.third) }
                append(
                    ResolverInteractionVector(definition.id, emptyList(), relationships),
                    edges.first().execution,
                    endpointRows,
                    edges,
                )
            }
        }
    }

    return observations.sortedWith(
        compareBy<ResolverInteractionVectorObservation> { it.vector.categoryId }
            .thenBy { it.test.batchId }
            .thenBy { it.test.schemaId }
            .thenBy { it.test.registryId }
            .thenBy { it.test.queryId }
            .thenBy { it.vector.toString() }
    )
}

private fun ResolverCoverageRow.interactionTaxonomy() =
    ResolverOccurrenceSignature(
        resolutionRole = resolutionRole,
        locus = locus,
        stampClass = stampClass,
        listAncestorCount = listAncestorCount,
        variableBindingSources = variableBindingSources,
        maxProviderPathDepth = maxProviderPathDepth,
        maxArgumentPathDepth = maxArgumentPathDepth,
        argumentState = argumentState,
        declaredOutputShape = declaredOutputShape,
        outputKind = outputKind,
    )

private fun CheckerCoverageOccurrence.interactionTaxonomy() =
    CheckerOccurrenceSignature(
        checkerKind = checkerKind,
        variableBindingSources = variableBindingSources,
        maxArgumentPathDepth = maxArgumentPathDepth,
        correspondingResolverRole = correspondingResolverRole,
    )

private fun ResolverOccurrenceSignature.interactionTaxonomyKey(): String =
    listOf(
        resolutionRole.name,
        locus.name,
        stampClass.name,
        listAncestorCount.toString(),
        variableBindingSources.map { it.name }.sorted().joinToString("|"),
        maxProviderPathDepth?.toString().orEmpty(),
        maxArgumentPathDepth.toString(),
        argumentState.name,
        declaredOutputShape.name,
        outputKind.name,
    ).joinToString("\u0000")

/** Combines completed suite measurements while preserving each saved case's suite-scoped identity. */
fun combineCoverageMeasurements(measurements: Collection<ResolverCoverageMeasurement>): ResolverCoverageMeasurement {
    require(measurements.isNotEmpty()) { "At least one suite measurement is required" }
    require(measurements.map { it.modelVersion }.distinct().size == 1) { "Cannot combine different coverage model versions" }
    val executions =
        measurements.flatMap { measurement ->
            measurement.executions.map { execution -> execution.copy(test = execution.test.withSuiteScopedSchemaId()) }
        }
    val executionsById = executions.associateBy { it.runId to it.executionId }
    return ResolverCoverageMeasurement(
        executions = executions,
        rows =
            measurements.flatMap { measurement ->
                measurement.rows.map { row -> row.copy(schemaId = row.test.withSuiteScopedSchemaId().schemaId) }
            },
        modelVersion = measurements.first().modelVersion,
        dependencies =
            measurements.flatMap { measurement ->
                measurement.dependencies.map { dependency ->
                    dependency.copy(execution = executionsById.getValue(dependency.runId to dependency.executionId))
                }
            },
        checkerOccurrences =
            measurements.flatMap { measurement ->
                measurement.checkerOccurrences.map { occurrence ->
                    occurrence.copy(execution = executionsById.getValue(occurrence.execution.runId to occurrence.execution.executionId))
                }
            },
        csvOccurrences = measurements.flatMap { measurement ->
            measurement.csvOccurrences.map { row -> row.copy(schemaId = row.test.withSuiteScopedSchemaId().schemaId) }
        },
    )
}

private fun CoverageTestId.withSuiteScopedSchemaId(): CoverageTestId {
    val suitePrefix = "${batchId.substringBefore('/')}/"
    return if (schemaId.startsWith(suitePrefix)) this else copy(schemaId = "$suitePrefix$schemaId")
}

internal fun resolverCoverageAttributes(measurement: ResolverCoverageMeasurement): List<ResolverCoverageAttribute> {
    val invoked = measurement.rows.filter { it.resolutionRole == ResolutionRole.INVOKED }
    val exactListDepths = invoked.map { it.listAncestorCount }.distinct().sorted()
    val exactProviderPathDepths = invoked.mapNotNull { it.maxProviderPathDepth }.distinct().sorted()
    val exactArgumentPathDepths = invoked.map { it.maxArgumentPathDepth }.distinct().sorted()
    val exactFragmentDepths = invoked.map { it.objectFragment.depth }.distinct().sorted()
    val checkerAttributes = buildList {
        CheckerKind.values().forEach { kind ->
            add(
                ResolverCoverageAttributeDefinition("checker_kind:${kind.name.lowercase()}", "A ${kind.name.lowercase()} checker is invoked.") { current ->
                    current.checkerOccurrences.filter { it.checkerKind == kind }.checkerSupport()
                },
            )
        }
        ResolverVariableBindingSource.values().forEach { source ->
            add(
                ResolverCoverageAttributeDefinition(
                    "checker_binding_source:${source.name.lowercase()}",
                    "An invoked checker uses a runtime variable bound from ${source.name.lowercase().replace('_', ' ')}."
                ) { current ->
                    current.checkerOccurrences.filter { source in it.variableBindingSources }.checkerSupport()
                },
            )
        }
        measurement.checkerOccurrences.map { it.maxArgumentPathDepth }.distinct().sorted().forEach { depth ->
            add(
                ResolverCoverageAttributeDefinition("checker_argument_path_depth:$depth", "An invoked checker has an argument input path of exactly $depth steps.") { current ->
                    current.checkerOccurrences.filter { it.maxArgumentPathDepth == depth }.checkerSupport()
                },
            )
        }
    }
    val openEndedAttributes =
        buildList {
            exactFragmentDepths.forEach { depth ->
                add(resolverAttribute("object_fragment_depth:$depth", "An invoked resolver's object fragment is exactly $depth selection levels deep.") { it.objectFragment.depth == depth })
            }
            exactListDepths.forEach { depth ->
                add(resolverAttribute("list_ancestor_count:$depth", "An invoked resolver has exactly $depth list ancestors.") { it.listAncestorCount == depth })
            }
            exactProviderPathDepths.forEach { depth ->
                add(resolverAttribute("provider_path_depth:$depth", "An invoked resolver has a provider path of exactly $depth steps.") { it.maxProviderPathDepth == depth })
            }
            exactArgumentPathDepths.forEach { depth ->
                add(resolverAttribute("argument_path_depth:$depth", "An invoked resolver has an argument input path of exactly $depth steps.") { it.maxArgumentPathDepth == depth })
            }
        }
    return (resolverCoverageAttributeDefinitions + openEndedAttributes + checkerAttributes).map { it.measure(measurement) }
}

private fun variableBindingSourcesLabel(sources: Set<ResolverVariableBindingSource>): String = if (sources.isEmpty()) "none" else sources.map { it.name.lowercase() }.sorted().joinToString("+")

internal data class ParsedResolverResultPath(val root: String, val components: List<Any?>) {
    fun isStrictAncestorOf(descendant: ParsedResolverResultPath): Boolean =
        root == descendant.root && components.size < descendant.components.size &&
            components == descendant.components.take(components.size)

    fun ownerPath(): ParsedResolverResultPath = copy(components = components.dropLast(1))
}

internal fun parsedResolverResultPath(resultPath: String): ParsedResolverResultPath {
    val path = PropertyTestJson.read<Map<String, Any?>>(resultPath)
    val root = requireNotNull(path["root"] as? String) { "Coverage result path has no root" }
    val components = requireNotNull(path["path"] as? List<*>) { "Coverage result path has no path components" }
    return ParsedResolverResultPath(root, components)
}

internal fun ResolverCoverageRow.parsedResultPath(): ParsedResolverResultPath = parsedResolverResultPath(resultPath)

internal fun Collection<ResolverDependencyRow>.diamondGroups(): List<List<ResolverDependencyRow>> {
    val diamonds = mutableListOf<List<ResolverDependencyRow>>()
    groupBy { it.runId to it.executionId }.values.forEach { executionEdges ->
        val byEndpoints = executionEdges.associateBy { it.providerOccurrenceId to it.consumerOccurrenceId }
        val consumersByProvider = executionEdges.groupBy { it.providerOccurrenceId }
            .mapValues { (_, edges) -> edges.mapTo(linkedSetOf()) { it.consumerOccurrenceId } }
        consumersByProvider.forEach { (source, firstHops) ->
            val mids = firstHops.toList()
            for (leftIndex in mids.indices) {
                for (rightIndex in leftIndex + 1 until mids.size) {
                    val left = mids[leftIndex]
                    val right = mids[rightIndex]
                    val commonTargets = consumersByProvider[left].orEmpty().intersect(consumersByProvider[right].orEmpty())
                    commonTargets.filter { it != source && it != left && it != right }.forEach { target ->
                        val edges = listOfNotNull(
                            byEndpoints[source to left],
                            byEndpoints[source to right],
                            byEndpoints[left to target],
                            byEndpoints[right to target],
                        )
                        if (edges.size == 4) diamonds += edges
                    }
                }
            }
        }
    }
    return diamonds
}

private val argumentAndObjectFieldSources =
    setOf(ResolverVariableBindingSource.ARGUMENT, ResolverVariableBindingSource.OBJECT_FIELD)

private fun List<ResolverCoverageRow>.support(): CoverageSupport =
    CoverageSupport(
        occurrences = map { Triple(it.runId, it.executionId, it.occurrenceId) }.distinct().size,
        executions = map { it.runId to it.executionId }.distinct().size,
        tests = map { it.test }.distinct().size,
        registries = map { it.batchId to it.registryId }.distinct().size,
        batches = map { it.batchId }.distinct().size,
        schemas = map { it.schemaId }.distinct().size,
    )

private fun List<CheckerCoverageOccurrence>.checkerSupport(): CoverageSupport =
    CoverageSupport(
        occurrences = size,
        executions = map { it.execution.runId to it.execution.executionId }.distinct().size,
        tests = map { it.execution.test }.distinct().size,
        registries = map { it.execution.test.batchId to it.execution.test.registryId }.distinct().size,
        batches = map { it.execution.test.batchId }.distinct().size,
        schemas = map { it.execution.test.schemaId }.distinct().size,
    )

private fun Collection<List<ResolverDependencyRow>>.dependencySupport(): CoverageSupport {
    val evidence = map { it.first() }
    return CoverageSupport(
        occurrences = size,
        executions = evidence.map { it.runId to it.executionId }.distinct().size,
        tests = evidence.map { it.execution.test }.distinct().size,
        registries = evidence.map { it.batchId to it.registryId }.distinct().size,
        batches = evidence.map { it.batchId }.distinct().size,
        schemas = evidence.map { it.schemaId }.distinct().size,
    )
}
