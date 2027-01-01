package example.application

import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.FieldEntryConfig
import viaduct.bootstrap.NodeEntryConfig
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.ResolverType
import viaduct.engine.api.instrumentation.resolver.ResolverInstrumentationContext
import viaduct.engine.api.spi.ExecutorFactory
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.service.api.spi.CodeInjector

@Suppress("UNUSED_PARAMETER")
class ApplicationExecutorFactory(injector: CodeInjector, manifest: ExecutionRegistryConfigFile) : ExecutorFactory {
    override fun createFieldResolverExecutor(
        configData: FieldEntryConfig,
        schema: EngineSchema
    ): FieldResolverExecutor =
        object : FieldResolverExecutor {
            override val objectSelectionSet = null
            override val querySelectionSet = null
            override val isSelective = false
            override val isBatching = false
            override val resolverId = "${configData.typeName}.${configData.fieldName}"
            override val metadata = ResolverMetadata.of("application-fixture", configData.attribution, ResolverType.FIELD)

            override suspend fun batchResolve(
                selectors: List<FieldResolverExecutor.Selector>,
                context: EngineExecutionContext,
                instrumentationContext: ResolverInstrumentationContext?,
            ): Map<FieldResolverExecutor.Selector, Result<Any?>> =
                mapOf(
                    selectors.single() to Result.success(
                        ResolvedEngineObjectData(
                            requireNotNull(schema.schema.getObjectType(configData.tenantAPIData.getValue("typeName") as String)),
                            mapOf("value" to configData.tenantAPIData.getValue("value")),
                        )
                    )
                )
        }

    override fun createNodeResolverExecutor(
        configData: NodeEntryConfig,
        schema: EngineSchema
    ): NodeResolverExecutor = error("The application fixture contributes field resolvers")
}
