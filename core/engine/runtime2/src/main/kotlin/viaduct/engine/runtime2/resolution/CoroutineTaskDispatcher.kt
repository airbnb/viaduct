package viaduct.engine.runtime2.resolution

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import viaduct.engine.runtime2.model.EngineResultCell
import viaduct.engine.runtime2.resolution.framework.MutationOrchestrationTask
import viaduct.engine.runtime2.resolution.framework.SharedTaskDispatcher
import viaduct.engine.runtime2.resolution.framework.awaitMutationPayloadCompletion

/** Owns the permitted request-root coroutine kinds for Resolver21-23 and Resolution. */
internal class CoroutineTaskDispatcher(
    private val requestScope: CoroutineScope,
) : SharedTaskDispatcher<CoroutineOrchestrationTaskBase<*>, CoroutinePublicationOccurrence, CoroutinePublicationOccurrence> {
    @Suppress("TooGenericExceptionCaught")
    override fun dispatchOrchestration(task: CoroutineOrchestrationTaskBase<*>) {
        task.checkDispatch()
        try {
            task.run()
        } catch (failure: Throwable) {
            if (!task.hasActiveWork) throw failure
            // The failure, a JVM Error included, belongs to the request and not to the caller that dispatched this orchestration.
            requestScope.launch(start = CoroutineStart.UNDISPATCHED) { throw failure }
        }
    }

    override fun dispatchFieldResolver(publication: CoroutinePublicationOccurrence) = publication.dispatch(requestScope)

    /** Dispatches an ordinary mutation field task and finishes its task and payload work. */
    override suspend fun dispatchMutationField(
        publication: CoroutinePublicationOccurrence,
        cell: EngineResultCell
    ) {
        coroutineScope { publication.dispatch(this) }
        cell.awaitMutationPayloadCompletion()
    }

    fun dispatchMutationOrchestration(task: MutationOrchestrationTask<*>) {
        task.checkDispatch()
        requestScope.launch { task.run() }
    }

    fun dispatchFieldChecker(publication: CoroutinePublicationOccurrence) = publication.dispatch(requestScope)

    fun dispatchTypeChecker(publication: CoroutinePublicationOccurrence) = publication.dispatch(requestScope)
}
