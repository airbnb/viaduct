package viaduct.engine.runtime.execution

import graphql.ExecutionInput as GJExecutionInput
import graphql.ExecutionResult
import graphql.GraphQL
import graphql.execution.AsyncExecutionStrategy
import graphql.execution.ExecutionContext
import graphql.execution.ExecutionStrategyParameters
import graphql.execution.instrumentation.InstrumentationContext
import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.SimpleInstrumentationContext
import graphql.execution.instrumentation.parameters.InstrumentationExecutionStrategyParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldCompleteParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldParameters
import graphql.schema.DataFetcher
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.ExecutionInput
import viaduct.engine.api.IncrementalEntry
import viaduct.engine.api.IncrementalExecutionResult
import viaduct.engine.api.instrumentation.ViaductModernGJInstrumentation
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.mocks.runFeatureTest
import viaduct.engine.runtime.context.CompositeLocalContext
import viaduct.engine.runtime.context.DispatcherLocalContext
import viaduct.engine.runtime.execution.ExecutionTestHelpers.createSchema
import viaduct.engine.runtime.execution.ExecutionTestHelpers.runExecutionTest
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.mocks.MockFlagManager

@Timeout(10)
class EngineExecutionTest {
    @Test
    fun `wrapper executes graphql-java data fetchers on the configured dispatcher`() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runExecutionTest {
                val executionThread = withContext(dispatcher) { Thread.currentThread() }
                val schema = createSchema(
                    "type Query { value: Int }",
                    mapOf(
                        "Query" to mapOf(
                            "value" to DataFetcher {
                                assertSame(executionThread, Thread.currentThread())
                                42
                            }
                        )
                    ),
                )
                val graphql = GraphQL.newGraphQL(schema.schema)
                    .queryExecutionStrategy(WrappedCoroutineExecutionStrategy(AsyncExecutionStrategy(), DefaultCoroutineInterop))
                    .build()
                val input = GJExecutionInput.newExecutionInput()
                    .query("{ value }")
                    .localContext(CompositeLocalContext.empty.addOrUpdate(DispatcherLocalContext(dispatcher)))
                    .build()

                val result = withTimeout(2_000) { graphql.executeAsync(input).await() }

                assertEquals(mapOf("value" to 42), result.getData<Map<String, Any?>>())
                assertTrue(result.errors.isEmpty())
            }
        }
    }

    @Test
    fun `nested wrapper execution preserves the delegated future and its cancellation`() {
        val context = mockk<ExecutionContext>()
        val expectedParameters = mockk<ExecutionStrategyParameters>()
        every { expectedParameters.parent } returns mockk<ExecutionStrategyParameters>()
        val pending = CompletableFuture<ExecutionResult>()
        val delegate = object : AsyncExecutionStrategy() {
            override fun execute(
                executionContext: ExecutionContext,
                parameters: ExecutionStrategyParameters,
            ): CompletableFuture<ExecutionResult> {
                assertSame(context, executionContext)
                assertSame(expectedParameters, parameters)
                return pending
            }
        }
        val wrapper = WrappedCoroutineExecutionStrategy(delegate, DefaultCoroutineInterop)

        val result = wrapper.execute(context, expectedParameters)

        assertSame(pending, result)
        result.cancel(true)
        assertTrue(pending.isCancelled)
    }

    @Test
    fun `wrapper preserves adapted field resolution for nested objects`() {
        runExecutionTest {
            val fields = mutableListOf<String>()
            val delegate = object : AsyncExecutionStrategy(), AdaptedExecutionStrategy {
                override fun resolveFieldWithInfo(
                    executionContext: ExecutionContext,
                    parameters: ExecutionStrategyParameters,
                ): Any {
                    fields.add(parameters.field.singleField.name)
                    return super.resolveFieldWithInfo(executionContext, parameters)
                }
            }
            val schema = createSchema(
                "type Query { obj: Obj } type Obj { value: Int }",
                mapOf(
                    "Query" to mapOf("obj" to DataFetcher { emptyMap<String, Any?>() }),
                    "Obj" to mapOf("value" to DataFetcher { 42 }),
                ),
            )
            val graphql = GraphQL.newGraphQL(schema.schema)
                .queryExecutionStrategy(WrappedCoroutineExecutionStrategy(delegate, DefaultCoroutineInterop))
                .build()

            val input = GJExecutionInput.newExecutionInput().query("{ obj { value } }").build()
            val result = withTimeout(2_000) { graphql.executeAsync(input).await() }

            assertEquals(mapOf("obj" to mapOf("value" to 42)), result.getData<Map<String, Any?>>())
            assertTrue(result.errors.isEmpty())
            assertEquals(listOf("obj", "value"), fields)
        }
    }

    @Test
    fun `wrapper supports graphql-java requests without a viaduct engine context`() {
        runExecutionTest {
            val schema = createSchema(
                "type Query { obj: Obj } type Obj { value: Int }",
                mapOf(
                    "Query" to mapOf("obj" to DataFetcher { emptyMap<String, Any?>() }),
                    "Obj" to mapOf("value" to DataFetcher { 42 }),
                ),
            )
            val graphql = GraphQL.newGraphQL(schema.schema)
                .queryExecutionStrategy(WrappedCoroutineExecutionStrategy(AsyncExecutionStrategy(), DefaultCoroutineInterop))
                .build()

            for (localContext in listOf(null, "fixture-context", CompositeLocalContext.empty)) {
                val input = GJExecutionInput.newExecutionInput()
                    .query("{ obj { value } }")
                    .localContext(localContext)
                    .build()
                val result = withTimeout(2_000) { graphql.executeAsync(input).await() }
                assertEquals(mapOf("obj" to mapOf("value" to 42)), result.getData<Map<String, Any?>>())
                assertTrue(result.errors.isEmpty())
            }
        }
    }

    enum class IdSelection {
        NONE,
        NODE_REFERENCE,
        NODE_WITH_RESOLVER,
        NODE_WITH_CHECKER,
        EMBEDDED_NODE,
        ORDINARY,
    }

    /** Checks which IDs allow a group wait and whether the first payload returns while a later fetch is pending. */
    @ParameterizedTest
    @CsvSource(
        "false, NONE, false",
        "true, NONE, false",
        "false, NODE_REFERENCE, false",
        "true, NODE_REFERENCE, true",
        "true, NODE_WITH_RESOLVER, true",
        "true, NODE_WITH_CHECKER, true",
        "true, EMBEDDED_NODE, true",
        "true, ORDINARY, true",
    )
    fun `completion waits for the current group while a later group is pending`(
        withTypeName: Boolean,
        idSelection: IdSelection,
        matEnabled: Boolean,
    ) {
        val slow = CompletableDeferred<Int>()
        val later = CompletableDeferred<Int>()
        val objectCompletionStarted = CompletableDeferred<Unit>()
        val slowWasReadyAtFastCompletion = AtomicReference<Boolean>()
        val instrumentation = object : ViaductModernGJInstrumentation {
            /** Signals when the test can release the slow field in the current group. */
            override fun beginCompleteObject(
                parameters: InstrumentationExecutionStrategyParameters,
                state: InstrumentationState?,
            ): InstrumentationContext<Any> {
                if (parameters.executionStrategyParameters.executionStepInfo.path.toList() == listOf("obj")) {
                    objectCompletionStarted.complete(Unit)
                }
                return SimpleInstrumentationContext.noOp()
            }

            /** Records whether completion of the fast field waited for the slow field. */
            override fun beginFieldCompletion(
                parameters: InstrumentationFieldCompleteParameters,
                state: InstrumentationState?,
            ): InstrumentationContext<Any>? {
                if (parameters.executionStepInfo.path.toList() == listOf("obj", "fast")) {
                    slowWasReadyAtFastCompletion.set(slow.isCompleted)
                }
                return null
            }
        }

        val usesNodeReference = idSelection in setOf(IdSelection.NODE_REFERENCE, IdSelection.NODE_WITH_RESOLVER, IdSelection.NODE_WITH_CHECKER)
        val nodeInterface = if (usesNodeReference || idSelection == IdSelection.EMBEDDED_NODE) "implements Node" else ""
        val idDefinition = if (idSelection == IdSelection.NONE) "" else "id: ID!"
        EngineTestModule("extend type Query { obj: Obj } type Obj $nodeInterface { $idDefinition fast: Int, slow: Int, later: Int }") {
            if (usesNodeReference) {
                field("Query" to "obj") {
                    valueFromContext { it.createNodeReference("obj-id", schema.schema.getObjectType("Obj")) }
                }
                type("Obj") {
                    nodeUnbatchedExecutor(selective = true) { _, _, _ -> createEngineObjectData(objectType, emptyMap()) }
                }
            } else {
                fieldWithValue("Query" to "obj", mapOf("id" to "obj-id"))
            }
            if (idSelection == IdSelection.NODE_WITH_RESOLVER) {
                fieldWithValue("Obj" to "id", "resolver-id")
            }
            if (idSelection == IdSelection.NODE_WITH_CHECKER) {
                field("Obj" to "id") {
                    checker { fn { _, _ -> Unit } }
                }
            }
            fieldWithValue("Obj" to "fast", 1)
            field("Obj" to "slow") {
                resolver { fn { _, _, _, _, _ -> slow.await() } }
            }
            field("Obj" to "later") {
                resolver { fn { _, _, _, _, _ -> later.await() } }
            }
        }.runFeatureTest(
            engineConfig = EngineConfiguration.featureTestDefault.copy(
                additionalInstrumentation = instrumentation,
                flagManager = if (matEnabled) MockFlagManager.create(FlagManager.Flags.ENABLE_MAT_RESOLUTION) else MockFlagManager.Disabled,
            )
        ) {
            runExecutionTest {
                val typeName = if (withTypeName) "kind: __typename" else ""
                val id = if (idSelection == IdSelection.NONE) "" else "key: id"
                val query = "{ obj { $typeName $id fast slow ... @defer { later } } }"
                try {
                    val result = withTimeout(2_000) {
                        launch {
                            objectCompletionStarted.await()
                            yield()
                            slow.complete(2)
                        }
                        assertInstanceOf(
                            IncrementalExecutionResult::class.java,
                            engine.execute(ExecutionInput(query, requestContext = Any())),
                        )
                    }
                    try {
                        val waitsForGroup = idSelection == IdSelection.NONE || idSelection == IdSelection.NODE_REFERENCE
                        assertEquals(waitsForGroup, slowWasReadyAtFastCompletion.get())
                        assertFalse(later.isCompleted)
                        val expected = mutableMapOf<String, Any>("fast" to 1, "slow" to 2)
                        if (withTypeName) expected["kind"] = "Obj"
                        if (idSelection != IdSelection.NONE) {
                            expected["key"] = if (idSelection == IdSelection.NODE_WITH_RESOLVER) "resolver-id" else "obj-id"
                        }
                        assertEquals(mapOf("obj" to expected), result.getData<Map<String, Any?>>())
                        assertTrue(result.errors.isEmpty())
                        assertTrue(result.hasNext)

                        later.complete(3)
                        val updates = result.updates.toList()
                        val patch = assertInstanceOf(IncrementalEntry.Object::class.java, updates.flatMap { it.incremental }.single())
                        assertEquals(mapOf("later" to 3), patch.data)
                        assertTrue(patch.errors.isEmpty())
                        assertFalse(updates.last().hasNext)
                    } finally {
                        result.cancel()
                    }
                } finally {
                    slow.complete(2)
                    later.complete(3)
                }
            }
        }
    }

    /** Holds a sibling fetch open to check when a non-null field failure can null the object. */
    @ParameterizedTest
    @CsvSource("false, required, false", "true, required, false", "true, __typename, false", "true, id, true")
    fun `non-null failure waits for a pending sibling on operations without defer`(
        withDefer: Boolean,
        requiredField: String,
        implementsNode: Boolean,
    ) {
        val requiredFetched = CompletableDeferred<Unit>()
        val slowStarted = CompletableDeferred<Unit>()
        val objectCompletionStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slowWasPendingAtFailure = AtomicReference<Boolean>()
        val instrumentation = object : ViaductModernGJInstrumentation {
            /** Makes the selected non-null field return null, including when it normally comes from the engine. */
            override fun instrumentDataFetcher(
                dataFetcher: DataFetcher<*>,
                parameters: InstrumentationFieldFetchParameters,
                state: InstrumentationState?,
            ): DataFetcher<*> =
                if (parameters.environment.fieldDefinition.name == requiredField) {
                    DataFetcher<Any?> { null }
                } else {
                    dataFetcher
                }

            /** Signals that the failed fetch is ready for object completion to observe. */
            override fun beginFieldExecution(
                parameters: InstrumentationFieldParameters,
                state: InstrumentationState?,
            ): InstrumentationContext<Any> =
                SimpleInstrumentationContext.whenCompleted { _, _ ->
                    if (parameters.executionStepInfo.path.toList() == listOf("obj", "first")) requiredFetched.complete(Unit)
                }

            /** Signals when the no-defer case can release the slow sibling. */
            override fun beginCompleteObject(
                parameters: InstrumentationExecutionStrategyParameters,
                state: InstrumentationState?,
            ): InstrumentationContext<Any> {
                if (parameters.executionStrategyParameters.executionStepInfo.path.toList() == listOf("obj")) {
                    objectCompletionStarted.complete(Unit)
                }
                return SimpleInstrumentationContext.noOp()
            }

            /** Records whether the failed field started completing while its sibling was still pending. */
            override fun beginFieldCompletion(
                parameters: InstrumentationFieldCompleteParameters,
                state: InstrumentationState?,
            ): InstrumentationContext<Any>? {
                if (parameters.executionStepInfo.path.toList() == listOf("obj", "first")) {
                    slowWasPendingAtFailure.set(!release.isCompleted)
                }
                return null
            }
        }
        val nodeInterface = if (implementsNode) "implements Node" else ""
        EngineTestModule("extend type Query { obj: Obj, later: Int } type Obj $nodeInterface { required: Int!, id: ID!, slow: Int, later: Int }") {
            if (implementsNode) {
                type("Obj") {
                    nodeUnbatchedExecutor(selective = true) { _, _, _ -> createEngineObjectData(objectType, emptyMap()) }
                }
            }
            field("Query" to "obj") {
                valueFromContext {
                    if (implementsNode) {
                        it.createNodeReference("obj-id", schema.schema.getObjectType("Obj"))
                    } else {
                        emptyMap<String, Any?>()
                    }
                }
                checker {
                    // Make the failed field available before object completion starts.
                    fn { _, _ ->
                        requiredFetched.await()
                        slowStarted.await()
                    }
                }
            }
            fieldWithValue("Obj" to "later", 17)
            field("Obj" to "slow") {
                resolver {
                    fn { _, _, _, _, _ ->
                        slowStarted.complete(Unit)
                        release.await()
                        1
                    }
                }
            }
            field("Query" to "later") {
                resolver {
                    fn { _, _, _, _, _ ->
                        release.await()
                        42
                    }
                }
            }
        }.runFeatureTest(engineConfig = EngineConfiguration.featureTestDefault.copy(additionalInstrumentation = instrumentation)) {
            runExecutionTest {
                val query = if (withDefer) {
                    "{ obj { first: $requiredField slow ... @defer { later } } ... @defer { later } }"
                } else {
                    "{ obj { first: $requiredField slow } }"
                }
                try {
                    val result = withTimeout(2_000) {
                        if (!withDefer) {
                            launch {
                                objectCompletionStarted.await()
                                yield()
                                release.complete(Unit)
                            }
                        }
                        engine.execute(ExecutionInput(query, requestContext = Any()))
                    }
                    try {
                        assertEquals(mapOf("obj" to null), result.getData<Map<String, Any?>>())
                        assertEquals(listOf("obj", "first"), result.errors.single().path)
                        assertTrue(requiredFetched.isCompleted)
                        assertTrue(slowStarted.isCompleted)
                        assertEquals(withDefer, slowWasPendingAtFailure.get())
                        if (withDefer) {
                            val incremental = assertInstanceOf(IncrementalExecutionResult::class.java, result)
                            assertFalse(release.isCompleted)
                            assertTrue(incremental.hasNext)

                            release.complete(Unit)
                            val updates = incremental.updates.toList()
                            val patch = assertInstanceOf(IncrementalEntry.Object::class.java, updates.flatMap { it.incremental }.single())
                            assertEquals(mapOf("later" to 42), patch.data)
                            assertTrue(patch.errors.isEmpty())
                            assertFalse(updates.last().hasNext)
                        } else {
                            assertFalse(result is IncrementalExecutionResult)
                        }
                    } finally {
                        (result as? IncrementalExecutionResult)?.cancel()
                    }
                } finally {
                    release.complete(Unit)
                }
            }
        }
    }
}
