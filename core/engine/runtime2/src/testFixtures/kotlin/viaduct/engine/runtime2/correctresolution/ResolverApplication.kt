@file:Suppress("ForbiddenImport", "DEPRECATION")

package viaduct.engine.runtime2.correctresolution

import java.util.IdentityHashMap
import kotlinx.coroutines.runBlocking
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.airbnb.node.NodeResolverContext
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.NodeReferenceIdentity
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelectionForest
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.ResolverOutputData
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.Selection
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.additionalContextForResolver
import viaduct.engine.runtime2.model.concatenateSelectionForests
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.hasOutputValue
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.nodeReferenceIdentityOrNull
import viaduct.engine.runtime2.model.outputValue
import viaduct.engine.runtime2.model.registry.FieldValueResolver
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.model.registry.VariableInstanceDefinition
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.resolution.framework.RootFieldReferenceInvocationObservation
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.fieldResolverCycleTask
import viaduct.engine.runtime2.resolution.framework.groundedArguments
import viaduct.engine.runtime2.resolution.framework.isContextuallyGrounded
import viaduct.engine.runtime2.resolution.framework.materializeResult

class ReappliedResolver(
    val output: ResolverOutputData?,
)

class ResolverApplicationCache(
    val root: ObjectEngineResult,
    internal val rootFieldReferenceWitness: RootFieldReferenceWitness,
    private val queryOERValidation: QueryOERValidationState,
) {
    private val applications =
        IdentityHashMap<
            ObjectEngineResult,
            MutableMap<ObjectEngineResult.ObjectKey, CachedResolverApplication>,
        >()
    private val checkerApplications =
        IdentityHashMap<
            ObjectEngineResult,
            MutableMap<ObjectEngineResult.ObjectKey, CachedCheckerApplication>,
        >()
    private val typeCheckerApplications = IdentityHashMap<ObjectEngineResult, CachedCheckerApplication>()
    private val rootFieldReferenceApplications =
        mutableMapOf<List<PathComponent>, CachedRootFieldReferenceApplication>()
    private val outputDemands = IdentityHashMap<EngineResult, SelectionForest>()

    fun completedOutputDemand(value: EngineResult?): SelectionForest = value.completedOutputDemand(outputDemands)

    fun getOrPut(
        result: ObjectEngineResult,
        key: ObjectEngineResult.ObjectKey,
        compute: () -> ReappliedResolver?,
    ): ReappliedResolver? {
        val byKey = applications.getOrPut(result, ::linkedMapOf)
        return byKey.getOrPut(key) {
            CachedResolverApplication(compute())
        }.application
    }

    fun getOrPutRootFieldReference(
        reference: RootFieldReferenceData,
        publicationPath: List<PathComponent>,
        compute: () -> ReappliedResolver?,
    ): ReappliedResolver? {
        val cached = rootFieldReferenceApplications[publicationPath]
        if (cached != null) {
            return cached.application.takeIf { cached.reference == reference }
        }
        return compute().also { application ->
            rootFieldReferenceApplications[publicationPath] =
                CachedRootFieldReferenceApplication(reference, application)
        }
    }

    fun getOrPutChecker(
        result: ObjectEngineResult,
        key: ObjectEngineResult.ObjectKey,
        compute: () -> ReappliedChecker?,
    ): ReappliedChecker? {
        val byKey = checkerApplications.getOrPut(result, ::linkedMapOf)
        return byKey.getOrPut(key) {
            CachedCheckerApplication(compute())
        }.application
    }

    fun getOrPutTypeChecker(
        result: ObjectEngineResult,
        compute: () -> ReappliedChecker?,
    ): ReappliedChecker? = typeCheckerApplications.getOrPut(result) { CachedCheckerApplication(compute()) }.application

    /** Structural paths exclude parent backedges and retain every intervening list index. */
    private val objectPaths by lazy {
        val paths = IdentityHashMap<ObjectEngineResult, List<PathComponent>>()

        fun visit(
            value: EngineResult?,
            path: List<PathComponent>
        ) {
            when (value) {
                is ObjectEngineResult -> {
                    paths[value] = path
                    value.keys.filterNot { it is ObjectEngineResult.ParentKey }.forEach { key ->
                        val cell = value.getCell(key)
                        if (cell.value.isCompleted) visit(cell.value.get(), path + key)
                    }
                }
                is ListEngineResult -> value.forEachIndexed { index, cell ->
                    if (cell.value.isCompleted) visit(cell.value.get(), path + ListEngineResult.Index.of(index))
                }
            }
        }
        visit(root, emptyList())
        paths
    }

    fun objectPath(result: ObjectEngineResult): List<PathComponent>? = objectPaths[result]

    fun rootFieldReferenceCandidates(publicationPath: List<PathComponent>): List<IndexedRootFieldReferenceObservation>? = rootFieldReferenceWitness.claim(root, publicationPath)

    fun acceptRootFieldReference(candidate: IndexedRootFieldReferenceObservation) {
        rootFieldReferenceWitness.accept(candidate)
    }

    fun hasCompleteRootFieldReferenceWitness(): Boolean = rootFieldReferenceWitness.isComplete()

    fun queryResultConforms(
        operation: SharedOperationContext<*>,
        result: ObjectEngineResult,
        ownerSelections: ObjectSelectionForest,
        selectionsAreChecked: Boolean = true,
        rootIsChecked: Boolean = false,
    ): Boolean =
        if (result === root) {
            queryOERValidation.isValidOrValidating(result) &&
                result.conformsToSelections(operation, ownerSelections) &&
                (
                    (!selectionsAreChecked && !rootIsChecked) ||
                        result.conformsToCheckedSelectionsAt(
                            operation = operation,
                            selections = if (selectionsAreChecked) ownerSelections else selectionForestOf(),
                            path = emptyList(),
                            resolverApplicationCache = this,
                            typeCheckDemanded = rootIsChecked,
                        )
                )
        } else {
            queryOERValidation.validate(
                operation = operation,
                result = result,
                ownerSelections = ownerSelections,
                rootFieldReferenceWitness = rootFieldReferenceWitness,
                selectionsAreChecked = selectionsAreChecked,
                rootIsChecked = rootIsChecked,
            )
        }
}

