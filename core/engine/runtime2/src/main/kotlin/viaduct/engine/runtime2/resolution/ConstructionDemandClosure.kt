package viaduct.engine.runtime2.resolution

import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelection
import viaduct.engine.runtime2.model.ObjectSelectionForest
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.Selection
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.VariableInstanceId
import viaduct.engine.runtime2.model.concatenateSelectionForests
import viaduct.engine.runtime2.model.guardedBy
import viaduct.engine.runtime2.model.hasOutputValue
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.objectKey
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.registry.FieldCheckerResolver
import viaduct.engine.runtime2.model.registry.FieldResolverDependencies
import viaduct.engine.runtime2.model.registry.FieldValueResolver
import viaduct.engine.runtime2.model.registry.InstantiatedFieldPathDefinition
import viaduct.engine.runtime2.model.registry.ResolverFragments
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.registry.VariableInstanceDefinition
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.rootFieldReferenceDataOrNull
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.model.usedVariables
import viaduct.engine.runtime2.resolution.framework.CycleTask
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.OrchestrationConstructionDemand
import viaduct.engine.runtime2.resolution.framework.ResolverInputConstructionDemand
import viaduct.engine.runtime2.resolution.framework.argumentsContainErrorValue
import viaduct.engine.runtime2.resolution.framework.descendants
import viaduct.engine.runtime2.resolution.framework.fieldCheckerCycleTask
import viaduct.engine.runtime2.resolution.framework.fieldResolverCycleTask
import viaduct.engine.runtime2.resolution.framework.merge
import viaduct.engine.runtime2.resolution.framework.plus
import viaduct.engine.runtime2.resolution.framework.readPassiveValue
import viaduct.engine.runtime2.resolution.framework.requiresStandardResolution
import viaduct.engine.runtime2.resolution.framework.typeCheckerCycleTask
import viaduct.graphql.schema.ViaductSchema

/**
 * The result of joint construction-demand closure for one object orchestration and its associated
 * Query OER. Retained across variable binding declaration, dispatch validation, and field installation.
 */
internal class ClosedConstructionDemandContext(
    val objectRooted: ClosedOERConstructionDemandContext,
    val queryRooted: ClosedOERConstructionDemandContext,
)

/** Closed symbolic demand and its executable occurrences for one side of an orchestration pair. */
internal class ClosedOERConstructionDemandContext(
    val constructionDemand: Demand<ObjectSelectionForest>,
    val closedValueSelections: ObjectSelectionForest,
    val fieldCheckerOccurrences: Map<ObjectEngineResult.ObjectKey, FieldCheckerOccurrence>,
    val typeCheckerOccurrence: TypeCheckerOccurrence? = null,
    val fieldResolverOccurrences: Map<ObjectEngineResult.ObjectKey, FieldResolverOccurrence>,
    val rootFieldReferenceOccurrences: Map<ObjectEngineResult.ObjectKey, RootFieldReferenceOccurrence>,
    val variableProviderReadsByResolverOccurrence: Map<ResolverOccurrenceId, List<VariableProviderReadOccurrence>>,
) {
    /** Whether any field of this OER is published by a task: a resolver invocation or a source reference. */
    val hasActiveFields: Boolean
        get() = fieldResolverOccurrences.isNotEmpty() || rootFieldReferenceOccurrences.isNotEmpty()

    /** Calls [action] on each occurrence that publishes one of this OER's active fields, resolver invocations first. */
    inline fun forEachActiveOccurrence(action: (ActiveFieldOccurrence) -> Unit) {
        fieldResolverOccurrences.values.forEach(action)
        rootFieldReferenceOccurrences.values.forEach(action)
    }

    /**
     * Returns the included keys whose values the passive source must supply before dispatch.
     * Passive descent may also supply source fields outside this set: ones the producer was asked for but closure did not add.
     */
    fun passiveKeys(): List<ObjectEngineResult.ObjectKey> =
        closedValueSelections.byKey().mapNotNull { (key, selection) ->
            val isIncluded = selection.inclusionCondition !== InclusionCondition.Never
            val isActive = key in fieldResolverOccurrences || key in rootFieldReferenceOccurrences
            key.takeIf { isIncluded && !isActive }
        }
}

/** The OER and path that root one provider fragment. */
internal data class ProviderReadRoot(
    val startingResult: ObjectEngineResult,
    val pathRoot: ObjectEngineResult,
    val pathToStartingResult: List<PathComponent>,
) {
    companion object {
        fun from(occurrence: OEROccurrence): ProviderReadRoot =
            ProviderReadRoot(
                startingResult = occurrence.target,
                pathRoot = occurrence.root,
                pathToStartingResult = occurrence.path,
            )

        fun atRoot(result: ObjectEngineResult): ProviderReadRoot =
            ProviderReadRoot(
                startingResult = result,
                pathRoot = result,
                pathToStartingResult = emptyList(),
            )
    }
}

