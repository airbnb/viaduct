package viaduct.engine.runtime2.execution

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import viaduct.dataloader.NextTickDispatcher

/**
 * One [NextTickDispatcher] for all the GraphQL executions of a request, so that a loader they share flushes only when
 * none of them can run. It lives until its last execution ends: executions with one request context are not always
 * nested, so the one that opened it can end first.
 *
 * After an uncaught failure of a callback, every current and later execution of the request fails: a request-scoped
 * loader may still cache a key whose value will never arrive.
 */
// TODO(VIADUCT-1485): A resolver that blocks its thread on a nested load that needs a batch deadlocks: it counts as running,
//  so the shared dispatcher never flushes.
internal class SharedRequestDispatcher {
    private class Open(val owner: CompletableJob, val dispatcher: NextTickDispatcher) {
        val executions = mutableMapOf<Job, (Throwable) -> Unit>()
    }

    private val root = Job()
    private var current: Open? = null
    private var failure: Throwable? = null

    /**
     * Returns the request's dispatcher, held open until [execution] ends. [fail] ends the execution with an error, and
     * [create] makes a dispatcher owned by the given job.
     */
    @OptIn(InternalCoroutinesApi::class)
    fun join(
        execution: Job,
        fail: (Throwable) -> Unit,
        create: (Job) -> NextTickDispatcher,
    ): NextTickDispatcher {
        val joined = synchronized(this) {
            val open = current ?: Job(root).let { Open(it, create(it)) }.also { current = it }
            open.also { it.executions[execution] = fail }
        }
        execution.invokeOnCompletion(onCancelling = true) { leave(joined, execution) }
        synchronized(this) { failure }?.let(fail)
        return joined.dispatcher
    }

    /** Fails every current and later execution if [context] is that of a callback on a dispatcher of this request. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun failExecutions(
        context: CoroutineContext,
        failure: Throwable,
    ) {
        val executions = synchronized(this) {
            if (generateSequence(context[Job]) { it.parent }.none { it === root }) return
            if (this.failure == null) this.failure = failure
            current?.executions?.values?.toList()
        }
        executions?.forEach { it(failure) }
    }

    private fun leave(
        open: Open,
        execution: Job,
    ) {
        val isLast = synchronized(this) {
            open.executions.remove(execution)
            open.executions.isEmpty().also { if (it) current = null }
        }
        if (isLast) open.owner.cancel(requestCancellation("Last GraphQL execution of the request ended"))
    }

    companion object {
        /** System property, off by default and read when an engine is built. */
        const val SWITCH = "viaduct.engine.runtime2.shareDerivedDispatcher"
    }
}
