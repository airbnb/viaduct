@file:Suppress("DEPRECATION")

package viaduct.engine.runtime.execution

import graphql.GraphQL
import graphql.execution.DataFetcherExceptionHandler
import graphql.execution.DataFetcherExceptionHandlerParameters
import graphql.execution.DataFetcherExceptionHandlerResult
import graphql.execution.SimpleDataFetcherExceptionHandler
import graphql.execution.instrumentation.FieldFetchingInstrumentationContext
import graphql.execution.instrumentation.InstrumentationContext
import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.SimpleInstrumentationContext
import graphql.execution.instrumentation.parameters.InstrumentationExecutionStrategyParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters
import graphql.schema.DataFetcher
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLTypeUtil
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.ParentManagedValue
import viaduct.engine.api.instrumentation.ChainedModernGJInstrumentation
import viaduct.engine.api.instrumentation.ViaductModernGJInstrumentation
import viaduct.engine.api.instrumentation.transformDataFetcherResult
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.spi.CoroutineInterop
import viaduct.engine.runtime.DispatcherRegistry
import viaduct.engine.runtime.FieldResolverDispatcher
import viaduct.engine.runtime.LazyEngineObjectData
import viaduct.engine.runtime.ResolverVariableDefinitions
import viaduct.engine.runtime.execution.ExecutionTestHelpers.createExecutionInput
import viaduct.engine.runtime.execution.ExecutionTestHelpers.createSchema
import viaduct.engine.runtime.execution.ExecutionTestHelpers.createViaductGraphQL
import viaduct.engine.runtime.execution.ExecutionTestHelpers.executeQuery
import viaduct.engine.runtime.execution.ExecutionTestHelpers.runExecutionTest
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.mocks.MockFlagManager

class NestedCancellationReportTest {
    @ParameterizedTest
    @CsvSource("false, false, false", "false, false, true", "false, true, false", "false, true, true", "true, false, false", "true, false, true", "true, true, false", "true, true, true")
    fun `ready mat fields avoid a future for each selected field`(
        asyncParent: Boolean,
        parentManaged: Boolean,
        listParent: Boolean,
    ) {
        runExecutionTest {
            val scopedFutures = AtomicInteger()
            val interop = object : CoroutineInterop by DefaultCoroutineInterop {
                override fun <T> scopedFuture(block: suspend CoroutineScope.() -> T): CompletableFuture<T> {
                    scopedFutures.incrementAndGet()
                    return DefaultCoroutineInterop.scopedFuture(block)
                }
            }
            val dispatcher = mockk<FieldResolverDispatcher>(relaxed = true) {
                every { isSelective } returns true
                every { objectSelectionSet } returns null
                every { querySelectionSet } returns null
                every { hasRequiredSelectionSets } returns false
                every { variableDefinitions } returns ResolverVariableDefinitions.EMPTY
            }
            val rootField = if (listParent) "nodes" else "node"
            val registry = DispatcherRegistry.Impl(
                mapOf(("Query" to rootField) to dispatcher),
                emptyMap(),
                emptyMap(),
                emptyMap(),
            )
            val expectedNodes = (1..if (listParent) 50 else 1).map {
                mapOf("messages" to "value$it", "other" to "other$it", "third" to "third$it")
            }
            val expected: Any = if (listParent) expectedNodes else expectedNodes.single()
            val rootType = if (listParent) "[Node]" else "Node"
            val schema = createSchema(
                "type Query { $rootField: $rootType } type Node { messages: String, other: String, third: String }",
                mapOf(
                    "Query" to mapOf(
                        rootField to DataFetcher { env ->
                            val nodes = expectedNodes.map { createEngineObjectData(env.graphQLSchema.getObjectType("Node"), it) }
                            val source: Any = if (listParent) nodes else nodes.single()
                            val value: Any = if (parentManaged) ParentManagedValue(source) else source
                            if (asyncParent) {
                                scopedFuture {
                                    yield()
                                    value
                                }
                            } else {
                                value
                            }
                        }
                    )
                ),
            )
            val result = withTimeout(5_000) {
                createViaductGraphQL(schema, coroutineInterop = interop).executeAsync(
                    createExecutionInput(
                        schema,
                        "{ $rootField { messages other third } }",
                        dispatcherRegistry = registry,
                        flagManager = MockFlagManager.create(FlagManager.Flags.ENABLE_MAT_RESOLUTION),
                    ),
                ).await()
            }

            assertEquals(mapOf(rootField to expected), result.getData<Map<String, Any?>>())
            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(1, scopedFutures.get())
        }
    }

    private class RecordingHandler : DataFetcherExceptionHandler {
        val seen = CopyOnWriteArrayList<String>()