/** The object-fragment and Query-fragment roots available to one resolver occurrence. */
internal data class ProviderReadRoots(
    val objectFragmentRoot: ProviderReadRoot,
    val queryFragmentRoot: ProviderReadRoot,
) {
    companion object {
        fun forOccurrences(
            objectOccurrence: OEROccurrence,
            queryOccurrence: OEROccurrence,
        ): ProviderReadRoots =
            ProviderReadRoots(
                objectFragmentRoot = ProviderReadRoot.from(objectOccurrence),
                queryFragmentRoot = ProviderReadRoot.from(queryOccurrence),
            )

        fun queryRooted(queryOccurrence: OEROccurrence): ProviderReadRoots {
            val queryFragmentRoot = ProviderReadRoot.from(queryOccurrence)
            return ProviderReadRoots(
                objectFragmentRoot = queryFragmentRoot,
                queryFragmentRoot = queryFragmentRoot,
            )
        }
    }
}

/**
 * One planned provider-path read that produces an instantiated variable binding.
 * The definition identifies the provider path and destination variable; the condition controls
 * execution, and [reader] identifies the consumer for cycle checking. The containing
 * object or Query result supplies the root from which the provider path is read.
 */
internal class VariableProviderReadOccurrence(
    val providerRoot: ProviderReadRoot,
    val definition: InstantiatedFieldPathDefinition,
    val reader: CycleTask,
    val inclusionCondition: InclusionCondition,
)

/**
 * Closes demand for one object orchestration and returns the closed construction demand,
 * the field resolver and root field reference occurrences that satisfy it, and the object- and
 * Query-fragment variable-provider reads required by those resolver occurrences. The associated
 * Query OER has no passive source; every demanded Query field uses its registered resolver.
 */
