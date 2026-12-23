package viaduct.engine.runtime2.execution

import graphql.GraphqlErrorBuilder
import graphql.TypeResolutionEnvironment
import graphql.execution.CoercedVariables
import graphql.execution.DataFetcherExceptionHandler
import graphql.execution.DataFetcherExceptionHandlerParameters
import graphql.execution.DataFetcherExceptionHandlerResult
import graphql.execution.DataFetcherResult
import graphql.execution.ResultPath
import graphql.execution.SimpleDataFetcherExceptionHandler
import graphql.execution.ValuesResolver
import graphql.language.Directive
import graphql.language.OperationDefinition
import graphql.schema.DataFetcher
import graphql.schema.DataFetchingEnvironment
import graphql.schema.DataFetchingEnvironmentImpl
import graphql.schema.FieldCoordinates
import graphql.schema.GraphQLCodeRegistry
import graphql.schema.GraphQLInterfaceType
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLSchema
import graphql.schema.GraphQLUnionType
import graphql.schema.TypeResolver
import graphql.schema.idl.FieldWiringEnvironment
import graphql.schema.idl.InterfaceWiringEnvironment
import graphql.schema.idl.UnionWiringEnvironment
import graphql.schema.idl.WiringFactory
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import viaduct.apiannotations.InternalApi
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.api.FieldDirectives
import viaduct.engine.runtime.execution.ViaductDataFetcherExceptionHandler
import viaduct.engine.runtime.observability.ResolverOutputMissingFieldException
import viaduct.engine.runtime.validation.SubscriptionDeferChecks
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.EngineResultCell
import viaduct.engine.runtime2.model.EngineResultIsPending
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.MutationObjectEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.Promise
import viaduct.engine.runtime2.model.awaitCheckedValue
import viaduct.engine.runtime2.model.materializeCheckedValue
import viaduct.engine.runtime2.model.scalarResultValue
import viaduct.engine.runtime2.schema.lowering.loweredFieldFromSourceCoordinate
import viaduct.graphql.schema.ViaductSchema

/**
 * GraphQL-Java completion wiring backed by a live runtime2 result tree.
 *
 * The execution strategy supplies a [Runtime2ExecutionSource] as the root source. Nested object values
 * retain the same request scope so pending runtime2 promises can be exposed as completion stages.
 *
 * [isFieldCheckerFinal] answers [viaduct.engine.runtime2.model.registry.ResolverRegistry.isFieldCheckerFinal]
 * for the registry that produced the results. The default is always safe: denied fields then wait for their values.
 */
class Runtime2WiringFactory(
    schema: ViaductSchema,
    isFieldCheckerFinal: (ViaductSchema.ObjectField) -> Boolean = { false },
) : WiringFactory {
    private val dataFetcher = ObjectEngineResultDataFetcher(schema, isFieldCheckerFinal)

    /** Replaces executable-schema field and abstract-type wiring with runtime2 completion wiring. */
    fun wire(sourceSchema: GraphQLSchema): GraphQLSchema {
        val codeRegistry = GraphQLCodeRegistry.newCodeRegistry(sourceSchema.codeRegistry)
        sourceSchema.allTypesAsList.forEach { type ->
            when (type) {
                is GraphQLObjectType ->
                    if (!type.name.startsWith("__")) {
                        type.fieldDefinitions.forEach { field ->
                            codeRegistry.dataFetcher(
                                FieldCoordinates.coordinates(type.name, field.name),
                                dataFetcher,
                            )
                        }
                    }
                is GraphQLInterfaceType -> codeRegistry.typeResolver(type, TypeResolver(::resolveType))
                is GraphQLUnionType -> codeRegistry.typeResolver(type, TypeResolver(::resolveType))
            }
        }
        return sourceSchema.transform { builder -> builder.codeRegistry(codeRegistry.build()) }
    }

    override fun getDefaultDataFetcher(environment: FieldWiringEnvironment): DataFetcher<*> = dataFetcher

    override fun providesTypeResolver(environment: InterfaceWiringEnvironment): Boolean = true

    override fun getTypeResolver(environment: InterfaceWiringEnvironment): TypeResolver = TypeResolver(::resolveType)

    override fun providesTypeResolver(environment: UnionWiringEnvironment): Boolean = true

    override fun getTypeResolver(environment: UnionWiringEnvironment): TypeResolver = TypeResolver(::resolveType)
}

