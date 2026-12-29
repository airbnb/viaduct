@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.MutationSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.OperationSelections
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.resolution.framework.CycleCheckState
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.MutationOrchestrationTask
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.ResolutionTask
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.fieldCheckerCycleTask
import viaduct.engine.runtime2.resolution.framework.materializeResult
import viaduct.engine.runtime2.resolution.framework.typeCheckerCycleTask
import viaduct.graphql.schema.ViaductSchema

/**
 * Starts one Resolution request and returns its live root result.
 *
 * The returned root has its complete selected key set installed and frozen, but its cell promises
 * may still be pending. All remaining work is owned by [requestScope].
 */
fun SharedOperationContext<*>.startResolve(
    selections: OperationSelections,
    requestScope: CoroutineScope,
): ObjectEngineResult = startResolution(selections, requestScope).root

/** Live root and completion of all work owned by this resolution. */
internal class StartedResolution(
    val root: ObjectEngineResult,
    private val completion: Job,
) {
    suspend fun await(): Unit =
        suspendCancellableCoroutine { continuation ->
            val subscription = completion.invokeOnCompletion { cause ->
                continuation.resumeWith(if (cause == null) Result.success(Unit) else Result.failure(cause))
            }
            continuation.invokeOnCancellation { subscription.dispose() }
        }
}

internal fun SharedOperationContext<*>.startResolution(
    selections: OperationSelections,
    requestScope: CoroutineScope,
    cycleChecker: CycleCheckState = CycleCheckState.create(),
    rootType: ViaductSchema.Object = world.schema.requireQueryTypeDef(),
): StartedResolution {
    val completion = Job(requestScope.coroutineContext[Job])
    val resolutionScope = CoroutineScope(requestScope.coroutineContext + completion)
    var started = false
    return try {
        val resolutionOperation =
            OperationContext.create(
                base = this@startResolution,
                requestScope = resolutionScope,
                cycleChecker = cycleChecker,
                inOrderedMutation = selections is MutationSelectionForest,
            )
        val root = resolutionOperation.startResolve(selections, rootType)
        completion.complete()
        started = true
        StartedResolution(root, completion)
    } catch (cause: Exception) {
        completion.completeExceptionally(cause)
        throw cause
    } finally {
        if (!started) {
            completion.cancel()
            requestScope.coroutineContext[Job]?.cancel(CancellationException("Resolution failed to start"))
        }
    }
}

internal fun OperationContext.startChildQuery(
    selections: Demand<SelectionForest>,
    parentScope: CoroutineScope,
    creator: ResolutionTask,
): Pair<OperationContext, ObjectEngineResult> {
    val completion = Job(parentScope.coroutineContext[Job])
    val operation = forChildScope(CoroutineScope(parentScope.coroutineContext + completion))
    return try {
        operation to operation.startResolve(selections, creator = creator)
    } finally {
        completion.complete()
    }
}

/** Starts the root forest of an operation; [rootType] applies only to ordinary demand. */
private fun OperationContext.startResolve(
    selections: OperationSelections,
    rootType: ViaductSchema.Object,
): ObjectEngineResult =
    when (selections) {
        is MutationSelectionForest -> startMutation(selections)
        is SelectionForest -> {
            val input = if (rootType == world.schema.requireQueryTypeDef()) {
                world.resolverRegistry.createRootQueryInput()
            } else {
                require(rootType == world.schema.subscriptionTypeDef) { "Expected a Query or Subscription root" }
                engineObjectDataOf(rootType)
            }
            startResolve(Demand.checked(selections), input)
        }
    }

/** Starts another independently rooted mutation in an existing logical operation. */
internal fun OperationContext.startMutation(
    selections: MutationSelectionForest,
    creator: ResolutionTask? = null,
): ObjectEngineResult {
    check(inOrderedMutation) { "Ordered mutation traversal started in a scope not marked ordered" }
    val task = MutationOrchestrationTask.createRoot(
        operation = this,
        selections = selections,
        prepareField = { task, occurrence, selection -> FieldResolverTask.prepareMutation(this, occurrence, selection, task) },
        namespacePrepared = { variableBindingDeclarations.markVariableBindingsDeclared(it.target) },
        checkerExecutionContext = { task, occurrence, key -> mutationCheckerExecutionContext(task, occurrence, key) },
        creator = creator,
    )
    dispatcher.dispatchMutationOrchestration(task)
    return task.occurrence.target
}

/** Starts another independently rooted ordinary execution in an existing logical operation. */
internal fun OperationContext.startResolve(
    selections: Demand<SelectionForest>,
    source: EngineObjectData.Sync = world.resolverRegistry.createRootQueryInput(),
    creator: ResolutionTask? = null,
): ObjectEngineResult {
    val result: ObjectEngineResult =
        OrchestrationTask.createObjectResult(this, source.schemaType(world.schema), selections)
    passiveValues.resolveObjectOccurrence(
        source = source,
        occurrence = OEROccurrence(root = result, path = emptyList(), target = result),
        constructionDemand = selections,
        creator = creator,
    )
    return result
}

private fun OperationContext.mutationCheckerExecutionContext(
    creator: ResolutionTask,
    occurrence: OEROccurrence,
    key: ObjectEngineResult.MutationKey?,
): ResolutionExecutionContext =
    object : ResolutionExecutionContext {
        override val engineExecutionContext get() = this@mutationCheckerExecutionContext.engineExecutionContext

        override val executionScope get() = this@mutationCheckerExecutionContext

        override suspend fun interopAncestors() = occurrence.interopAncestors(this@mutationCheckerExecutionContext)

        override suspend fun resolveSelectionSet(selections: MaterializeSelectionForest): EngineObjectData.Sync =
            coroutineScope {
                // Mutation checkers run inline, so their Query work must be owned by the orchestration coroutine.
                val operation = this@mutationCheckerExecutionContext.forChildScope(this)
                val reader = if (key == null) occurrence.typeCheckerCycleTask() else occurrence.fieldCheckerCycleTask(key)
                val result = operation.startResolve(Demand.unchecked(operation.world.selectionForestFactory.constructionSelections(selections)), creator = creator)
                result.materializeResult(operation, selections, reader, operation.cycleChecker, checked = false)
            }
    }