/** Recursion-safe shared-OER validation with an independent conformance check for every owner. */
class QueryOERValidationState {
    private val results = IdentityHashMap<ObjectEngineResult, Boolean?>()
    private val replayCaches = IdentityHashMap<ObjectEngineResult, ResolverApplicationCache>()

    fun replayCache(
        root: ObjectEngineResult,
        witness: RootFieldReferenceWitness
    ): ResolverApplicationCache = replayCaches.getOrPut(root) { ResolverApplicationCache(root, witness, this) }

    fun isValidOrValidating(result: ObjectEngineResult): Boolean = results.containsKey(result) && results[result] != false

    fun validate(
        operation: SharedOperationContext<*>,
        result: ObjectEngineResult,
        ownerSelections: ObjectSelectionForest,
        rootFieldReferenceWitness: RootFieldReferenceWitness,
        selectionsAreChecked: Boolean = true,
        rootIsChecked: Boolean = false,
    ): Boolean {
        if (!result.conformsToSelections(operation, ownerSelections)) return false
        if (!results.containsKey(result)) {
            results[result] = null
            val queryOER =
                (operation.resolutionObserver as? CorrectnessResolverObserver)
                    ?.queryOER(result)
            val selections = queryOER?.closedValueSelections ?: ownerSelections
            val hasExactOERKeys =
                queryOER == null ||
                    result.keys.toSet() == queryOER.closedValueSelections.byKey().keys
            val valid =
                hasExactOERKeys &&
                    result.correctResolution(
                        operation,
                        selections,
                        rootFieldReferenceWitness,
                        this,
                        selectionsAreChecked = false,
                    )
            results[result] = valid
        }
        if (results[result] != true) return false
        // Cached structural validation is shared, but each consumer retains its own field and
        // root obligations. A prior associated/raw read cannot discharge a checked execution root.
        return (!selectionsAreChecked && !rootIsChecked) ||
            result.conformsToCheckedSelectionsAt(
                operation = operation,
                selections = if (selectionsAreChecked) ownerSelections else selectionForestOf(),
                path = emptyList(),
                resolverApplicationCache =
                    resolverApplicationCache(
                        result,
                        rootFieldReferenceWitness,
                        this,
                    ),
                typeCheckDemanded = rootIsChecked,
            )
    }
}