/** One runtime2 object occurrence and the request scope that owns its pending promise bridges. */
internal data class Runtime2ExecutionSource(
    val objectResult: ObjectEngineResult,
    val requestScope: CoroutineScope,
    val exceptionHandler: DataFetcherExceptionHandler = SimpleDataFetcherExceptionHandler(),
    val operationLocalContext: Any? = null,
)

/**
 * Smallest list of objects eligible to complete on its own request task.
 * A pending future lets GraphQL Java continue list completion on the worker that completes it.
 */
internal const val COMPLETION_LIST_FAN_OUT_MIN_SIZE = 16

/**
 * Lets instrumentation retain the DataFetcher that obtains field values from runtime2 results.
 * This helper lives beside [Runtime2ExecutionSource] because that class is internal to runtime2;
 * instrumentation in other modules cannot reference it directly to perform this type check.
 */
@InternalApi
fun isRuntime2CompletionSource(value: Any?): Boolean = value is Runtime2ExecutionSource

private class ObjectEngineResultDataFetcher(
    private val schema: ViaductSchema,
    private val isFieldCheckerFinal: (ViaductSchema.ObjectField) -> Boolean,
) : DataFetcher<Any?> {
    override fun get(environment: DataFetchingEnvironment): Any? {
        val source = requireExecutionSource(environment.getSource())
        val objectResult = source.objectResult
        val sourceFieldName = environment.fieldDefinition.name
        val field = schema.loweredFieldFromSourceCoordinate(objectResult.type.name, sourceFieldName)
        require(field is ViaductSchema.ObjectField) {
            "Runtime2 completion requires a concrete field for " +
                "${objectResult.type.name}/$sourceFieldName"
        }
        val key =
            ObjectEngineResult.GroundKey.of(
                field = field,
                arguments = environment.arguments,
            )
        val publicationKey = if (objectResult is MutationObjectEngineResult) {
            ObjectEngineResult.MutationKey.of(key, environment.field.resultKey)
        } else {
            key
        }
        val value =
            objectResult
                .getCell(publicationKey)
        return value.toGraphQLJavaValue(source, environment, isFieldCheckerFinal(field))
    }
}

private fun resolveType(environment: TypeResolutionEnvironment): GraphQLObjectType {
    val source = requireExecutionSource(environment.getObject())
    return environment.schema.getObjectType(source.objectResult.type.name)
        ?: throw IllegalStateException(
            "GraphQL schema has no object type named ${source.objectResult.type.name}",
        )
}

private fun requireExecutionSource(source: Any?): Runtime2ExecutionSource =
    source as? Runtime2ExecutionSource
        ?: error("Runtime2 field access requires a Runtime2ExecutionSource with a request scope")

/** Lets the checker error decide whether it applies to the selected field, including the field's list elements. */
private fun DataFetchingEnvironment.enforces(error: CheckerResult.Error): Boolean =
    error.isErrorForCompletion(
        CheckerResultContext(
            fieldDirectives = MergedFieldDirectives(this),
            operationLocalContext = requireExecutionSource(getSource()).operationLocalContext,
        ),
    )

/** Exposes a directive only when every merged occurrence matches, so one occurrence cannot weaken another. */
private class MergedFieldDirectives(
    private val environment: DataFetchingEnvironment,
) : FieldDirectives {
    override fun hasDirective(
        name: String,
        args: ((Map<String, Any?>) -> Boolean)?,
    ): Boolean =
        environment.mergedField.fields.all { field ->
            field.getDirectives(name).any { args == null || args(argumentValues(it)) }
        }

    private fun argumentValues(directive: Directive): Map<String, Any?> =
        ValuesResolver.getArgumentValues(
            environment.graphQLSchema.codeRegistry,
            environment.graphQLSchema.getDirective(directive.name).arguments,
            directive.arguments,
            CoercedVariables.of(environment.variables),
            environment.graphQlContext,
            environment.locale,
        )
}

