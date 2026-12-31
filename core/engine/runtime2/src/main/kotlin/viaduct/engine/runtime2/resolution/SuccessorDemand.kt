package viaduct.engine.runtime2.resolution

import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.Selection
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.containsErrorValue
import viaduct.engine.runtime2.model.containsParentKeys
import viaduct.engine.runtime2.model.flatMapToSelectionForest
import viaduct.engine.runtime2.model.guardedBy
import viaduct.engine.runtime2.model.mapSelections
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.objectKey
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.registry.PreparedParentDemand
import viaduct.engine.runtime2.model.registry.ResolverRegistry
import viaduct.engine.runtime2.model.requireField
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.model.toSelectionForest
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.plus
import viaduct.graphql.schema.ViaductSchema

/** Producer-facing values for ordinary checked selections. */
internal fun SelectionForest.successorDemand(
    world: Assumptions,
    engineExecutionContext: EngineExecutionContext?,
): SelectionForest = Demand.checked(this).successorDemandFromConstructionDemand(world, engineExecutionContext = engineExecutionContext)

/**
 * Retains checked/unchecked provenance while expanding fixed inputs, as in grounded successor demand.
 * Parent construction lookahead and parent successor lifting are fused into the successor demand
 * traversal so the construction demand forest is walked once per provenance instead of four times.
 */
internal fun Demand<SelectionForest>.successorDemandFromConstructionDemand(
    world: Assumptions,
    possibleRootTypes: Set<ViaductSchema.Object> = emptySet(),
    engineExecutionContext: EngineExecutionContext?,
    operationDemandCache: OperationDemandCache? = null,
): SelectionForest {
    val context = FusedSuccessorDemandContext(world, engineExecutionContext, operationDemandCache)
    val checkedResult = checked.fusedSuccessorDemandWithChecks(context, checked = true)
    val uncheckedResult = unchecked.fusedSuccessorDemandWithChecks(context, checked = false)
    val typeCheckerDemand = if (typeCheckCondition !== InclusionCondition.Never) {
        possibleRootTypes.fixedTypeCheckerInputDemand(context.expansionContext).guardedBy(typeCheckCondition)
    } else {
        selectionForestOf()
    }
    val topLevelParent = context.parentApplication.combine(checkedResult.parentDemand, uncheckedResult.parentDemand)
    val topLevelParentSuccessor =
        if (topLevelParent === PreparedParentDemand.EMPTY) {
            selectionForestOf()
        } else {
            val parentLocal = topLevelParent.localDemand
            parentLocal.checked.fusedSuccessorDemandWithChecks(context, checked = true).successorDemand +
                parentLocal.unchecked.fusedSuccessorDemandWithChecks(context, checked = false).successorDemand
        }
    return checkedResult.successorDemand + uncheckedResult.successorDemand + typeCheckerDemand + topLevelParentSuccessor
}

/** Implemented only by prepared registries; decorating a registry must not inherit its cache. */
internal interface FixedSuccessorDemandCacheOwner {
    val fixedSuccessorDemandCache: FixedSuccessorDemandCache
}

/** Registry-lifetime memoization of immutable, recursion-stack-independent template expansions. */
internal class FixedSuccessorDemandCache {
    private val demands = ConcurrentHashMap<SuccessorBoundary, SelectionForest>()

    private var inputs: Map<SuccessorBoundary, PreparedSuccessorInputs> = emptyMap()