private class CachedResolverApplication(
    val application: ReappliedResolver?,
)

private class CachedCheckerApplication(
    val application: ReappliedChecker?,
)

private class CachedRootFieldReferenceApplication(
    val reference: RootFieldReferenceData,
    val application: ReappliedResolver?,
)

data class IndexedRootFieldReferenceObservation(
    val index: Int,
    val observation: RootFieldReferenceInvocationObservation,
)

class RootFieldReferenceWitness(
    private val observations: List<RootFieldReferenceInvocationObservation>,
    private val allowedPublicationRoots: List<ObjectEngineResult>,
) {
    private val indexedObservations =
        observations.mapIndexed(::IndexedRootFieldReferenceObservation)
    private val claimedPublicationPaths =
        IdentityHashMap<ObjectEngineResult, MutableSet<List<PathComponent>>>()
    private val acceptedIndices = linkedSetOf<Int>()
    private val forbiddenInvocationRoots =
        buildList {
            addAll(allowedPublicationRoots)
            addAll(observations.map { observation -> observation.publicationRoot })
        }

    fun claim(
        publicationRoot: ObjectEngineResult,
        publicationPath: List<PathComponent>,
    ): List<IndexedRootFieldReferenceObservation>? {
        if (!claimedPublicationPaths.getOrPut(publicationRoot, ::linkedSetOf).add(publicationPath)) {
            return null
        }
        return indexedObservations.filter { candidate ->
            candidate.observation.publicationRoot === publicationRoot &&
                candidate.observation.publicationPath == publicationPath
        }
    }

    fun accept(candidate: IndexedRootFieldReferenceObservation) {
        check(acceptedIndices.add(candidate.index)) {
            "Root-field-reference observation was accepted twice"
        }
    }

    fun isComplete(): Boolean =
        observations.haveDistinctInvocationRoots() &&
            observations.all { observation ->
                allowedPublicationRoots.any { allowedRoot ->
                    observation.publicationRoot === allowedRoot
                }
            } &&
            indexedObservations.none { candidate ->
                forbiddenInvocationRoots.any { forbiddenRoot ->
                    candidate.observation.invocationRoot === forbiddenRoot
                }
            } &&
            acceptedIndices == indexedObservations.mapTo(linkedSetOf()) { candidate -> candidate.index }

    fun validatedObservations(): List<RootFieldReferenceInvocationObservation> =
        indexedObservations
            .filter { candidate -> candidate.index in acceptedIndices }
            .map(IndexedRootFieldReferenceObservation::observation)
}

private fun List<RootFieldReferenceInvocationObservation>.haveDistinctInvocationRoots(): Boolean {
    val roots = IdentityHashMap<ObjectEngineResult, Unit>()
    return all { observation -> roots.put(observation.invocationRoot, Unit) == null }
}

fun SharedOperationContext<*>.rootFieldReferenceWitness(primaryRoot: ObjectEngineResult): RootFieldReferenceWitness {
    val observations = resolutionObserver as? CorrectnessResolverObserver
    return RootFieldReferenceWitness(
        observations = observations?.rootFieldReferenceInvocations().orEmpty(),
        allowedPublicationRoots =
            listOf(primaryRoot) +
                observations
                    ?.allQueryFragmentResults()
                    ?.values
                    ?.flatten()
                    .orEmpty() +
                observations
                    ?.allCheckerQueryFragmentResults()
                    ?.values
                    ?.flatten()
                    .orEmpty(),
    )
}

fun resolverApplicationCache(
    root: ObjectEngineResult,
    rootFieldReferenceWitness: RootFieldReferenceWitness,
    queryOERValidation: QueryOERValidationState = QueryOERValidationState(),
): ResolverApplicationCache = queryOERValidation.replayCache(root, rootFieldReferenceWitness)

