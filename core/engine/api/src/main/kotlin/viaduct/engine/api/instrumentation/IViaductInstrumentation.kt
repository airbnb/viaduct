package viaduct.engine.api.instrumentation

import graphql.ExecutionInput
import graphql.ExecutionResult
import graphql.execution.ExecutionContext
import graphql.execution.instrumentation.DocumentAndVariables
import graphql.execution.instrumentation.ExecutionStrategyInstrumentationContext
import graphql.execution.instrumentation.FieldFetchingInstrumentationContext
import graphql.execution.instrumentation.Instrumentation
import graphql.execution.instrumentation.InstrumentationContext
import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.SimplePerformantInstrumentation
import graphql.execution.instrumentation.parameters.InstrumentationCreateStateParameters
import graphql.execution.instrumentation.parameters.InstrumentationExecuteOperationParameters
import graphql.execution.instrumentation.parameters.InstrumentationExecutionParameters
import graphql.execution.instrumentation.parameters.InstrumentationExecutionStrategyParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldCompleteParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldParameters
import graphql.execution.instrumentation.parameters.InstrumentationValidationParameters
import graphql.language.Document
import graphql.schema.DataFetcher
import graphql.schema.DataFetchingEnvironment
import graphql.schema.GraphQLSchema
import graphql.validation.ValidationError
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import viaduct.apiannotations.InternalApi
import viaduct.engine.api.IncrementalExecutionResult
import viaduct.engine.api.spi.CheckerExecutor
import viaduct.engine.api.spi.ShadowFieldExecutionComparison

/**
 * An optimized instrumentation interface for Viaduct. Provides specialized interface methods that
 * are executed synchronously in every field, allowing OptimizedChainedInstrumentation to only run instrumentations
 * that are needed and optimize the chained instrumentation loop.
 *
 * Use `asStandardInstrumentation`/`asStandardInstrumentations` defined below to convert to a standard
 * Instrumentation class.
 */
open class ViaductInstrumentationBase : IViaductInstrumentation {
    fun asStandardInstrumentation() = asStandardInstrumentation

    open val asStandardInstrumentation by lazy { ViaductInstrumentationAdapter(this) }
}

fun List<ViaductInstrumentationBase>.asStandardInstrumentations(): List<ViaductModernGJInstrumentation> = this.map { it.asStandardInstrumentation() }

fun transformDataFetcherResult(
    result: Any?,
    transform: (Any?) -> Any?
): Any? {
    if (result !is CompletionStage<*>) {
        return transform(result)
    }
    return result.thenCompose {
        @Suppress("UNCHECKED_CAST")
        when (val transformed = transform(it)) {
            is CompletionStage<*> -> transformed as CompletionStage<Any?>
            else -> CompletableFuture.completedFuture(transformed)
        }
    }
}

/**
 * Observes a request with incremental execution enabled.
 * Initial and update callbacks run before delivery. Completion runs once after request cleanup,
 * including on failure or cancellation, without waiting for the caller to read buffered updates.
 */
interface IncrementalExecutionInstrumentationContext {
    /** Runs before the initial result is returned. */
    fun onInitialResult(result: ExecutionResult) {}

    /** Runs before each update is buffered. */
    fun onUpdate(update: IncrementalExecutionResult.Update) {}

    /**
     * Runs once after execution and cleanup.
     * [throwable] reports an execution or cleanup failure; GraphQL errors are reported in the initial result and updates.
     */
    fun onCompleted(throwable: Throwable?) {}
}

interface IViaductInstrumentation {
    val default: Instrumentation
        get() = SimplePerformantInstrumentation.INSTANCE

    fun createState(parameters: InstrumentationCreateStateParameters): InstrumentationState? = null

    fun beginExecution(
        parameters: InstrumentationExecutionParameters,
        state: InstrumentationState?
    ): InstrumentationContext<ExecutionResult>? = default.beginExecution(parameters, state)

    /**
     * Runs before operation execution when incremental execution is enabled.
     */
    fun beginIncrementalExecution(
        parameters: InstrumentationExecutionParameters,
        state: InstrumentationState?
    ): IncrementalExecutionInstrumentationContext? = null

    /**
     * Synchronously transforms completed fields at the parameters' response path before delivery.
     * The returned data must be present and either a map keyed by response name or null with at least one error.
     * The runtime uses only data and errors from the returned result and owns any follow-up work.
     * Treat the input result as read-only.
     * Follow-up work beneath removed or nulled objects is discarded.
     * Runs for each deferred task and for the root only when deferred tasks exist.
     * An execution task can serve several delivery groups.
     * For deferred tasks, recoverable exceptions fail their delivery groups. Cancellation and fatal errors propagate.
     */
    fun instrumentExecutionGroupResult(
        result: ExecutionResult,
        parameters: InstrumentationExecutionStrategyParameters,
        state: InstrumentationState?
    ): ExecutionResult = result

    fun beginParse(
        parameters: InstrumentationExecutionParameters,
        state: InstrumentationState?
    ): InstrumentationContext<Document>? = default.beginParse(parameters, state)

    fun beginValidation(
        parameters: InstrumentationValidationParameters,
        state: InstrumentationState?
    ): InstrumentationContext<MutableList<ValidationError>>? = default.beginValidation(parameters, state)

    fun beginExecuteOperation(
        parameters: InstrumentationExecuteOperationParameters,
        state: InstrumentationState?
    ): InstrumentationContext<ExecutionResult>? = default.beginExecuteOperation(parameters, state)

