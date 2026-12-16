package viaduct.engine.runtime

import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.instrumentation.resolver.ResolverInstrumentationContext
import viaduct.engine.api.spi.FieldResolverExecutor

/**
 * Loads the result of a field resolver for one [FieldResolverExecutor.Selector].
 *
 * Resolver dispatchers depend only on this interface, not on [viaduct.dataloader.DataLoader]
 * or its cache-key type, so an engine can return loaders that batch or cache differently.
 * [FieldDataLoader] is the default implementation.
 */
interface FieldLoader {
    suspend fun loadByKey(
        key: FieldResolverExecutor.Selector,
        context: EngineExecutionContext,
        instrumentationContext: ResolverInstrumentationContext?,
    ): Result<Any?>
}
