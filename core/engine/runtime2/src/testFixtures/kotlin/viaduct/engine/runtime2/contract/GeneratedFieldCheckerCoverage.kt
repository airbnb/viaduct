package viaduct.engine.runtime2.contract

import java.util.Collections
import java.util.IdentityHashMap
import viaduct.engine.runtime2.arbitrary.ArbitraryRegistry
import viaduct.engine.runtime2.arbitrary.FieldCoordinate
import viaduct.engine.runtime2.arbitrary.GeneratedFieldCheckerMode
import viaduct.engine.runtime2.arbitrary.ResolverTestRun
import viaduct.engine.runtime2.correctresolution.CorrectnessResolverObserver
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.resolution.framework.CheckerInvocationObservation

/** Independently observable interactions in a generated field-checker case. */
enum class GeneratedFieldCheckerCoverageSignature {
    FIELD_CHECKER,
    NONEMPTY_OBJECT_FRAGMENT,
    NONEMPTY_QUERY_FRAGMENT,
    FROM_ARGUMENT_VARIABLE,
    FROM_OBJECT_FIELD_VARIABLE,
    FROM_QUERY_FIELD_VARIABLE,
    FROM_PROVIDER_VARIABLE,
    NESTED_FROM_ARGUMENT_VARIABLE,
    NULLABLE_FROM_ARGUMENT_TRAVERSAL,
    PARENT_READING_RESOLVER_INPUT,
    DUPLICATE_NAMED_PAIR_PROJECTIONS,
    EMPTY_NAMED_PAIR,
    CHECKER_ONLY_OBJECT_DEMAND,
    CHECKER_ONLY_QUERY_DEMAND,
    PASSIVE_CHECKED_FIELD,
    SHARED_QUERY_OER_MULTIPLE_OWNERS,
    CHECKER_IN_ASSOCIATED_QUERY_OER,
    LIST_ELEMENT_OCCURRENCE,
    REPEATED_CHECKER_COORDINATE,
    ARGUMENT_DISTINCT_OCCURRENCES,
    SYMBOLIC_CHECKER_KEY,
    ROOT_FIELD_REFERENCE_RESULT,
    CHECKER_SUCCESS,
    CHECKER_DENIAL,
    RESOLVER_WITHOUT_CHECKER,
}

/** Generated potential and runtime activation evidence for one generated case. */
internal data class GeneratedFieldCheckerCoverageSnapshot(
    val generated: Set<GeneratedFieldCheckerCoverageSignature>,
    val activated: Set<GeneratedFieldCheckerCoverageSignature>,
    val activatedApplications: Map<GeneratedFieldCheckerCoverageSignature, Int>,
    val withheld: Set<GeneratedFieldCheckerCoverageSignature>,
) {
    init {
        require(generated.containsAll(activated)) {
            "Activated field-checker signatures were not generated: ${activated - generated}"
        }
    }
}

/** Aggregate signature counts, kept separate for generation and runtime activation. */
class GeneratedFieldCheckerCoverage(
    private val mode: GeneratedFieldCheckerMode,
) {
    private val generatedCases =
        GeneratedFieldCheckerCoverageSignature.entries.associateWithTo(linkedMapOf()) { 0 }
    private val activatedCases =
        GeneratedFieldCheckerCoverageSignature.entries.associateWithTo(linkedMapOf()) { 0 }
    private val activatedApplications =
        GeneratedFieldCheckerCoverageSignature.entries.associateWithTo(linkedMapOf()) { 0 }
    private val withheldCases =
        GeneratedFieldCheckerCoverageSignature.entries.associateWithTo(linkedMapOf()) { 0 }

    fun record(
        registry: ArbitraryRegistry,
        observation: GeneratedCaseObservation,
    ) {
        val snapshot = registry.fieldCheckerCoverage(mode, observation)
        snapshot.generated.forEach { signature -> generatedCases.increment(signature) }
        snapshot.activated.forEach { signature -> activatedCases.increment(signature) }
        snapshot.activatedApplications.forEach { (signature, count) ->
            activatedApplications.increment(signature, count)
        }
        snapshot.withheld.forEach { signature -> if (signature !in snapshot.generated) withheldCases.increment(signature) }
    }

    fun requireCovered(
        run: ResolverTestRun,
        required: Set<GeneratedFieldCheckerCoverageSignature>,
    ) {
        val missingGenerated = required.filterTo(linkedSetOf()) { generatedCases.getValue(it) == 0 }
        val missingActivated = required.filterTo(linkedSetOf()) { activatedCases.getValue(it) == 0 }
        run.requireCoverage(
            missingGenerated.isEmpty() && missingActivated.isEmpty(),
            missedFieldCheckerCoverageMessage(mode, missingGenerated, missingActivated, withheldCases, summary()),
        )
    }

    fun summary(): String =
        "generatedCases=$generatedCases, " +
            "activatedCases=$activatedCases, " +
            "activatedApplications=$activatedApplications"
}