    internal fun prepare(
        schema: ViaductSchema,
        registry: ResolverRegistry,
        argumentSelectionFields: Set<ViaductSchema.ObjectField>,
    ) {
        val prepared = mutableMapOf<SuccessorBoundary, PreparedSuccessorInputs>()
        val selectionForestFactory = registry.selectionForestFactory
        schema.types.values.filterIsInstance<ViaductSchema.Object>().forEach { type ->
            type.fields.forEach { field ->
                if (field in registry) {
                    val resolver = registry.resolver(field)
                    val variants = resolver.dependencyAlternatives.associateWith { it.objectFragment.withoutInclusionConditions(selectionForestFactory = selectionForestFactory) }
                    prepared[SuccessorBoundary(field = field, kind = SuccessorBoundaryKind.RESOLVER)] = PreparedSuccessorInputs(
                        variants.values,
                        { context, _ -> variants.getValue(resolver.dependenciesFor(context)) },
                        field !in argumentSelectionFields && (resolver.dependencyAlternatives.size == 1 || variants.values.all { it.isEmpty() }),
                    )
                }
                registry.fieldChecker(field)?.let { checker ->
                    val template = checker.objectFragment
                    val conservative = template.withoutInclusionConditions(selectionForestFactory = selectionForestFactory)
                    val requestDependent = checker.hasObjectEnvironmentConditions
                    prepared[SuccessorBoundary(field = field, kind = SuccessorBoundaryKind.CHECKER)] = PreparedSuccessorInputs(
                        listOf(conservative),
                        { _, inOperation ->
                            if (requestDependent && inOperation) template.withoutInclusionConditions(evaluateEnvironment = true) else conservative
                        },
                        // Cache pruned selections per operation so one request's skip decision can't affect another.
                        selectionIndependent = !requestDependent,
                    )
                }
            }
            registry.typeChecker(type)?.let { checker ->
                val fragment = checker.objectFragment.withoutInclusionConditions(selectionForestFactory = selectionForestFactory)
                prepared[SuccessorBoundary(type = type, kind = SuccessorBoundaryKind.TYPE_CHECKER)] = PreparedSuccessorInputs(listOf(fragment), { _, _ -> fragment })
            }
        }

        fun references(
            forest: SelectionForest,
            checked: Boolean
        ): Set<SuccessorBoundary> =
            buildSet {
                forest.forEach { selection ->
                    selection.possibleTypes.forEach { type ->
                        val field = selection.objectKey(type).field
                        add(SuccessorBoundary(field = field, kind = SuccessorBoundaryKind.RESOLVER))
                        if (checked) {
                            add(SuccessorBoundary(field = field, kind = SuccessorBoundaryKind.CHECKER))
                            (field.type.baseTypeDef as? ViaductSchema.CompositeTypeDef)?.possibleObjectTypes.orEmpty().forEach { output ->
                                add(SuccessorBoundary(type = output, kind = SuccessorBoundaryKind.TYPE_CHECKER))
                            }
                        }
                    }
                    addAll(references(selection.subselections, checked))
                }
            }
        val dependencies = prepared.mapValues { (boundary, input) ->
            input.fragments.flatMap { references(it, boundary.kind == SuccessorBoundaryKind.RESOLVER) }.toSet()
        }
        // A cached expansion must be independent of every downstream input choice.
        do {
            var changed = false
            prepared.forEach { (boundary, input) ->
                if (input.selectionIndependent && dependencies.getValue(boundary).any { prepared[it]?.selectionIndependent == false }) {
                    input.selectionIndependent = false
                    changed = true
                }
            }
        } while (changed)
        inputs = prepared
    }

    internal fun preparedInput(boundary: SuccessorBoundary): PreparedSuccessorInputs? = inputs[boundary]

    internal fun get(boundary: SuccessorBoundary): SelectionForest? = demands[boundary]

    internal fun put(
        boundary: SuccessorBoundary,
        demand: SelectionForest,
    ) {
        demands.putIfAbsent(boundary, demand)
    }
}

internal class PreparedSuccessorInputs(
    val fragments: Collection<SelectionForest>,
    val select: (EngineExecutionContext?, Boolean) -> SelectionForest,
    var selectionIndependent: Boolean = true,
)

private data class DemandMode(val checked: Boolean, val producerSuppliableOnly: Boolean)

private class FusedSuccessorDemandContext(
    val world: Assumptions,
    engineExecutionContext: EngineExecutionContext?,
    operationDemandCache: OperationDemandCache?,
) {
    val expansionContext = SuccessorDemandContext(world.resolverRegistry, world.parentFieldRelations, engineExecutionContext, operationDemandCache)
    val parentApplication = ParentDemandApplication(world, engineExecutionContext, operationDemandCache = operationDemandCache)
    val hasParentRelations = world.parentFieldRelations.isNotEmpty()

    // Fixed inputs finish unwinding their cycle stack before requested traversal resumes.
    val requestedDemands = IdentityHashMap<SelectionForest, MutableMap<DemandMode, FusedSuccessorResult>>()
}