internal fun EngineObjectData.Sync.closeOrchestrationConstructionDemand(
    world: Assumptions,
    objectOccurrence: OEROccurrence,
    queryOccurrence: OEROccurrence,
    initialDemand: OrchestrationConstructionDemand<SelectionForest>,
    engineExecutionContext: EngineExecutionContext?,
): ClosedConstructionDemandContext {
    require(schemaType(world.schema) == objectOccurrence.target.type) {
        "Source type ${type.name} does not match result type ${objectOccurrence.target.type.name}"
    }
    require(queryOccurrence.target.type == world.schema.requireQueryTypeDef()) {
        "Query-rooted construction demand must target Query"
    }
    require(
        queryOccurrence.root === queryOccurrence.target &&
            queryOccurrence.path.isEmpty(),
    ) {
        "Query-rooted construction demand must use a root OER occurrence"
    }
    require(queryOccurrence.root !== objectOccurrence.root) {
        "Resolver Query demand must not reuse the containing operation root"
    }

    // The same four forests as grounded closure, retaining symbolic argument identities.
    var pendingDemand = initialDemand.withLiftedParentDemand(world, engineExecutionContext)
    val demandContributions = mutableListOf(pendingDemand)

    // Query fragments demand fields within the associated root. Schema validation prohibits
    // parent backedges to Query, so this root cannot acquire incoming type-check demand.
    val objectTypeChecker = objectOccurrence.typeCheckerContext(world, engineExecutionContext)

    // Unlike grounded expanded-key sets, these also retain excluded/error reservations for
    // finalization. Only newly discovered satisfiable inclusions contribute fragment demand.
    val objectResolverContexts = linkedMapOf<ObjectEngineResult.ObjectKey, ResolverContext>()
    val queryResolverContexts = linkedMapOf<ObjectEngineResult.ObjectKey, ResolverContext>()
    val objectCheckerContexts = linkedMapOf<ObjectEngineResult.ObjectKey, CheckerContext>()
    val queryCheckerContexts = linkedMapOf<ObjectEngineResult.ObjectKey, CheckerContext>()
    val expansionState = SymbolicExpansionState()

    while (true) {
        val newObjectResolverKeyInclusions = pendingDemand.objectRooted.newResolverKeyInclusions(
            world = world,
            occurrence = objectOccurrence,
            resolverContexts = objectResolverContexts,
            expansionState = expansionState,
            requiresStandardResolution = ::requiresStandardResolution,
            engineExecutionContext = engineExecutionContext,
        )
        val newQueryResolverKeyInclusions = pendingDemand.queryRooted.newResolverKeyInclusions(
            world = world,
            occurrence = queryOccurrence,
            resolverContexts = queryResolverContexts,
            expansionState = expansionState,
            requiresStandardResolution = { true },
            engineExecutionContext = engineExecutionContext,
        )
        val newObjectCheckerKeyInclusions = pendingDemand.objectRooted.newCheckerKeyInclusions(
            world,
            objectOccurrence,
            objectCheckerContexts,
            expansionState,
        )
        val newQueryCheckerKeyInclusions = pendingDemand.queryRooted.newCheckerKeyInclusions(
            world,
            queryOccurrence,
            queryCheckerContexts,
            expansionState,
        )
        val newObjectTypeInclusion = objectTypeChecker.addInclusion(pendingDemand.objectRooted.typeCheckCondition)
        if (
            newObjectResolverKeyInclusions.isEmpty() &&
            newQueryResolverKeyInclusions.isEmpty() &&
            newObjectCheckerKeyInclusions.isEmpty() &&
            newQueryCheckerKeyInclusions.isEmpty() &&
            newObjectTypeInclusion == null
        ) {
            break
        }
        val queryType = queryOccurrence.target.type
        val objectResolverInputs = newObjectResolverKeyInclusions.resolverInputDemand(objectResolverContexts, objectOccurrence.target.type, queryType)
        val queryResolverInputs = newQueryResolverKeyInclusions.resolverInputDemand(queryResolverContexts, queryType, queryType)
        val queryInputSelections =
            objectResolverInputs.queryFragment +
                queryResolverInputs.objectFragment +
                queryResolverInputs.queryFragment
        val objectCheckerInputs = newObjectCheckerKeyInclusions.checkerInputDemand(objectCheckerContexts, objectOccurrence.target.type, queryType)
        val queryCheckerInputs = newQueryCheckerKeyInclusions.checkerInputDemand(queryCheckerContexts, queryType, queryType)
        val objectTypeInputs = objectTypeChecker.inputDemand(newObjectTypeInclusion, objectOccurrence.target.type, queryType)
        val objectInputs = Demand(
            checked = objectResolverInputs.objectFragment,
            unchecked = objectCheckerInputs.objectFragment + objectTypeInputs.objectFragment,
            typeCheckDemanded = false,
        )
        val queryInputs = Demand(
            checked = queryInputSelections,
            unchecked = objectCheckerInputs.queryFragment +
                queryCheckerInputs.objectFragment + queryCheckerInputs.queryFragment +
                objectTypeInputs.queryFragment,
            typeCheckDemanded = false,
        )
        pendingDemand = OrchestrationConstructionDemand(
            objectRooted = objectInputs,
            queryRooted = queryInputs,
        ).withLiftedParentDemand(world, engineExecutionContext)
        demandContributions += pendingDemand
    }
    val accumulatedDemand = demandContributions.concatenateDemand()
    val providerReadRoots = ProviderReadRoots.forOccurrences(objectOccurrence, queryOccurrence)
    val queryProviderReadRoots = ProviderReadRoots.queryRooted(queryOccurrence)

    return ClosedConstructionDemandContext(
        objectRooted =
            finalizeClosedOERConstructionDemand(
                world = world,
                passiveSource = this,
                occurrence = objectOccurrence,
                accumulatedDemand = accumulatedDemand.objectRooted,
                resolverContexts = objectResolverContexts,
                checkerContexts = objectCheckerContexts,
                typeCheckerOccurrence = objectTypeChecker?.toOccurrence(objectOccurrence, queryOccurrence),
                requiresStandardResolution = ::requiresStandardResolution,
                providerReadRoots = providerReadRoots,
            ),
        queryRooted =
            finalizeClosedOERConstructionDemand(
                world = world,
                passiveSource = null,
                occurrence = queryOccurrence,
                accumulatedDemand = accumulatedDemand.queryRooted,
                resolverContexts = queryResolverContexts,
                checkerContexts = queryCheckerContexts,
                typeCheckerOccurrence = null,
                requiresStandardResolution = { true },
                providerReadRoots = queryProviderReadRoots,
            ),
    )
}

/** Concatenates closure frontiers once instead of repeatedly copying the accumulated prefix. */
private fun List<OrchestrationConstructionDemand<SelectionForest>>.concatenateDemand(): OrchestrationConstructionDemand<SelectionForest> =
    OrchestrationConstructionDemand(
        objectRooted = map { it.objectRooted }.concatenateDemand(),
        queryRooted = map { it.queryRooted }.concatenateDemand(),
    )

private fun List<Demand<SelectionForest>>.concatenateDemand(): Demand<SelectionForest> =
    Demand(
        checked = map { it.checked }.concatenateSelectionForests(),
        unchecked = map { it.unchecked }.concatenateSelectionForests(),
        typeCheckDemanded = any { it.typeCheckDemanded },
        typeCheckCondition = InclusionCondition.anyOf(map { it.typeCheckCondition }),
    )

