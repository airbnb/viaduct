package viaduct.engine.runtime2.resolution.framework

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import viaduct.engine.runtime2.model.EngineResultCell

/** A resolution task retains the task that created it; execution roots have no creator. */
interface ResolutionTask {
    val creator: ResolutionTask?
}

/**
 * Prepared orchestration task for one object OER and its paired shared Query OER. It is created
 * from closed demand and holds the state needed by descendants; passive
 * resolution materializes [objectOER] before handing the paired task to
 * [SharedTaskDispatcher.dispatchOrchestration]. The task supplies its owning context through
 * [operation]; it is not itself an operation context.
 */
interface SharedOrchestrationTask<out O : SharedOperationContext<*>> : ResolutionTask {
    /** The owning operation, retaining its resolver-specific type. */
    val operation: O

    /** The containing OER, including its source and closed construction demand. */
    val objectOER: SharedOERContext

    /** The Query OER paired with this orchestration; its closed demand may be empty. */
    val queryOER: SharedOERContext
}

/**
 * One field or list-element publication, with its operation, containing object, and destination cell.
 * Also supplies the owning operation contract, implemented by delegation to [operation].
 */
interface SharedFieldPublicationOccurrence<
    out O : SharedOperationContext<D>,
    out D : SharedTaskDispatcher<Nothing, Nothing, Nothing>,
> : SharedOperationContext<D> {
    /** The owning operation; implementations may specialize its type for their resolver. */
    val operation: O
    val creator: ResolutionTask?
    val oerOccurrence: OEROccurrence
    val publicationCell: EngineResultCell
}

/**
 * Schedules the resolver task kinds. Implementations own coroutine launch or queue ordering; task contexts retain the inputs needed by the corresponding task bodies.
 * [O] preserves the concrete orchestration-task type, [F] the field-publication occurrence type,
 * and [M] the prepared mutation-field type.
 */
interface SharedTaskDispatcher<in O : SharedOrchestrationTask<*>, in F, in M> {
    /** Dispatches prepared object work after its passive fields have been resolved. */
    fun dispatchOrchestration(task: O)

    /** Dispatches field work according to this resolver's dependency-ordering policy. */
    fun dispatchFieldResolver(publication: F)

    /** Dispatches a prepared mutation field and waits for its task and complete payload. */
    suspend fun dispatchMutationField(
        publication: M,
        cell: EngineResultCell,
    )

    /**
     * The only entry into tenant code. The block runs in a child scope of the calling engine task, so tenant code
     * that cancels its own job fails as an ordinary exception in a task that is still active to publish it.
     */
    suspend fun <T> runTenantCode(block: suspend () -> T): T =
        coroutineScope {
            ensureActive()
            block()
        }
}