/** Names the missed signatures, and those that [mode] withholds by installing no checker on the only coordinates that carry them. */
fun missedFieldCheckerCoverageMessage(
    mode: GeneratedFieldCheckerMode,
    missingGenerated: Set<GeneratedFieldCheckerCoverageSignature>,
    missingActivated: Set<GeneratedFieldCheckerCoverageSignature>,
    withheldCases: Map<GeneratedFieldCheckerCoverageSignature, Int>,
    summary: String,
): String =
    buildString {
        append("Generated field-checker profile missed required coverage signatures")
        if (missingGenerated.isNotEmpty()) append("; not generated=$missingGenerated")
        if (missingActivated.isNotEmpty()) append("; not activated=$missingActivated")
        val withheld = missingGenerated.filter { withheldCases.getOrDefault(it, 0) > 0 }
        if (withheld.isNotEmpty()) {
            append("; withheld by $mode=")
            append(withheld.joinToString(prefix = "[", postfix = "]") { "$it in ${withheldCases.getValue(it)} cases" })
            append(
                " (each occurs only at generated checker coordinates $mode leaves without a checker; " +
                    "ArbitraryRegistry.generatedFieldCheckerCoordinates chooses them, so restore an installed witness there " +
                    "rather than topping up the suite)",
            )
        }
        append("; ")
        append(summary)
    }

