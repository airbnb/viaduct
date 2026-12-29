package viaduct.engine.runtime2.resolution

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.includeAnyReadyAlternative
import viaduct.engine.runtime2.model.registry.CheckerInput
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.resolution.framework.CheckerInvocationObservation
import viaduct.engine.runtime2.resolution.framework.CheckerKind
import viaduct.engine.runtime2.resolution.framework.CycleSlotKind
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.ResolutionTask
import viaduct.engine.runtime2.resolution.framework.SharedOERContext
import viaduct.engine.runtime2.resolution.framework.materializeResult
import viaduct.engine.runtime2.resolution.framework.publishCheckerResult
import viaduct.engine.runtime2.resolution.framework.typeCheckerCycleTask

/** One concrete OER owns this publication and all of its runtime checker variable bindings. */
internal class SymbolicTypeCheckerPublicationOccurrence private constructor(
    val operation: OperationContext,
    val oerOccurrence: OEROccurrence,
    val checkerOccurrence: TypeCheckerOccurrence,
    val queryOER: SharedOERContext,
    val creator: ResolutionTask? = null,
) : CoroutinePublicationOccurrence {
    override lateinit var task: TypeCheckerTask
        private set

    companion object {
        fun create(
            operation: OperationContext,
            oerOccurrence: OEROccurrence,
            checkerOccurrence: TypeCheckerOccurrence,
            queryOER: SharedOERContext,
            creator: ResolutionTask? = null,
        ): SymbolicTypeCheckerPublicationOccurrence =
            SymbolicTypeCheckerPublicationOccurrence(
                operation,
                oerOccurrence,
                checkerOccurrence,
                queryOER,
                creator,
            ).apply {
                task = TypeCheckerTask(this)
            }
    }

    override fun dispatch(requestScope: CoroutineScope) {
        requestScope.launch { task.run(this) }
    }
}