private fun EngineResultCell.toGraphQLJavaValue(
    source: Runtime2ExecutionSource,
    environment: DataFetchingEnvironment,
    isFieldCheckerFinal: Boolean,
    path: ResultPath = environment.executionStepInfo.path,
): Any? {
    val attempt = materializeCheckedValue(isFieldCheckerFinal) { environment.enforces(it) }
    if (attempt !== EngineResultIsPending) {
        return attempt.toGraphQLJavaValue(source, environment, path)
    }
    return source.requestScope.asCompletableFuture(
        preferredFailure = this::preferredTerminalFailureOrNull,
    ) {
        awaitGraphQLJavaValue(source, environment, path, isFieldCheckerFinal)
    }
}

private fun EngineResult?.toGraphQLJavaValue(
    source: Runtime2ExecutionSource,
    environment: DataFetchingEnvironment,
    path: ResultPath = environment.executionStepInfo.path,
): Any? =
    when (this) {
        null -> null
        is ErrorEngineResult -> {
            val result = errorResult(errorData, source.exceptionHandler, environment, path)
            if (result.isDone) result.join() else result
        }
        is ObjectEngineResult -> toGraphQLJavaObject(source, environment, path)
        is ListEngineResult ->
            if (completesOnOwnTask(environment)) {
                source.requestScope.asCompletableFuture(
                    preferredFailure = { preferredTerminalFailureOrNull(environment) },
                ) {
                    this@toGraphQLJavaValue.toGraphQLJavaListAwaiting(source, environment, path)
                }
            } else {
                val ready = if (source.requestScope.isActive) toGraphQLJavaListIfReady(source, environment, path) else null
                ready?.takeIf { source.requestScope.isActive } ?: source.requestScope.asCompletableFuture(
                    preferredFailure = { preferredTerminalFailureOrNull(environment) },
                ) {
                    this@toGraphQLJavaValue.toGraphQLJavaListAwaiting(source, environment, path)
                }
            }
        is ViaductSchema.EnumValue -> name
        else -> scalarResultValue()
    }

private fun ListEngineResult.completesOnOwnTask(environment: DataFetchingEnvironment): Boolean {
    val operation = environment.operationDefinition?.operation
    return size >= COMPLETION_LIST_FAN_OUT_MIN_SIZE &&
        typeExpr.baseTypeDef is ViaductSchema.CompositeTypeDef &&
        (operation == OperationDefinition.Operation.QUERY || operation == OperationDefinition.Operation.MUTATION)
}

private suspend fun EngineResult?.toGraphQLJavaValueAwaiting(
    source: Runtime2ExecutionSource,
    environment: DataFetchingEnvironment,
    path: ResultPath,
): Any? =
    when (this) {
        null -> null
        is ErrorEngineResult -> errorResult(errorData, source.exceptionHandler, environment, path).await()
        is ObjectEngineResult -> toGraphQLJavaObject(source, environment, path)
        is ListEngineResult ->
            toGraphQLJavaListIfReady(source, environment, path)
                ?: toGraphQLJavaListAwaiting(source, environment, path)
        is ViaductSchema.EnumValue -> name
        else -> scalarResultValue()
    }

/**
 * Checks subscription defer when a non-null object reaches completion.
 * The error result lets graphql-java apply its existing null propagation to fields and list items.
 */
private fun ObjectEngineResult.toGraphQLJavaObject(
    source: Runtime2ExecutionSource,
    environment: DataFetchingEnvironment,
    path: ResultPath,
): Any {
    val error = SubscriptionDeferChecks.error(
        environment,
        type.name,
        path,
    )
    // Nested completion uses Engine2's query-strategy wrapper, so check at the shared value bridge.
    return if (error == null) source.copy(objectResult = this) else DataFetcherResult.newResult<Any>().error(error).build()
}