/** Recursion state belongs to one computation, even when completed expansions are shared. */
private class SuccessorDemandContext(
    val registry: ResolverRegistry,
    val parentFieldRelations: Map<ViaductSchema.ObjectField, ViaductSchema.ObjectField>,
    val engineExecutionContext: EngineExecutionContext?,
    operationDemandCache: OperationDemandCache? = null,
) {
    // Request context exists only while an operation runs.
    val inOperation = operationDemandCache != null
    val hasParentRelations = parentFieldRelations.isNotEmpty()
    val compactedDemands = SuccessorDemandCompactionCache()

    // Fixed fragments run under an active boundary stack, so cycle-cut answers cannot be reused.
    val traversedDemands = IdentityHashMap<SelectionForest, MutableMap<DemandMode, SelectionForest>>()
    val expansionState = SuccessorExpansionState(
        (registry as? FixedSuccessorDemandCacheOwner)?.fixedSuccessorDemandCache,
        operationDemandCache,
    )
}

/** Memoizes only expansions independent of the current recursion stack. */
private class SuccessorExpansionState(
    private val sharedCache: FixedSuccessorDemandCache?,
    private val operationCache: OperationDemandCache?,
) {
    private val expandingBoundaries = mutableSetOf<SuccessorBoundary>()
    private val fixedInputDemand = mutableMapOf<SuccessorBoundary, SelectionForest>()
    private var cycleCuts = 0

    val cycleCutCount: Int get() = cycleCuts

    fun preparedInput(boundary: SuccessorBoundary): PreparedSuccessorInputs? = sharedCache?.preparedInput(boundary)

    fun cachedInputDemand(boundary: SuccessorBoundary): SelectionForest? =
        if (preparedInput(boundary)?.selectionIndependent != false) {
            sharedCache?.get(boundary) ?: fixedInputDemand[boundary]
        } else {
            operationCache?.successorDemands?.get(boundary) ?: fixedInputDemand[boundary]
        }

    fun beginExpansion(boundary: SuccessorBoundary): Int? {
        if (expandingBoundaries.add(boundary)) return cycleCuts
        cycleCuts++
        return null
    }

    fun endExpansion(boundary: SuccessorBoundary) {
        expandingBoundaries.remove(boundary)
    }

    fun cacheInputDemand(
        boundary: SuccessorBoundary,
        cutsBefore: Int,
        demand: SelectionForest
    ) {
        if (cycleCuts == cutsBefore) {
            when {
                sharedCache != null && preparedInput(boundary)?.selectionIndependent != false -> sharedCache.put(boundary, demand)
                operationCache != null && preparedInput(boundary)?.selectionIndependent == false -> operationCache.successorDemands.putIfAbsent(boundary, demand)
                else -> fixedInputDemand[boundary] = demand
            }
        }
    }
}

/** Unlike grounded boundaries, fixed-template boundaries do not depend on argument values. */
internal data class SuccessorBoundary(
    val field: ViaductSchema.ObjectField? = null,
    val type: ViaductSchema.Object? = null,
    val kind: SuccessorBoundaryKind,
)

internal enum class SuccessorBoundaryKind {
    RESOLVER,
    CHECKER,
    TYPE_CHECKER,
}

private class FusedSuccessorResult(
    val successorDemand: SelectionForest,
    val parentDemand: PreparedParentDemand,
    val successorContainsParentKeys: Boolean,
)

private val EMPTY_FUSED_RESULT = FusedSuccessorResult(selectionForestOf(), PreparedParentDemand.EMPTY, false)

/**
 * Fused successor demand traversal: walks the construction demand once, simultaneously computing
 * successor demand (walk 2/3), integrating parent construction demand from the transition table
 * (walk 1), and resolving ParentKey selections in the successor demand (walk 4).
 */