/** Corresponds to grounded groundWithLiftedParentDemand, applied only to new symbolic contributions. */
private fun OrchestrationConstructionDemand<SelectionForest>.withLiftedParentDemand(
    world: Assumptions,
    engineExecutionContext: EngineExecutionContext?
): OrchestrationConstructionDemand<SelectionForest> =
    OrchestrationConstructionDemand(
        objectRooted = objectRooted + objectRooted.liftParentConstructionDemand(world, engineExecutionContext),
        queryRooted = queryRooted + queryRooted.liftParentConstructionDemand(world, engineExecutionContext),
    )

/** Discover expansion events separately from collecting their fixed fragment contributions. */
internal data class NewKeyInclusions(
    val resolverKeys: List<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>>,
    val checkerKeys: List<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>>,
)

/**
 * Records this demand's selections in the occurrence's resolver and checker contexts and returns the keys whose inclusions are new.
 * Mutates [resolverContexts], [checkerContexts] and [expansionState].
 */
internal fun Demand<SelectionForest>.newKeyInclusions(
    world: Assumptions,
    occurrence: OEROccurrence,
    resolverContexts: MutableMap<ObjectEngineResult.ObjectKey, ResolverContext>,
    checkerContexts: MutableMap<ObjectEngineResult.ObjectKey, CheckerContext>,
    expansionState: SymbolicExpansionState,
    requiresStandardResolution: (ObjectEngineResult.ObjectKey) -> Boolean,
    engineExecutionContext: EngineExecutionContext?,
): NewKeyInclusions {
    val resolverKeys = mutableListOf<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>>()
    val checkerKeys = mutableListOf<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>>()
    val includeResolverKey = resolverKeyStep(
        world = world,
        occurrence = occurrence,
        resolverContexts = resolverContexts,
        expansionState = expansionState,
        requiresStandardResolution = requiresStandardResolution,
        engineExecutionContext = engineExecutionContext,
        newKeys = resolverKeys,
    )
    val includeCheckerKey = checkerKeyStep(
        world = world,
        occurrence = occurrence,
        checkerContexts = checkerContexts,
        expansionState = expansionState,
        newKeys = checkerKeys,
    )

    checked.forEach { selection ->
        includeResolverKey(selection)
        includeCheckerKey(selection)
    }
    unchecked.forEach(includeResolverKey)

    return NewKeyInclusions(resolverKeys, checkerKeys)
}

/**
 * Records this demand's selections in the occurrence's resolver contexts and returns the keys whose resolver inclusions are new.
 * Mutates [resolverContexts] and [expansionState].
 */
internal fun Demand<SelectionForest>.newResolverKeyInclusions(
    world: Assumptions,
    occurrence: OEROccurrence,
    resolverContexts: MutableMap<ObjectEngineResult.ObjectKey, ResolverContext>,
    expansionState: SymbolicExpansionState,
    requiresStandardResolution: (ObjectEngineResult.ObjectKey) -> Boolean,
    engineExecutionContext: EngineExecutionContext?,
): List<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>> =
    buildList {
        val includeResolverKey = resolverKeyStep(
            world = world,
            occurrence = occurrence,
            resolverContexts = resolverContexts,
            expansionState = expansionState,
            requiresStandardResolution = requiresStandardResolution,
            engineExecutionContext = engineExecutionContext,
            newKeys = this,
        )
        values.forEach(includeResolverKey)
    }

/**
 * Records this demand's checked selections in the occurrence's checker contexts and returns the keys whose checker inclusions are new.
 * Mutates [checkerContexts] and [expansionState].
 */
internal fun Demand<SelectionForest>.newCheckerKeyInclusions(
    world: Assumptions,
    occurrence: OEROccurrence,
    checkerContexts: MutableMap<ObjectEngineResult.ObjectKey, CheckerContext>,
    expansionState: SymbolicExpansionState,
): List<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>> =
    buildList {
        val includeCheckerKey = checkerKeyStep(
            world = world,
            occurrence = occurrence,
            checkerContexts = checkerContexts,
            expansionState = expansionState,
            newKeys = this,
        )
        checked.forEach(includeCheckerKey)
    }

/**
 * Returns a step that records a selection's inclusion in its key's [ResolverContext] and appends the key to [newKeys] when that inclusion is new and satisfiable.
 * The step mutates [resolverContexts] and [expansionState], and reserves a context for every key with a standard resolver, even when it rejects the inclusion.
 */
