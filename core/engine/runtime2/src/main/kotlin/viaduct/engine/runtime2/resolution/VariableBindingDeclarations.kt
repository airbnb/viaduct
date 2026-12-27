package viaduct.engine.runtime2.resolution

import java.util.concurrent.ConcurrentHashMap
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.Promise

/** Resolution readiness state for the variable binding domain of each object-result occurrence. */
internal class VariableBindingDeclarations {
    private val declarationsByObject =
        ConcurrentHashMap<ObjectEngineResult, Promise<Unit>>()

    suspend fun awaitVariableBindingsDeclared(target: ObjectEngineResult) {
        declarationsByObject
            .computeIfAbsent(target) { Promise.ofDeferred() }
            .await()
    }

    fun markVariableBindingsDeclared(target: ObjectEngineResult) {
        check(
            declarationsByObject
                .computeIfAbsent(target) { Promise.ofDeferred() }
                .complete(Unit),
        ) { "Resolution variable bindings were declared twice for one object occurrence" }
    }
}