private fun SelectionForest.fusedSuccessorDemandWithChecks(
    context: FusedSuccessorDemandContext,
    checked: Boolean,
    producerSuppliableOnly: Boolean = false,
): FusedSuccessorResult {
    if (isEmpty()) return EMPTY_FUSED_RESULT
    val results = context.requestedDemands.getOrPut(this, ::mutableMapOf)
    val mode = DemandMode(checked, producerSuppliableOnly)
    results[mode]?.let { return it }
    var combinedParentDemand = PreparedParentDemand.EMPTY
    var anyParentKeys = false
    val successorDemand = flatMap { selection ->
        var selectionParent = PreparedParentDemand.EMPTY
        val successor = selection.possibleTypes.flatMapToSelectionForest { type ->
            val key = selection.objectKey(type)
            val requested = selection.fusedRequestedSuccessorDemand(context, key, type, checked, producerSuppliableOnly)
            selectionParent = context.parentApplication.combine(selectionParent, requested.parentDemand)
            val fixedDemand = selection.fixedSuccessorInputDemand(context.expansionContext, key, checked)
            anyParentKeys = anyParentKeys || requested.successorContainsParentKeys || fixedDemand.containsParentKeys()
            requested.successorDemand + fixedDemand
        }

        // Walk 1: resolve parent transition at this selection
        val parentInduced =
            if (!producerSuppliableOnly && context.hasParentRelations) {
                resolveParentTransition(context, selection, selectionParent, checked)
            } else {
                null
            }
        if (parentInduced != null) {
            selectionParent = parentInduced.remainingParentDemand
        }
        combinedParentDemand = context.parentApplication.combine(combinedParentDemand, selectionParent)
        if (parentInduced != null) successor + parentInduced.inducedSuccessorDemand else successor
    }.compactSuccessorDemand(context.expansionContext.compactedDemands)
    return FusedSuccessorResult(successorDemand, combinedParentDemand, anyParentKeys).also { results[mode] = it }
}

private class ParentTransitionResult(
    val inducedSuccessorDemand: SelectionForest,
    val remainingParentDemand: PreparedParentDemand,
)

private fun resolveParentTransition(
    context: FusedSuccessorDemandContext,
    selection: Selection,
    nestedParentDemand: PreparedParentDemand,
    checked: Boolean,
): ParentTransitionResult? {
    var anyTransition = false
    var combinedParentResult = PreparedParentDemand.EMPTY
    selection.possibleTypes.forEach { type ->
        val transition = context.world.resolverRegistry.parentSelectionDemand(type)[selection.key.field.name] ?: return@forEach
        anyTransition = true
        val typeInputs = if (checked && selection.inclusionCondition !== InclusionCondition.Never) context.parentApplication.typeInputs(transition) else PreparedParentDemand.EMPTY
        val nested = context.parentApplication.combine(nestedParentDemand, typeInputs)
        val fixed = context.parentApplication.fixedInputs(transition, checked)
        if (nested !== PreparedParentDemand.EMPTY || fixed !== PreparedParentDemand.EMPTY) {
            val concrete = Selection.of(selection.objectKey(type), setOf(type), selection.subselections, selection.inclusionCondition)
            combinedParentResult = context.parentApplication.combine(combinedParentResult, context.parentApplication.apply(concrete, checked, nested, fixed))
        }
    }
    if (!anyTransition) return null
    val localDemand = combinedParentResult.localDemand
    val inducedSuccessor =
        if (localDemand === Demand.EMPTY) {
            selectionForestOf()
        } else {
            localDemand.checked.fusedSuccessorDemandWithChecks(context, checked = true).successorDemand +
                localDemand.unchecked.fusedSuccessorDemandWithChecks(context, checked = false).successorDemand
        }
    return ParentTransitionResult(inducedSuccessor, parentDemandOf(requests = combinedParentResult.requests))
}

