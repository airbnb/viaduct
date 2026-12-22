package viaduct.engine.runtime2.resolution

import java.util.concurrent.atomic.AtomicBoolean
import viaduct.apiannotations.InternalApi
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.resolution.framework.ResolutionTask
import viaduct.engine.runtime2.resolution.framework.ResolutionTaskState
import viaduct.engine.runtime2.resolution.framework.SharedOERContext
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.SharedOrchestrationTask

/**
 * Prepared object task with one-shot dispatch and synchronous publication preparation, dispatch, and freezing.
 * Supplies its concretely typed operation through [operation], separately from the task lifecycle.
 */
@InternalApi
abstract class CoroutineOrchestrationTaskBase<O : SharedOperationContext<*>>(
    final override val operation: O,
    final override val objectOER: SharedOERContext,
    queryOER: SharedOERContext =
        SharedOERContext.undemandedQuery(operation.world.schema.requireQueryTypeDef()),
    final override val creator: ResolutionTask? = null,
) : SharedOrchestrationTask<O> {
    final override val queryOER: SharedOERContext = queryOER

    private val dispatched = AtomicBoolean(false)

    /**
     * Whether [run] launched any coroutines, such as a field-resolver task, on behalf of the OER being orchestrated.
     *
     * Valid once [run] has returned or thrown, and not cleared when those coroutines finish. If [run] throws, `true`
     * means it had coroutines to launch, even if it failed before launching them. In production Resolution, this also
     * covers unconditional lists launched during passive descent, before [run].
     */
    internal abstract val hasActiveWork: Boolean

    /** Claims dispatch before validation or running the orchestration body. */
    internal fun checkDispatch() {
        if (!dispatched.compareAndSet(false, true)) {
            throw duplicateDispatchException()
        }
        validateDispatch()
    }

    protected open fun duplicateDispatchException(): RuntimeException =
        IllegalArgumentException(
            "Orchestration task at ${objectOER.occurrence.path} was dispatched twice",
        )

    /** Prepares and dispatches field work before sealing this object's field set. */
    internal fun run() {
        operation.resolutionObserver.onTaskExecution?.invoke(this, ResolutionTaskState.STARTED, null)
        try {
            prepareAndDispatchFieldWork()
            objectOER.occurrence.target.freeze()
            queryOER.occurrence.target.freeze()
        } catch (e: Exception) {
            operation.resolutionObserver.onTaskExecution?.invoke(this, ResolutionTaskState.FINISHED, e)
            throw e
        }
        operation.resolutionObserver.onTaskExecution?.invoke(this, ResolutionTaskState.FINISHED, null)
    }

    protected open fun validateDispatch() {}

    protected abstract fun prepareAndDispatchFieldWork()
}