fun SharedOperationContext<*>.resolverApplicationCache(root: ObjectEngineResult): ResolverApplicationCache = resolverApplicationCache(root, rootFieldReferenceWitness(root))

/** Reference invocations published beneath this root and justified by deterministic replay. */
internal fun ObjectEngineResult.ownedRootFieldReferenceInvocations(operation: SharedOperationContext<*>): List<
    RootFieldReferenceInvocationObservation,
> {
    val witness = operation.rootFieldReferenceWitness(this)
    val cache = resolverApplicationCache(this, witness)
    check(conformsToResolvers(operation, cache)) {
        "Cannot reconstruct root-field-reference applications from a nonconforming result"
    }
    return witness.validatedObservations()
}

/**
 * Reconstructs source ownership while traversing the completed result.
 *
 * The extensional correctness judgment re-evaluates deterministic resolver relations. An
 * argumentless field present in that output belongs to its ancestor source; an absent registered
 * field belongs to its standard resolver.
 */
internal fun ObjectEngineResult.reapplyResolver(
    operation: SharedOperationContext<*>,
    resolverApplicationCache: ResolverApplicationCache,
    key: ObjectEngineResult.ObjectKey,
    path: List<PathComponent>,
): ReappliedResolver? = ResolverReplayLogic(operation, resolverApplicationCache).reapply(this, key, path)

/** Reapplies every independently rooted resolver hop that justified one consumer value. */
internal fun SharedOperationContext<*>.reapplyRootFieldReference(
    resolverApplicationCache: ResolverApplicationCache,
    reference: RootFieldReferenceData,
    publicationRoot: ObjectEngineResult,
    publicationPath: List<PathComponent>,
    validationDemand: SelectionForest,
): ReappliedResolver? =
    ResolverReplayLogic(this, resolverApplicationCache).reapplyRootFieldReference(
        reference,
        publicationRoot,
        publicationPath,
        validationDemand,
    )

/**
 * Replays deterministic resolver relations using one operation and an existing per-result cache.
 * Nested Query validation creates its own cache while retaining this cache's reference witness.
 * This logic neither allocates replacement caches nor changes witness ownership.
 */