/** Preserve requested metadata, including excluded selections, where the producer can supply it. */
private fun Selection.fusedRequestedSuccessorDemand(
    context: FusedSuccessorDemandContext,
    key: ObjectEngineResult.ObjectKey,
    type: ViaductSchema.Object,
    checked: Boolean,
    producerSuppliableOnly: Boolean,
): FusedSuccessorResult {
    val hasRegisteredResolver = key.field in context.expansionContext.registry
    if (hasRegisteredResolver &&
        (
            key !is ObjectEngineResult.GroundKey ||
                (producerSuppliableOnly && key.field.args.isNotEmpty() && !context.expansionContext.registry.preservesArgumentSelections(key.field, context.expansionContext.engineExecutionContext))
        )
    ) {
        return EMPTY_FUSED_RESULT
    }
    check(key is ObjectEngineResult.GroundKey) { "Resolution found open arguments on passive key $key" }
    val typeCheckerInputs = if (checked && inclusionCondition !== InclusionCondition.Never) {
        (key.field.type.baseTypeDef as? ViaductSchema.CompositeTypeDef)?.possibleObjectTypes
            ?.fixedTypeCheckerInputDemand(context.expansionContext) ?: selectionForestOf()
    } else {
        selectionForestOf()
    }
    val nestedResult = subselections.fusedSuccessorDemandWithChecks(context, checked, producerSuppliableOnly)
    val nestedHasParentKeys = nestedResult.successorContainsParentKeys || typeCheckerInputs.containsParentKeys()
    val nestedSuccessor = nestedResult.successorDemand + typeCheckerInputs

    val successorDemand = rootAndLiftSuccessorDemand(
        context.world.parentFieldRelations,
        context.hasParentRelations,
        key,
        type,
        nestedSuccessor,
        nestedHasParentKeys,
    )
    return FusedSuccessorResult(
        successorDemand,
        nestedResult.parentDemand,
        key is ObjectEngineResult.ParentKey || nestedHasParentKeys,
    )
}

/**
 * Shared composition for both fused and non-fused successor demand: resolves walk-4 ParentKey
 * selections, builds the rooted producer selection, and guards the lifted demand. Both
 * requestedSuccessorDemand and fusedRequestedSuccessorDemand delegate here to avoid drift.
 */
private fun Selection.rootAndLiftSuccessorDemand(
    parentFieldRelations: Map<ViaductSchema.ObjectField, ViaductSchema.ObjectField>,
    hasParentRelations: Boolean,
    key: ObjectEngineResult.GroundKey,
    type: ViaductSchema.Object,
    nestedDemand: SelectionForest,
    nestedContainsParentKeys: Boolean,
): SelectionForest {
    val lifted =
        if (hasParentRelations && nestedContainsParentKeys) {
            resolveParentKeySelections(parentFieldRelations, key.field, type, nestedDemand)
        } else {
            selectionForestOf()
        }
    val rootedSelection = Selection.of(
        key = key,
        possibleTypes = setOf(key.field.containingDef),
        subselections = nestedDemand,
        inclusionCondition = inclusionCondition,
    )
    return selectionForestOf(rootedSelection) + lifted.guardedBy(inclusionCondition)
}

private fun resolveParentKeySelections(
    parentFieldRelations: Map<ViaductSchema.ObjectField, ViaductSchema.ObjectField>,
    producerField: ViaductSchema.ObjectField,
    producerType: ViaductSchema.Object,
    nestedSuccessor: SelectionForest,
): SelectionForest {
    val childType = producerField.type.baseTypeDef as? ViaductSchema.Object ?: return selectionForestOf()
    val merged = nestedSuccessor.merge(childType)
    var lifted = selectionForestOf()
    merged.byKey().values.forEach { childSelection ->
        val parentKey = childSelection.key as? ObjectEngineResult.ParentKey ?: return@forEach
        if (parentFieldRelations[parentKey.field] == producerType.requireField(producerField.name)) {
            lifted = lifted + childSelection.subselections
        }
    }
    return lifted
}

private fun Selection.fixedSuccessorInputDemand(
    context: SuccessorDemandContext,
    key: ObjectEngineResult.ObjectKey,
    checked: Boolean,
): SelectionForest {
    if (inclusionCondition === InclusionCondition.Never || key.arguments.containsErrorValue()) {
        return selectionForestOf()
    }
    val resolverInputs = key.field.fixedResolverInputDemand(context)
    val checkerInputs = if (checked) key.field.fixedCheckerInputDemand(context) else selectionForestOf()
    return (resolverInputs + checkerInputs).guardedBy(inclusionCondition)
}

private fun ViaductSchema.ObjectField.fixedResolverInputDemand(context: SuccessorDemandContext): SelectionForest =
    SuccessorBoundary(field = this, kind = SuccessorBoundaryKind.RESOLVER).fixedInputDemand(context)

private fun ViaductSchema.ObjectField.fixedCheckerInputDemand(context: SuccessorDemandContext): SelectionForest =
    SuccessorBoundary(field = this, kind = SuccessorBoundaryKind.CHECKER).fixedInputDemand(context)

