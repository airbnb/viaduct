package viaduct.engine.runtime2.resolution

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineObjectOrErrorData
import viaduct.engine.runtime2.model.EngineResultCell
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.MutationSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelection
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.guardedBy
import viaduct.engine.runtime2.model.hasOutputValue
import viaduct.engine.runtime2.model.nodeReferenceIdentityOrNull
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.outputValue
import viaduct.engine.runtime2.model.registry.FieldResolverDependencies
import viaduct.engine.runtime2.model.registry.InteropAncestor
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.registry.ResolverFragment
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.rootFieldReferenceDataOrNull
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.resolution.framework.CycleSlotKind
import viaduct.engine.runtime2.resolution.framework.CycleTask
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.ResolutionTask
import viaduct.engine.runtime2.resolution.framework.ResolutionTaskState
import viaduct.engine.runtime2.resolution.framework.SharedFieldPublicationOccurrence
import viaduct.engine.runtime2.resolution.framework.SharedOERContext
import viaduct.engine.runtime2.resolution.framework.argumentsContainErrorValue
import viaduct.engine.runtime2.resolution.framework.fetchGroundedArguments
import viaduct.engine.runtime2.resolution.framework.fieldResolverCycleTask
import viaduct.engine.runtime2.resolution.framework.materializeResult
import viaduct.engine.runtime2.resolution.framework.tryPublication
import viaduct.errors.isJvmSignal
import viaduct.graphql.schema.isNode

/**
 * One field or list-element value publication: its operation, containing object occurrence,
 * initial value source, destination cell, and provider reads. Retained across all reference-hop
 * invocations of its task; publication completes the destination cell's value slot.
 */
