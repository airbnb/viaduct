package viaduct.engine.runtime2.resolvers.resolver21

import kotlinx.coroutines.coroutineScope
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.MutationSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.OperationSelections
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.resolution.framework.CycleCheckState
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.MutationOrchestrationTask
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.ResolutionTask
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.graphql.schema.ViaductSchema

/** Resolves one operation through request-root tasks and exact value promises. */
internal class CoroutineResolve(
    private val operation: SharedOperationContext<*>,
    private val complete: (Demand<SelectionForest>, Set<ViaductSchema.Object>) -> SelectionForest,
    private val cycleChecker: CycleCheckState = CycleCheckState.create(),
    private val selectiveResolvers: Boolean = false,
) {
    suspend fun resolve(
        source: EngineObjectData.Sync,
        selections: OperationSelections
    ): ObjectEngineResult =
        coroutineScope {
            val context = CoroutineOperationContext(
                operation,
                this,
                complete,
                cycleChecker,
                selectiveResolvers,
            )
            when (selections) {
                is MutationSelectionForest -> context.startMutation(selections)
                is SelectionForest -> context.startResolve(source = source, demand = Demand.checked(selections))
            }
        }
}

private fun CoroutineOperationContext.startMutation(selections: MutationSelectionForest): ObjectEngineResult {
    val task = MutationOrchestrationTask.createRoot(
        operation = this,
        selections = selections,
        checkerExecutionContext = { _, _, _ -> ResolutionExecutionContext.Unsupported },
        prepareField = { task, occurrence, selection -> CoroutineFieldResolverTask.prepareMutation(this, occurrence, selection, task) },
    )
    dispatcher.dispatchMutationOrchestration(task)
    return task.occurrence.target
}

/** Prepares and dispatches a fresh Query root; its fields remain owned by the request scope. */
fun CoroutineOperationContext.startResolve(
    source: EngineObjectData.Sync,
    demand: Demand<SelectionForest>,
    queryFragmentOwner: ResolverOccurrenceId? = null,
    creator: ResolutionTask? = null,
): ObjectEngineResult {
    val result = CoroutineOrchestrationTask.createObjectResult(this, source.schemaType(world.schema), demand)
    val orchestration =
        this@startResolve.passiveValues.closeAndPrepareOrchestration(
            OEROccurrence(result, emptyList(), result),
            source,
            demand,
            creator,
        )
    queryFragmentOwner?.let {
        resolutionObserver.onIndependentQueryFragmentPrepared?.invoke(it, result)
    }
    dispatcher.dispatchOrchestration(orchestration)
    return result
}
