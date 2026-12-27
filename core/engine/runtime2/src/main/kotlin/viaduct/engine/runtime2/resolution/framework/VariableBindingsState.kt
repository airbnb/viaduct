package viaduct.engine.runtime2.resolution.framework

import java.util.concurrent.ConcurrentHashMap
import viaduct.engine.runtime2.model.EngineInputData
import viaduct.engine.runtime2.model.Promise
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.VariableInstanceId

/** The monotonic variable bindings belonging to one resolution operation. */
class VariableBindingsState {
    private val variableBindings =
        ConcurrentHashMap<VariableInstanceId, Promise<VariableBinding>>()

    /** Whether [variableId] has a completed variable binding, including one whose value is null. */
    fun isBound(variableId: VariableInstanceId): Boolean = variableBindings[variableId]?.isCompleted == true

    /** Declares one incomplete variable binding. */
    fun declareBinding(variableId: VariableInstanceId) {
        write(variableId, Promise.ofDeferred())
    }

    /** Installs one already-completed variable binding. */
    fun bindVariable(
        variableId: VariableInstanceId,
        variableBinding: VariableBinding,
    ) {
        write(variableId, Promise.of(variableBinding))
    }

    fun bindVariable(
        variableId: VariableInstanceId,
        value: EngineInputData?,
    ) = bindVariable(variableId, VariableBinding.of(value))

    /** Atomically completes one declared variable binding and reports whether this call won. */
    fun completeBinding(
        variableId: VariableInstanceId,
        variableBinding: VariableBinding,
    ): Boolean = variableBindingPromise(variableId).complete(variableBinding)

    fun completeBinding(
        variableId: VariableInstanceId,
        value: EngineInputData?,
    ) = completeBinding(variableId, VariableBinding.of(value))

    /** Reads one completed variable binding without suspending. */
    fun getBinding(variableId: VariableInstanceId): VariableBinding = variableBindingPromise(variableId).get()

    /** Awaits one declared variable binding. */
    suspend fun fetchBinding(variableId: VariableInstanceId): VariableBinding = variableBindingPromise(variableId).await()

    private fun write(
        variableId: VariableInstanceId,
        variableBinding: Promise<VariableBinding>,
    ) {
        check(variableBindings.putIfAbsent(variableId, variableBinding) == null) {
            "$variableId already written"
        }
    }

    private fun variableBindingPromise(variableId: VariableInstanceId): Promise<VariableBinding> = checkNotNull(variableBindings[variableId]) { "$variableId not found" }
}