private fun ArbitraryRegistry.fieldCheckerCoverage(
    mode: GeneratedFieldCheckerMode,
    observation: GeneratedCaseObservation,
): GeneratedFieldCheckerCoverageSnapshot {
    val installedCheckerCoordinates = generatedFieldCheckerCoordinates(mode)
    val uncheckedCoordinates = generatedFieldCheckerCoordinates - installedCheckerCoordinates
    val generated =
        installedCheckerCoordinates
            .flatMapTo(linkedSetOf()) { sourceField -> generatedCheckerSignatures(sourceField) }
            .apply {
                if (installedCheckerCoordinates.isNotEmpty()) {
                    add(GeneratedFieldCheckerCoverageSignature.DUPLICATE_NAMED_PAIR_PROJECTIONS)
                    add(GeneratedFieldCheckerCoverageSignature.EMPTY_NAMED_PAIR)
                }
                if (
                    generatedFieldCheckerOnlyObjectDemandCoordinates.any(
                        installedCheckerCoordinates::contains,
                    )
                ) {
                    add(GeneratedFieldCheckerCoverageSignature.CHECKER_ONLY_OBJECT_DEMAND)
                }
                if (
                    generatedFieldCheckerOnlyQueryDemandCoordinates.any(
                        installedCheckerCoordinates::contains,
                    )
                ) {
                    add(GeneratedFieldCheckerCoverageSignature.CHECKER_ONLY_QUERY_DEMAND)
                }
                if (
                    features.sometimesPassiveFieldCount > 0 ||
                    features.generatedRootFieldReferenceCount > 0
                ) {
                    add(GeneratedFieldCheckerCoverageSignature.PASSIVE_CHECKED_FIELD)
                }
                if (installedCheckerCoordinates.size > 1) {
                    add(GeneratedFieldCheckerCoverageSignature.SHARED_QUERY_OER_MULTIPLE_OWNERS)
                }
                if (features.queryFragmentCount > 0) {
                    add(GeneratedFieldCheckerCoverageSignature.CHECKER_IN_ASSOCIATED_QUERY_OER)
                }
                if (features.variableCount > 0 && installedCheckerCoordinates.isNotEmpty()) {
                    add(GeneratedFieldCheckerCoverageSignature.SYMBOLIC_CHECKER_KEY)
                }
                if (observation.testCase.schema.features.hasOutputLists) {
                    add(GeneratedFieldCheckerCoverageSignature.LIST_ELEMENT_OCCURRENCE)
                    add(GeneratedFieldCheckerCoverageSignature.REPEATED_CHECKER_COORDINATE)
                }
                if (
                    observation.testCase.query.features.hasDuplicateSelections ||
                    features.queryFragmentCount > 0 ||
                    observation.ordinary.fragment.subselections
                        .repeatedSelectedFieldCoordinates()
                        .any { sourceResolverCoordinate(it) in installedCheckerCoordinates }
                ) {
                    add(GeneratedFieldCheckerCoverageSignature.REPEATED_CHECKER_COORDINATE)
                }
                if (
                    observation.testCase.query.features.hasDistinctArgumentSelections ||
                    installedCheckerCoordinates.any { coordinate ->
                        observation.ordinary.world.schema
                            .requireObjectField(coordinate.typeName, coordinate.fieldName)
                            .args
                            .isNotEmpty()
                    }
                ) {
                    add(GeneratedFieldCheckerCoverageSignature.ARGUMENT_DISTINCT_OCCURRENCES)
                }
                if (
                    installedCheckerCoordinates.isNotEmpty() &&
                    features.generatedRootFieldReferenceCount > 0
                ) {
                    add(GeneratedFieldCheckerCoverageSignature.ROOT_FIELD_REFERENCE_RESULT)
                }
                if (
                    installedCheckerCoordinates.any { coordinate ->
                        !generatedFieldCheckerDenies(coordinate, mode)
                    }
                ) {
                    add(GeneratedFieldCheckerCoverageSignature.CHECKER_SUCCESS)
                }
                if (
                    installedCheckerCoordinates.any { coordinate ->
                        generatedFieldCheckerDenies(coordinate, mode)
                    }
                ) {
                    add(GeneratedFieldCheckerCoverageSignature.CHECKER_DENIAL)
                }
                if (uncheckedCoordinates.isNotEmpty()) {
                    add(GeneratedFieldCheckerCoverageSignature.RESOLVER_WITHOUT_CHECKER)
                }
            }
    val activatedApplications = linkedMapOf<GeneratedFieldCheckerCoverageSignature, Int>()
    observation.executions.forEach { execution ->
        val resolutionObserver = execution.operation.resolutionObserver as CorrectnessResolverObserver
        val associatedRoots =
            Collections.newSetFromMap(IdentityHashMap<ObjectEngineResult, Boolean>()).apply {
                resolutionObserver.allQueryFragmentResults().values.flatten().forEach(::add)
                resolutionObserver.allCheckerQueryFragmentResults().values.flatten().forEach(::add)
            }
        val ownersByAssociatedRoot =
            IdentityHashMap<ObjectEngineResult, MutableSet<ResolverOccurrenceId>>()
        resolutionObserver.allQueryFragmentResults().forEach { (owner, roots) ->
            roots.forEach { root ->
                ownersByAssociatedRoot.computeIfAbsent(root) { linkedSetOf() }.add(owner)
            }
        }
        resolutionObserver.allCheckerQueryFragmentResults().forEach { (checkerOwner, roots) ->
            val owner = checkerOwner.second
            roots.forEach { root ->
                ownersByAssociatedRoot.computeIfAbsent(root) { linkedSetOf() }.add(owner)
            }
        }
        ownersByAssociatedRoot.values
            .filter { owners -> owners.size > 1 }
            .forEach { owners ->
                activatedApplications.increment(
                    GeneratedFieldCheckerCoverageSignature.SHARED_QUERY_OER_MULTIPLE_OWNERS,
                    owners.size,
                )
            }
        val invokedResolvers = resolutionObserver.invokedResolverOccurrences()
        execution.checkerApplications.forEach { application ->
            if (application.occurrencePath.last() !is ObjectEngineResult.GroundKey) {
                activatedApplications.increment(GeneratedFieldCheckerCoverageSignature.SYMBOLIC_CHECKER_KEY)
            }
            val sourceField =
                sourceResolverCoordinate(
                    FieldCoordinate(
                        application.checkedCoordinate.containingDef.name,
                        application.checkedCoordinate.name,
                    ),
                )
            generatedCheckerSignatures(sourceField).forEach { signature ->
                activatedApplications.increment(signature)
            }
            activatedApplications.increment(
                if (generatedFieldCheckerDenies(sourceField, mode)) {
                    GeneratedFieldCheckerCoverageSignature.CHECKER_DENIAL
                } else {
                    GeneratedFieldCheckerCoverageSignature.CHECKER_SUCCESS
                },
            )
            if (sourceField in generatedFieldCheckerOnlyObjectDemandCoordinates) {
                activatedApplications.increment(
                    GeneratedFieldCheckerCoverageSignature.CHECKER_ONLY_OBJECT_DEMAND,
                )
            }
            if (sourceField in generatedFieldCheckerOnlyQueryDemandCoordinates) {
                activatedApplications.increment(
                    GeneratedFieldCheckerCoverageSignature.CHECKER_ONLY_QUERY_DEMAND,
                )
            }
            activatedApplications.increment(
                GeneratedFieldCheckerCoverageSignature.DUPLICATE_NAMED_PAIR_PROJECTIONS,
            )
            activatedApplications.increment(GeneratedFieldCheckerCoverageSignature.EMPTY_NAMED_PAIR)
            if (
                ResolverOccurrenceId.at(
                    application.logicalQueryRoot,
                    application.occurrencePath,
                ) !in invokedResolvers
            ) {
                activatedApplications.increment(
                    GeneratedFieldCheckerCoverageSignature.PASSIVE_CHECKED_FIELD,
                )
            }
            if (associatedRoots.contains(application.logicalQueryRoot)) {
                activatedApplications.increment(
                    GeneratedFieldCheckerCoverageSignature.CHECKER_IN_ASSOCIATED_QUERY_OER,
                )
            }
            if (application.occurrencePath.any { component -> component is ListEngineResult.Index }) {
                activatedApplications.increment(
                    GeneratedFieldCheckerCoverageSignature.LIST_ELEMENT_OCCURRENCE,
                )
            }
            if (
                resolutionObserver.rootFieldReferenceInvocations().any { reference ->
                    reference.publicationRoot === application.logicalQueryRoot &&
                        application.occurrencePath.startsWith(reference.publicationPath)
                }
            ) {
                activatedApplications.increment(
                    GeneratedFieldCheckerCoverageSignature.ROOT_FIELD_REFERENCE_RESULT,
                )
            }
        }
        execution.checkerApplications
            .groupBy(CheckerInvocationObservation::checkedCoordinate)
            .values
            .filter { applications -> applications.size > 1 }
            .forEach { applications ->
                activatedApplications.increment(
                    GeneratedFieldCheckerCoverageSignature.REPEATED_CHECKER_COORDINATE,
                    applications.size,
                )
                val distinctArguments =
                    applications
                        .map { application -> checkNotNull(application.arguments).fieldValues }
                        .distinct()
                if (distinctArguments.size > 1) {
                    check(distinctArguments.any(Map<*, *>::isNotEmpty)) {
                        "Argument-distinct checker classification found only empty tuples: " +
                            applications.map(CheckerInvocationObservation::arguments)
                    }
                    activatedApplications.increment(
                        GeneratedFieldCheckerCoverageSignature.ARGUMENT_DISTINCT_OCCURRENCES,
                        applications.size,
                    )
                }
            }
        resolutionObserver.allResolverInvocations()
            .map { invocation ->
                sourceResolverCoordinate(
                    FieldCoordinate(
                        invocation.field.containingDef.name,
                        invocation.field.name,
                    ),
                )
            }.filter { coordinate ->
                coordinate in generatedFieldCheckerCoordinates &&
                    coordinate !in installedCheckerCoordinates
            }
            .forEach {
                activatedApplications.increment(
                    GeneratedFieldCheckerCoverageSignature.RESOLVER_WITHOUT_CHECKER,
                )
            }
    }
    return GeneratedFieldCheckerCoverageSnapshot(
        generated = generated,
        activated = activatedApplications.keys,
        activatedApplications = activatedApplications,
        withheld = uncheckedCoordinates.flatMapTo(linkedSetOf()) { generatedCheckerSignatures(it) },
    )
}