private fun resolverKeyStep(
    world: Assumptions,
    occurrence: OEROccurrence,
    resolverContexts: MutableMap<ObjectEngineResult.ObjectKey, ResolverContext>,
    expansionState: SymbolicExpansionState,
    requiresStandardResolution: (ObjectEngineResult.ObjectKey) -> Boolean,
    engineExecutionContext: EngineExecutionContext?,
    newKeys: MutableList<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>>,
): (Selection) -> Unit =
    fun(selection: Selection) {
        val type = occurrence.target.type
        if (type !in selection.possibleTypes) return
        val key = selection.objectKey(type)
        val inclusion = selection.inclusionCondition

        val hasStandardResolver = key.field in world.resolverRegistry && requiresStandardResolution(key)
        if (!hasStandardResolver) return

        // Reserve the key's context before rejecting the inclusion, so finalization retains excluded and error keys.
        val resolverContext = resolverContexts.getOrPut(key) {
            createResolverContext(world, occurrence, key, engineExecutionContext)
        }

        val hasErrorArguments = key is ObjectEngineResult.GroundKey && key.arguments.argumentsContainErrorValue()
        if (hasErrorArguments || inclusion === InclusionCondition.Never) return
        val isNewInclusion = resolverContext.accumulatedKeyInclusions.add(inclusion)
        if (!isNewInclusion) return

        val isFirstInclusion = resolverContext.accumulatedKeyInclusions.size == 1
        if (isFirstInclusion) {
            expansionState.register(occurrence.root, key, checker = false, resolverContext.variableDefinitions)
        }
        newKeys += key to inclusion
    }

/**
 * Returns a step that records a selection's inclusion in its key's [CheckerContext] and appends the key to [newKeys] when that inclusion is new.
 * The step mutates [checkerContexts] and [expansionState], and reserves a context for every checked key with a satisfiable inclusion, even when the key's arguments contain an error.
 */
private fun checkerKeyStep(
    world: Assumptions,
    occurrence: OEROccurrence,
    checkerContexts: MutableMap<ObjectEngineResult.ObjectKey, CheckerContext>,
    expansionState: SymbolicExpansionState,
    newKeys: MutableList<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>>,
): (Selection) -> Unit =
    fun(selection: Selection) {
        val type = occurrence.target.type
        if (type !in selection.possibleTypes) return
        val key = selection.objectKey(type)
        val inclusion = selection.inclusionCondition

        if (key is ObjectEngineResult.ParentKey) return
        val checker = world.resolverRegistry.fieldChecker(key.field) ?: return
        if (inclusion === InclusionCondition.Never) return

        // Reserve the key's context and register its checker for expansion before rejecting error arguments, so finalization retains error keys.
        val checkerContext = checkerContexts.getOrPut(key) {
            val fragments = checker.instantiateFragmentsAt(occurrence.root, occurrence.coordinate(key))
            val variableDefinitions = fragments.objectFragment.variableDefinitions + fragments.queryFragment.variableDefinitions
            expansionState.register(occurrence.root, key, checker = true, variableDefinitions)
            CheckerContext(checker, fragments)
        }

        val hasErrorArguments = key is ObjectEngineResult.GroundKey && key.arguments.argumentsContainErrorValue()
        if (hasErrorArguments) return
        val isNewInclusion = checkerContext.accumulatedKeyInclusions.add(inclusion)
        if (isNewInclusion) newKeys += key to inclusion
    }

private fun List<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>>.resolverInputDemand(
    resolverContexts: Map<ObjectEngineResult.ObjectKey, ResolverContext>,
    objectType: ViaductSchema.Object,
    queryType: ViaductSchema.Object,
): ResolverInputConstructionDemand {
    var objectFragment: SelectionForest = selectionForestOf()
    var queryFragment: SelectionForest = selectionForestOf()
    forEach { (key, inclusion) ->
        val fragments = resolverContexts.getValue(key).fragments
        objectFragment += fragments.objectFragment.constructionSelections.merge(objectType).guardedBy(inclusion)
        queryFragment += fragments.queryFragment.constructionSelections.merge(queryType).guardedBy(inclusion)
    }
    return ResolverInputConstructionDemand(objectFragment, queryFragment)
}

private fun List<Pair<ObjectEngineResult.ObjectKey, InclusionCondition>>.checkerInputDemand(
    checkerContexts: Map<ObjectEngineResult.ObjectKey, CheckerContext>,
    objectType: ViaductSchema.Object,
    queryType: ViaductSchema.Object,
): ResolverInputConstructionDemand {
    var objectFragment: SelectionForest = selectionForestOf()
    var queryFragment: SelectionForest = selectionForestOf()
    forEach { (key, inclusion) ->
        val context = checkerContexts.getValue(key)
        val fragments = context.fragments
        val objectSelections = fragments.objectFragment.constructionSelections
        val querySelections = fragments.queryFragment.constructionSelections
        val objectDemand = if (context.checker.hasObjectEnvironmentConditions) {
            objectSelections.retainEnvironmentIncludedSelections()
        } else {
            objectSelections
        }
        val queryDemand = if (context.checker.hasQueryEnvironmentConditions) {
            querySelections.retainEnvironmentIncludedSelections()
        } else {
            querySelections
        }
        objectFragment += objectDemand.merge(objectType).guardedBy(inclusion)
        queryFragment += queryDemand.merge(queryType).guardedBy(inclusion)
    }
    return ResolverInputConstructionDemand(objectFragment, queryFragment)
}

