@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import viaduct.engine.airbnb.EngineGraphQLJavaCompat
import viaduct.engine.api.Engine
import viaduct.engine.api.ResolveSelectionSetOptions
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockExecutorCodeInjector
import viaduct.engine.runtime.context.CompositeLocalContext
import viaduct.engine.runtime.execution.DefaultCoroutineInterop
import viaduct.service.api.ExecutionInput
import viaduct.service.api.ExecutionResult
import viaduct.service.api.SchemaId
import viaduct.service.api.Viaduct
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

    @Test
    fun `caller cancellation reaches nested mutations without cancelling another request`() =
        runBlocking {
            val viaduct = requestLifetimeViaduct()
            val cancelled = RequestControl("cancelled", ResolveSelectionSetOptions.MUTATION)
            val survivor = RequestControl("survivor", ResolveSelectionSetOptions.MUTATION)
            val execution = async { viaduct.execute(input(cancelled), SchemaId.Base) }
            val survivingExecution = async { viaduct.execute(input(survivor), SchemaId.Base) }
            try {
                withTimeout(TIMEOUT_MILLIS) {
                    cancelled.nestedStarted.await()
                    survivor.nestedStarted.await()
                }
                execution.cancel(CancellationException("caller cancelled nested mutation"))
                withTimeout(TIMEOUT_MILLIS) {
                    cancelled.nestedCancelled.await()
                    cancelled.outerCancelled.await()
                    execution.join()
                }
                assertFalse(survivor.nestedCancelled.isCompleted)
                assertFalse(survivingExecution.isCompleted)
                survivor.allowNestedResult.complete(Unit)
                val result = withTimeout(TIMEOUT_MILLIS) { survivingExecution.await() }
                assertEquals(emptyList(), result.errors)
                assertEquals(mapOf("outer" to "survivor"), result.getData())
                assertTrue(execution.isCancelled)
            } finally {
                execution.cancel()
                survivingExecution.cancel()
            }
        }

    @Test
    fun `caller cancellation interrupts mutations while response completion waits`() =
        runBlocking {
            val viaduct = requestLifetimeViaduct()
            val control = RequestControl("mutation")
            val execution = async {
                viaduct.execute(
                    ExecutionInput.create(operationText = "mutation { failed later }", requestContext = control),
                    SchemaId.Base,
                )
            }
            try {
                withTimeout(TIMEOUT_MILLIS) { control.nestedStarted.await() }
                assertFalse(execution.isCompleted)
                execution.cancel(CancellationException("caller cancelled"))
                withTimeout(TIMEOUT_MILLIS) {
                    control.nestedCancelled.await()
                    execution.join()
                }
                assertTrue(execution.isCancelled)
                assertFalse(control.allowNestedResult.isCompleted)
            } finally {
                execution.cancel()
            }
        }

    @Test
    fun `executeAsync cancellation reaches nested resolution and is isolated by request`() =
        runBlocking {
            val viaduct = requestLifetimeViaduct()
            val cancelled = RequestControl("cancelled")
            val survivor = RequestControl("survivor")
            val executor = Executors.newFixedThreadPool(2)
            try {
                val cancelledFuture = viaduct.executeAsync(input(cancelled), SchemaId.Base, executor)
                val survivorFuture = viaduct.executeAsync(input(survivor), SchemaId.Base, executor)
                withTimeout(TIMEOUT_MILLIS) {
                    cancelled.nestedStarted.await()
                    survivor.nestedStarted.await()
                }

                assertTrue(cancelledFuture.cancel(true))
                withTimeout(TIMEOUT_MILLIS) {
                    cancelled.nestedCancelled.await()
                    cancelled.outerCancelled.await()
                }

                assertFalse(survivor.nestedCancelled.isCompleted)
                assertFalse(survivorFuture.isDone)
                survivor.allowNestedResult.complete(Unit)

                val result = survivorFuture.get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                assertEquals(emptyList(), result.errors)
                assertEquals(mapOf("outer" to "survivor"), result.getData())
                assertTrue(cancelledFuture.isCancelled)
                assertFalse(cancelled.allowNestedResult.isCompleted)
            } finally {
                executor.shutdownNow()
            }
        }

    @Test
    fun `suspending execute cancellation reaches nested resolution`() =
        runBlocking {
            val viaduct = requestLifetimeViaduct()
            val cancelled = RequestControl("cancelled")
            val execution = async { viaduct.execute(input(cancelled), SchemaId.Base) }
            withTimeout(TIMEOUT_MILLIS) { cancelled.nestedStarted.await() }

            execution.cancel(CancellationException("caller cancelled"))
            withTimeout(TIMEOUT_MILLIS) {
                cancelled.nestedCancelled.await()
                cancelled.outerCancelled.await()
                execution.join()
            }

            assertTrue(execution.isCancelled)
            assertFalse(cancelled.allowNestedResult.isCompleted)
        }

    @Test
    fun `reactiveExecute collector cancellation before the initial result reaches nested resolution`() =
        runBlocking {
            val viaduct = requestLifetimeViaduct()
            val cancelled = RequestControl("cancelled")
            val survivor = RequestControl("survivor")
            val collection = launch { viaduct.reactiveExecute(input(cancelled), SchemaId.Base).collect {} }
            val survivingExecution = async { viaduct.reactiveExecute(input(survivor), SchemaId.Base).toList() }
            try {
                withTimeout(TIMEOUT_MILLIS) {
                    cancelled.nestedStarted.await()
                    survivor.nestedStarted.await()
                }

                collection.cancel(CancellationException("collector cancelled"))
                withTimeout(TIMEOUT_MILLIS) {
                    cancelled.nestedCancelled.await()
                    cancelled.outerCancelled.await()
                    collection.join()
                }

                assertTrue(collection.isCancelled)
                assertFalse(cancelled.allowNestedResult.isCompleted)
                assertFalse(survivor.nestedCancelled.isCompleted)
                survivor.allowNestedResult.complete(Unit)
                val result = withTimeout(TIMEOUT_MILLIS) { survivingExecution.await() }.single() as ExecutionResult.Standard
                assertEquals(emptyList(), result.errors)
                assertEquals(mapOf("outer" to "survivor"), result.getData())
            } finally {
                collection.cancel()
                survivingExecution.cancel()
            }
        }

    private fun requestLifetimeViaduct(): Viaduct {
        val suppliedModule =
            EngineTestModule(SCHEMA) {
                field("Mutation" to "failed") {
                    resolver { fn { _, _, _, _, _ -> error("mutation failed") } }
                }
                field("Mutation" to "later") {
                    resolver {
                        fn { _, _, _, _, context ->
                            val control = context.requestContext as RequestControl
                            control.nestedStarted.complete(Unit)
                            try {
                                control.allowNestedResult.await()
                                control.value
                            } catch (cancellation: CancellationException) {
                                control.nestedCancelled.complete(Unit)
                                throw cancellation
                            }
                        }
                    }
                }
                field("Query" to "outer") {
                    resolver {
                        fn { _, _, _, _, context ->
                            val control = context.requestContext as RequestControl
                            val (type, field) = when (control.nestedOptions.operationType) {
                                Engine.OperationType.QUERY -> "Query" to "nested"
                                Engine.OperationType.MUTATION -> "Mutation" to "later"
                            }
                            val selections =
                                context.engineSelectionSetFactory.engineSelectionSet(
                                    type,
                                    field,
                                    emptyMap(),
                                )
                            try {
                                val result =
                                    context.engine.resolveSelectionSet(
                                        requireNotNull(context.executionHandle),
                                        selections,
                                        control.nestedOptions,
                                    )
                                result.get(field)
                            } catch (cancellation: CancellationException) {
                                control.outerCancelled.complete(Unit)
                                throw cancellation
                            }
                        }
                    }
                }
                field("Query" to "nested") {
                    resolver {
                        fn { _, _, _, _, context ->
                            val control = context.requestContext as RequestControl
                            control.nestedStarted.complete(Unit)
                            try {
                                control.allowNestedResult.await()
                                control.value
                            } catch (cancellation: CancellationException) {
                                control.nestedCancelled.complete(Unit)
                                throw cancellation
                            }
                        }
                    }
                }
            }
        return StandardViaduct.Builder()
            .withTenantModuleInjectorFactory(
                MockExecutorCodeInjector(suppliedModule.mockExecutorRegistry),
            ).withExecutorRegistryConfigSources(listOf(suppliedModule.toModuleConfigSource()))
            .withSchemaConfiguration(SchemaConfiguration.fromSdl(SCHEMA))
            .withFlagManager(
                object : FlagManager {
                    override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
                },
            ).build()
    }

    private fun input(control: RequestControl): ExecutionInput =
        ExecutionInput.create(
            operationText = "{ outer }",
            requestContext = control,
        )

    private class RequestControl(
        val value: String,
        val nestedOptions: ResolveSelectionSetOptions = ResolveSelectionSetOptions.DEFAULT,
    ) {
        val nestedStarted = CompletableDeferred<Unit>()
        val allowNestedResult = CompletableDeferred<Unit>()
        val nestedCancelled = CompletableDeferred<Unit>()
        val outerCancelled = CompletableDeferred<Unit>()
    }

    private companion object {
        const val TIMEOUT_MILLIS = 5_000L
        val SCHEMA =
            """
            extend type Query {
                outer: String @resolver
                nested: String @resolver
            }
            extend type Mutation {
                failed: Int! @resolver
                later: String! @resolver
            }
            """.trimIndent()
    }
}