private class ResolverReplayLogic(
    private val operation: SharedOperationContext<*>,
    private val resolverApplicationCache: ResolverApplicationCache,
) {
    fun reapply(
        result: ObjectEngineResult,
        key: ObjectEngineResult.ObjectKey,
        path: List<PathComponent>,
    ): ReappliedResolver? = result.reapplyResolver(key, path)

    private fun ObjectEngineResult.reapplyResolver(
        key: ObjectEngineResult.ObjectKey,
        path: List<PathComponent>,
    ): ReappliedResolver? =
        resolverApplicationCache.getOrPut(this, key) {
            val arguments = key.groundedArguments(operation) as? Arguments.Resolved ?: return@getOrPut null
            val resolver = operation.world.resolverRegistry.resolver(key.field)
            val coordinate = path + key
            val providerDefinitions =
                resolver.declaredDependencies.instantiatedVariableDefinitions(ResolverOccurrenceId.at(resolverApplicationCache.root, coordinate))
                    .filter { it.definition == VariableDefinition.FromProvider }
            if (providerDefinitions.any { it.hasProviderError() }) {
                return@getOrPut resolver.reapplyProviderFailure(arguments, providerDefinitions)
            }
            val fragments =
                resolver.fragmentsSatisfiedBy(
                    operation = operation,
                    root = resolverApplicationCache.root,
                    result = this,
                    path = coordinate,
                ) ?: return@getOrPut null
            val objectFragment = fragments.objectFragment
            if (
                !conformsToCheckedSelectionsAt(
                    operation = operation,
                    selections = objectFragment.constructionSelections,
                    path = path,
                    resolverApplicationCache = resolverApplicationCache,
                )
            ) {
                return@getOrPut null
            }
            val input: EngineObjectData.Sync =
                runBlocking {
                    materializeResult(
                        operation = operation,
                        selections =
                            resolver.declaredDependencies.instantiateObjectMaterializationSelections(
                                objectFragment.resolverOccurrenceId,
                            ),
                        reader = resolverApplicationCache.root.fieldResolverCycleTask(coordinate),
                    )
                }
            val resolverArguments =
                Arguments.Resolved.of(
                    field = key.field,
                    fields = arguments.fieldValues,
                )
            val resolverOccurrenceId = objectFragment.resolverOccurrenceId
            val queryFragment = fragments.queryFragment
            val queryValue =
                if (queryFragment.constructionSelections.isEmpty()) {
                    engineObjectDataOf(operation.world.schema.requireQueryTypeDef())
                } else {
                    val queryResult =
                        (operation.resolutionObserver as? CorrectnessResolverObserver)
                            ?.queryFragmentResults(resolverOccurrenceId)
                            ?.singleOrNull()
                            ?: return@getOrPut null
                    val querySelections =
                        queryFragment.constructionSelections
                            .merge(operation.world.schema.requireQueryTypeDef())
                    if (
                        !resolverApplicationCache.queryResultConforms(
                            operation,
                            queryResult,
                            querySelections,
                        )
                    ) {
                        return@getOrPut null
                    }
                    runBlocking {
                        queryResult.materializeResult(
                            operation = operation,
                            selections =
                                resolver.declaredDependencies.instantiateQueryMaterializationSelections(
                                    queryFragment.resolverOccurrenceId,
                                ),
                            reader = resolverApplicationCache.root.fieldResolverCycleTask(coordinate),
                        )
                    }
                }
            val replayInputs = operation.resolverInputsForReplay(
                occurrenceId = resolverOccurrenceId,
                objectResult = this,
                objectSelections = resolver.declaredDependencies.instantiateObjectMaterializationSelections(resolverOccurrenceId),
                querySelections = resolver.declaredDependencies.instantiateQueryMaterializationSelections(resolverOccurrenceId),
                expectedObjectValue = input,
                expectedQueryValue = queryValue,
            ) ?: return@getOrPut null
            ReappliedResolver(
                runBlocking {
                    resolver.invoke(
                        input = replayInputs.objectValue,
                        queryValue = replayInputs.queryValue,
                        arguments = resolverArguments,
                        selections = resolverApplicationCache.completedOutputDemand(getCell(key).value.get()),
                        executionContext = ResolutionExecutionContext.Unsupported,
                    )
                },
            )
        }

    private fun VariableInstanceDefinition.hasProviderError(): Boolean =
        operation.variableBindings.isBound(requireNotNull(variable.instanceId)) &&
            operation.variableBindings.getBinding(requireNotNull(variable.instanceId)) == VariableBinding.Error

    private fun FieldValueResolver.reapplyProviderFailure(
        arguments: Arguments.Resolved,
        providerDefinitions: List<VariableInstanceDefinition>,
    ): ReappliedResolver? {
        val failed =
            try {
                runBlocking { requireNotNull(declaredDependencies.variablesProvider)(arguments) }.keys !=
                    providerDefinitions.mapTo(linkedSetOf()) { it.variable.variableName }
            } catch (_: Exception) {
                true
            }
        return if (failed && providerDefinitions.all { it.hasProviderError() }) {
            ReappliedResolver(EngineErrorData.of())
        } else {
            null
        }
    }

    /** Reapplies every independently rooted resolver hop that justified one consumer value. */
    fun reapplyRootFieldReference(
        reference: RootFieldReferenceData,
        publicationRoot: ObjectEngineResult,
        publicationPath: List<PathComponent>,
        validationDemand: SelectionForest,
    ): ReappliedResolver? =
        resolverApplicationCache.getOrPutRootFieldReference(reference, publicationPath) compute@{
            if (publicationRoot !== resolverApplicationCache.root) return@compute null
            val candidates =
                resolverApplicationCache.rootFieldReferenceCandidates(publicationPath)
                    ?: return@compute null
            if (candidates.isEmpty()) return@compute null

            var authoritativeNodeIdentity = reference.nodeReferenceIdentityOrNull()
            var expectedReference = reference
            candidates.forEach { candidate ->
                val observation = candidate.observation
                if (!observation.matches(expectedReference, publicationRoot)) return@compute null
                val application =
                    observation.reapplyReferencedResolver(validationDemand) ?: return@compute null
                resolverApplicationCache.acceptRootFieldReference(candidate)
                val output = application.output
                if (output is RootFieldReferenceData) {
                    authoritativeNodeIdentity = authoritativeNodeIdentity ?: output.nodeReferenceIdentityOrNull()
                    expectedReference = output
                } else {
                    return@compute ReappliedResolver(
                        output.withAuthoritativeNodeId(authoritativeNodeIdentity, validationDemand),
                    )
                }
            }
            null
        }

    private fun ResolverOutputData?.withAuthoritativeNodeId(
        identity: NodeReferenceIdentity?,
        demand: SelectionForest,
    ): ResolverOutputData? {
        if (identity == null || this !is EngineObjectData.Sync) return this
        if (schemaType(operation.world.schema) != identity.type) return this
        val idField = identity.type.field("id") ?: return this
        val idDemanded = demand
            .merge(identity.type)
            .byKey()
            .keys
            .any { key -> key.field == idField }
        val fields = getSelections().associateWith(::outputValue)
        val context = additionalContextForResolver
        return engineObjectDataOf(
            identity.type,
            if (idDemanded) fields + (idField.name to identity.id) else fields,
            additionalContextForResolver = if (context is NodeResolverContext) NodeResolverContext(context.retainedContext, identity) else context,
        )
    }

    private fun RootFieldReferenceInvocationObservation.matches(
        expectedReference: RootFieldReferenceData,
        expectedPublicationRoot: ObjectEngineResult,
    ): Boolean {
        val expectedInvocationPath: List<PathComponent> =
            expectedReference.path.mapIndexed { index, field ->
                ObjectEngineResult.GroundKey.of(
                    field = field,
                    arguments =
                        if (index == expectedReference.path.lastIndex) {
                            expectedReference.arguments
                        } else {
                            Arguments.Resolved.of(field, emptyMap())
                        },
                )
            }
        return reference == expectedReference &&
            invocationRoot !== expectedPublicationRoot &&
            invocationRoot.type == operation.world.schema.requireQueryTypeDef() &&
            invocationRoot.keys.isEmpty() &&
            invocationPath == expectedInvocationPath &&
            invocationKey == expectedInvocationPath.last()
    }

    private fun RootFieldReferenceInvocationObservation.reapplyReferencedResolver(validationDemand: SelectionForest): ReappliedResolver? {
        if (!invocationKey.isContextuallyGrounded(operation)) return null
        val arguments = invocationKey.groundedArguments(operation) as? Arguments.Resolved ?: return null
        val resolver = operation.world.resolverRegistry.resolver(invocationKey.field)
        val fragments = resolver.declaredDependencies.instantiateFragmentsAt(invocationRoot, invocationPath)
        if (!fragments.objectFragment.constructionSelections.isEmpty()) {
            return null
        }
        val input = engineObjectDataOf(invocationKey.field.containingDef)
        val resolverArguments =
            Arguments.Resolved.of(
                field = invocationKey.field,
                fields = arguments.fieldValues,
            )
        val resolverOccurrenceId = fragments.objectFragment.resolverOccurrenceId
        if (resolverOccurrenceId != ResolverOccurrenceId.at(invocationRoot, invocationPath)) return null
        val variableDefinitions = resolver.declaredDependencies.instantiatedVariableDefinitions(resolverOccurrenceId)
        if (
            variableDefinitions.any { definition ->
                val instanceId = requireNotNull(definition.variable.instanceId)
                val source = definition.definition
                !operation.variableBindings.isBound(instanceId) ||
                    (
                        source is viaduct.engine.runtime2.model.registry.VariableDefinition.FromArgument &&
                            operation.variableBindings.getBinding(instanceId) !=
                            VariableBinding.of(source.read(arguments))
                    )
            }
        ) {
            return null
        }
        val providerDefinitions = variableDefinitions.filter { it.definition == VariableDefinition.FromProvider }
        if (providerDefinitions.any { it.hasProviderError() }) {
            return resolver.reapplyProviderFailure(arguments, providerDefinitions)
        }
        val queryFragment = fragments.queryFragment
        val queryValue =
            if (queryFragment.constructionSelections.isEmpty()) {
                engineObjectDataOf(operation.world.schema.requireQueryTypeDef())
            } else {
                val queryResult =
                    (operation.resolutionObserver as? CorrectnessResolverObserver)
                        ?.queryFragmentResults(resolverOccurrenceId)
                        ?.singleOrNull()
                        ?: return null
                val querySelections =
                    queryFragment.constructionSelections.merge(operation.world.schema.requireQueryTypeDef())
                if (
                    !resolverApplicationCache.queryResultConforms(
                        operation,
                        queryResult,
                        querySelections,
                        // This source-replayed reference starts an independent checked execution.
                        rootIsChecked = true,
                    )
                ) {
                    return null
                }
                runBlocking {
                    queryResult.materializeResult(
                        operation = operation,
                        selections =
                            resolver.declaredDependencies.instantiateQueryMaterializationSelections(
                                queryFragment.resolverOccurrenceId,
                            ),
                        reader = invocationRoot.fieldResolverCycleTask(invocationPath),
                    )
                }
            }
        val replayInputs = operation.resolverInputsForReplay(
            occurrenceId = resolverOccurrenceId,
            objectResult = null,
            objectSelections = resolver.declaredDependencies.instantiateObjectMaterializationSelections(resolverOccurrenceId),
            querySelections = resolver.declaredDependencies.instantiateQueryMaterializationSelections(resolverOccurrenceId),
            expectedObjectValue = input,
            expectedQueryValue = queryValue,
        ) ?: return null
        return ReappliedResolver(
            runBlocking {
                resolver.invoke(
                    input = replayInputs.objectValue,
                    queryValue = replayInputs.queryValue,
                    arguments = resolverArguments,
                    selections = validationDemand,
                    executionContext = ResolutionExecutionContext.Unsupported,
                )
            },
        )
    }
}