private fun Set<ViaductSchema.Object>.fixedTypeCheckerInputDemand(context: SuccessorDemandContext): SelectionForest =
    flatMapToSelectionForest { type ->
        SuccessorBoundary(type = type, kind = SuccessorBoundaryKind.TYPE_CHECKER).fixedInputDemand(context)
    }

private fun SuccessorBoundary.fixedInputDemand(context: SuccessorDemandContext): SelectionForest {
    context.expansionState.cachedInputDemand(this)?.let { return it }
    val cutsBefore = context.expansionState.beginExpansion(this) ?: return selectionForestOf()
    val result = try {
        val prepared = context.expansionState.preparedInput(this)
        val fragment = prepared?.select?.invoke(context.engineExecutionContext, context.inOperation) ?: when (kind) {
            SuccessorBoundaryKind.RESOLVER ->
                if (requireNotNull(field) in context.registry) context.registry.resolver(field).dependenciesFor(context.engineExecutionContext).objectFragment else null
            SuccessorBoundaryKind.CHECKER -> context.registry.fieldChecker(requireNotNull(field))?.objectFragment
            SuccessorBoundaryKind.TYPE_CHECKER -> context.registry.typeChecker(requireNotNull(type))?.objectFragment
        }
        // Descendant occurrence variable bindings do not exist while choosing a producer's passive output.
        (if (prepared == null) fragment?.withoutInclusionConditions(context.inOperation) else fragment)?.successorDemandWithChecks(
            context,
            checked = kind == SuccessorBoundaryKind.RESOLVER,
            producerSuppliableOnly = true,
        ) ?: selectionForestOf()
    } finally {
        context.expansionState.endExpansion(this)
    }
    // A cycle-cut result depends on the current stack and cannot be reused elsewhere.
    context.expansionState.cacheInputDemand(this, cutsBefore, result)
    return result
}

/**
 * Non-fused successor demand for fixed fragment expansion. Fixed fragments use the existing
 * expansion cache and do not need parent transition integration (their parent demand is
 * already captured in the transition table).
 */
private fun SelectionForest.successorDemandWithChecks(
    context: SuccessorDemandContext,
    checked: Boolean,
    producerSuppliableOnly: Boolean = false,
): SelectionForest {
    val results = context.traversedDemands.getOrPut(this, ::mutableMapOf)
    val mode = DemandMode(checked, producerSuppliableOnly)
    results[mode]?.let { return it }
    val cutsBefore = context.expansionState.cycleCutCount
    val result = flatMap { selection ->
        selection.possibleTypes.flatMapToSelectionForest { type ->
            val key = selection.objectKey(type)
            selection.requestedSuccessorDemand(context, key, type, checked, producerSuppliableOnly) +
                selection.fixedSuccessorInputDemand(context, key, checked)
        }
    }.compactSuccessorDemand(context.compactedDemands)
    if (context.expansionState.cycleCutCount == cutsBefore) results[mode] = result
    return result
}

private fun Selection.requestedSuccessorDemand(
    context: SuccessorDemandContext,
    key: ObjectEngineResult.ObjectKey,
    type: ViaductSchema.Object,
    checked: Boolean,
    producerSuppliableOnly: Boolean,
): SelectionForest {
    val hasRegisteredResolver = key.field in context.registry
    if (hasRegisteredResolver &&
        (
            key !is ObjectEngineResult.GroundKey ||
                (producerSuppliableOnly && key.field.args.isNotEmpty() && !context.registry.preservesArgumentSelections(key.field, context.engineExecutionContext))
        )
    ) {
        return selectionForestOf()
    }
    check(key is ObjectEngineResult.GroundKey) { "Resolution found open arguments on passive key $key" }
    val typeCheckerInputs = if (checked && inclusionCondition !== InclusionCondition.Never) {
        (key.field.type.baseTypeDef as? ViaductSchema.CompositeTypeDef)?.possibleObjectTypes
            ?.fixedTypeCheckerInputDemand(context) ?: selectionForestOf()
    } else {
        selectionForestOf()
    }
    val nestedDemand = subselections.successorDemandWithChecks(context, checked, producerSuppliableOnly) + typeCheckerInputs

    return rootAndLiftSuccessorDemand(
        context.parentFieldRelations,
        context.hasParentRelations,
        key,
        type,
        nestedDemand,
        nestedDemand.containsParentKeys(),
    )
}

