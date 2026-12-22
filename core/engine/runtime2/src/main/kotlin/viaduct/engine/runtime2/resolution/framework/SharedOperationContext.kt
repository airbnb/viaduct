package viaduct.engine.runtime2.resolution.framework

import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.runtime2.model.DuplicateValueClaim
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.EngineResultCell
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.claimReport
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.errors.FrameworkException
import viaduct.errors.isJvmSignal
import viaduct.utils.slf4j.logger

/**
 * Structurally immutable configuration and state references for one semantic operation.
 * More specific contexts implement this contract by delegating to their owning operation.
 * [D] preserves the dispatcher type. Nothing terminates the recursive task/context bounds.
 */
interface SharedOperationContext<out D : SharedTaskDispatcher<Nothing, Nothing, Nothing>> {
    val world: Assumptions
    val variableBindings: VariableBindingsState
    val resolutionObserver: ResolutionObserver
    val engineExecutionContext: EngineExecutionContext?
    val dispatcher: D
    val missingFieldErrorsEnabled: Boolean get() = false
    val onError: ((List<PathComponent>, Throwable) -> Unit)? get() = null

    fun reportError(
        path: List<PathComponent>,
        cause: Throwable
    ) {
        try {
            onError?.invoke(path, cause)
        } catch (failure: Exception) {
            if (failure.isJvmSignal()) throw failure
            log.warn("Could not report resolution error", failure)
        }
    }

    fun reportUnpublishedException(
        path: List<PathComponent>,
        cause: Exception
    ) {
        reportError(path, FrameworkException(cause.message ?: "Cannot publish field value", cause))
    }

    fun errorResult(
        path: List<PathComponent>,
        error: EngineErrorData
    ): ErrorEngineResult {
        if (onError != null && error.claimReport()) {
            reportError(path, error.cause ?: IllegalStateException("Runtime2 field resolution failed"))
        }
        return ErrorEngineResult.of(error)
    }

    companion object {
        private val log by logger()

        /** Creates a standalone semantic operation without task-dispatch capability. */
        @JvmStatic
        fun create(
            world: Assumptions,
            variableBindings: VariableBindingsState = VariableBindingsState(),
            resolutionObserver: ResolutionObserver = ResolutionObserver.NOP,
            engineExecutionContext: EngineExecutionContext? = null,
            onError: ((List<PathComponent>, Throwable) -> Unit)? = null,
            missingFieldErrorsEnabled: Boolean = false,
        ): SharedOperationContext<Nothing> =
            object : SharedOperationContext<Nothing> {
                override val world = world
                override val variableBindings = variableBindings
                override val resolutionObserver = resolutionObserver
                override val engineExecutionContext = engineExecutionContext
                override val onError = onError
                override val missingFieldErrorsEnabled = missingFieldErrorsEnabled
                override val dispatcher: Nothing
                    get() = error("This operation does not dispatch resolver tasks")
            }

        /** Creates an operation with a concretely typed dispatcher and stable shared state references. */
        @JvmStatic
        fun <D : SharedTaskDispatcher<Nothing, Nothing, Nothing>> create(
            world: Assumptions,
            dispatcher: D,
            variableBindings: VariableBindingsState = VariableBindingsState(),
            resolutionObserver: ResolutionObserver = ResolutionObserver.NOP,
            engineExecutionContext: EngineExecutionContext? = null,
            onError: ((List<PathComponent>, Throwable) -> Unit)? = null,
            missingFieldErrorsEnabled: Boolean = false,
        ): SharedOperationContext<D> =
            object : SharedOperationContext<D> {
                override val world = world
                override val variableBindings = variableBindings
                override val resolutionObserver = resolutionObserver
                override val engineExecutionContext = engineExecutionContext
                override val onError = onError
                override val missingFieldErrorsEnabled = missingFieldErrorsEnabled
                override val dispatcher = dispatcher
            }
    }
}

internal inline fun <T> SharedOperationContext<*>.tryPublication(
    path: List<PathComponent>,
    publish: () -> T
): T? =
    try {
        publish()
    } catch (duplicate: DuplicateValueClaim) {
        reportUnpublishedException(path, duplicate)
        null
    }

internal fun SharedOperationContext<*>.completeValue(
    cell: EngineResultCell,
    path: List<PathComponent>,
    value: EngineResult?
) {
    if (!cell.value.complete(value)) reportUnpublishedException(path, IllegalStateException("Field value was completed twice"))
}