        override fun handleException(handlerParameters: DataFetcherExceptionHandlerParameters): CompletableFuture<DataFetcherExceptionHandlerResult> {
            seen += "${handlerParameters.path}: ${handlerParameters.exception}"
            return SimpleDataFetcherExceptionHandler().handleException(handlerParameters)
        }
    }

    private class RecordingFetchInstrumentation : ViaductModernGJInstrumentation {
        val failures = CopyOnWriteArrayList<String>()

        override fun beginFieldFetching(
            parameters: InstrumentationFieldFetchParameters,
            state: InstrumentationState?,
        ): FieldFetchingInstrumentationContext =
            object : FieldFetchingInstrumentationContext {
                override fun onDispatched() {}

                override fun onCompleted(
                    result: Any?,
                    t: Throwable?,
                ) {
                    if (t != null) failures += "${parameters.executionStepInfo.path}: $t"
                }
            }
    }

    private class Reports(val handled: List<String>, val instrumented: List<String>)

    private class PendingLazyData(
        override val type: GraphQLObjectType,
        private val pending: Deferred<Unit>,
    ) : LazyEngineObjectData {
        override suspend fun fetch(selection: String): Any? = error("unresolved")

        override suspend fun fetchOrNull(selection: String): Any? = null

        override suspend fun fetchSelections(): Iterable<String> = emptyList()

        override suspend fun resolveData(
            selections: EngineSelectionSet,
            context: EngineExecutionContext,
        ): EngineObjectData? {
            pending.await()
            return null
        }
    }

    private fun graphQL(
        schema: EngineSchema,
        handler: DataFetcherExceptionHandler,
        instrumentation: ViaductModernGJInstrumentation = RecordingFetchInstrumentation(),
    ): GraphQL {
        @Suppress("DEPRECATION")
        val factory = ViaductExecutionStrategy.Factory.Impl(
            dataFetcherExceptionHandler = handler,
            executionParametersFactory = ExecutionParameters.Factory(QueryPlanFactory.Default),
            accessCheckRunner = AccessCheckRunner(DefaultCoroutineInterop),
            coroutineInterop = DefaultCoroutineInterop,
            airbnbBypassPolicyCheckDuringCompletion = false,
        )
        return GraphQL.newGraphQL(schema.schema)
            .queryExecutionStrategy(factory.create(isSerial = false))
            .instrumentation(ChainedModernGJInstrumentation(listOf(instrumentation)))
            .build()
    }

    /** Mirrors a component prefetch: the caller starts a nested query, then cancels it once it is not needed. */
    private enum class Parent { EAGER, LAZY, FINISHED_COROUTINE }

