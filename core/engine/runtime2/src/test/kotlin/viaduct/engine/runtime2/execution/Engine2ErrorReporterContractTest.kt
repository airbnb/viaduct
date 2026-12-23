@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import graphql.ExecutionInput
import graphql.schema.GraphQLFieldDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import viaduct.engine.EngineConfiguration
import viaduct.engine.airbnb.EngineGraphQLJavaCompat
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.runtime.context.CompositeLocalContext
import viaduct.engine.runtime.execution.DefaultCoroutineInterop
import viaduct.engine.runtime.execution.SourceReportingContract
import viaduct.engine.runtime.execution.ViaductDataFetcherExceptionHandler
import viaduct.service.api.spi.ErrorReporter
import viaduct.service.api.spi.ResolverErrorBuilder

class Engine2ErrorReporterContractTest : SourceReportingContract, Engine2QueryExecutionContract {
    @Test
    fun `reports carry the engine request context when the GraphQL execution was given none`() {
        val engineRequestContext = Any()
        assertSame(engineRequestContext, reportedRequestContext(graphQLRequestContext = null, engineRequestContext))
    }

    @Test
    fun `source reports use the schema field and operation local context even for an alias`() {
        val reports = mutableListOf<ErrorReporter.Metadata>()
        val reporter = ErrorReporter { _, _, metadata -> reports.add(metadata) }
        val handler = object : ViaductDataFetcherExceptionHandler(reporter, ResolverErrorBuilder.NOOP) {
            override fun enrichResolutionMetadata(
                metadata: ErrorReporter.Metadata,
                fieldDefinition: GraphQLFieldDefinition?,
                localContext: CompositeLocalContext?,
            ): ErrorReporter.Metadata =
                metadata.copy(
                    componentName = fieldDefinition?.name,
                    isSuboperation = localContext?.get<String>() == "suboperation",
                )
        }
        val config = EngineConfiguration.featureTestDefault.copy(resolverErrorReporter = reporter, dataFetcherExceptionHandler = handler)
        EngineTestModule("extend type Query { broken: String @resolver }") {
            field("Query" to "broken") { resolver { fn { _, _, _, _, _ -> error("resolver failed") } } }
        }.runContractTest(engineConfig = config) {
            val input = ExecutionInput.newExecutionInput()
                .query("{ alias: broken }")
                .localContext(CompositeLocalContext.withContexts("suboperation"))
                .build()
            val graphQL = (engine as EngineGraphQLJavaCompat).getGraphQL()
            val result = runBlocking {
                DefaultCoroutineInterop.enterThreadLocalCoroutineContext(coroutineContext) {
                    graphQL.executeAsync(input).await()
                }.await()
            }
            assertEquals(listOf("alias"), result.errors.single().path)
        }
        assertEquals("broken", reports.single().componentName)
        assertEquals(true, reports.single().isSuboperation)
    }
}
