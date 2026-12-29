package viaduct.engine.runtime2.resolvers.resolver08

import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.OperationSelections
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolvers.resolver06.DepthFirstReactor
import viaduct.engine.runtime2.resolvers.resolver06.DepthFirstTask
import viaduct.engine.runtime2.resolvers.successorDemand

/**
 * Resolves [selections] through a depth-first work queue with selective resolver applications.
 * Whether the results contain only the necessary OER nodes has not been proved.
 *
 * Precondition: `world.schema` has no `@parent` fields.
 */
fun SharedOperationContext<*>.resolve(selections: OperationSelections): ObjectEngineResult = resolve(selections, onTaskStarted = {})

fun SharedOperationContext<*>.resolve(
    selections: OperationSelections,
    onTaskStarted: (DepthFirstTask) -> Unit,
): ObjectEngineResult {
    val source = world.resolverRegistry.createRootQueryInput()
    return DepthFirstReactor(
        operation = this@resolve,
        complete = { completedSelections ->
            completedSelections.successorDemand(this@resolve)
        },
        selectiveResolvers = true,
        source = source,
        selections = selections,
        onTaskStarted = onTaskStarted,
    ).resolve()
}
