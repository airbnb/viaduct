@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import graphql.ExecutionResult
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Provider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import viaduct.dataloader.BatchLoaderEnvironment
import viaduct.dataloader.DataLoader
import viaduct.dataloader.DataLoaderInstrumentation
import viaduct.engine.airbnb.EngineGraphQLJavaCompat
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockCheckerExecutorFactory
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

    @ParameterizedTest(name = "immediate dispatch {0}, load started one execution deeper {1}")
    @CsvSource("false, false", "true, false", "false, true", "true, true")
    fun `a nested execution can use a shared load after the nested execution that started it completes`(
        immediateDispatch: Boolean,
        startsDeeper: Boolean,
    ): Unit =
        runBlocking {
            val loader = SharedLoader(immediateDispatch)
            val denial = CompletableDeferred<Unit>()
            val sdl = "extend type Query { outer: String @resolver denied: String @resolver reader: String @resolver }"
            val module = EngineTestModule(sdl) {
                // The denial is final for a scalar, so the execution completes while the resolver is still loading.
                field("Query" to "denied") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            if (startsDeeper) executeWithRequestContext("{ reader }").getData<Map<String, Any?>>()["reader"] else loader.load("key")
                        }
                    }
                    checker {
                        fn { _, _ ->
                            denial.await()
                            throw SecurityException("denied")
                        }
                    }
                }
                field("Query" to "reader") {
                    resolver { fn { _, _, _, _, _ -> loader.load("key") } }
                }
                field("Query" to "outer") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            coroutineScope {
                                // Unconfined makes the race between result instrumentation and lifetime cleanup deterministic.
                                val starter = async(Dispatchers.Unconfined) { executeWithRequestContext("{ denied }") }
                                loader.loadStarted.await()
                                val reader = async { executeWithRequestContext("{ reader }") }
                                loader.secondCallerJoined.await()

                                denial.complete(Unit)
                                assertEquals(listOf("denied"), starter.await().errors.map { it.path.single() })
                                // A wrong cancellation reaches the load asynchronously, so give it time to arrive.
                                assertNull(withTimeoutOrNull(200) { loader.cancelled.await() }, "The shared load was cancelled")
                                loader.release.complete(Unit)

                                val result = reader.await()
                                assertEquals(emptyList(), result.errors)
                                result.getData<Map<String, Any?>>().getValue("reader")
                            }
                        }
                    }
                }
            }

            val result = withTimeout(TIMEOUT_MILLIS) { module.executeOutermost(sdl, "{ outer }") }

            assertEquals(emptyList(), result.errors)
            assertEquals(mapOf("outer" to "loaded key"), result.getData<Map<String, Any?>>())
        }

    @Test
    fun `work a nested execution leaves behind is cancelled when the enclosing request completes`(): Unit =
        runBlocking {
            val resolverStarted = CompletableDeferred<Unit>()
            val resolverCancelled = CompletableDeferred<Unit>()
            val sdl = "extend type Query { outer: String @resolver denied: String @resolver }"
            val module = EngineTestModule(sdl) {
                field("Query" to "denied") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            resolverStarted.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                resolverCancelled.complete(Unit)
                            }
                        }
                    }
                    checker {
                        fn { _, _ ->
                            resolverStarted.await()
                            throw SecurityException("denied")
                        }
                    }
                }
                field("Query" to "outer") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            executeWithRequestContext("{ denied }")
                            "done"
                        }
                    }
                }
            }

            val result = withTimeout(TIMEOUT_MILLIS) { module.executeOutermost(sdl, "{ outer }") }

            assertEquals(mapOf("outer" to "done"), result.getData<Map<String, Any?>>())
            withTimeout(TIMEOUT_MILLIS) { resolverCancelled.await() }
        }

    /** The host's context for the whole request, which Classic fragment loading passes on to nested executions. */
    private lateinit var requestContext: EngineExecutionContext

    private suspend fun EngineTestModule.executeOutermost(
        sdl: String,
        query: String
    ): ExecutionResult {
        val viaduct = StandardViaduct.Builder()
            .withTenantModuleInjectorFactory(MockExecutorCodeInjector(mockExecutorRegistry))
            .withExecutorRegistryConfigSources(listOf(toModuleConfigSource()))
            .withCheckerExecutorFactory(MockCheckerExecutorFactory(checkerExecutors))
            .withSchemaConfiguration(SchemaConfiguration.fromSdl(sdl))
            .withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
            }).build()
        requestContext = viaduct.createEngineExecutionContext(SchemaId.Base, null)
        return DefaultCoroutineInterop.enterThreadLocalCoroutineContext(currentCoroutineContext()) { executeWithRequestContext(query) }.await()
    }

    private suspend fun executeWithRequestContext(query: String): ExecutionResult =
        (requestContext.engine as EngineGraphQLJavaCompat).getGraphQL().executeAsync(
            graphql.ExecutionInput.newExecutionInput().query(query).localContext(CompositeLocalContext.withContexts(requestContext)).build(),
        ).await()

    /** A loader that several executions of one request share, like a request-scoped Classic loader. */
    private class SharedLoader(private val immediateDispatch: Boolean) : DataLoader<String, String, String>() {
        val loadStarted = CompletableDeferred<Unit>()
        val secondCallerJoined = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        private val waitingCallers = AtomicInteger()

        override fun shouldUseImmediateDispatch() = immediateDispatch

        override val dataLoaderInstrumentationProvider = Provider<DataLoaderInstrumentation> {
            object : DataLoaderInstrumentation {
                override fun <K> beginLoad(
                    key: K,
                    keyContext: Any?,
                    batchState: DataLoaderInstrumentation.BatchState,
                ): DataLoaderInstrumentation.OnCompleteLoad {
                    // An immediate load runs before its own caller gets here; a batched one runs after.
                    if (waitingCallers.incrementAndGet() == (if (immediateDispatch) 1 else 2)) secondCallerJoined.complete(Unit)
                    return super.beginLoad(key, keyContext, batchState)
                }
            }
        }

        suspend fun load(key: String): String? = internalDataLoader.load(key)

        override suspend fun internalLoad(
            keys: Set<String>,
            environment: BatchLoaderEnvironment<String>,
        ): Map<String, String?> {
            loadStarted.complete(Unit)
            try {
                release.await()
            } catch (e: CancellationException) {
                cancelled.complete(Unit)
                throw e
            }
            return keys.associateWith { "loaded $it" }
        }
    }

    private companion object {
        const val TIMEOUT_MILLIS = 5_000L
    }
}