    private fun reportsAfterCancellingNestedCaller(parent: Parent): Reports {
        val innerHandler = RecordingHandler()
        val innerInstrumentation = RecordingFetchInstrumentation()
        runExecutionTest {
            val innerStarted = CompletableDeferred<Unit>()
            val innerSchema = createSchema(
                "type Query { node: Node } type Node { messages: String }",
                mapOf(
                    "Query" to mapOf(
                        "node" to DataFetcher { env ->
                            when (parent) {
                                Parent.LAZY -> {
                                    val pending = scopedAsync {
                                        innerStarted.complete(Unit)
                                        awaitCancellation()
                                    }
                                    PendingLazyData(env.graphQLSchema.getObjectType("Node"), pending)
                                }
                                // The child field starts from this coroutine's completion handler.
                                Parent.FINISHED_COROUTINE -> scopedFuture {
                                    yield()
                                    emptyMap<String, Any?>()
                                }
                                Parent.EAGER -> emptyMap<String, Any?>()
                            }
                        }
                    ),
                    "Node" to mapOf(
                        "messages" to DataFetcher {
                            scopedFuture<String> {
                                innerStarted.complete(Unit)
                                awaitCancellation()
                            }
                        }
                    ),
                )
            )
            val innerGraphQL = graphQL(innerSchema, innerHandler, innerInstrumentation)
            val outerSchema = createSchema(
                "type Query { outer: String }",
                mapOf(
                    "Query" to mapOf(
                        "outer" to DataFetcher {
                            scopedFuture {
                                val prefetch = Job(coroutineContext[Job])
                                val nested = CoroutineScope(coroutineContext + prefetch).async {
                                    executeQuery(innerSchema, innerGraphQL, "{ node { messages } }", emptyMap())
                                }
                                innerStarted.await()
                                prefetch.cancel()
                                runCatching { nested.await() }
                                delay(200)
                                "done"
                            }
                        }
                    )
                )
            )

            val result = withTimeout(5000) {
                executeQuery(outerSchema, graphQL(outerSchema, RecordingHandler()), "{ outer }", emptyMap())
            }
            assertEquals(mapOf("outer" to "done"), result.getData<Map<String, Any?>>())
        }
        return Reports(innerHandler.seen.toList(), innerInstrumentation.failures.toList())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `cancelled nested query does not report asynchronous scalar transformation errors`(mat: Boolean) {
        val handler = RecordingHandler()
        val recording = RecordingFetchInstrumentation()
        runExecutionTest {
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val moderation = object : ViaductModernGJInstrumentation {
                override fun instrumentDataFetcher(
                    dataFetcher: DataFetcher<*>,
                    parameters: InstrumentationFieldFetchParameters,
                    state: InstrumentationState?,
                ): DataFetcher<*> {
                    if (parameters.environment.fieldDefinition.name != "messages") return dataFetcher
                    return DataFetcher<Any?> { env ->
                        transformDataFetcherResult(dataFetcher.get(env)) {
                            scopedFuture<String> {
                                started.complete(Unit)
                                try {
                                    awaitCancellation()
                                } finally {
                                    cancelled.complete(Unit)
                                }
                            }
                        }
                    }
                }
            }
            val dispatcher = mockk<FieldResolverDispatcher>(relaxed = true) {
                every { isSelective } returns true
                every { objectSelectionSet } returns null
                every { querySelectionSet } returns null
                every { hasRequiredSelectionSets } returns false
                every { variableDefinitions } returns ResolverVariableDefinitions.EMPTY
            }
            val registry = DispatcherRegistry.Impl(
                mapOf(("Query" to "node") to dispatcher),
                emptyMap(),
                emptyMap(),
                emptyMap(),
            )
            val schema = createSchema(
                "type Query { node: Node } type Node { messages: String! }",
                mapOf(
                    "Query" to mapOf("node" to DataFetcher { createEngineObjectData(it.graphQLSchema.getObjectType("Node"), mapOf("messages" to "value")) }),
                    "Node" to mapOf("messages" to DataFetcher { "value" }),
                ),
            )
            val inner = graphQL(schema, handler, ChainedModernGJInstrumentation(listOf(recording, moderation)))
            val outerSchema = createSchema(
                "type Query { outer: String }",
                mapOf(
                    "Query" to mapOf(
                        "outer" to DataFetcher {
                            scopedFuture {
                                val prefetch = Job(coroutineContext[Job])
                                val nested = CoroutineScope(coroutineContext + prefetch).async {
                                    inner.executeAsync(
                                        createExecutionInput(
                                            schema,
                                            "{ node { messages } }",
                                            dispatcherRegistry = registry,
                                            flagManager = if (mat) MockFlagManager.create(FlagManager.Flags.ENABLE_MAT_RESOLUTION) else FlagManager.Disabled,
                                        ),
                                    ).await()
                                }
                                started.await()
                                prefetch.cancel()
                                runCatching { nested.await() }
                                cancelled.await()
                                delay(200)
                                "done"
                            }
                        }
                    )
                ),
            )
            val result = withTimeout(5_000) {
                executeQuery(outerSchema, graphQL(outerSchema, RecordingHandler()), "{ outer }", emptyMap())
            }
            assertEquals(mapOf("outer" to "done"), result.getData<Map<String, Any?>>())
        }
        assertEquals(emptyList<String>(), handler.seen)
        assertEquals(emptyList<String>(), recording.failures)
    }

    @ParameterizedTest
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `object fetch completion failures follow existing recovery behavior`(
        mat: Boolean,
        isList: Boolean
    ) {
        runExecutionTest {
            val objectCompleted = CompletableDeferred<Unit>()
            val failure = IllegalStateException("object fetch completion failed")
            val instrumentation = object : ViaductModernGJInstrumentation {
                override fun beginFetchObject(
                    parameters: InstrumentationExecutionStrategyParameters,
                    state: InstrumentationState?,
                ): InstrumentationContext<Unit> {
                    if (GraphQLTypeUtil.unwrapAll(parameters.executionStrategyParameters.executionStepInfo.type).name != "Node") {
                        return super.beginFetchObject(parameters, state)
                    }
                    return SimpleInstrumentationContext.whenCompleted { _, _ ->
                        objectCompleted.complete(Unit)
                        throw failure
                    }
                }

                override fun instrumentDataFetcher(
                    dataFetcher: DataFetcher<*>,
                    parameters: InstrumentationFieldFetchParameters,
                    state: InstrumentationState?,
                ): DataFetcher<*> {
                    if (parameters.environment.fieldDefinition.name != "messages") return dataFetcher
                    return DataFetcher<Any?> { env ->
                        transformDataFetcherResult(dataFetcher.get(env)) { value ->
                            scopedFuture {
                                yield()
                                value
                            }
                        }
                    }
                }
            }
            val dispatcher = mockk<FieldResolverDispatcher>(relaxed = true) {
                every { isSelective } returns true
                every { objectSelectionSet } returns null
                every { querySelectionSet } returns null
                every { hasRequiredSelectionSets } returns false
                every { variableDefinitions } returns ResolverVariableDefinitions.EMPTY
            }
            val registry = DispatcherRegistry.Impl(
                mapOf(("Query" to "node") to dispatcher),
                emptyMap(),
                emptyMap(),
                emptyMap(),
            )
            val schema = createSchema(
                "type Query { node: ${if (isList) "[Node]" else "Node"} sibling: String } type Node { messages: String }",
                mapOf(
                    "Query" to mapOf(
                        "node" to DataFetcher {
                            val node = createEngineObjectData(it.graphQLSchema.getObjectType("Node"), mapOf("messages" to "value"))
                            if (isList) listOf(node) else node
                        },
                        "sibling" to DataFetcher {
                            scopedFuture {
                                objectCompleted.await()
                                yield()
                                "ok"
                            }
                        },
                    ),
                    "Node" to mapOf("messages" to DataFetcher { "value" }),
                ),
            )
            val response = runCatching {
                withTimeout(5_000) {
                    graphQL(schema, RecordingHandler(), instrumentation).executeAsync(
                        createExecutionInput(
                            schema,
                            "{ node { messages } sibling }",
                            dispatcherRegistry = registry,
                            flagManager = if (mat) MockFlagManager.create(FlagManager.Flags.ENABLE_MAT_RESOLUTION) else FlagManager.Disabled,
                        ),
                    ).await()
                }
            }
            if (isList) {
                val result = response.getOrThrow()
                assertEquals(
                    mapOf("node" to listOf(mapOf("messages" to "value")), "sibling" to "ok"),
                    result.getData<Map<String, Any?>>(),
                )
                assertTrue(result.errors.isEmpty(), result.errors.toString())
            } else {
                val exception = assertInstanceOf(IllegalStateException::class.java, response.exceptionOrNull())
                assertEquals(failure.message, exception.message)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `independent future cancellation reports a field error and preserves its sibling`(preCompleted: Boolean) {
        runExecutionTest {
            val source = CompletableFuture<String>()
            val started = CompletableDeferred<Unit>()
            val handler = RecordingHandler()
            val instrumentation = RecordingFetchInstrumentation()
            val schema = createSchema(
                "type Query { cancelled: String, sibling: String }",
                mapOf(
                    "Query" to mapOf(
                        "cancelled" to DataFetcher {
                            started.complete(Unit)
                            if (preCompleted) source.cancel(false)
                            source
                        },
                        "sibling" to DataFetcher { "ok" },
                    )
                ),
            )
            withTimeout(5_000) {
                val result = async {
                    executeQuery(schema, graphQL(schema, handler, instrumentation), "{ cancelled sibling }", emptyMap())
                }
                started.await()
                yield()
                if (!preCompleted) source.cancel(false)
                val response = result.await()
                assertEquals(mapOf("cancelled" to null, "sibling" to "ok"), response.getData<Map<String, Any?>>())
                assertEquals(listOf(listOf("cancelled")), response.errors.map { it.path })
                assertEquals(1, handler.seen.size)
                assertEquals(1, instrumentation.failures.size)
            }
        }
    }

    @Test
    fun `cancelling a nested caller does not report its pending eager field`() {
        assertEquals(emptyList<String>(), reportsAfterCancellingNestedCaller(Parent.EAGER).handled)
    }

    @Test
    fun `cancelling a nested caller does not report children of its pending lazy object`() {
        assertEquals(emptyList<String>(), reportsAfterCancellingNestedCaller(Parent.LAZY).handled)
    }

    @Test
    fun `cancelling a nested caller does not report fields started from a finished coroutine`() {
        assertEquals(emptyList<String>(), reportsAfterCancellingNestedCaller(Parent.FINISHED_COROUTINE).handled)
    }

    @Test
    fun `cancelling a nested caller does not fail fetch instrumentation for its pending eager field`() {
        assertEquals(emptyList<String>(), reportsAfterCancellingNestedCaller(Parent.EAGER).instrumented)
    }

    @Test
    fun `cancelling a nested caller does not fail fetch instrumentation for children of its pending lazy object`() {
        assertEquals(emptyList<String>(), reportsAfterCancellingNestedCaller(Parent.LAZY).instrumented)
    }

    @Test
    fun `cancelling a nested caller does not fail fetch instrumentation for fields started from a finished coroutine`() {
        assertEquals(emptyList<String>(), reportsAfterCancellingNestedCaller(Parent.FINISHED_COROUTINE).instrumented)
    }
}