private fun ListEngineResult.toGraphQLJavaListIfReady(
    source: Runtime2ExecutionSource,
    environment: DataFetchingEnvironment,
    path: ResultPath,
): List<Any?>? {
    val values = ArrayList<Any?>(size)
    forEachIndexed { index, cell ->
        val value = cell.toGraphQLJavaListElementIfReady(source, environment, path, index)
        if (value is PendingListElement) return null
        values.add(value)
    }
    return values
}

private fun EngineResultCell.toGraphQLJavaListElementIfReady(
    source: Runtime2ExecutionSource,
    environment: DataFetchingEnvironment,
    listPath: ResultPath,
    index: Int,
): Any? {
    val attempt = try {
        materializeCheckedValue(isFieldCheckerFinal = false) { environment.enforces(it) }
    } catch (failure: Exception) {
        // The async path applies list-wide failure selection.
        return PendingListElement(index, failure)
    }
    return when (attempt) {
        // Error handling can suspend and must only run once, in the asynchronous path.
        EngineResultIsPending, is ErrorEngineResult -> PendingListElement(index)
        is ListEngineResult -> attempt.toGraphQLJavaListIfReady(source, environment, listPath.segment(index)) ?: PendingListElement(index)
        else -> attempt.toGraphQLJavaValue(source, environment, listPath.segment(index))
    }
}

private suspend fun EngineResultCell.awaitGraphQLJavaValue(
    source: Runtime2ExecutionSource,
    environment: DataFetchingEnvironment,
    path: ResultPath,
    isFieldCheckerFinal: Boolean,
): Any? = awaitCheckedValue(isFieldCheckerFinal) { environment.enforces(it) }.toGraphQLJavaValueAwaiting(source, environment, path)

private data class PendingListElement(val index: Int, val failure: Exception? = null)

private suspend fun ListEngineResult.toGraphQLJavaListAwaiting(
    source: Runtime2ExecutionSource,
    environment: DataFetchingEnvironment,
    path: ResultPath,
): List<Any?> {
    val values = arrayOfNulls<Any?>(size)
    var pendingElements: MutableList<PendingListElement>? = null
    forEachIndexed { index, cell ->
        val value = cell.toGraphQLJavaListElementIfReady(source, environment, path, index)
        if (value is PendingListElement) {
            val pending = pendingElements ?: mutableListOf<PendingListElement>().also { pendingElements = it }
            pending.add(value)
        } else {
            values[index] = value
        }
    }

    pendingElements?.let { pending ->
        coroutineScope {
            val awaiting = pending.map { (index, failure) ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    if (failure != null) throw failure
                    values[index] = get(index).awaitGraphQLJavaValue(source, environment, path.segment(index), isFieldCheckerFinal = false)
                }
            }
            try {
                awaiting.awaitAll()
            } catch (failure: Exception) {
                throw (preferredTerminalFailureOrNull(environment) ?: failure)
            }
        }
    }
    return values.asList()
}

private fun Promise<*>.terminalFailureOrNull(): Exception? {
    if (!isCompleted) return null
    return try {
        get()
        null
    } catch (failure: Exception) {
        failure
    }
}

private fun EngineResultCell.preferredTerminalFailureOrNull(): Exception? {
    var cancellation: Exception? = null
    var allCheckersCompleted = true
    val checkerPromises =
        buildList {
            add(fieldCheckerResult)
            val valuePromise = value
            if (valuePromise.isCompleted) {
                val value =
                    try {
                        valuePromise.get()
                    } catch (failure: Exception) {
                        return failure
                    }
                if (value is ObjectEngineResult) {
                    add(value.typeCheckerResult)
                }
            }
        }
    checkerPromises.forEach { promise ->
        val failure = promise.terminalFailureOrNull()
        if (failure != null) {
            if (failure !is CancellationException) return failure
            if (cancellation == null) cancellation = failure
        }
        if (!promise.isCompleted) allCheckersCompleted = false
    }
    if (cancellation != null) return cancellation
    if (!allCheckersCompleted) return null
    return try {
        // Only a thrown failure matters here, and it doesn't depend on whether the field check is final.
        materializeCheckedValue(isFieldCheckerFinal = false) { true }
        null
    } catch (failure: Exception) {
        failure
    }
}