/**
 * Finalizes demand for task preparation. Symbolic closure retains the occurrences and provider
 * descriptions it discovered; this step neither expands demand nor installs tasks or promises.
 */
internal fun finalizeClosedOERConstructionDemand(
    world: Assumptions,
    passiveSource: EngineObjectData.Sync?,
    occurrence: OEROccurrence,
    accumulatedDemand: Demand<SelectionForest>,
    checkerContexts: Map<ObjectEngineResult.ObjectKey, CheckerContext>,
    typeCheckerOccurrence: TypeCheckerOccurrence?,
    resolverContexts: Map<ObjectEngineResult.ObjectKey, ResolverContext>,
    requiresStandardResolution: (ObjectEngineResult.ObjectKey) -> Boolean,
    providerReadRoots: ProviderReadRoots,
): ClosedOERConstructionDemandContext {
    val type = passiveSource?.schemaType(world.schema) ?: occurrence.target.type
    val constructionDemand = accumulatedDemand.merge(type)
    val closedValueSelections = constructionDemand.values.merge(type)
    check(
        closedValueSelections.keys().count { key -> key.field in world.resolverRegistry && requiresStandardResolution(key) } == resolverContexts.size &&
            resolverContexts.keys.all { it in closedValueSelections.byKey() },
    ) {
        "Resolution closed demand and required resolvers are misaligned"
    }
    val fieldResolverOccurrences =
        resolverContexts.mapValues { (objectKey, resolverContext) ->
            resolverContext.toFieldResolverOccurrence(
                selection = closedValueSelections.byKey().getValue(objectKey),
                constructionDemand = constructionDemand.descendants(objectKey),
            )
        }
    val referenceOccurrences =
        passiveSource?.discoverRootFieldReferences(world, occurrence, closedValueSelections, constructionDemand).orEmpty()
    check(referenceOccurrences.keys.none { it in fieldResolverOccurrences }) {
        "Resolution classified one field as both an ordinary resolver and a root reference"
    }
    return ClosedOERConstructionDemandContext(
        constructionDemand = constructionDemand,
        closedValueSelections = closedValueSelections,
        typeCheckerOccurrence = typeCheckerOccurrence,
        fieldCheckerOccurrences = checkerContexts.mapValues { (key, context) ->
            context.toFieldCheckerOccurrence(
                selection = constructionDemand.checked.byKey().getValue(key),
                providerReadRoots = providerReadRoots,
                reader = occurrence.fieldCheckerCycleTask(key),
            )
        },
        fieldResolverOccurrences = fieldResolverOccurrences,
        rootFieldReferenceOccurrences = referenceOccurrences,
        variableProviderReadsByResolverOccurrence = fieldResolverOccurrences.values.associate { fieldResolverOccurrence ->
            val selection = fieldResolverOccurrence.selection
            val key = selection.key
            val providerReads =
                if (
                    key is ObjectEngineResult.GroundKey && key.arguments.argumentsContainErrorValue() ||
                    fieldResolverOccurrence.fragments.objectFragment.pathVariableDefinitions.isEmpty() &&
                    fieldResolverOccurrence.fragments.queryFragment.pathVariableDefinitions.isEmpty()
                ) {
                    emptyList()
                } else {
                    fieldResolverOccurrence.fragments.variableProviderReads(
                        providerReadRoots,
                        occurrence.fieldResolverCycleTask(key),
                        selection.inclusionCondition,
                    )
                }
            fieldResolverOccurrence.resolverOccurrenceId to providerReads
        },
    )
}

/** Instructions for future provider reads; no variable binding is declared or read during construction. */
private fun ResolverFragments.variableProviderReads(
    providerReadRoots: ProviderReadRoots,
    reader: CycleTask,
    inclusionCondition: InclusionCondition,
): List<VariableProviderReadOccurrence> =
    objectFragment.pathVariableDefinitions.map { definition ->
        VariableProviderReadOccurrence(
            providerRoot = providerReadRoots.objectFragmentRoot,
            definition = definition,
            reader = reader,
            inclusionCondition = inclusionCondition,
        )
    } + queryFragment.pathVariableDefinitions.map { definition ->
        VariableProviderReadOccurrence(
            providerRoot = providerReadRoots.queryFragmentRoot,
            definition = definition,
            reader = reader,
            inclusionCondition = inclusionCondition,
        )
    }

