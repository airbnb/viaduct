package viaduct.engine.runtime

import graphql.language.Argument
import graphql.language.SelectionSet
import viaduct.apiannotations.ExcludeFromJacocoGeneratedReport
import viaduct.dataloader.BatchLoaderEnvironment
import viaduct.dataloader.CacheKeyFn
import viaduct.dataloader.CacheKeyMatchCandidateFn
import viaduct.dataloader.CacheKeyMatchFn
import viaduct.dataloader.DataLoader
import viaduct.dataloader.DataLoaderOptions
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.EngineSelection
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.fragment.Fragment
import viaduct.engine.api.instrumentation.resolver.ResolverInstrumentationContext
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.engine.runtime.select.covers

/** How a loader for a selective node resolver reuses one lookup for another. */
enum class SelectiveNodeReuse {
    /** A lookup is served by any earlier lookup whose selections cover it. */
    COVERING,

    /** A lookup is served only by one whose selections are equal, so callers pass selections with value equality. */
    EXACT,
}

/**
 * The engine's dispatch strategy decides whether to collect calls into batches or dispatch immediately.
 * Results are cached within this loader unless caching is disabled.
 */
class NodeDataLoader(
    private val resolver: NodeResolverExecutor,
    private val selectiveReuse: SelectiveNodeReuse,
    private val cachingEnabled: Boolean = true,
    private val dispatchStrategy: ResolverDispatchStrategy = RuntimeDispatchStrategy,
) : DataLoader<NodeResolverExecutor.Selector, Result<EngineObjectData>, NodeResolverExecutor.Selector>() {
    suspend fun loadByKey(
        key: NodeResolverExecutor.Selector,
        context: EngineExecutionContext,
        instrumentationContext: ResolverInstrumentationContext? = null,
    ): Result<EngineObjectData> {
        return internalDataLoader.load(key, ResolverInvocationContext(context, instrumentationContext)) ?: throw IllegalStateException("Received null NodeDataLoader value for node ID: ${key.id}")
    }

    override suspend fun internalLoad(
        keys: Set<NodeResolverExecutor.Selector>,
        environment: BatchLoaderEnvironment<NodeResolverExecutor.Selector>
    ): Map<NodeResolverExecutor.Selector, Result<EngineObjectData>?> {
        val invocation = invocationContextForBatchLoadFromKeys(keys, environment)
        return resolver.resolve(keys.toList(), invocation.executionContext, invocation.instrumentationContext)
    }

    override fun getDataLoaderOptions(): DataLoaderOptions = DataLoaderOptions(cachingEnabled = cachingEnabled)

    override fun shouldUseImmediateDispatch(): Boolean = dispatchStrategy.shouldDispatchImmediately(resolver)

    override val cacheKeyFn: CacheKeyFn<NodeResolverExecutor.Selector, NodeResolverExecutor.Selector> get() =
        if (resolver.isSelective) {
            { selector -> selector }
        } else {
            { selector -> NodeResolverExecutor.Selector(selector.id, NonSelectiveCacheMarker) }
        }

    override val cacheKeyMatchFn: CacheKeyMatchFn<NodeResolverExecutor.Selector>? get() =
        if (resolver.isSelective && selectiveReuse == SelectiveNodeReuse.COVERING) {
            { newKey, cachedKey -> cachedKey.covers(newKey) }
        } else {
            null
        }

    override val cacheKeyMatchCandidateFn: CacheKeyMatchCandidateFn<NodeResolverExecutor.Selector>? get() =
        if (resolver.isSelective && selectiveReuse == SelectiveNodeReuse.COVERING) {
            { selector -> selector.id }
        } else {
            null
        }
}

/**
 * Returns true if the selectors have the same node ID and the receiver's selection set covers [other]'s.
 */
internal fun NodeResolverExecutor.Selector.covers(other: NodeResolverExecutor.Selector): Boolean {
    if (other.id != this.id) return false
    return this.selections.covers(
        other.selections,
        implicitlyCoveredFields = setOf("__typename"),
        implicitlyCoveredTopLevelFields = setOf("id")
    )
}

/**
 * Sentinel used as the selections component of cache keys for non-selective resolvers, so that all
 * loads for the same ID produce an equal Selector and computeIfAbsent deduplicates them atomically.
 * No methods on this object are ever called — it exists only for Selector data-class equality.
 */
@ExcludeFromJacocoGeneratedReport
private object NonSelectiveCacheMarker : EngineSelectionSet {
    override val type: String get() = throw UnsupportedOperationException()

    override val schema: EngineSchema get() = throw UnsupportedOperationException()

    override fun selections(): List<EngineSelection> = throw UnsupportedOperationException()

    override fun traversableSelections(): List<EngineSelection> = throw UnsupportedOperationException()

    override fun toSelectionSet(): SelectionSet = throw UnsupportedOperationException()

    override fun addVariables(variables: Map<String, Any?>): EngineSelectionSet = throw UnsupportedOperationException()

    override fun toFragment(): Fragment = throw UnsupportedOperationException()

    override fun toNodelikeSelectionSet(
        nodeFieldName: String,
        arguments: List<Argument>
    ): EngineSelectionSet = throw UnsupportedOperationException()

    override fun printAsFieldSet(): String = throw UnsupportedOperationException()

    override fun containsField(
        type: String,
        field: String
    ): Boolean = throw UnsupportedOperationException()

    override fun containsSelection(
        type: String,
        selectionName: String
    ): Boolean = throw UnsupportedOperationException()

    override fun resolveSelection(
        type: String,
        selectionName: String
    ): EngineSelection = throw UnsupportedOperationException()

    override fun requestsType(type: String): Boolean = throw UnsupportedOperationException()

    override fun selectionSetForField(
        type: String,
        field: String
    ): EngineSelectionSet = throw UnsupportedOperationException()

    override fun selectionSetForSelection(
        type: String,
        selectionName: String
    ): EngineSelectionSet = throw UnsupportedOperationException()

    override fun selectionSetForType(type: String): EngineSelectionSet = throw UnsupportedOperationException()

    override fun isEmpty(): Boolean = throw UnsupportedOperationException()

    override fun isTransitivelyEmpty(): Boolean = throw UnsupportedOperationException()

    override fun argumentsOfSelection(
        type: String,
        selectionName: String
    ): Map<String, Any?>? = throw UnsupportedOperationException()
}
