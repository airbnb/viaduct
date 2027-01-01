package viaduct.engine.runtime2.execution

import java.util.concurrent.ConcurrentHashMap
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.engine.runtime.DispatcherExecutionContext
import viaduct.engine.runtime.NodeDataLoader
import viaduct.engine.runtime.SelectiveNodeReuse
import viaduct.engine.runtime2.model.registry.ExecutionScope
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext

/** Dispatcher context that chooses node loaders per resolver invocation. */
internal interface Runtime2NodeLoaderContext : DispatcherExecutionContext {
    /** Shared by every execution of one request, or null when the caller does not track nesting. */
    val outermostRequestJob: OutermostRequestJob? get() = null

    /** Shared by every execution of one request, or null when the caller does not pass its request context. */
    val sharedDispatcher: SharedRequestDispatcher? get() = null

    /** The loader for [resolver] in [invocation]'s execution scope; an immediate loader when its lookups are not shared. */
    fun nodeDataLoader(
        resolver: NodeResolverExecutor,
        invocation: ResolutionExecutionContext,
    ): NodeDataLoader

    /** Whether node lookups in [invocation]'s execution scope share loaders. */
    fun sharesNodeLookups(
        isBatching: Boolean,
        metadata: ResolverMetadata,
        invocation: ResolutionExecutionContext,
    ): Boolean

    /** Drops shared node loaders after a nested mutation finishes, including on failure. */
    fun discardNodeLoaders()
}

/** Shared node loaders of one GraphQL execution, one set per [ExecutionScope]. */
internal class Runtime2NodeLoaders {
    private val loaders = ConcurrentHashMap<ExecutionScope, ConcurrentHashMap<NodeResolverExecutor, NodeDataLoader>>()

    internal val retainedScopeCount: Int get() = loaders.size

    /** The shared loader for [invocation], or null when its node lookups dispatch immediately. */
    fun loaderFor(
        resolver: NodeResolverExecutor,
        invocation: ResolutionExecutionContext,
    ): NodeDataLoader? {
        val scope = sharingScope(resolver.isBatching, resolver.metadata, invocation) ?: return null
        val scopeLoaders = loaders[scope] ?: createScopeLoaders(scope)
        // Kept results could predate a write, so a loader under an ordered mutation batches without keeping them.
        return scopeLoaders.computeIfAbsent(resolver) { NodeDataLoader(it, SelectiveNodeReuse.EXACT, cachingEnabled = !scope.inOrderedMutation) }
    }

    fun shares(
        isBatching: Boolean,
        metadata: ResolverMetadata,
        invocation: ResolutionExecutionContext
    ): Boolean = sharingScope(isBatching, metadata, invocation) != null

    private fun sharingScope(
        isBatching: Boolean,
        metadata: ResolverMetadata,
        invocation: ResolutionExecutionContext,
    ): ExecutionScope? {
        // Remote node callbacks use one invocation context per RPC.
        if (!isBatching || metadata.isRemote) return null
        return invocation.executionScope
    }

    private fun createScopeLoaders(scope: ExecutionScope): ConcurrentHashMap<NodeResolverExecutor, NodeDataLoader> {
        val scopeLoaders = ConcurrentHashMap<NodeResolverExecutor, NodeDataLoader>()
        return loaders.putIfAbsent(scope, scopeLoaders) ?: scopeLoaders.also {
            scope.invokeOnCompletion { loaders.remove(scope) }
        }
    }

    /** Drops every loader so later lookups read what a finished mutation wrote. */
    fun discard() = loaders.clear()
}