/**
 * Generated potential, independent of execution: the same concrete field can be selected under
 * different object paths, including paths through interfaces or unions. Syntactic repetitions
 * can still merge at runtime, so this does not establish activation.
 */
fun SelectionForest.repeatedSelectedFieldCoordinates(): Set<FieldCoordinate> {
    val seen = mutableSetOf<FieldCoordinate>()
    val repeated = mutableSetOf<FieldCoordinate>()

    fun visit(selections: SelectionForest) {
        selections.forEach { selection ->
            selection.possibleTypes.forEach { type ->
                val coordinate = FieldCoordinate(type.name, selection.key.field.name)
                if (!seen.add(coordinate)) repeated.add(coordinate)
            }
            visit(selection.subselections)
        }
    }
    visit(this)
    return repeated
}

private fun <T> List<T>.startsWith(prefix: List<T>): Boolean = size >= prefix.size && take(prefix.size) == prefix

private fun ArbitraryRegistry.generatedCheckerSignatures(sourceField: FieldCoordinate): Set<GeneratedFieldCheckerCoverageSignature> =
    buildSet {
        add(GeneratedFieldCheckerCoverageSignature.FIELD_CHECKER)
        if (sourceField in parentSelectingFragmentOwnerFields) return@buildSet
        if (objectFragmentSources.getValue(sourceField).isNotEmpty()) {
            add(GeneratedFieldCheckerCoverageSignature.NONEMPTY_OBJECT_FRAGMENT)
        }
        if (queryFragmentSources.getValue(sourceField).isNotEmpty()) {
            add(GeneratedFieldCheckerCoverageSignature.NONEMPTY_QUERY_FRAGMENT)
        }
        if (sourceField in fromObjectFieldVariableOwnerFields) add(GeneratedFieldCheckerCoverageSignature.FROM_OBJECT_FIELD_VARIABLE)
        if (sourceField in fromQueryFieldVariableOwnerFields) add(GeneratedFieldCheckerCoverageSignature.FROM_QUERY_FIELD_VARIABLE)
        if (sourceField in fromProviderVariableOwnerFields) add(GeneratedFieldCheckerCoverageSignature.FROM_PROVIDER_VARIABLE)
        if (sourceField in fromArgumentVariableOwnerFields) {
            add(GeneratedFieldCheckerCoverageSignature.FROM_ARGUMENT_VARIABLE)
        }
        if (sourceField in nestedFromArgumentVariableOwnerFields) {
            add(GeneratedFieldCheckerCoverageSignature.NESTED_FROM_ARGUMENT_VARIABLE)
        }
        if (sourceField in nullableTraversalFromArgumentVariableOwnerFields) {
            add(GeneratedFieldCheckerCoverageSignature.NULLABLE_FROM_ARGUMENT_TRAVERSAL)
        }
        if (sourceField in parentReadingResolverInputOwnerFields) {
            add(GeneratedFieldCheckerCoverageSignature.PARENT_READING_RESOLVER_INPUT)
        }
    }

private fun <K> MutableMap<K, Int>.increment(
    key: K,
    count: Int = 1,
) {
    this[key] = getOrDefault(key, 0) + count
}