/**
 * Reconstructs one canonical demand from the completed output occurrence under judgment.
 *
 * This is an extensional reapplication input, not a claim about the exact demand supplied by a
 * resolver algorithm. Selective resolver relations are required to agree on coordinates shared by
 * different demands, so this demand is sufficient for completed-result correctness without adding
 * scheduler witnesses to the judgment.
 */
internal fun EngineResult?.completedOutputDemand(): SelectionForest = completedOutputDemand(IdentityHashMap())

private fun EngineResult?.completedOutputDemand(cache: MutableMap<EngineResult, SelectionForest>): SelectionForest =
    when (this) {
        is ObjectEngineResult ->
            cache.getOrPut(this) {
                keys
                    .filter { key ->
                        key !is ObjectEngineResult.ParentKey &&
                            getCell(key).value.isCompleted
                    }
                    .map { key ->
                        selectionForestOf(
                            Selection.of(
                                key = key,
                                possibleTypes = setOf(type),
                                subselections =
                                    getCell(key)
                                        .value
                                        .get()
                                        .completedOutputDemand(cache),
                            ),
                        )
                    }.concatenateSelectionForests()
            }
        is ListEngineResult ->
            cache.getOrPut(this) {
                indices
                    .map { index -> get(index).value.get().completedOutputDemand(cache) }
                    .concatenateSelectionForests()
            }
        else -> selectionForestOf()
    }

internal fun EngineObjectData.Sync?.requireArgumentlessField(key: ObjectEngineResult.ObjectKey) {
    if (this?.hasOutputValue(key.field.name) == true) {
        require(key.field.args.isEmpty()) {
            "Resolver output must not supply argument-bearing field " +
                "${key.field.containingDef.name}/${key.field.name}"
        }
    }
}
