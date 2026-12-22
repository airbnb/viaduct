package viaduct.engine.api.spi

import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.instrumentation.resolver.ResolverInstrumentationContext

/**
 * Executes tenant-written node resolver function.
 */
interface NodeResolverExecutor {
    /**
     * The name of the Node type this resolves
     */
    val typeName: String

    /** Tenant-digestible metadata associated with this particular resolver */
    val metadata: ResolverMetadata

    /**
     * The input for a single node in the batch
     *
     * @param id: The serialized GlobalID of the Node being resolved
     * @param selections: The selections requested by the caller of this resolver
     */
    data class Selector(
        val id: String,
        val selections: EngineSelectionSet
    ) {
        // Avoid traversing selection trees; equality still distinguishes selections.
        override fun hashCode(): Int = id.hashCode()
    }

    val isBatching: Boolean

    /**
     * Whether this resolver is selective (varies its response based on the selection set).
     *
     * When `true`, the resolver may return different data based on what fields are requested,
     * and cache entries must match both ID and selection set.
     *
     * When `false` (default), the resolver always returns its full output selection set,
     * and cache entries only need to match the ID.
     */
    val isSelective: Boolean

    /**
     * Executes the tenant-written resolver function, and unwraps
     * the result into a map of `Result<EngineObjectData>`.
     *
     * Return one result per distinct selector and verify that each successful result supplies node data for that selector.
     * The engine checks returned objects for missing requested fields.
     *
     * The invocation waits for the subquery work it owns, including cleanup, before completing.
     * Cancelling the invocation cancels that work. Nested work scheduled in an engine-owned scope
     * follows that scope's lifetime. Recovering an ordinary subquery failure leaves the invocation
     * active. Interruption and fatal JVM failures propagate out of the invocation.
     *
     * @param context The batch execution context. Use `context.invocationContextFor(selector)`
     * for each selector's tenant context and nested execution; selectors may have different contexts.
     */
    suspend fun resolve(
        selectors: List<Selector>,
        context: EngineExecutionContext,
        instrumentationContext: ResolverInstrumentationContext? = null,
    ): Map<Selector, Result<EngineObjectData>>
}