private fun ListEngineResult.preferredTerminalFailureOrNull(environment: DataFetchingEnvironment): Exception? {
    var cancellation: Exception? = null
    forEach { cell ->
        val failure = cell.preferredTerminalFailureOrNull()
        if (failure != null) {
            if (failure !is CancellationException) return failure
            if (cancellation == null) cancellation = failure
            return@forEach
        }
        val attempt =
            try {
                cell.materializeCheckedValue(isFieldCheckerFinal = false) { environment.enforces(it) }
            } catch (_: Exception) {
                return@forEach
            }
        if (attempt is ListEngineResult) {
            val nestedFailure = attempt.preferredTerminalFailureOrNull(environment)
            if (nestedFailure != null) {
                if (nestedFailure !is CancellationException) return nestedFailure
                if (cancellation == null) cancellation = nestedFailure
            }
        }
    }
    return cancellation
}

internal fun <T> CoroutineScope.asCompletableFuture(
    preferredFailure: () -> Exception? = { null },
    block: suspend () -> T,
): CompletableFuture<T> {
    val result = CompletableFuture<T>()
    val task =
        launch {
            try {
                result.complete(block())
            } catch (cause: Exception) {
                try {
                    currentCoroutineContext().ensureActive()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                }
                result.completeExceptionally(preferredFailure() ?: cause)
            }
        }
    task.invokeOnCompletion { cause ->
        if (cause is CancellationException) {
            result.completeExceptionally(CoroutineCancellationBridgeException(cause))
        }
    }
    result.whenComplete { _, _ ->
        if (result.isCancelled && task.isActive) task.cancel()
    }
    return result
}

/** Prevents Kotlin coroutine cancellation from acquiring Java future-cancellation semantics. */
internal class CoroutineCancellationBridgeException(
    cause: CancellationException,
) : RuntimeException("Runtime2 coroutine was cancelled", cause)

private fun errorResult(
    errorData: EngineErrorData,
    handler: DataFetcherExceptionHandler,
    environment: DataFetchingEnvironment,
    path: ResultPath,
): CompletableFuture<DataFetcherResult<Any>> {
    // A list element's error belongs to its indexed path, not the enclosing field's path.
    val errorEnvironment =
        DataFetchingEnvironmentImpl.newDataFetchingEnvironment(environment)
            .executionStepInfo(environment.executionStepInfo.transform { it.path(path) })
            .build()
    val failure = errorData.cause
    if (failure is ResolverOutputMissingFieldException) {
        val error = GraphqlErrorBuilder.newError(errorEnvironment)
            .message(checkNotNull(failure.message))
            .extensions(mapOf("code" to ResolverOutputMissingFieldException.GRAPHQL_ERROR_CODE))
            .build()
        return CompletableFuture.completedFuture(DataFetcherResult.newResult<Any>().error(error).build())
    }
    val handled = handler.handleStoredError(errorEnvironment, failure ?: Runtime2FieldResolutionException())
    return handled.thenApply { result ->
        DataFetcherResult.newResult<Any>().errors(result.errors).build()
    }
}

internal fun DataFetcherExceptionHandler.handleStoredError(
    environment: DataFetchingEnvironment,
    failure: Throwable,
): CompletableFuture<DataFetcherExceptionHandlerResult> =
    try {
        val params = DataFetcherExceptionHandlerParameters.newExceptionParameters()
            .dataFetchingEnvironment(environment)
            .exception(failure)
            .build()
        if (this is ViaductDataFetcherExceptionHandler) handleReportedException(params) else handleException(params)
    } catch (handlerException: Exception) {
        // Keep handler failures at the element's indexed path, matching GraphQL Java's fallback.
        SimpleDataFetcherExceptionHandler().handleException(
            DataFetcherExceptionHandlerParameters.newExceptionParameters()
                .dataFetchingEnvironment(environment)
                .exception(handlerException)
                .build(),
        )
    }

private class Runtime2FieldResolutionException :
    RuntimeException("Runtime2 field resolution failed")