/** Resolves named raw inputs and runtime variables before publishing the OER-owned type result. */
internal class TypeCheckerTask(
    val publication: SymbolicTypeCheckerPublicationOccurrence,
) : ResolutionExecutionContext, ResolutionTask {
    override val creator get() = publication.creator
    private lateinit var scope: CoroutineScope

    private val operation = publication.operation
    private val occurrence = publication.checkerOccurrence
    private val reader = publication.oerOccurrence.typeCheckerCycleTask()

    override val engineExecutionContext get() = operation.engineExecutionContext

    override val executionScope get() = operation

    override suspend fun interopAncestors() = publication.oerOccurrence.interopAncestors(operation)

    companion object {
        /** Installs exact OER writer ownership before passive descent or local dispatch. */
        fun prepareAll(orchestrationTask: OrchestrationTask): List<SymbolicTypeCheckerPublicationOccurrence> {
            val oer = orchestrationTask.objectOER
            val checker = orchestrationTask.closedConstructionDemand.objectRooted.typeCheckerOccurrence
            if (checker == null) {
                // Close speculative parent-lookahead reservations before exposing the OER.
                if (!oer.occurrence.target.typeCheckerResult.isCompleted) oer.occurrence.target.typeCheckerResult.complete(null)
                return emptyList()
            }
            check(!oer.occurrence.target.typeCheckerResult.isCompleted) {
                "Applicable type-checker result was completed before orchestration preparation"
            }
            orchestrationTask.operation.cycleChecker.registerWriter(
                owner = oer.occurrence.target,
                kind = CycleSlotKind.TYPE_CHECKER,
                writer = oer.occurrence.typeCheckerCycleTask(),
            )
            return listOf(SymbolicTypeCheckerPublicationOccurrence.create(orchestrationTask.operation, oer.occurrence, checker, orchestrationTask.queryOER, orchestrationTask))
        }
    }

    suspend fun run(scope: CoroutineScope) {
        this.scope = scope
        publishCheckerResult(
            publication.oerOccurrence.target.typeCheckerResult,
            onFailure = { completePendingVariableBindings(VariableBinding.Error) },
            report = { operation.reportError(publication.oerOccurrence.path, it) },
        ) {
            execute()
        }
    }

    private suspend fun execute(): CheckerResult? {
        val included = occurrence.inclusionCondition.includeAnyReadyAlternative { variable ->
            when (val variableBinding = operation.variableBindings.fetchBinding(requireNotNull(variable.instanceId))) {
                VariableBinding.Error -> error("Checker inclusion-condition variable failed")
                is VariableBinding.Input -> variableBinding.value as? Boolean ?: error("Checker condition must be Boolean")
            }
        }
        if (!included) {
            completePendingVariableBindings(VariableBinding.of(null))
            return null
        }
        if (occurrence.providerReads.isNotEmpty()) {
            scope.launchProviderVariableBindings(operation, occurrence.providerReads)
        }
        val providerDefinitions = occurrence.variableDefinitions.filter { it.definition == VariableDefinition.FromProvider }
        if (providerDefinitions.isNotEmpty()) {
            val variables =
                withVariablesProviderResolutionContext(this) {
                    operation.dispatcher.runTenantCode { occurrence.checker.provideVariables() }
                }
            providerDefinitions.forEach { definition ->
                check(
                    operation.variableBindings.completeBinding(
                        requireNotNull(definition.variable.instanceId),
                        VariableBinding.of(variables.getValue(definition.variable.variableName)),
                    )
                ) { "Checker provider variable binding was completed twice" }
            }
        }
        val id = occurrence.fragments.objectFragment.resolverOccurrenceId
        val objectSelections = occurrence.checker.instantiateObjectMaterializationSelections(id)
        val querySelections = occurrence.checker.instantiateQueryMaterializationSelections(id)
        val inputs = occurrence.checker.fragmentTemplates.keys.associateWith { name ->
            CheckerInput(
                objectValue = publication.oerOccurrence.target.materializeResolverInput(
                    operation = operation,
                    cycleChecker = operation.cycleChecker,
                    selections = objectSelections.getValue(name),
                    reader = reader,
                    resultPath = publication.oerOccurrence.path,
                    checked = false,
                ),
                queryValue = publication.queryOER.occurrence.target.materializeResolverInput(
                    operation = operation,
                    cycleChecker = operation.cycleChecker,
                    selections = querySelections.getValue(name),
                    reader = reader,
                    resultPath = emptyList(),
                    checked = false,
                ),
            )
        }
        if (!occurrence.fragments.queryFragment.constructionSelections.isEmpty()) {
            operation.resolutionObserver.onCheckerQueryFragmentPrepared?.invoke(occurrence.checker.target, id, publication.queryOER.occurrence.target)
        }
        operation.resolutionObserver.onCheckerInvocation?.invoke(
            CheckerInvocationObservation(
                checkerKind = CheckerKind.TYPE,
                logicalQueryRoot = publication.oerOccurrence.root,
                occurrencePath = publication.oerOccurrence.path,
                arguments = null,
                checkedTarget = ResolverTarget.TypeCheckerTarget(publication.oerOccurrence.target.type),
            ),
            inputs,
        )
        return operation.dispatcher.runTenantCode { occurrence.checker(inputs, this) }
    }

    private fun completePendingVariableBindings(variableBinding: VariableBinding) {
        occurrence.variableDefinitions.forEach { definition ->
            operation.variableBindings.completeBinding(requireNotNull(definition.variable.instanceId), variableBinding)
        }
    }

    override suspend fun resolveSelectionSet(selections: MaterializeSelectionForest): EngineObjectData.Sync {
        val (childOperation, result) = operation.startChildQuery(
            Demand.unchecked(operation.world.selectionForestFactory.constructionSelections(selections)),
            scope,
            this,
        )
        return result.materializeResult(childOperation, selections, reader, childOperation.cycleChecker, checked = false)
    }
}