// At most 28 comparisons per scan, without a temporary hash table.
private const val SMALL_FOREST_SIZE = 8

/**
 * Fixed resolver/checker fragments can reach the same passive field along many dependency paths.
 * Normalize each concrete branch before reusing it, including descendants, so those paths do not
 * become an exponentially duplicated producer forest. Merging pushes each alternative's guard
 * into its own descendants and preserves distinct symbolic keys.
 */
internal class SuccessorDemandCompactionCache {
    private val forests = IdentityHashMap<SelectionForest, SelectionForest>()
    private val occurrences = mutableMapOf<OccurrenceKey, SelectionForest>()

    fun compact(forest: SelectionForest): SelectionForest {
        forests[forest]?.let { return it }
        if (forest.isEmpty()) return forest
        val members = if (forest.size <= SMALL_FOREST_SIZE) {
            buildList<Selection>(forest.size) {
                forest.forEach { selection -> if (indices.none { this[it] === selection }) add(selection) }
            }
        } else {
            val seen = IdentityHashMap<Selection, Boolean>()
            buildList {
                forest.forEach { selection -> if (seen.put(selection, true) == null) add(selection) }
            }
        }
        val result = occurrences.getOrPut(OccurrenceKey(members)) {
            val unique = if (members.size == forest.size) forest else members.toSelectionForest()
            unique.compactSuccessorDemandUncached(this, members)
        }
        forests[forest] = result
        forests[result] = result
        return result
    }

    // Let different forests with the same selection objects in the same order share a cached result.
    private class OccurrenceKey(val members: List<Selection>) {
        private val hash = members.fold(1) { result, selection -> 31 * result + System.identityHashCode(selection) }

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean = other is OccurrenceKey && members.size == other.members.size && members.indices.all { members[it] === other.members[it] }
    }
}

private fun SelectionForest.compactSuccessorDemand(cache: SuccessorDemandCompactionCache): SelectionForest = cache.compact(this)

private fun SelectionForest.compactSuccessorDemandUncached(
    cache: SuccessorDemandCompactionCache,
    members: List<Selection>,
): SelectionForest {
    if (size == 1) {
        val selection = single()
        val compactedChildren = selection.subselections.compactSuccessorDemand(cache)
        return if (compactedChildren === selection.subselections) {
            this
        } else {
            selectionForestOf(
                Selection.of(
                    key = selection.key,
                    possibleTypes = selection.possibleTypes,
                    inclusionCondition = selection.inclusionCondition,
                    subselections = compactedChildren,
                ),
            )
        }
    }
    if (size <= SMALL_FOREST_SIZE) {
        val type = members.first().possibleTypes.singleOrNull()
        if (type != null && members.all { it.possibleTypes.singleOrNull() == type }) {
            for (i in members.indices) {
                if ((0 until i).any { members[it].key == members[i].key }) return merge(type).compactChildren(cache)
            }
            return compactChildren(cache)
        }
    }
    val selectionsByType = linkedMapOf<ViaductSchema.Object, MutableList<Selection>>()
    forEach { selection ->
        selection.possibleTypes.forEach { type ->
            selectionsByType.getOrPut(type, ::mutableListOf).add(selection)
        }
    }
    if (selectionsByType.size == 1) {
        val keys = linkedSetOf<ObjectEngineResult.Key>()
        forEach { keys += it.key }
        if (keys.size == size) return compactChildren(cache)
    }
    return selectionsByType.entries.flatMapToSelectionForest { (type, group) ->
        val applicableForest = if (group.size == size) this else group.toSelectionForest()
        applicableForest.merge(type).compactChildren(cache)
    }
}

private fun SelectionForest.compactChildren(cache: SuccessorDemandCompactionCache): SelectionForest =
    mapSelections { selection ->
        Selection.of(
            key = selection.key,
            possibleTypes = selection.possibleTypes,
            inclusionCondition = selection.inclusionCondition,
            subselections = selection.subselections.compactSuccessorDemand(cache),
        )
    }
