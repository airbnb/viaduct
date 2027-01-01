package viaduct.engine.runtime2.execution

import graphql.ExecutionResult
import graphql.execution.AsyncExecutionStrategy
import graphql.execution.DataFetcherExceptionHandler
import graphql.execution.ExecutionContext
import graphql.execution.ExecutionId
import graphql.execution.ExecutionStrategyParameters
import graphql.execution.SimpleDataFetcherExceptionHandler
import graphql.incremental.DelayedIncrementalPartialResult
import graphql.incremental.IncrementalExecutionResult
import graphql.incremental.IncrementalExecutionResultImpl
import graphql.language.OperationDefinition
import graphql.schema.GraphQLFieldsContainer
import graphql.schema.GraphQLSchema
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.future.future
import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription
import viaduct.dataloader.NextTickDispatcher
import viaduct.engine.api.Engine
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.runtime.context.CompositeLocalContext
import viaduct.engine.runtime.execution.UnwrapExceptionUtil
import viaduct.engine.runtime.execution.ViaductDataFetcherExceptionHandler
import viaduct.engine.runtime.execution.frameworkAttribution
import viaduct.engine.runtime.execution.resolverCallChain
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.resolution.framework.CycleCheckState
import viaduct.engine.runtime2.resolution.framework.ResolutionObserver
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.startResolution
import viaduct.engine.runtime2.schema.selectionsFrom
import viaduct.service.api.spi.ErrorReporter

/**
 * GraphQL operation execution boundary for the runtime2 GraphQL-Java harness.
 *
 * Each request decodes its validated operation into runtime2 selections, starts Resolution, and
 * delegates GraphQL completion with a live promise-backed OER as the root source.
 * The resolver context is borrowed; the strategy owns only its request job.
 * [RequestLifetimeInstrumentation] must be installed on the enclosing `GraphQL` instance so incremental
 * publisher termination owns final request cleanup.
 */
