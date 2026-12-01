package viaduct.engine.api.instrumentation

import graphql.ExecutionResult
import graphql.execution.instrumentation.InstrumentationContext
import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.parameters.InstrumentationExecutionParameters
import graphql.execution.instrumentation.parameters.InstrumentationExecutionStrategyParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldParameters
import graphql.schema.DataFetchingEnvironment
import viaduct.apiannotations.InternalApi
import viaduct.engine.api.IncrementalExecutionResult
import viaduct.engine.api.spi.CheckerExecutor
import viaduct.engine.api.spi.ShadowFieldExecutionComparison

/**
 * Composite [ViaductModernGJInstrumentation] that delegates each lifecycle hook to every
 * instrumentation in [gjInstrumentations] in order.
 *
 * For hooks that return a single value (e.g. [instrumentAccessCheck]) the result of each
 * delegate is threaded as the input to the next, producing a composed result. For hooks that
 * return an [graphql.execution.instrumentation.InstrumentationContext], each delegate's context
 * is collected into a [ChainedInstrumentationContext] that dispatches to all of them.
 * Shadow execution callbacks are combined so all requesting instrumentations share one shadow
 * execution.
 */
open class ChainedModernGJInstrumentation(
    val gjInstrumentations: List<ViaductModernGJInstrumentation>
) : ChainedInstrumentation(gjInstrumentations), ViaductModernGJInstrumentation {
    override fun beginIncrementalExecution(
        parameters: InstrumentationExecutionParameters,
        state: InstrumentationState?
    ): IncrementalExecutionInstrumentationContext? {
        val contexts = gjInstrumentations.mapNotNull { it.beginIncrementalExecution(parameters, getState(it, state)) }
        if (contexts.isEmpty()) return null
        return object : IncrementalExecutionInstrumentationContext {
            override fun onInitialResult(result: ExecutionResult) = contexts.forEach { it.onInitialResult(result) }

            override fun onUpdate(update: IncrementalExecutionResult.Update) = contexts.forEach { it.onUpdate(update) }

            override fun onCompleted(throwable: Throwable?) = contexts.forEach { it.onCompleted(throwable) }
        }
    }

    override fun instrumentExecutionGroupResult(
        result: ExecutionResult,
        parameters: InstrumentationExecutionStrategyParameters,
        state: InstrumentationState?
    ): ExecutionResult =
        gjInstrumentations.fold(result) { current, instrumentation ->
            instrumentation.instrumentExecutionGroupResult(current, parameters, getState(instrumentation, state))
        }

    override fun beginFetchObject(
        parameters: InstrumentationExecutionStrategyParameters,
        state: InstrumentationState?
    ): InstrumentationContext<Unit> =
        ChainedInstrumentationContext(
            gjInstrumentations.map { instr ->
                instr.beginFetchObject(parameters, getState(instr, state))
            }
        )

    override fun beginCompleteObject(
        parameters: InstrumentationExecutionStrategyParameters,
        state: InstrumentationState?
    ): InstrumentationContext<Any> =
        ChainedInstrumentationContext(
            gjInstrumentations.map { instr ->
                instr.beginCompleteObject(parameters, getState(instr, state))
            }
        )

    @InternalApi
    override fun requestShadowFieldExecution(
        parameters: InstrumentationFieldParameters,
        state: InstrumentationState?,
    ): ShadowFieldExecutionComparison? =
        ShadowFieldExecutionComparison.combine(
            gjInstrumentations.mapNotNull { instrumentation ->
                instrumentation.requestShadowFieldExecution(
                    parameters,
                    getState(instrumentation, state),
                )
            }
        )

    override fun instrumentAccessCheck(
        checkerExecutor: CheckerExecutor,
        dataFetchingEnvironment: DataFetchingEnvironment,
        parameters: InstrumentationExecutionStrategyParameters,
        state: InstrumentationState?
    ): CheckerExecutor {
        var instrumentedChecker = checkerExecutor
        for (instr in gjInstrumentations) {
            instrumentedChecker = instr.instrumentAccessCheck(instrumentedChecker, dataFetchingEnvironment, parameters, getState(instr, state))
        }

        return instrumentedChecker
    }

    override fun beginNodeFetching(
        parameters: InstrumentNodeFetchingParameters,
        state: InstrumentationState?
    ): InstrumentationContext<Any>? =
        ChainedInstrumentationContext(
            gjInstrumentations.mapNotNull { instr ->
                instr.beginNodeFetching(parameters, getState(instr, state))
            }
        )
}