    fun beginExecutionStrategy(
        parameters: InstrumentationExecutionStrategyParameters,
        state: InstrumentationState?
    ): ExecutionStrategyInstrumentationContext? = default.beginExecutionStrategy(parameters, state)

    fun beginSubscribedFieldEvent(
        parameters: InstrumentationFieldParameters,
        state: InstrumentationState?
    ): InstrumentationContext<ExecutionResult>? = default.beginSubscribedFieldEvent(parameters, state)

    fun instrumentExecutionInput(
        executionInput: ExecutionInput,
        parameters: InstrumentationExecutionParameters,
        state: InstrumentationState?
    ): ExecutionInput = default.instrumentExecutionInput(executionInput, parameters, state)

    fun instrumentDocumentAndVariables(
        documentAndVariables: DocumentAndVariables,
        parameters: InstrumentationExecutionParameters,
        state: InstrumentationState?
    ): DocumentAndVariables = default.instrumentDocumentAndVariables(documentAndVariables, parameters, state)

    fun instrumentSchema(
        schema: GraphQLSchema,
        parameters: InstrumentationExecutionParameters,
        state: InstrumentationState?
    ): GraphQLSchema = default.instrumentSchema(schema, parameters, state)

    fun instrumentExecutionContext(
        executionContext: ExecutionContext,
        parameters: InstrumentationExecutionParameters,
        state: InstrumentationState?
    ): ExecutionContext = default.instrumentExecutionContext(executionContext, parameters, state)

    fun instrumentExecutionResult(
        executionResult: ExecutionResult,
        parameters: InstrumentationExecutionParameters,
        state: InstrumentationState?
    ): CompletableFuture<ExecutionResult> = default.instrumentExecutionResult(executionResult, parameters, state)

    interface WithBeginFieldExecution : IViaductInstrumentation {
        fun beginFieldExecution(
            parameters: InstrumentationFieldParameters,
            state: InstrumentationState?
        ): InstrumentationContext<Any>?
    }

    /**
     * Temporary Airbnb-internal opt-in to field-level shadow execution.
     *
     * Returning `null` leaves the field on its normal execution path. Returning a comparison
     * requests one additional execution of the field's registered resolver.
     */
    @InternalApi
    interface WithShadowFieldExecution : IViaductInstrumentation {
        fun requestShadowFieldExecution(
            parameters: InstrumentationFieldParameters,
            state: InstrumentationState?,
        ): ShadowFieldExecutionComparison?
    }

    interface WithBeginFieldFetch : IViaductInstrumentation {
        fun beginFieldFetch(
            parameters: InstrumentationFieldFetchParameters,
            state: InstrumentationState?
        ): InstrumentationContext<Any>?
    }

    /** Viaduct execution currently does not invoke [FieldFetchingInstrumentationContext.onFetchedValue]. */
    interface WithBeginFieldFetching : IViaductInstrumentation {
        fun beginFieldFetching(
            parameters: InstrumentationFieldFetchParameters,
            state: InstrumentationState?
        ): FieldFetchingInstrumentationContext?
    }

    interface WithBeginFieldCompletion : IViaductInstrumentation {
        fun beginFieldCompletion(
            parameters: InstrumentationFieldCompleteParameters,
            state: InstrumentationState?
        ): InstrumentationContext<Any>?
    }

    interface WithBeginFieldListCompletion : IViaductInstrumentation {
        fun beginFieldListCompletion(
            parameters: InstrumentationFieldCompleteParameters,
            state: InstrumentationState?
        ): InstrumentationContext<Any>?
    }

    interface WithInstrumentDataFetcher : IViaductInstrumentation {
        fun instrumentDataFetcher(
            dataFetcher: DataFetcher<*>,
            parameters: InstrumentationFieldFetchParameters,
            state: InstrumentationState?
        ): DataFetcher<*>

        fun transformResult(
            dataFetcher: DataFetcher<*>,
            transform: DataFetchingEnvironment.(Any?) -> Any?
        ): DataFetcher<*> {
            return DataFetcher { env ->
                transformDataFetcherResult(dataFetcher.get(env)) { env.transform(it) }
            }
        }
    }

    interface WithBeginFetchObject : IViaductInstrumentation {
        fun beginFetchObject(
            parameters: InstrumentationExecutionStrategyParameters,
            state: InstrumentationState?
        ): InstrumentationContext<Unit>
    }

    interface WithBeginCompleteObject : IViaductInstrumentation {
        fun beginCompleteObject(
            parameters: InstrumentationExecutionStrategyParameters,
            state: InstrumentationState?
        ): InstrumentationContext<Any>
    }

    interface WithBeginNodeFetching : IViaductInstrumentation {
        fun beginNodeFetching(
            parameters: InstrumentNodeFetchingParameters,
            state: InstrumentationState?
        ): InstrumentationContext<Any>?
    }

    interface WithInstrumentAccessCheck : IViaductInstrumentation {
        fun instrumentAccessCheck(
            checkerExecutor: CheckerExecutor,
            dataFetchingEnvironment: DataFetchingEnvironment,
            parameters: InstrumentationExecutionStrategyParameters,
            state: InstrumentationState?
        ): CheckerExecutor
    }

    companion object {
        @JvmStatic
        fun asStandardInstrumentations(viaductInstrumentations: List<ViaductInstrumentationBase>) = viaductInstrumentations.asStandardInstrumentations()
    }
}