class Runtime2ExecutionStrategy(
    private val world: Assumptions,
    private val sourceSchema: GraphQLSchema,
    private val resolverCoroutineContext: CoroutineContext,
    private val engineExecutionContextFactory: (ExecutionContext) -> EngineExecutionContext? = { null },
    dataFetcherExceptionHandler: DataFetcherExceptionHandler =
        SimpleDataFetcherExceptionHandler(),
    private val resolverErrorReporter: ErrorReporter = ErrorReporter.NOOP,
    private val missingFieldErrorsEnabled: Boolean = false,
) : AsyncExecutionStrategy(dataFetcherExceptionHandler) {
    private val resolverExceptionHandler = dataFetcherExceptionHandler

    private fun reportFailure(
        path: List<PathComponent>,
        failure: Throwable,
        executionContext: ExecutionContext,
        requestContext: Any?,
    ) {
        val handler = resolverExceptionHandler as? ViaductDataFetcherExceptionHandler
        if (handler?.previouslyReportedErrors(failure) != null) return
        val reporter = resolverErrorReporter.takeUnless { it === ErrorReporter.NOOP } ?: handler?.errorReporter ?: return
        val exception = UnwrapExceptionUtil.unwrapException(failure, UnwrapExceptionUtil::isConcurrencyWrapper)
        val field = path.lastOrNull { it is ObjectEngineResult.ObjectKey } as? ObjectEngineResult.ObjectKey
        val operationName = executionContext.operationDefinition.name
        val metadata = ErrorReporter.Metadata(
            fieldName = field?.field?.name,
            parentType = field?.field?.containingDef?.name,
            operationName = operationName,
            requestContext = requestContext,
            executionPath = path.map {
                when (it) {
                    is ObjectEngineResult.MutationKey -> it.responseKey
                    is ObjectEngineResult.ObjectKey -> it.field.name
                    is ListEngineResult.Index -> it.index
                }
            },
            isFrameworkError = exception.frameworkAttribution(),
            resolvers = exception.resolverCallChain(),
        )
        val fieldDefinition = field?.field?.let {
            (sourceSchema.getType(it.containingDef.name) as? GraphQLFieldsContainer)?.getFieldDefinition(it.name)
        }
        val localContext = executionContext.getLocalContext<Any?>() as? CompositeLocalContext
        reporter.reportResolverError(
            UnwrapExceptionUtil.unwrapExceptionForError(exception),
            "Error resolving ${metadata.parentType}.${metadata.fieldName} in $operationName",
            handler?.enrichResolutionMetadata(metadata, fieldDefinition, localContext) ?: metadata,
        )
    }

    override fun execute(
        executionContext: ExecutionContext,
        parameters: ExecutionStrategyParameters,
    ): CompletableFuture<ExecutionResult> {
        // Query Planning: Convert operation to be executed into [OperationSelections]
        val selections =
            world.selectionsFrom(
                sourceSchema = sourceSchema,
                operation = executionContext.operationDefinition,
                variables = executionContext.coercedVariables,
                graphQLContext = executionContext.graphQLContext,
                locale = executionContext.locale,
                fragmentsByName = executionContext.fragmentsByName,
            )

        val engineExecutionContext = engineExecutionContextFactory(executionContext)
        val requestJob = Job()
        val outermostJob = (engineExecutionContext as? Runtime2NodeLoaderContext)?.outermostRequestJob?.enter(requestJob) ?: requestJob
        executionContext.graphQLContext
            .get<Runtime2CallerCancellation>(Runtime2CallerCancellationKey)
            ?.attach(requestJob)
        val requestFailure = CompletableFuture<Throwable>()
        val failRequest = { throwable: Throwable ->
            requestFailure.complete(throwable)
            requestJob.cancel(requestCancellation("QPlan request failed", throwable))
        }
        val sharedDispatcher = (engineExecutionContext as? Runtime2NodeLoaderContext)?.sharedDispatcher
        val requestExceptionHandler = CoroutineExceptionHandler { context, throwable ->
            failRequest(throwable)
            sharedDispatcher?.failExecutions(context, throwable)
        }
        val executionCoroutineContext = if (engineExecutionContext is Runtime2NodeLoaderContext) {
            val resolverDispatcher = (resolverCoroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
                ?.takeUnless { it === Dispatchers.Unconfined } ?: Dispatchers.Default
            val newDispatcher = { owner: Job ->
                if (resolverDispatcher is NextTickDispatcher) {
                    resolverDispatcher.forRequest(owner, requestExceptionHandler)
                } else {
                    NextTickDispatcher(
                        wrappedDispatcher = resolverDispatcher,
                        nextTickQueueDispatcher = if (resolverDispatcher == Dispatchers.IO) Dispatchers.Default else Dispatchers.IO,
                        nextTickExceptionHandler = requestExceptionHandler,
                        parentJob = owner,
                    )
                }
            }
            resolverCoroutineContext + (sharedDispatcher?.join(requestJob, failRequest, newDispatcher) ?: newDispatcher(requestJob))
        } else {
            resolverCoroutineContext
        }
        val cycleChecker = executionContext.graphQLContext.get<CycleCheckState>(CycleCheckState::class.java)
            ?: CycleCheckState.create()
        // The independent job lets incremental work outlive initial response completion.
        val requestScope =
            CoroutineScope(
                executionCoroutineContext +
                    requestJob +
                    requestExceptionHandler,
            )
        val lifetimeKey = Runtime2RequestLifetimeKey(executionContext.executionId)
        executionContext.graphQLContext.put(
            lifetimeKey,
            Runtime2RequestLifetime(requestJob),
        )

        val resolution =
            try {
                SharedOperationContext.create(
                    world,
                    engineExecutionContext = engineExecutionContext,
                    missingFieldErrorsEnabled = missingFieldErrorsEnabled,
                    onError = { path, failure ->
                        reportFailure(
                            path,
                            failure,
                            executionContext,
                            // Embedders can create the engine context before the request context exists.
                            executionContext.legacyRequestContext() ?: engineExecutionContext?.requestContext,
                        )
                    },
                    resolutionObserver = executionContext.graphQLContext.getOrDefault<ResolutionObserver>(
                        ResolutionObserver::class.java,
                        ResolutionObserver.NOP,
                    ),
                ).startResolution(
                    selections,
                    requestScope,
                    cycleChecker,
                    rootType = if (executionContext.operationDefinition.operation == OperationDefinition.Operation.SUBSCRIPTION) {
                        requireNotNull(world.schema.subscriptionTypeDef)
                    } else {
                        world.schema.requireQueryTypeDef()
                    },
                )
            } catch (throwable: Exception) {
                executionContext.graphQLContext.delete(lifetimeKey)
                requestJob.cancel(requestCancellation("Runtime2 request failed to start", throwable))
                throw throwable
            }

        val graphqlFuture =
            try {
                val completionParameters =
                    parameters.transform { builder ->
                        builder.source(Runtime2ExecutionSource(resolution.root, requestScope, resolverExceptionHandler, executionContext.getLocalContext()))
                    }
                if (executionContext.operationDefinition.operation == OperationDefinition.Operation.MUTATION) {
                    // Null propagation can finish GraphQL completion early. Every mutation must
                    // finish before that completion is allowed to terminate the request.
                    requestScope.future { resolution.await() }
                        .thenCompose { super.execute(executionContext, completionParameters) }
                } else {
                    super.execute(executionContext, completionParameters)
                }
            } catch (throwable: Exception) {
                executionContext.graphQLContext.delete(lifetimeKey)
                requestJob.cancel(requestCancellation("GraphQL completion failed", throwable))
                throw throwable
            }
        val resultFuture = CompletableFuture<ExecutionResult>()
        graphqlFuture.whenComplete { result, throwable ->
            val resolverFailure = requestFailure.getNow(null)
            if (resolverFailure != null) {
                executionContext.graphQLContext.delete(lifetimeKey)
                resultFuture.completeExceptionally(resolverFailure)
            } else if (throwable != null) {
                executionContext.graphQLContext.delete(lifetimeKey)
                requestJob.cancel(requestCancellation("GraphQL completion failed", throwable))
                resultFuture.completeExceptionally(throwable)
            } else if (result is IncrementalExecutionResult) {
                executionContext.graphQLContext.delete(lifetimeKey)
                resultFuture.complete(result.withRequestLifetime(requestJob))
            } else {
                val requestCompleted = !executionContext.incrementalCallState.incrementalCallsDetected
                // Delete the lifetime first, or RequestLifetimeInstrumentation cancels requestJob before cancelWith can defer it.
                if (requestCompleted) executionContext.graphQLContext.delete(lifetimeKey)
                resultFuture.complete(result)
                if (requestCompleted) {
                    // Drop the failure callbacks, which hold this execution's results, in case requestJob stays active.
                    requestFailure.cancel(false)
                    requestJob.cancelWith(outermostJob)
                }
            }
        }
        requestFailure.thenAccept { throwable ->
            executionContext.graphQLContext.delete(lifetimeKey)
            resultFuture.completeExceptionally(throwable)
        }
        resultFuture.whenComplete { _, _ ->
            if (resultFuture.isCancelled) {
                graphqlFuture.cancel(true)
                requestJob.cancel(requestCancellation("GraphQL execution future cancelled"))
            }
        }
        return resultFuture
    }
}

/** Returns the legacy context the caller supplied, or null when GraphQL Java substituted its own GraphQLContext. */
@Suppress("DEPRECATION")
internal fun ExecutionContext.legacyRequestContext(): Any? = getContext<Any?>()?.takeUnless { it === graphQLContext }

internal fun IncrementalExecutionResult.withRequestLifetime(requestJob: Job): IncrementalExecutionResult {
    val original = incrementalItemPublisher
    val wrapped =
        Publisher<DelayedIncrementalPartialResult> { downstream ->
            try {
                original.subscribe(
                    object : Subscriber<DelayedIncrementalPartialResult> {
                        override fun onSubscribe(subscription: Subscription) {
                            downstream.onSubscribe(
                                object : Subscription {
                                    override fun request(count: Long) = subscription.request(count)

                                    override fun cancel() {
                                        try {
                                            subscription.cancel()
                                        } finally {
                                            requestJob.cancel(
                                                requestCancellation(
                                                    "Incremental subscriber cancelled",
                                                ),
                                            )
                                        }
                                    }
                                },
                            )
                        }

                        override fun onNext(item: DelayedIncrementalPartialResult) = downstream.onNext(item)

                        override fun onError(throwable: Throwable) {
                            try {
                                downstream.onError(throwable)
                            } finally {
                                requestJob.cancel(
                                    requestCancellation(
                                        "Incremental publisher failed",
                                        throwable,
                                    ),
                                )
                            }
                        }

                        override fun onComplete() {
                            try {
                                downstream.onComplete()
                            } finally {
                                requestJob.cancel(
                                    requestCancellation("Incremental publisher completed"),
                                )
                            }
                        }
                    },
                )
            } catch (throwable: Exception) {
                requestJob.cancel(
                    requestCancellation("Incremental publisher subscription failed", throwable),
                )
                throw throwable
            }
        }
    return IncrementalExecutionResultImpl
        .fromIncrementalExecutionResult(this)
        .incrementalItemPublisher(wrapped)
        .build()
}

/** Identifies the outermost GraphQL execution of a request, which Classic fragment loading nests others in. */
internal class OutermostRequestJob {
    private val current = AtomicReference<Job?>()

    /** Returns the outermost execution's job: [requestJob] itself, unless another execution is already in progress. */
    fun enter(requestJob: Job): Job = checkNotNull(current.updateAndGet { it?.takeIf(Job::isActive) ?: requestJob })
}

/**
 * Cancels a completed execution's leftover work when the [outermost] execution of its request ends.
 *
 * Request-scoped loaders are shared by every GraphQL execution of a request, and a load runs on the job of the
 * execution that asked first. Another execution can still be waiting for that load when the first one completes.
 */
@OptIn(InternalCoroutinesApi::class)
private fun Job.cancelWith(outermost: Job) {
    val cancellation = requestCancellation("GraphQL request completed")
    if (outermost === this) {
        cancel(cancellation)
        return
    }
    val registration = outermost.invokeOnCompletion(onCancelling = true) { cancel(cancellation) }
    invokeOnCompletion { registration.dispose() }
}

internal fun requestCancellation(
    message: String,
    cause: Throwable? = null,
): CancellationException =
    CancellationException(message).also { cancellation ->
        if (cause != null) cancellation.initCause(cause)
    }

internal data class Runtime2RequestLifetime(
    val requestJob: Job,
)

internal data class Runtime2RequestLifetimeKey(
    val executionId: ExecutionId,
)

/**
 * Propagates caller cancellation into an independently owned request job.
 *
 * The request job cannot be a structured child of the caller: an incremental result must outlive
 * the initial [Engine.execute] call until its publisher ends.
 */
internal class Runtime2CallerCancellation {
    private val requestJob = AtomicReference<Job?>()
    private val cancellation = AtomicReference<CancellationException?>()

    fun attach(job: Job) {
        check(requestJob.compareAndSet(null, job)) { "Runtime2 caller cancellation already has an active request job" }
        job.invokeOnCompletion { requestJob.compareAndSet(job, null) }
        cancellation.get()?.let(job::cancel)
    }

    fun cancel(cause: CancellationException) {
        cancellation.compareAndSet(null, cause)
        requestJob.get()?.cancel(requireNotNull(cancellation.get()))
    }
}

internal data object Runtime2CallerCancellationKey