// Closure inputs and bookkeeping for one required standard resolver occurrence.
internal data class ResolverContext(
    val invocationRoot: ObjectEngineResult,
    val invocationPath: List<PathComponent>,
    val resolverOccurrenceId: ResolverOccurrenceId,
    val resolver: FieldValueResolver,
    val variableDefinitions: List<VariableInstanceDefinition>,
    val fragments: ResolverFragments,
    val dependencies: FieldResolverDependencies,
) {
    val accumulatedKeyInclusions: MutableSet<InclusionCondition> = linkedSetOf()

    fun toFieldResolverOccurrence(
        selection: ObjectSelection,
        constructionDemand: Demand<SelectionForest>,
    ): FieldResolverOccurrence =
        FieldResolverOccurrence(
            selection = selection,
            invocationRoot = invocationRoot,
            invocationPath = invocationPath,
            resolverOccurrenceId = resolverOccurrenceId,
            resolver = resolver,
            dependencies = dependencies,
            variableDefinitions = variableDefinitions,
            fragments = fragments,
            publicationConstructionDemand = constructionDemand,
        )
}

private fun EngineObjectData.Sync.discoverRootFieldReferences(
    world: Assumptions,
    occurrence: OEROccurrence,
    demand: ObjectSelectionForest,
    constructionDemand: Demand<ObjectSelectionForest>,
): Map<ObjectEngineResult.ObjectKey, RootFieldReferenceOccurrence> =
    buildMap {
        demand.byKey().forEach { (objectKey, selection) ->
            if (selection.inclusionCondition === InclusionCondition.Never) return@forEach
            if (objectKey.field.args.isNotEmpty() || !hasOutputValue(objectKey.field.name)) return@forEach
            // Discovery only probes for references. Passive descent owns the field's value or error.
            val reference = readPassiveValue(objectKey.field.name) { null }.rootFieldReferenceDataOrNull()
                ?: return@forEach
            require(objectKey is ObjectEngineResult.GroundKey) {
                "Source-provided root-field reference has an open consumer key: $objectKey"
            }
            val consumerArguments = objectKey.arguments
            require(consumerArguments is viaduct.engine.runtime2.model.Arguments.Resolved && consumerArguments.fieldValues.isEmpty()) {
                "Source-provided root-field reference must occupy an argumentless field: $objectKey"
            }
            require(reference.targetField in world.resolverRegistry) {
                "Root-field-reference target has no registered resolver: " +
                    "${reference.targetField.containingDef.name}/${reference.targetField.name}"
            }
            check(
                put(
                    objectKey,
                    RootFieldReferenceOccurrence(
                        selection = selection,
                        reference = reference,
                        publicationConstructionDemand = constructionDemand.descendants(objectKey),
                        publicationPath = occurrence.coordinate(objectKey),
                    ),
                ) == null,
            ) {
                "Resolution discovered a root-field reference twice: $objectKey"
            }
        }
    }

internal fun createResolverContext(
    world: Assumptions,
    occurrence: OEROccurrence,
    objectKey: ObjectEngineResult.ObjectKey,
    engineExecutionContext: EngineExecutionContext?,
): ResolverContext {
    val resolver: FieldValueResolver = world.resolverRegistry.resolver(objectKey.field)
    val dependencies = resolver.dependenciesFor(engineExecutionContext)
    val resolverOccurrenceId =
        ResolverOccurrenceId.at(
            occurrence.root,
            occurrence.coordinate(objectKey),
        )
    val fragments = dependencies.instantiateFragments(resolverOccurrenceId)
    if (
        objectKey is ObjectEngineResult.GroundKey &&
        objectKey.arguments.argumentsContainErrorValue()
    ) {
        return ResolverContext(
            invocationRoot = occurrence.root,
            invocationPath = occurrence.coordinate(objectKey),
            resolverOccurrenceId = resolverOccurrenceId,
            resolver = resolver,
            dependencies = dependencies,
            variableDefinitions = fragments.queryFragment.variableDefinitions,
            fragments = fragments,
        )
    }
    return ResolverContext(
        invocationRoot = occurrence.root,
        invocationPath = occurrence.coordinate(objectKey),
        resolverOccurrenceId = resolverOccurrenceId,
        resolver = resolver,
        dependencies = dependencies,
        variableDefinitions = dependencies.instantiatedVariableDefinitions(resolverOccurrenceId),
        fragments = fragments,
    )
}