internal class SymbolicFieldPublicationOccurrence private constructor(
    override val operation: OperationContext,
    override val oerOccurrence: OEROccurrence,
    val sourceOccurrence: ValueSourceOccurrence,
    override val publicationCell: EngineResultCell,
    /** Associated Query context for ordinary fragments; absent for mutation and list-reference publications. */
    val queryOER: SharedOERContext?,
    /** Variable-provider reads rooted in the publication's object or associated Query OER. */
    val variableProviderReads: List<VariableProviderReadOccurrence>,
    val checkerScheduled: Boolean = false,
    override val creator: ResolutionTask? = null,
) : SharedFieldPublicationOccurrence<OperationContext, CoroutineTaskDispatcher>,
    CoroutinePublicationOccurrence,
    OperationContext by operation {
    override lateinit var task: FieldResolverTask
        private set

    companion object {
        fun create(
            operation: OperationContext,
            oerOccurrence: OEROccurrence,
            sourceOccurrence: ValueSourceOccurrence,
            publicationCell: EngineResultCell,
            queryOER: SharedOERContext?,
            variableProviderReads: List<VariableProviderReadOccurrence>,
            checkerScheduled: Boolean = false,
            creator: ResolutionTask? = null,
        ): SymbolicFieldPublicationOccurrence =
            SymbolicFieldPublicationOccurrence(
                operation,
                oerOccurrence,
                sourceOccurrence,
                publicationCell,
                queryOER,
                variableProviderReads,
                checkerScheduled,
                creator,
            ).apply {
                task = FieldResolverTask(this)
                operation.resolutionObserver.onTaskPrepared?.invoke(task)
            }
    }

    override fun dispatch(requestScope: CoroutineScope) {
        requestScope.launch { runObserved(this) }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runObserved(scope: CoroutineScope) {
        val observe = operation.resolutionObserver.onTaskExecution
        if (observe == null) {
            task.run(scope)
            return
        }
        observe(task, ResolutionTaskState.STARTED, null)
        try {
            task.run(scope)
        } catch (cause: Throwable) {
            // Caught only to report the termination cause; always rethrown.
            observe(task, ResolutionTaskState.FINISHED, cause)
            throw cause
        }
        observe(task, ResolutionTaskState.FINISHED, null)
    }
}

/** Owns setup and resolution for one field publication. */
internal class FieldResolverTask(
    publication: SymbolicFieldPublicationOccurrence,
) : CoroutineFieldResolverTaskBase<SymbolicFieldPublicationOccurrence>(publication),
    ResolutionExecutionContext {
    override val engineExecutionContext get() = publication.operation.engineExecutionContext

    override val executionScope get() = publication.operation

    override val interopParentOccurrence get() = publication.oerOccurrence.takeUnless { it.path.isEmpty() }

    override suspend fun interopAncestors(): List<InteropAncestor> = publication.oerOccurrence.interopAncestors(publication.operation)

    private val resolutionLogic = FieldResolutionLogic(this)

    override val producingResolvers: Sequence<Pair<String, String?>>
        get() = sequence {
            // A reference target runs in the task of the field whose resolver returned the reference.
            if (resolutionLogic.currentInvocation !== publication.sourceOccurrence) {
                if (hasUnknownProducer) return@sequence
                sourceResolver?.let { yield(it) }
            }
            for (producer in generateSequence(creator) { it.creator }.filterIsInstance<FieldResolverTask>()) {
                if (producer.hasUnknownProducer) return@sequence
                producer.nodeResolver?.let { yield(it) }
                producer.sourceResolver?.let { yield(it) }
            }
        }

    /** Null when an enclosing resolver supplied this field's value or reference. */
    private val sourceResolver: Pair<String, String?>?
        get() = (publication.sourceOccurrence as? FieldResolverOccurrence)?.selection?.key?.field?.let { it.containingDef.name to it.name }

    private val nodeResolver: Pair<String, String?>?
        get() = resolutionLogic.currentInvocation?.selection?.key?.nodeReferenceIdentityOrNull()?.let { it.type.name to null }

    /** True when a node resolver may have returned the last reference: earlier reference hops are not retained. */
    private val hasUnknownProducer: Boolean
        get() {
            val invocation = resolutionLogic.currentInvocation ?: return false
            return invocation !== publication.sourceOccurrence && nodeResolver == null && invocation.selection.key.field.outputType.baseTypeDef.isNode
        }

    private val publicationCycleTask =
        publication.oerOccurrence.root
            .fieldResolverCycleTask(publication.sourceOccurrence.publicationPath)

    companion object {
        fun prepareMutation(
            operation: OperationContext,
            occurrence: OEROccurrence,
            selection: ObjectSelection,
            creator: ResolutionTask? = null,
        ): SymbolicFieldPublicationOccurrence {
            val path = occurrence.coordinate(selection.key)
            val id = ResolverOccurrenceId.at(occurrence.root, path)
            val resolver = operation.world.resolverRegistry.resolver(selection.key.field)
            val dependencies = resolver.dependenciesFor(operation.engineExecutionContext)
            return prepare(
                operation,
                occurrence,
                FieldResolverOccurrence(selection, occurrence.root, path, id, resolver, emptyList(), dependencies.instantiateFragments(id), dependencies),
                providerReads = emptyList(),
                checkerScheduled = true,
                creator = creator,
            )
        }

        /** Installs all local value promises and writers before orchestration dispatches any producer. */
        fun prepareAll(orchestrationTask: OrchestrationTask): List<SymbolicFieldPublicationOccurrence> {
            val operation = orchestrationTask.operation
            return listOf(
                orchestrationTask.objectOER to orchestrationTask.closedConstructionDemand.objectRooted,
                orchestrationTask.queryOER to orchestrationTask.closedConstructionDemand.queryRooted,
            ).flatMap { (oer, closedOER) ->
                buildList {
                    closedOER.forEachActiveOccurrence { activeOccurrence ->
                        val objectKey = activeOccurrence.selection.key

                        // Check that the source agrees with closure's classification, then find the provider reads.
                        val providerReads =
                            when (activeOccurrence) {
                                is FieldResolverOccurrence -> {
                                    check(objectKey.field in operation.world.resolverRegistry) {
                                        "Resolution attempted to install passive key $objectKey"
                                    }
                                    check(objectKey.field.args.isNotEmpty() || !oer.source.hasOutputValue(objectKey.field.name)) {
                                        "Resolution attempted to install source-provided key $objectKey"
                                    }
                                    closedOER.variableProviderReadsByResolverOccurrence.getValue(activeOccurrence.resolverOccurrenceId)
                                }
                                is RootFieldReferenceOccurrence -> {
                                    check(oer.source.outputValue(objectKey.field.name).rootFieldReferenceDataOrNull() === activeOccurrence.reference) {
                                        "Resolution root reference does not match its source value"
                                    }
                                    emptyList()
                                }
                            }

                        operation.tryPublication(activeOccurrence.publicationPath) {
                            prepare(
                                operation = operation,
                                creator = orchestrationTask,
                                oerOccurrence = oer.occurrence,
                                sourceOccurrence = activeOccurrence,
                                checkerScheduled = objectKey in closedOER.fieldCheckerOccurrences,
                                queryOER = orchestrationTask.queryOER,
                                providerReads = providerReads,
                            )
                        }?.let { add(it) }
                    }
                }
            }
        }

        /** Claims and dispatches a reference publication at its exact list-element path. */
        fun prepareAndDispatchListElement(
            operation: OperationContext,
            oerOccurrence: OEROccurrence,
            sourceOccurrence: ValueSourceOccurrence,
            publicationCell: EngineResultCell,
            creator: ResolutionTask? = null,
        ) {
            operation.tryPublication(sourceOccurrence.publicationPath) { publicationCell.value.claim() } ?: return
            operation.cycleChecker.registerWriter(
                owner = publicationCell,
                kind = CycleSlotKind.VALUE,
                writer = oerOccurrence.root.fieldResolverCycleTask(sourceOccurrence.publicationPath),
            )
            operation.dispatcher.dispatchFieldResolver(
                SymbolicFieldPublicationOccurrence.create(
                    operation,
                    oerOccurrence,
                    sourceOccurrence,
                    publicationCell,
                    null,
                    emptyList(),
                    creator = creator,
                ),
            )
        }

        /** Claims an asynchronous passive field during descent; its orchestration owns dispatch. */
        fun prepareAsyncPassiveValue(
            orchestrationTask: OrchestrationTask,
            sourceOccurrence: PassiveValueOccurrence,
        ): SymbolicFieldPublicationOccurrence =
            prepare(
                operation = orchestrationTask.operation,
                creator = orchestrationTask,
                oerOccurrence = orchestrationTask.objectOER.occurrence,
                sourceOccurrence = sourceOccurrence,
                queryOER = orchestrationTask.queryOER,
                providerReads = emptyList(),
                checkerScheduled = sourceOccurrence.selection.key in
                    orchestrationTask.closedConstructionDemand.objectRooted.fieldCheckerOccurrences,
            )

        private fun prepare(
            operation: OperationContext,
            oerOccurrence: OEROccurrence,
            sourceOccurrence: ValueSourceOccurrence,
            queryOER: SharedOERContext? = null,
            providerReads: List<VariableProviderReadOccurrence>,
            checkerScheduled: Boolean = false,
            creator: ResolutionTask? = null,
        ): SymbolicFieldPublicationOccurrence {
            val objectKey = sourceOccurrence.selection.key
            val publicationCell = oerOccurrence.target.reserveCell(objectKey)
            publicationCell.value.claim()
            operation.cycleChecker.registerWriter(
                owner = publicationCell,
                kind = CycleSlotKind.VALUE,
                writer = oerOccurrence.fieldResolverCycleTask(objectKey),
            )
            return SymbolicFieldPublicationOccurrence.create(
                operation,
                oerOccurrence,
                sourceOccurrence,
                publicationCell,
                queryOER,
                providerReads,
                checkerScheduled,
                creator,
            )
        }
    }

    override suspend fun executeAndPublish() {
        try {
            resolutionLogic.validate()
        } catch (cause: Exception) {
            currentCoroutineContext().ensureActive()
            // Validation precedes provider readers, so no helper will complete their variable bindings.
            publication.variableProviderReads.forEach { providerRead ->
                publication.operation.variableBindings.completeBinding(
                    requireNotNull(providerRead.definition.variable.instanceId),
                    VariableBinding.Error,
                )
            }
            throw cause
        }
        launchTaskSetupCoroutines()
        resolutionLogic.publishResult()
    }

    override fun publishFailure(cause: Exception) {
        resolutionLogic.publishFieldError(cause)
    }

    /**
     * Resolves a nested `ctx.query` selection as structured child work of this field task.
     *
     * This is distinct from the resolver's declared Query fragment. Startup installs the selected
     * result cells; [materializeResult] projects their values for the caller and can await them.
     */
    override suspend fun resolveSelectionSet(selections: MaterializeSelectionForest): EngineObjectData.Sync {
        val (childOperation, result) = publication.operation.startChildQuery(
            Demand.checked(publication.operation.world.selectionForestFactory.constructionSelections(selections)),
            fieldTaskScope,
            this,
        )
        return result.materializeResult(
            operation = childOperation,
            selections = selections,
            reader = publicationCycleTask,
            cycleChecker = childOperation.cycleChecker,
        )
    }

    /** Finishes every nested mutation before materialization can fail or return to the caller. */
    override suspend fun resolveMutationSelectionSet(
        selections: MaterializeSelectionForest,
        mutations: MutationSelectionForest,
    ): EngineObjectData.Sync {
        val nestedMutation = fieldTaskScope.async {
            try {
                Result.success(
                    coroutineScope {
                        publication.operation.forChildScope(this, inOrderedMutation = true).startMutation(mutations, creator = this@FieldResolverTask)
                    },
                )
            } catch (cause: Exception) {
                if (cause.isJvmSignal()) throw cause
                currentCoroutineContext().ensureActive()
                Result.failure(cause)
            }
        }
        val result = try {
            nestedMutation.await().getOrThrow()
        } finally {
            // A cancelled caller must still wait for mutation cleanup before starting another mutation.
            withContext(NonCancellable) {
                nestedMutation.cancelAndJoin()
            }
        }
        return result.materializeResult(
            operation = publication.operation,
            selections = selections,
            reader = publicationCycleTask,
            cycleChecker = publication.operation.cycleChecker,
        )
    }

    private fun launchTaskSetupCoroutines() {
        publication.sourceOccurrence as? FieldResolverOccurrence ?: return
        if (publication.variableProviderReads.isNotEmpty()) {
            fieldTaskScope.launch {
                if (!publication.publicationCell.fetchActivated()) return@launch
                launchProviderVariableBindings(
                    publication.operation,
                    publication.variableProviderReads,
                )
            }
        }
    }

    /** Produces the independent Query input for one root-field-reference invocation. */
    fun launchIndependentQueryFragmentProducer(fieldResolverOccurrence: FieldResolverOccurrence): Deferred<EngineObjectOrErrorData> {
        val selectionKey = fieldResolverOccurrence.selection.key
        return fieldTaskScope
            .async {
                try {
                    val objectValue =
                        if (
                            selectionKey is ObjectEngineResult.GroundKey &&
                            selectionKey.arguments.argumentsContainErrorValue()
                        ) {
                            engineObjectDataOf(publication.operation.world.schema.requireQueryTypeDef())
                        } else {
                            fieldResolverOccurrence.dependencies.resolveQueryFragment(
                                queryFragment = fieldResolverOccurrence.fragments.queryFragment,
                                operation = publication.operation,
                                creator = this@FieldResolverTask,
                                reader = fieldResolverOccurrence.cycleTask,
                                inclusionCondition =
                                    fieldResolverOccurrence.selection.inclusionCondition,
                            )
                        }
                    EngineObjectOrErrorData.of(objectValue)
                } catch (cause: Exception) {
                    currentCoroutineContext().ensureActive()
                    completeQueryPathVariableBindingsWithError(fieldResolverOccurrence)
                    EngineObjectOrErrorData.of(EngineErrorData.of(cause))
                }
            }
    }

    private fun completeQueryPathVariableBindingsWithError(fieldResolverOccurrence: FieldResolverOccurrence) {
        fieldResolverOccurrence.fragments.queryFragment.pathVariableDefinitions.forEach { definition ->
            publication.operation.variableBindings.completeBinding(
                requireNotNull(definition.variable.instanceId),
                VariableBinding.Error,
            )
        }
    }
}

internal suspend fun OEROccurrence.interopAncestors(operation: OperationContext): List<InteropAncestor> =
    generateSequence(this) { it.parent }
        .toList().asReversed().filter { it.path.isNotEmpty() }.map { occurrence ->
            val key = occurrence.path.filterIsInstance<ObjectEngineResult.ObjectKey>().last()
            InteropAncestor(
                occurrence.path,
                key.fetchGroundedArguments(operation) as Arguments.Resolved,
                occurrence.producingDemand,
                occurrence.additionalContextForResolver,
                occurrence,
            )
        }

private suspend fun FieldResolverDependencies.resolveQueryFragment(
    queryFragment: ResolverFragment,
    operation: OperationContext,
    creator: ResolutionTask,
    reader: CycleTask,
    inclusionCondition: InclusionCondition,
): EngineObjectData.Sync {
    if (queryFragment.constructionSelections.isEmpty()) {
        return engineObjectDataOf(operation.world.schema.requireQueryTypeDef())
    }

    val constructionSelections =
        queryFragment.constructionSelections.guardedBy(inclusionCondition)
    val source = operation.world.resolverRegistry.createRootQueryInput()
    val queryResult =
        OrchestrationTask.createObjectResult(operation, source.schemaType(operation.world.schema), Demand.checked(constructionSelections))
    // Observers must see the prepared Query OER before dispatch, so this skips resolveObjectOccurrence.
    val orchestration =
        operation.passiveValues.closeAndPrepareOrchestration(
            occurrence = OEROccurrence(root = queryResult, path = emptyList(), target = queryResult),
            source = source,
            constructionDemand = Demand.checked(constructionSelections),
            creator = creator,
        )
    operation.resolutionObserver.onIndependentQueryFragmentPrepared?.invoke(queryFragment.resolverOccurrenceId, queryResult)
    operation.dispatcher.dispatchOrchestration(orchestration)
    completeProviderVariableBindings(
        operation = operation,
        providerReads =
            queryFragment.pathVariableDefinitions.map { definition ->
                VariableProviderReadOccurrence(
                    providerRoot = ProviderReadRoot.atRoot(queryResult),
                    definition = definition,
                    reader = reader,
                    inclusionCondition = inclusionCondition,
                )
            },
    )
    val materializeSelections =
        instantiateQueryMaterializationSelections(queryFragment.resolverOccurrenceId)
            .guardedBy(inclusionCondition)
    return queryResult.materializeResolverInput(
        operation = operation,
        cycleChecker = operation.cycleChecker,
        selections = materializeSelections,
        reader = reader,
        resultPath = emptyList(),
    )
}
