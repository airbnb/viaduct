package viaduct.engine.runtime2.resolution

import viaduct.engine.api.CheckerResult
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime.observability.ResolverOutputMissingFieldException
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.Promise
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.ResolutionTask
import viaduct.engine.runtime2.resolution.framework.SharedOERContext
import viaduct.engine.runtime2.resolution.framework.argumentsContainErrorValue
import viaduct.engine.runtime2.resolution.framework.tryPublication
import viaduct.graphql.schema.ViaductSchema

/**
 * Prepares and dispatches the work associated with one object-result occurrence.
 *
 * The orchestration body does not suspend and runs on its dispatcher's stack without a coroutine.
 * It runs in its caller's context, not the request scope's, so it must not use thread-local or coroutine-context state.
 * A failure of an occurrence with active work fails the request, not the task that dispatched it.
 */
internal class OrchestrationTask private constructor(
    operation: OperationContext,
    objectOER: SharedOERContext,
    queryOER: SharedOERContext,
    val closedConstructionDemand: ClosedConstructionDemandContext,
    creator: ResolutionTask?,
) : CoroutineOrchestrationTaskBase<OperationContext>(operation, objectOER, queryOER, creator) {
    private var variableBindingDeclarationStarted = false
    internal lateinit var checkerPreparation: FieldCheckerPreparation
        private set
    internal var typeCheckerPublications = emptyList<SymbolicTypeCheckerPublicationOccurrence>()
        private set
    internal override var hasActiveWork = false
        private set
    private val asyncPassivePublications = mutableListOf<SymbolicFieldPublicationOccurrence>()

    init {
        val occurrence = objectOER.occurrence
        val source = objectOER.source
        require(occurrence.root.type in listOfNotNull(operation.world.schema.queryTypeDef, operation.world.schema.mutationTypeDef, operation.world.schema.subscriptionTypeDef)) {
            "Resolution occurrence root must have Query, Mutation or Subscription type"
        }
        require(occurrence.path.isEmpty() == (occurrence.root === occurrence.target)) {
            "Only a root Resolution occurrence may use its root as its target"
        }
        require(source.schemaType(operation.world.schema) == occurrence.target.type) {
            "Source type ${source.schemaType(operation.world.schema).name} does not match result type ${occurrence.target.type.name}"
        }
    }

    companion object {
        fun createObjectResult(
            operation: OperationContext,
            type: ViaductSchema.Object,
            constructionDemand: Demand<SelectionForest>,
        ): ObjectEngineResult =
            ObjectEngineResult.of(
                type = type,
                mutable = true,
                // Parent lookahead can introduce a checked incoming backedge during closure.
                typeCheckerResult = if ((constructionDemand.typeCheckCondition !== InclusionCondition.Never || operation.world.parentFieldRelations.isNotEmpty()) &&
                    operation.world.resolverRegistry.typeChecker(type) != null
                ) {
                    Promise.ofDeferred<CheckerResult?>()
                } else {
                    Promise.of<CheckerResult?>(null)
                },
            )

        /**
         * Returns a task ready for passive descent. Declares the closed demand's variable bindings, installs its
         * `@parent` cells, reserves checker cells and prepares checker publications; dispatches nothing.
         */
        fun prepare(
            operation: OperationContext,
            occurrence: OEROccurrence,
            queryOccurrence: OEROccurrence,
            source: EngineObjectData.Sync,
            closedConstructionDemand: ClosedConstructionDemandContext,
            creator: ResolutionTask? = null,
        ): OrchestrationTask {
            val emptyQuerySource = operation.world.resolverRegistry.createRootQueryInput()
            val objectOER =
                SharedOERContext(
                    occurrence = occurrence,
                    source = source,
                    closedValueSelections = closedConstructionDemand.objectRooted.closedValueSelections,
                )
            val queryOER =
                SharedOERContext(
                    occurrence = queryOccurrence,
                    source = emptyQuerySource,
                    closedValueSelections = closedConstructionDemand.queryRooted.closedValueSelections,
                )
            return OrchestrationTask(operation, objectOER, queryOER, closedConstructionDemand, creator).apply {
                declareVariableBindings()
                listOf(this.objectOER, this.queryOER).forEach { oer ->
                    oer.occurrence.installParentBackedgeFields(
                        operation,
                        oer.closedValueSelections
                            .byKey()
                            .keys
                            .filterIsInstance<ObjectEngineResult.ParentKey>(),
                    )
                    operation.variableBindingDeclarations.markVariableBindingsDeclared(oer.occurrence.target)
                }
                checkerPreparation = FieldCheckerTask.prepareAll(this)
                typeCheckerPublications = TypeCheckerTask.prepareAll(this)
                observeQueryOER()
                operation.resolutionObserver.onTaskPrepared?.invoke(this)
            }
        }
    }

    /** Starts an unconditional list during passive descent. Other lists start with this task's field work. */
    internal fun prepareAsyncPassiveValue(sourceOccurrence: PassiveValueOccurrence) {
        val publication = operation.tryPublication(sourceOccurrence.publicationPath) {
            FieldResolverTask.prepareAsyncPassiveValue(this, sourceOccurrence)
        } ?: return
        if (sourceOccurrence.selection.inclusionCondition === InclusionCondition.Always) {
            hasActiveWork = true
            operation.dispatcher.dispatchFieldResolver(publication)
        } else {
            asyncPassivePublications += publication
        }
    }

    override fun prepareAndDispatchFieldWork() {
        // Set before anything here can throw, because the dispatcher uses it to route the failure.
        hasActiveWork = hasActiveWork || hasFieldWork()
        val fieldPublications = FieldResolverTask.prepareAll(this)
        (fieldPublications + asyncPassivePublications).forEach(operation.dispatcher::dispatchFieldResolver)
        checkerPreparation.executablePublications.forEach { publication ->
            operation.dispatcher.dispatchFieldChecker(publication)
        }
        typeCheckerPublications.forEach(operation.dispatcher::dispatchTypeChecker)
        checkerPreparation.publishReadyAbsences()
        val checkedCells = checkerPreparation.claimedSlots.mapTo(linkedSetOf()) { it.cell }
        listOf(objectOER, queryOER).forEach { oer ->
            oer.occurrence.target.keys.forEach { key ->
                val cell = oer.occurrence.target.getCell(key)
                if (
                    cell !in checkedCells &&
                    cell.value.isCompleted &&
                    !cell.fieldCheckerResult.isCompleted
                ) {
                    check(cell.fieldCheckerResult.complete(null)) {
                        "Field-checker result was completed twice"
                    }
                }
            }
        }
    }

    private fun hasFieldWork(): Boolean =
        typeCheckerPublications.isNotEmpty() || asyncPassivePublications.isNotEmpty() ||
            listOf(closedConstructionDemand.objectRooted, closedConstructionDemand.queryRooted).any { closedOER ->
                closedOER.fieldCheckerOccurrences.isNotEmpty() ||
                    closedOER.hasActiveFields ||
                    closedOER.variableProviderReadsByResolverOccurrence.values.any { it.isNotEmpty() }
            }

    // The checker may have reserved a cell even though no producer supplied its value.
    override fun validateDispatch() {
        listOf(objectOER to closedConstructionDemand.objectRooted, queryOER to closedConstructionDemand.queryRooted)
            .forEach { (oer, closedOER) ->
                closedOER.passiveKeys().forEach passive@{ key ->
                    val target = oer.occurrence.target
                    if (target.isCellSet(key) && target.getCell(key).value.isClaimed) return@passive
                    check(key is ObjectEngineResult.GroundKey && oer === objectOER) {
                        "Resolution passive key $key has no local publication site"
                    }
                    val path = oer.occurrence.coordinate(key)
                    val error = EngineErrorData.of(ResolverOutputMissingFieldException(target.type.name, key.field.name))
                    val selection = closedOER.closedValueSelections.byKey().getValue(key)
                    if (selection.inclusionCondition === InclusionCondition.Always) {
                        target.setCellValue(key, operation.missingFieldResult(path, error))
                    } else {
                        prepareAsyncPassiveValue(
                            PassiveValueOccurrence(selection, error, selectionForestOf(), Demand.EMPTY, path),
                        )
                    }
                }
            }
    }

    // Adds every variable binding introduced by the closed construction demand to the operation's variable binding domain.
    // Grounded argument variable bindings receive values immediately; open and provider variable bindings remain pending.
    private fun declareVariableBindings() {
        check(!variableBindingDeclarationStarted) {
            "Resolution orchestration task attempted to declare its variable bindings twice"
        }
        variableBindingDeclarationStarted = true
        listOf(closedConstructionDemand.objectRooted, closedConstructionDemand.queryRooted).forEach { closedOER ->
            closedOER.fieldResolverOccurrences.values.forEach { fieldResolverOccurrence ->
                val ownerKey = fieldResolverOccurrence.selection.key
                fieldResolverOccurrence.variableDefinitions.forEach { variableDefinition ->
                    val variableId = requireNotNull(variableDefinition.variable.instanceId)
                    when (val definition = variableDefinition.definition) {
                        VariableDefinition.FromProvider ->
                            operation.variableBindings.declareBinding(variableId)

                        is VariableDefinition.FromArgument ->
                            if (ownerKey is ObjectEngineResult.GroundKey) {
                                operation.variableBindings.bindVariable(
                                    variableId,
                                    variableBindingFor(ownerKey.arguments, definition),
                                )
                            } else {
                                operation.variableBindings.declareBinding(variableId)
                            }

                        is VariableDefinition.FromField -> Unit
                    }
                }
            }
            closedOER.fieldCheckerOccurrences.values.forEach { checkerOccurrence ->
                val ownerKey = checkerOccurrence.selection.key
                checkerOccurrence.variableDefinitions.forEach { variableDefinition ->
                    val id = requireNotNull(variableDefinition.variable.instanceId)
                    val definition = variableDefinition.definition
                    if (definition is VariableDefinition.FromArgument && ownerKey is ObjectEngineResult.GroundKey) {
                        operation.variableBindings.bindVariable(id, variableBindingFor(ownerKey.arguments, definition))
                    } else {
                        operation.variableBindings.declareBinding(id)
                    }
                }
            }
            closedOER.typeCheckerOccurrence?.variableDefinitions?.forEach { definition ->
                operation.variableBindings.declareBinding(requireNotNull(definition.variable.instanceId))
            }
            val providerVariableIds =
                closedOER.variableProviderReadsByResolverOccurrence.values
                    .flatten()
                    .mapTo(linkedSetOf()) { providerRead ->
                        requireNotNull(providerRead.definition.variable.instanceId)
                    }
            providerVariableIds.forEach(operation.variableBindings::declareBinding)
            closedOER.fieldResolverOccurrences.values.forEach { fieldResolverOccurrence ->
                fieldResolverOccurrence.fragments.queryFragment.pathVariableDefinitions
                    .map { definition -> requireNotNull(definition.variable.instanceId) }
                    .filterNot(providerVariableIds::contains)
                    .forEach(operation.variableBindings::declareBinding)
            }
        }
    }

    private fun observeQueryOER() {
        operation.resolutionObserver.onQueryOERPrepared?.invoke(this, null)
        val onQueryFragmentPrepared = operation.resolutionObserver.onQueryFragmentPrepared
        val onQueryFragmentOwnerAddress = operation.resolutionObserver.onQueryFragmentOwnerAddress
        if (onQueryFragmentPrepared == null && onQueryFragmentOwnerAddress == null) return

        listOf(objectOER to closedConstructionDemand.objectRooted, queryOER to closedConstructionDemand.queryRooted)
            .forEach { (resolverOER, closedOER) ->
                closedOER.fieldResolverOccurrences.values.forEach { fieldResolverOccurrence ->
                    val queryFragment = fieldResolverOccurrence.fragments.queryFragment
                    val selectionKey = fieldResolverOccurrence.selection.key
                    if (
                        !queryFragment.constructionSelections.isEmpty() &&
                        !(
                            selectionKey is ObjectEngineResult.GroundKey &&
                                selectionKey.arguments.argumentsContainErrorValue()
                        )
                    ) {
                        onQueryFragmentPrepared?.invoke(queryFragment.resolverOccurrenceId, queryOER.occurrence.target, objectOER.occurrence)
                        onQueryFragmentOwnerAddress?.invoke(queryFragment.resolverOccurrenceId, resolverOER.occurrence, selectionKey)
                    }
                }
            }
    }
}

// Reads one FromArgument definition from grounded arguments while preserving argument errors.
internal fun variableBindingFor(
    arguments: Arguments.Ground,
    definition: VariableDefinition.FromArgument,
): VariableBinding =
    when (arguments) {
        Arguments.Error -> VariableBinding.Error
        is Arguments.Resolved -> VariableBinding.of(definition.read(arguments))
    }
