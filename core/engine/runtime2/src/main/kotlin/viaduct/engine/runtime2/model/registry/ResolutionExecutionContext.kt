package viaduct.engine.runtime2.model.registry

import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.MutationSelectionForest
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.SelectionForest

data class InteropAncestor(
    val path: List<PathComponent>,
    val arguments: Arguments.Resolved,
    val demand: SelectionForest,
    /** Reserved for Airbnb internal API compatibility; unrelated resolver code must ignore this value. */
    val additionalContextForResolver: Any? = null,
) {
    var occurrenceIdentity: Any? = null
        private set

    constructor(
        path: List<PathComponent>,
        arguments: Arguments.Resolved,
        demand: SelectionForest,
        additionalContextForResolver: Any?,
        occurrenceIdentity: Any,
    ) : this(path, arguments, demand, additionalContextForResolver) {
        this.occurrenceIdentity = occurrenceIdentity
    }
}

/**
 * One Resolution execution scope: the primary execution, or one nested ctx.query()/ctx.mutation() or checker query.
 * Reference-target Query fragments run in their caller's scope. Compared by reference.
 */
interface ExecutionScope {
    /** True when this scope, or a scope enclosing it, is rooted at Mutation. */
    val inOrderedMutation: Boolean

    /** Runs when all execution work owned by this scope has finished, including on cancellation. */
    fun invokeOnCompletion(action: () -> Unit)
}

/** Execution capabilities available to one resolver invocation. */
interface ResolutionExecutionContext {
    /** Stable identity of the last interop ancestor, when available without reconstructing the ancestry. */
    val interopParentOccurrence: Any?
        get() = null

    /** Reconstructs integration metadata without retaining GraphQL execution steps. */
    suspend fun interopAncestors(): List<InteropAncestor> = emptyList()

    /**
     * Resolvers that produced the object this invocation runs on and its enclosing objects, nearest first.
     * Each is a type and field name, or a node type and null. Says nothing about which resolvers demanded the field.
     */
    val producingResolvers: Sequence<Pair<String, String?>>
        get() = emptySequence()

    /** Request-owned Engine API context, when execution was entered through an engine adapter. */
    val engineExecutionContext: EngineExecutionContext?
        get() = null

    /** The execution scope this invocation belongs to, or null when it runs outside a Resolution execution. */
    val executionScope: ExecutionScope?
        get() = null

    /** Resolves a response-key-preserving selection set from the Query root. */
    suspend fun resolveSelectionSet(selections: MaterializeSelectionForest): EngineObjectData.Sync

    /** Resolves an ordered Mutation selection and returns its response-keyed projection. */
    suspend fun resolveMutationSelectionSet(
        selections: MaterializeSelectionForest,
        mutations: MutationSelectionForest,
    ): EngineObjectData.Sync =
        throw UnsupportedOperationException(
            "Mutation selection execution is not available in this resolver application",
        )

    /** Context for semantic applications whose resolver does not use execution capabilities. */
    object Unsupported : ResolutionExecutionContext {
        override suspend fun resolveSelectionSet(selections: MaterializeSelectionForest): EngineObjectData.Sync =
            throw UnsupportedOperationException(
                "Selection execution is not available in this resolver application",
            )
    }
}
