@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import viaduct.engine.airbnb.EngineGraphQLJavaCompat
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockExecutorCodeInjector
import viaduct.engine.runtime.context.CompositeLocalContext
import viaduct.engine.runtime.execution.DefaultCoroutineInterop
import viaduct.service.api.ExecutionInput
import viaduct.service.api.SchemaId
import viaduct.service.api.spi.FlagManager
import viaduct.service.runtime.SchemaConfiguration
import viaduct.service.runtime.StandardViaduct

class Engine2RequestLifetimeTest {
    @Test
    fun `each invocation exposes its fragments and coerced variable defaults`(): Unit =
        runBlocking {
            val sdl = "extend type Query { scopeEcho(value: Int): String @resolver }"
            val module = EngineTestModule(sdl) {
                field("Query" to "scopeEcho") {
                    resolver {
                        fn { _, _, _, _, context ->
                            val scope = context.fieldScope
                            "${scope.variables.getValue("value")}:${scope.fragments.keys.single()}"
                        }
                    }
                }
            }
            val viaduct = StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(MockExecutorCodeInjector(module.mockExecutorRegistry))
                .withExecutorRegistryConfigSources(listOf(module.toModuleConfigSource()))
                .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withFlagManager(object : FlagManager {
                    override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                }).build()
            val results = listOf("First" to emptyMap<String, Any?>(), "Second" to mapOf("value" to 9)).map { (fragment, variables) ->
                async {
                    viaduct.execute(
                        ExecutionInput.create(
                            operationText = "query Scope(\$value: Int = 7) { ...$fragment } fragment $fragment on Query { scopeEcho(value: \$value) }",
                            variables = variables,
                        ),
                        SchemaId.Base,
                    )
                }
            }.awaitAll()

            results.forEach { assertEquals(emptyList(), it.errors) }
            assertEquals(mapOf("scopeEcho" to "7:First"), results[0].getData())
            assertEquals(mapOf("scopeEcho" to "9:Second"), results[1].getData())
        }

    @Test
    fun `concurrent invocations sharing request state retain distinct fragment metadata`(): Unit =
        runBlocking {
            val requestContext = Any()
            val started = AtomicInteger()
            val bothStarted = CompletableDeferred<Unit>()
            val sdl = "extend type Query { scopeEcho(value: Int): String @resolver }"
            val module = EngineTestModule(sdl) {
                field("Query" to "scopeEcho") {
                    resolver {
                        fn { _, _, _, _, context ->
                            assertSame(requestContext, context.requestContext)
                            if (started.incrementAndGet() == 2) bothStarted.complete(Unit)
                            withTimeout(TIMEOUT_MILLIS) { bothStarted.await() }
                            val scope = context.fieldScope
                            "${scope.variables.getValue("value")}:${scope.fragments.keys.single()}"
                        }
                    }
                }
            }
            val viaduct = StandardViaduct.Builder()
                .withTenantModuleInjectorFactory(MockExecutorCodeInjector(module.mockExecutorRegistry))
                .withExecutorRegistryConfigSources(listOf(module.toModuleConfigSource()))
                .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
                .withFlagManager(object : FlagManager {
                    override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                }).build()
            val shared = viaduct.createEngineExecutionContext(SchemaId.Base, requestContext)
            val localContext = CompositeLocalContext.withContexts(shared)
            val graphQL = (shared.engine as EngineGraphQLJavaCompat).getGraphQL()
            val results = withTimeout(TIMEOUT_MILLIS) {
                listOf("First" to emptyMap<String, Any?>(), "Second" to mapOf("value" to 9)).map { (fragment, variables) ->
                    async {
                        DefaultCoroutineInterop.enterThreadLocalCoroutineContext(coroutineContext) {
                            graphQL.executeAsync(
                                graphql.ExecutionInput.newExecutionInput()
                                    .query("query Scope(\$value: Int = 7) { ...$fragment } fragment $fragment on Query { scopeEcho(value: \$value) }")
                                    .variables(variables)
                                    .localContext(localContext)
                                    .build(),
                            ).await()
                        }.await()
                    }
                }.awaitAll()
            }

            results.forEach { assertEquals(emptyList(), it.errors) }
            assertEquals(mapOf("scopeEcho" to "7:First"), results[0].getData())
            assertEquals(mapOf("scopeEcho" to "9:Second"), results[1].getData())
            assertTrue(shared.fieldScope.fragments.isEmpty())
            assertTrue(shared.fieldScope.variables.isEmpty())
        }

    private companion object {
        const val TIMEOUT_MILLIS = 5_000L
    }
}