/** One symbolic checker occurrence; its named pairs share the existing variable binding domain. */
internal class FieldCheckerOccurrence(
    val selection: ObjectSelection,
    val checker: FieldCheckerResolver,
    val fragments: ResolverFragments,
    val providerReads: List<VariableProviderReadOccurrence>,
) {
    val variableDefinitions = (fragments.objectFragment.variableDefinitions + fragments.queryFragment.variableDefinitions)
        .distinctBy { it.variable }
}

internal class CheckerContext(
    val checker: FieldCheckerResolver,
    val fragments: ResolverFragments
) {
    val accumulatedKeyInclusions = linkedSetOf<InclusionCondition>()

    fun toFieldCheckerOccurrence(
        selection: ObjectSelection,
        providerReadRoots: ProviderReadRoots,
        reader: CycleTask,
    ): FieldCheckerOccurrence =
        FieldCheckerOccurrence(
            selection,
            checker,
            fragments,
            fragments.variableProviderReads(
                providerReadRoots,
                reader,
                selection.inclusionCondition,
            ),
        )
}

/**
 * Detects unbounded symbolic expansion before it can monopolize synchronous closure. Revisiting
 * an existing key is finite; creating a new key through variables owned by the same root, field,
 * and executor kind again would instantiate the same fragment cycle indefinitely.
 */
internal class SymbolicExpansionState {
    private data class Site(
        val root: ObjectEngineResult,
        val field: ViaductSchema.ObjectField,
        val checker: Boolean
    )

    private val ancestors = mutableMapOf<VariableInstanceId, Set<Site>>()

    fun register(
        root: ObjectEngineResult,
        key: ObjectEngineResult.ObjectKey,
        checker: Boolean,
        variables: List<VariableInstanceDefinition>
    ) {
        val site = Site(root, key.field, checker)
        val inherited = key.arguments.usedVariables().flatMapTo(linkedSetOf()) { variable ->
            ancestors[variable.instanceId].orEmpty()
        }
        require(site !in inherited) { "Unbounded symbolic checker/resolver demand at ${key.field.containingDef.name}/${key.field.name}" }
        val lineage = inherited + site
        variables.forEach { definition -> ancestors[requireNotNull(definition.variable.instanceId)] = lineage }
    }
}

/** An OER-owned checker context has no field key or field-argument activation dependency. */
internal class TypeCheckerOccurrence(
    val checker: TypeCheckerResolver,
    val fragments: ResolverFragments,
    val inclusionCondition: InclusionCondition,
    val providerReads: List<VariableProviderReadOccurrence>,
) {
    val variableDefinitions = (fragments.objectFragment.variableDefinitions + fragments.queryFragment.variableDefinitions)
        .distinctBy { it.variable }
}

internal class TypeCheckerContext(
    val checker: TypeCheckerResolver,
    val fragments: ResolverFragments,
) {
    var inclusionCondition: InclusionCondition = InclusionCondition.Never

    fun toOccurrence(
        occurrence: OEROccurrence,
        queryOccurrence: OEROccurrence
    ): TypeCheckerOccurrence? {
        if (inclusionCondition === InclusionCondition.Never) return null
        return TypeCheckerOccurrence(
            checker,
            fragments,
            inclusionCondition,
            fragments.variableProviderReads(
                providerReadRoots = ProviderReadRoots.forOccurrences(occurrence, queryOccurrence),
                reader = occurrence.typeCheckerCycleTask(),
                inclusionCondition = inclusionCondition,
            ),
        )
    }
}

internal fun OEROccurrence.typeCheckerContext(
    world: Assumptions,
    engineExecutionContext: EngineExecutionContext?
): TypeCheckerContext? =
    world.resolverRegistry.typeChecker(target.type)?.takeIf { it.isApplicable(root, path, engineExecutionContext) }?.let { checker ->
        TypeCheckerContext(checker, checker.instantiateFragmentsAt(root, path))
    }

internal fun TypeCheckerContext?.addInclusion(condition: InclusionCondition): InclusionCondition? {
    if (this == null || condition === InclusionCondition.Never) return null
    val combined = inclusionCondition.or(condition)
    if (combined == inclusionCondition) return null
    inclusionCondition = combined
    return condition
}

private fun TypeCheckerContext?.inputDemand(
    inclusion: InclusionCondition?,
    objectType: ViaductSchema.Object,
    queryType: ViaductSchema.Object,
): ResolverInputConstructionDemand {
    return ResolverInputConstructionDemand(
        if (this == null || inclusion == null) selectionForestOf() else fragments.objectFragment.constructionSelections.merge(objectType).guardedBy(inclusion),
        if (this == null || inclusion == null) selectionForestOf() else fragments.queryFragment.constructionSelections.merge(queryType).guardedBy(inclusion),
    )
}
