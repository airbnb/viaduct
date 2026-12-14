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
        return scopeLoaders.computeIfAbsent(resolver) { NodeDataLoader(it, SelectiveNodeReuse.EXACT) }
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
        // A shared loader keeps results, so a read inside an ordered mutation could miss an earlier write.
        return invocation.executionScope?.takeUnless { it.inOrderedMutation }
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
