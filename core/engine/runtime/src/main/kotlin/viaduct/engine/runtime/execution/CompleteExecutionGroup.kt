package viaduct.engine.runtime.execution

import graphql.ErrorClassification
import graphql.ExecutionResult
import graphql.GraphQLError
import graphql.execution.NonNullableFieldWasNullException
import graphql.execution.instrumentation.parameters.InstrumentationExecutionStrategyParameters
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CancellationException
import viaduct.engine.runtime.execution.CompletionErrors.FieldCompletionException
import viaduct.utils.slf4j.logger

/**
 * Completes the fields for one task, returning data, errors, and any further deferred work.
 * This algorithm replaces `ExecuteExecutionGroup` from section 6.5.2, Collecting Execution Groups
 *
 * [CollectExecutionGroups] creates tasks for fields that will be added to the response later.
 * Each task calls [CompleteExecutionGroup] when it runs. For example:
 * ```graphql
 * {
 *   user {
 *     ... @defer(label: "summary") { name }
 *     ... @defer(label: "details") { name bio }
 *   }
 * }
 * ```
 *
 * [CollectExecutionGroups] creates 2 tasks at response path `["user"]`. When they run,
 * [CompleteExecutionGroup] returns a separate result for each task. For example:
 *   - `{"name": "Ada"}` as data for the `name` task, needed by both `summary` and `details`, and
 *   - `{"bio": "Enjoys hiking"}` as data for the `bio` task, needed only by `details`
 *
 * Each result contains only that task's errors. If one of its fields must have a value and fails,
 * the task's data is null. Further deferred parts discovered during completion are returned as [Work].
 */
object CompleteExecutionGroup {
    private val log by logger()

    suspend operator fun invoke(
        ctx: ExecutionParameters,
        collectedFieldsMap: CollectedFieldsMap,
    ): ExecutionGroupResult {
        val groupCtx = ctx.copy(errorAccumulator = ErrorAccumulator())
        val completion = runCatching { groupCtx.constants.fieldCompleter.completeExecutionGroupFields(groupCtx, collectedFieldsMap).await() }
        val original = buildResult(completion, groupCtx.errorAccumulator.toList())
        val result = try {
            ctx.instrumentation.instrumentExecutionGroupResult(
                ExecutionResult.newExecutionResult().data(original.data).errors(original.errors).build(),
                InstrumentationExecutionStrategyParameters(groupCtx.executionContextWithLocalContext, groupCtx.gjParameters),
                ctx.executionContext.instrumentationState,
            ).toExecutionGroupResult(original.work)
        } catch (exception: Exception) {
            val cause = UnwrapExceptionUtil.unwrapException(exception) { it is CompletionException || it is ExecutionException }
            if (cause is CancellationException || cause !is Exception) throw cause
            log.error("Instrumentation of execution group at {} failed", ctx.path, exception)
            val error = GraphQLError.newError()
                .message("Instrumentation of execution group failed")
                .errorType(ErrorClassification.errorClassification("VIADUCT_INTERNAL_ENGINE_EXCEPTION"))
                .path(ctx.path)
                .build()
            ExecutionGroupResult(null, original.errors + error, Work.empty)
        }
        return result.copy(work = result.work.retainForData(original.data, result.data, ctx.path))
    }

    internal fun buildResult(
        completion: Result<ExecutionPlanResult>,
        errors: List<GraphQLError>,
    ): ExecutionGroupResult =
        completion.fold(
            onSuccess = { completed -> ExecutionGroupResult(completed.data, errors, completed.work) },
            onFailure = { exception ->
                when (exception) {
                    is NonNullableFieldWasNullException, is FieldCompletionException -> {
                        if (errors.isEmpty()) throw exception
                        ExecutionGroupResult(null, errors, Work.empty)
                    }
                    else -> throw exception
                }
            },
        )
}
