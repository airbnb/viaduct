package example.independent

import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.FieldEntryConfig
import viaduct.bootstrap.NodeEntryConfig
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.ResolverType
import viaduct.engine.api.instrumentation.resolver.ResolverInstrumentationContext
import viaduct.engine.api.spi.ExecutorFactory
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.service.api.spi.CodeInjector

class GreetingExecutorFactory(
    private val injector: CodeInjector,
    @Suppress("UNUSED_PARAMETER") manifest: ExecutionRegistryConfigFile,
) : ExecutorFactory {
    override fun createFieldResolverExecutor(
        configData: FieldEntryConfig,
        schema: EngineSchema
    ): FieldResolverExecutor = GreetingExecutor(configData, injector.getProvider(GreetingResolver::class.java)::get)

    override fun createNodeResolverExecutor(
        configData: NodeEntryConfig,
        schema: EngineSchema
    ): NodeResolverExecutor = error("The greeting API only supports field resolvers")
}

class GreetingResolver {
    fun greet(
        prefix: String,
        name: String?
    ): String = "$prefix ${name ?: "world"}!"
}

private class GreetingExecutor(config: FieldEntryConfig, private val resolver: () -> GreetingResolver) : FieldResolverExecutor {
    private val prefix = config.tenantAPIData.getValue("prefix") as String
    override val objectSelectionSet = null
    override val querySelectionSet = null
    override val isSelective = config.isSelective
    override val isBatching = config.isBatching
    override val resolverId = "${config.typeName}.${config.fieldName}"
    override val metadata = ResolverMetadata.of("independent", config.attribution, ResolverType.FIELD)

    override suspend fun batchResolve(
        selectors: List<FieldResolverExecutor.Selector>,
        context: EngineExecutionContext,
        instrumentationContext: ResolverInstrumentationContext?,
    ): Map<FieldResolverExecutor.Selector, Result<Any?>> {
        val selector = selectors.single()
        return mapOf(selector to Result.success(resolver().greet(prefix, selector.arguments["name"] as String?)))
    }
}
