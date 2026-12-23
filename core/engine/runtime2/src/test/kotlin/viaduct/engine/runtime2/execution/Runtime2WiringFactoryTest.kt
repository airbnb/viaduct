package viaduct.engine.runtime2.execution

import graphql.ExecutionInput
import graphql.GraphQL
import graphql.GraphqlErrorBuilder
import graphql.execution.DataFetcherExceptionHandler
import graphql.execution.DataFetcherExceptionHandlerParameters
import graphql.execution.DataFetcherExceptionHandlerResult
import graphql.execution.ExecutionId
import graphql.execution.ExecutionStepInfo
import graphql.execution.MergedField
import graphql.execution.ResultPath
import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.SimplePerformantInstrumentation
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters
import graphql.incremental.DeferPayload
import graphql.incremental.IncrementalExecutionResult
import graphql.language.Field
import graphql.language.OperationDefinition
import graphql.schema.DataFetcher
import graphql.schema.DataFetchingEnvironmentImpl
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import graphql.schema.idl.UnExecutableSchemaGenerator
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.runtime.execution.CheckOutcome
import viaduct.engine.runtime.execution.ExemptDenial
import viaduct.engine.runtime2.execution.testing.ExecutionTestFixture
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.Promise
import viaduct.engine.runtime2.model.awaitCheckedValue
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.engineResultOf
import viaduct.engine.runtime2.resolution.framework.FailedCheck
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.graphql.schema.ViaductSchema

class Runtime2WiringFactoryTest {
    @Test
    fun `fully resolved nested lists convert without dispatching coroutine work`() =
        runTest {
            val sdl = "type Query { values: [[String]] }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val expected = listOf(listOf("before", null, "after"), emptyList(), null)
            val root = world.engineResultOf("Query") { "values" resolvesTo expected }

            val result = fetchValues(sdl, world.schema, root, backgroundScope)

            assertEquals(expected, result)
        }

    @Test
    fun `a pending list element preserves ready siblings and their order`() =
        runTest {
            val sdl = "type Query { values: [String] }"
            val schema = TestWorld.fromSDL(sdl).assumptions.schema
            val field = schema.requireObjectField("Query", "values")
            val list = ListEngineResult.ofPendingValues(field.outputType.unwrapList()!!, 3)
            list[0].value.set("before")
            list[2].value.set("after")
            val root = ObjectEngineResult.of(
                schema.requireQueryTypeDef(),
                mapOf(ObjectEngineResult.GroundKey.of(field, emptyMap()) to list),
            )

            val result = fetchValues(sdl, schema, root, backgroundScope) as CompletableFuture<*>
            testScheduler.runCurrent()
            assertFalse(result.isDone)
            list[1].value.set("middle")

            assertEquals(listOf("before", "middle", "after"), result.await())
        }

    @Test
    fun `ready lists respect request cancellation before conversion`() =
        runTest {
            val sdl = "type Query { values: [String] }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val root = world.engineResultOf("Query") { "values" resolvesTo listOf("ready") }
            val requestJob = Job().apply { cancel() }
            val requestScope = CoroutineScope(coroutineContext + requestJob)

            val result = fetchValues(sdl, world.schema, root, requestScope) as CompletableFuture<*>
            testScheduler.runCurrent()

            val failure = assertThrows<CompletionException> { result.join() }
            assertInstanceOf(CoroutineCancellationBridgeException::class.java, failure.cause)
        }

    @Test
    fun `a query moves a ready list of objects of the minimum size to a request task`() =
        runTest {
            val world = TestWorld.fromSDL(ITEMS_SCHEMA).assumptions
            val items = world.items(COMPLETION_LIST_FAN_OUT_MIN_SIZE)
            val root = world.engineResultOf("Query") { "values" resolvesTo items }

            val result = fetchValues(ITEMS_SCHEMA, world.schema, root, backgroundScope)

            val future = assertInstanceOf(CompletableFuture::class.java, result)
            assertFalse(future.isDone)
            testScheduler.runCurrent()
            assertEquals(items, future.await().completedObjects())
        }

    @Test
    fun `a query can fetch a large list before its field value is published`() =
        runTest {
            val world = TestWorld.fromSDL(ITEMS_SCHEMA).assumptions
            val items = world.items(COMPLETION_LIST_FAN_OUT_MIN_SIZE)
            val field = world.schema.requireObjectField("Query", "values")
            val root = ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
            val cell = root.reserveCell(ObjectEngineResult.GroundKey.of(field, emptyMap()))
            cell.setActivated(true)
            cell.fieldCheckerResult.complete(null)
            cell.value.claim()
            root.freeze()

            val result = fetchValues(ITEMS_SCHEMA, world.schema, root, backgroundScope)
            val future = assertInstanceOf(CompletableFuture::class.java, result)
            testScheduler.runCurrent()
            assertFalse(future.isDone)

            cell.value.complete(ListEngineResult.of(field.outputType.unwrapList()!!, items))
            assertEquals(items, future.await().completedObjects())
        }

    @Test
    fun `sibling lists overlap even when one future finishes before GraphQL sees it`() {
        val sdl = "type Query { first: [Item] second: [Item] } type Item { name: String }"
        val world = TestWorld.fromSDL(sdl).assumptions
        val items = world.items(COMPLETION_LIST_FAN_OUT_MIN_SIZE)
        val firstField = world.schema.requireObjectField("Query", "first")
        val firstList = ListEngineResult.ofPendingValues(firstField.outputType.unwrapList()!!, items.size)
        items.dropLast(1).forEachIndexed { index, item -> firstList[index].value.set(item) }
        val root = world.engineResultOf("Query") {
            "first" resolvesTo firstList
            "second" resolvesTo items
        }
        val bothListsCompleting = CountDownLatch(2)
        val instrumentation = object : SimplePerformantInstrumentation() {
            override fun instrumentDataFetcher(
                dataFetcher: DataFetcher<*>,
                parameters: InstrumentationFieldFetchParameters,
                state: InstrumentationState?,
            ): DataFetcher<*> =
                DataFetcher { environment ->
                    val path = environment.executionStepInfo.path.toString()
                    if (path == "/second[0]/name") firstList.last().value.set(items.last())
                    if (path == "/first[0]/name" || path == "/second[0]/name") {
                        bothListsCompleting.countDown()
                        check(bothListsCompleting.await(10, TimeUnit.SECONDS)) { "The sibling list did not start completing" }
                    }
                    val value = dataFetcher.get(environment)
                    if (path == "/second") {
                        // Exercise a future that finishes before graphql-java can attach its completion callback.
                        assertInstanceOf(CompletableFuture::class.java, value).get(10, TimeUnit.SECONDS)
                    }
                    value
                }
        }
        val sourceSchema = UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(sdl))
        val graphql = GraphQL.newGraphQL(Runtime2WiringFactory(world.schema).wire(sourceSchema))
            .instrumentation(instrumentation)
            .build()

        Executors.newFixedThreadPool(2).asCoroutineDispatcher().use { dispatcher ->
            val requestScope = CoroutineScope(dispatcher)
            try {
                val input = ExecutionInput.newExecutionInput()
                    .query("{ first { name } second { name } }")
                    .root(Runtime2ExecutionSource(root, requestScope))
                    .build()
                val result = graphql.executeAsync(input).get(20, TimeUnit.SECONDS)

                val expected = items.indices.map { index -> mapOf("name" to "item-$index") }
                assertEquals(mapOf("data" to mapOf("first" to expected, "second" to expected)), result.toSpecification())
            } finally {
                requestScope.cancel()
            }
        }
    }

    @Test
    fun `a partially ready list on a request task completes in list order`(): Unit =
        runTest {
            val world = TestWorld.fromSDL(ITEMS_SCHEMA).assumptions
            val items = world.items(COMPLETION_LIST_FAN_OUT_MIN_SIZE)
            val firstPending = 2
            val lastPending = items.lastIndex - 1
            val field = world.schema.requireObjectField("Query", "values")
            val list = ListEngineResult.ofPendingValues(field.outputType.unwrapList()!!, items.size)
            items.forEachIndexed { index, item ->
                if (index != firstPending && index != lastPending) list[index].value.set(item)
            }
            val root = world.engineResultOf("Query") { "values" resolvesTo list }

            val future = fetchValues(ITEMS_SCHEMA, world.schema, root, backgroundScope) as CompletableFuture<*>
            testScheduler.runCurrent()
            assertFalse(future.isDone)
            list[lastPending].value.set(items[lastPending])
            testScheduler.runCurrent()
            assertFalse(future.isDone)
            list[firstPending].value.set(items[firstPending])

            assertEquals(items, future.await().completedObjects())
        }

    @ParameterizedTest(name = "size={0}, operation={1}")
    @CsvSource(
        "${COMPLETION_LIST_FAN_OUT_MIN_SIZE - 1}, QUERY",
        "${COMPLETION_LIST_FAN_OUT_MIN_SIZE - 1}, MUTATION",
        "$COMPLETION_LIST_FAN_OUT_MIN_SIZE, SUBSCRIPTION",
    )
    fun `a ready list of objects converts inline below the minimum size or in a subscription`(
        size: Int,
        operation: OperationDefinition.Operation,
    ) = runTest {
        val world = TestWorld.fromSDL(ITEMS_SCHEMA).assumptions
        val items = world.items(size)
        val root = world.engineResultOf("Query") { "values" resolvesTo items }

        val result = fetchValues(ITEMS_SCHEMA, world.schema, root, backgroundScope, operation)

        assertEquals(items, result.completedObjects())
    }

    @Test
    fun `a query converts a ready list of scalars inline`() =
        runTest {
            val sdl = "type Query { values: [String] }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val expected = List(COMPLETION_LIST_FAN_OUT_MIN_SIZE) { index -> "value-$index" }
            val root = world.engineResultOf("Query") { "values" resolvesTo expected }

            val result = fetchValues(sdl, world.schema, root, backgroundScope)

            assertEquals(expected, result)
        }

    @Test
    fun `a query applies the minimum size to the outermost list of nested lists of objects`() =
        runTest {
            val sdl = "type Query { values: [[Item]] } type Item { name: String }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val rows = List(COMPLETION_LIST_FAN_OUT_MIN_SIZE) { world.items(1) }
            val root = world.engineResultOf("Query") { "values" resolvesTo rows }

            val result = fetchValues(sdl, world.schema, root, backgroundScope) as CompletableFuture<*>
            testScheduler.runCurrent()

            assertEquals(rows, (result.await() as List<*>).map { row -> row.completedObjects() })
        }

    @Test
    fun `a list of objects on a request task respects request cancellation`() =
        runTest {
            val world = TestWorld.fromSDL(ITEMS_SCHEMA).assumptions
            val root = world.engineResultOf("Query") { "values" resolvesTo world.items(COMPLETION_LIST_FAN_OUT_MIN_SIZE) }
            val requestJob = Job().apply { cancel() }
            val requestScope = CoroutineScope(coroutineContext + requestJob)

            val result = fetchValues(ITEMS_SCHEMA, world.schema, root, requestScope) as CompletableFuture<*>
            testScheduler.runCurrent()

            val failure = assertThrows<CompletionException> { result.join() }
            assertInstanceOf(CoroutineCancellationBridgeException::class.java, failure.cause)
        }

    @Test
    fun `a list of objects on a request task keeps nulls, element errors and type checker denials in list order`() =
        runTest {
            val world = TestWorld.fromSDL(CHECKER_SCHEMA).assumptions
            val protectedType = world.schema.requireType("Protected") as ViaductSchema.Object
            val textKey = ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Protected", "text"), emptyMap())
            val failed = 3
            val denied = 5
            val values = List(COMPLETION_LIST_FAN_OUT_MIN_SIZE) { index ->
                when (index) {
                    1 -> null
                    failed -> ErrorEngineResult.of(EngineErrorData.of(IllegalStateException("element failed")))
                    else -> ObjectEngineResult.of(
                        type = protectedType,
                        typeCheckerResult = Promise.of(if (index == denied) TestCheckerError("list item denied") else null),
                        values = mapOf(textKey to "text-$index"),
                    )
                }
            }
            val list = ListEngineResult.of(world.schema.requireObjectField("Query", "listTypeDenied").outputType.unwrapList()!!, values)
            val root = world.engineResultOf("Query") { "listTypeDenied" resolvesTo list }

            val fixture = ExecutionTestFixture.fromResolvedRoot(CHECKER_SCHEMA, world.schema, root, backgroundScope)

            val result = fixture.runQueryAsync("{ listTypeDenied { text } }").await()

            assertEquals(
                mapOf("listTypeDenied" to values.indices.map { index -> if (index in setOf(1, failed, denied)) null else mapOf("text" to "text-$index") }),
                result.getData(),
            )
            assertEquals(listOf(listOf("listTypeDenied", failed), listOf("listTypeDenied", denied)), result.errors.map { it.path })
        }

    @Test
    fun `a list of objects on a request task completes inside a deferred fragment`() =
        runTest {
            val sdl = "type Query { fast: Int values: [Item] } type Item { name: String }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val root = world.engineResultOf("Query") {
                "fast" resolvesTo 1
                "values" resolvesTo world.items(COMPLETION_LIST_FAN_OUT_MIN_SIZE)
            }
            val fixture = ExecutionTestFixture.fromResolvedRoot(sdl, world.schema, root, backgroundScope)

            val initial = fixture.runQueryAsync("{ fast ... @defer { values { name } } }", incrementalSupport = true).await()

            val incremental = assertInstanceOf(IncrementalExecutionResult::class.java, initial)
            assertEquals(mapOf("fast" to 1), incremental.getData())
            val delayed = incremental.incrementalItemPublisher.nextIncrementalResult().await()
            val payload = assertInstanceOf(DeferPayload::class.java, delayed.incremental.single())
            assertTrue(payload.errors.isEmpty(), payload.errors.joinToString { it.message })
            assertEquals(mapOf("values" to List(COMPLETION_LIST_FAN_OUT_MIN_SIZE) { index -> mapOf("name" to "item-$index") }), payload.getData())
        }

    @Test
    fun `list objects wait for their type checker before exposing data`() =
        runTest {
            val sdl = "type Query { values: [Item] } type Item { name: String }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val checker = Promise.ofDeferred<CheckerResult?>()
            val item = ObjectEngineResult.of(
                world.schema.requireType("Item") as ViaductSchema.Object,
                values = mapOf(ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Item", "name"), emptyMap()) to "visible"),
                typeCheckerResult = checker,
            )
            val root = world.engineResultOf("Query") { "values" resolvesTo listOf(item) }
            val fixture = ExecutionTestFixture.fromResolvedRoot(sdl, world.schema, root, backgroundScope)

            val result = fixture.runQueryAsync("{ values { name } }")
            testScheduler.runCurrent()
            assertFalse(result.isDone)
            checker.complete(CheckerResult.Success)

            val completed = result.await()
            assertTrue(completed.errors.isEmpty())
            assertEquals(mapOf("values" to listOf(mapOf("name" to "visible"))), completed.getData())
        }

    @ParameterizedTest(name = "size={0}, earlierElementCancelled={1}")
    @CsvSource(
        "2, false",
        "2, true",
        "$COMPLETION_LIST_FAN_OUT_MIN_SIZE, false",
        "$COMPLETION_LIST_FAN_OUT_MIN_SIZE, true",
    )
    fun `a failed type checker wins over an earlier pending or cancelled element`(
        size: Int,
        earlierElementCancelled: Boolean,
    ): Unit =
        runTest {
            val sdl = "type Query { values: [Item] } type Item { name: String }"
            val schema = TestWorld.fromSDL(sdl).assumptions.schema
            val field = schema.requireObjectField("Query", "values")
            val checker = Promise.ofDeferred<CheckerResult?>()
            val failure = IllegalStateException("checker failed")
            checker.fail(failure)
            val item = ObjectEngineResult.of(schema.requireType("Item") as ViaductSchema.Object, typeCheckerResult = checker)
            val list = ListEngineResult.ofPendingValues(field.outputType.unwrapList()!!, size)
            if (earlierElementCancelled) {
                list[0].value.claim().fail(CancellationException("sibling cancelled"))
            }
            list[1].value.set(item)
            val root = ObjectEngineResult.of(
                schema.requireQueryTypeDef(),
                mapOf(ObjectEngineResult.GroundKey.of(field, emptyMap()) to list),
            )

            val result = fetchValues(sdl, schema, root, backgroundScope) as CompletableFuture<*>
            testScheduler.runCurrent()

            val thrown = assertThrows<CompletionException> { result.join() }
            assertSame(failure, thrown.cause)
            assertEquals(earlierElementCancelled, list[0].value.isCompleted)
        }

    @Test
    fun `a throwing error handler preserves nullable list element isolation`() =
        runTest {
            val sdl = "type Query { values: [String] }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val resolverFailure = IllegalArgumentException("resolver failed")
            val handlerFailure = IllegalStateException("handler failed")
            val failure = ErrorEngineResult.of(EngineErrorData.of(resolverFailure))
            val root = world.engineResultOf("Query") {
                "values" resolvesTo listOf("before", failure, "after")
            }
            val handlerCalls = mutableListOf<DataFetcherExceptionHandlerParameters>()
            val handler = DataFetcherExceptionHandler { parameters ->
                handlerCalls.add(parameters)
                throw handlerFailure
            }
            val sourceSchema = UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(sdl))
            val graphQL = GraphQL.newGraphQL(Runtime2WiringFactory(world.schema).wire(sourceSchema))
                .defaultDataFetcherExceptionHandler(handler)
                .build()

            val result = graphQL.executeAsync(
                ExecutionInput.newExecutionInput()
                    .query("{ aliased: values }")
                    .root(Runtime2ExecutionSource(root, backgroundScope, handler))
                    .build(),
            ).await()

            assertEquals(mapOf("aliased" to listOf("before", null, "after")), result.getData())
            assertEquals(1, handlerCalls.size)
            assertSame(resolverFailure, handlerCalls.single().exception)
            assertEquals(listOf("aliased", 1), handlerCalls.single().path.toList())
            val error = result.errors.single()
            assertEquals(listOf("aliased", 1), error.path)
            assertEquals("Exception while fetching data (/aliased[1]) : handler failed", error.message)
        }

    @Test
    fun `completion source detection requires a request-scoped wrapper`() =
        runTest {
            val schema = TestWorld.fromSDL("type Query { value: String }").assumptions.schema
            val root = ObjectEngineResult.of(schema.requireQueryTypeDef(), emptyMap())

            assertFalse(isRuntime2CompletionSource(root))
            assertTrue(isRuntime2CompletionSource(Runtime2ExecutionSource(root, backgroundScope)))
            assertFalse(isRuntime2CompletionSource(mapOf("value" to "Classic data")))
            assertFalse(isRuntime2CompletionSource(Any()))
            assertFalse(isRuntime2CompletionSource(null))
        }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `completion waits for an asynchronous error handler inside nested lists`(initiallyPending: Boolean) =
        runTest {
            val sdl = "type Query { nested: [[String]] }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val failure = ErrorEngineResult.of(EngineErrorData.of(IllegalStateException("nested failure")))
            val resolved = world.engineResultOf("Query") { "nested" resolvesTo listOf(listOf("good", failure)) }
            val key = ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Query", "nested"), emptyMap())
            val list = resolved.getCell(key).value.get()
            val root = ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
            val cell = root.reserveCell(key)
            cell.setActivated(true)
            cell.fieldCheckerResult.complete(null)
            if (!initiallyPending) root.setCellValue(key, list)
            val pendingHandler = CompletableFuture<DataFetcherExceptionHandlerResult>()
            val handlerParameters = CompletableFuture<DataFetcherExceptionHandlerParameters>()
            var handlerCalls = 0
            val handler = DataFetcherExceptionHandler { parameters ->
                handlerCalls++
                handlerParameters.complete(parameters)
                pendingHandler
            }
            val sourceSchema = UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(sdl))
            val graphQL = GraphQL.newGraphQL(Runtime2WiringFactory(world.schema).wire(sourceSchema)).build()

            val resultFuture =
                graphQL.executeAsync(
                    ExecutionInput.newExecutionInput()
                        .query("{ aliased: nested }")
                        .root(Runtime2ExecutionSource(root, backgroundScope, handler))
                        .build(),
                )
            if (initiallyPending) root.setCellValue(key, list)
            val parameters = handlerParameters.await()
            assertEquals(listOf("aliased", 0, 1), parameters.path.toList())
            assertFalse(resultFuture.isDone)

            pendingHandler.complete(
                DataFetcherExceptionHandlerResult.newResult()
                    .error(
                        GraphqlErrorBuilder.newError(parameters.dataFetchingEnvironment)
                            .message("Public nested failure")
                            .build(),
                    ).build(),
            )
            val result = resultFuture.await()

            assertEquals(mapOf("aliased" to listOf(listOf("good", null))), result.getData())
            assertEquals(1, handlerCalls)
            assertEquals("Public nested failure", result.errors.single().message)
            assertEquals(listOf("aliased", 0, 1), result.errors.single().path)
        }

    @Test
    fun `wiring completes values with a request scope`() =
        runTest {
            val registry = SchemaParser().parse("type Query { greeting(prefix: String!): String! }")
            val source = UnExecutableSchemaGenerator.makeUnExecutableSchema(registry)
            val schema = ViaductAndGJSchema.fromGraphQLSchema(source).loweredSchema
            val key =
                ObjectEngineResult.GroundKey.of(
                    field = schema.requireObjectField("Query", "greeting"),
                    arguments = mapOf("prefix" to "hello"),
                )
            val root =
                ObjectEngineResult.of(
                    type = schema.requireQueryTypeDef(),
                    values = mapOf(key to "hello world"),
                )
            val executableSchema =
                SchemaGenerator().makeExecutableSchema(
                    registry,
                    RuntimeWiring.newRuntimeWiring().wiringFactory(Runtime2WiringFactory(schema)).build(),
                )

            val result =
                GraphQL.newGraphQL(executableSchema).build().executeAsync(
                    ExecutionInput.newExecutionInput()
                        .query("query(${'$'}prefix: String!) { message: greeting(prefix: ${'$'}prefix) }")
                        .variables(mapOf("prefix" to "hello"))
                        .root(Runtime2ExecutionSource(root, backgroundScope))
                        .build(),
                ).await()

            assertTrue(result.errors.isEmpty(), result.errors.joinToString { it.message })
            assertEquals(mapOf("message" to "hello world"), result.getData())
        }

    @Test
    fun `vanilla GraphQL execution completes a resolved OER tree`() =
        runTest {
            val world = TestWorld.fromSDL(SCHEMA).assumptions
            val friend =
                world.engineResultOf("User") {
                    "id" resolvesTo "user-2"
                    "role" resolvesTo "MEMBER"
                    "tags" resolvesTo emptyList<String>()
                    "friends" resolvesTo emptyList<Any>()
                }
            val user =
                world.engineResultOf("User") {
                    "id".resolvesTo("user-1", fieldCheckerResult = CheckerResult.Success)
                    "role" resolvesTo "ADMIN"
                    "tags" resolvesTo listOf("engineer", null)
                    "friends" resolvesTo listOf(friend)
                }
            val root =
                world.engineResultOf("Query") {
                    field("user", "id" to "user-1").resolvesTo(
                        value = user,
                        fieldCheckerResult = CheckerResult.Success,
                    )
                }
            val fixture =
                ExecutionTestFixture.fromResolvedRoot(
                    schemaSDL = SCHEMA,
                    schema = world.schema,
                    root = root,
                    requestScope = backgroundScope,
                )

            val result =
                fixture.runQueryAsync(
                    """
                query User(${'$'}id: ID!) {
                  account: user(id: ${'$'}id) {
                    id
                    role
                    tags
                    friends {
                      id
                      role
                    }
                  }
                }
                    """.trimIndent(),
                    variables = mapOf("id" to "user-1"),
                ).await()

            assertTrue(result.errors.isEmpty(), result.errors.joinToString { it.message })
            assertEquals(
                mapOf(
                    "account" to
                        mapOf(
                            "id" to "user-1",
                            "role" to "ADMIN",
                            "tags" to listOf("engineer", null),
                            "friends" to
                                listOf(
                                    mapOf(
                                        "id" to "user-2",
                                        "role" to "MEMBER",
                                    ),
                                ),
                        ),
                ),
                result.getData(),
            )
        }

    @Test
    fun `GraphQL completion enforces field and type checker errors`() =
        runTest {
            val world = TestWorld.fromSDL(CHECKER_SCHEMA).assumptions
            val completionOnlyDenial = TestCheckerError("field denied", resolverError = false)
            val typeDenial = TestCheckerError("type denied")
            val listDenial = TestCheckerError("list item denied")
            val protectedType = world.schema.requireType("Protected") as ViaductSchema.Object
            val textKey =
                ObjectEngineResult.GroundKey.of(
                    world.schema.requireObjectField("Protected", "text"),
                    emptyMap(),
                )

            fun protected(
                text: String,
                typeCheckerResult: CheckerResult?,
            ): ObjectEngineResult =
                ObjectEngineResult.of(
                    type = protectedType,
                    typeCheckerResult = Promise.of(typeCheckerResult),
                    values = mapOf(textKey to text),
                )
            val listField = world.schema.requireObjectField("Query", "listTypeDenied")
            val list =
                ListEngineResult.of(
                    typeExpr = listField.outputType.unwrapList()!!,
                    values = listOf(protected("visible", null), protected("secret", listDenial)),
                )
            val root =
                world.engineResultOf("Query") {
                    "fieldDenied".resolvesTo("secret", completionOnlyDenial)
                    "typeDenied" resolvesTo protected("secret", typeDenial)
                    "listTypeDenied" resolvesTo list
                }
            val fixture =
                ExecutionTestFixture.fromResolvedRoot(
                    schemaSDL = CHECKER_SCHEMA,
                    schema = world.schema,
                    root = root,
                    requestScope = backgroundScope,
                )

            val result = fixture.runQueryAsync("{ fieldDenied typeDenied { text } listTypeDenied { text } }").await()

            assertEquals(
                mapOf(
                    "fieldDenied" to null,
                    "typeDenied" to null,
                    "listTypeDenied" to listOf(mapOf("text" to "visible"), null),
                ),
                result.getData(),
            )
            assertEquals(
                setOf(
                    listOf("fieldDenied"),
                    listOf("typeDenied"),
                    listOf("listTypeDenied", 1),
                ),
                result.errors.map { error -> error.path }.toSet(),
            )
        }

    @Test
    fun `final completion denial does not wait for the raw value`() =
        runTest {
            val world = TestWorld.fromSDL("type Query { value: String }").assumptions
            val key =
                ObjectEngineResult.GroundKey.of(
                    world.schema.requireObjectField("Query", "value"),
                    emptyMap(),
                )
            val denial = TestCheckerError("completion denied")
            val root = ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
            val cell = root.reserveCell(key)
            cell.value
            cell.setActivated(true)
            cell.fieldCheckerResult.complete(denial)
            val fixture =
                ExecutionTestFixture.fromResolvedRoot(
                    schemaSDL = "type Query { value: String }",
                    schema = world.schema,
                    root = root,
                    requestScope = backgroundScope,
                    isFieldCheckerFinal = world.resolverRegistry::isFieldCheckerFinal,
                )

            val result = fixture.runQueryAsync("{ value }").await()

            assertEquals(mapOf("value" to null), result.getData())
            assertEquals(listOf("value"), result.errors.single().path)
            assertTrue(result.errors.single().message.contains("completion denied"))
            assertFalse(cell.value.isCompleted)
        }

    @ParameterizedTest(name = "value resolved before completion={0}")
    @ValueSource(booleans = [true, false])
    fun `completion withholds the value when combining exempted errors throws`(resolvedBefore: Boolean) =
        runTest {
            val sdl = "type Query { item: Item } type Item { name: String }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val item =
                ObjectEngineResult.of(
                    type = world.schema.requireType("Item") as ViaductSchema.Object,
                    typeCheckerResult = Promise.of(ExemptDenial("type denied") { throw IllegalStateException("combine failed") }),
                    values = mapOf(ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Item", "name"), emptyMap()) to "classified"),
                )
            val root = ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
            val cell = root.reserveCell(ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Query", "item"), emptyMap()))
            cell.setActivated(true)
            cell.fieldCheckerResult.complete(ExemptDenial("field denied"))
            if (resolvedBefore) cell.value.set(item)
            val fixture =
                ExecutionTestFixture.fromResolvedRoot(
                    schemaSDL = sdl,
                    schema = world.schema,
                    root = root,
                    requestScope = backgroundScope,
                )

            val execution = fixture.runQueryAsync("{ item { name } }")
            assertEquals(resolvedBefore, execution.isDone)
            if (!resolvedBefore) cell.value.set(item)
            val result = execution.await()

            assertEquals(mapOf("item" to null), result.getData())
            assertEquals(listOf("item"), result.errors.single().path)
            assertTrue(result.errors.single().message.contains("combine failed"))
        }

    @ParameterizedTest(name = "field check={0}, type check={1}")
    @CsvSource(
        "THROWS, THROWS",
        "THROWS, SUCCEEDS",
        "THROWS, ALLOWS",
        "SUCCEEDS, THROWS",
        "ALLOWS, THROWS",
    )
    fun `the error of a checker that throws decides without combine and the type checker's wins`(
        fieldOutcome: CheckOutcome,
        typeOutcome: CheckOutcome,
    ) = runTest {
        val sdl = "type Query { item: Item } type Item { name: String }"
        val world = TestWorld.fromSDL(sdl).assumptions
        var combineCalls = 0

        fun result(outcome: CheckOutcome): CheckerResult =
            when (outcome) {
                CheckOutcome.THROWS -> FailedCheck(IllegalStateException("checker failed"))
                CheckOutcome.SUCCEEDS -> CheckerResult.Success
                CheckOutcome.ALLOWS ->
                    ExemptDenial("exempt") {
                        combineCalls++
                        ExemptDenial("combined")
                    }
            }
        val fieldResult = result(fieldOutcome)
        val typeResult = result(typeOutcome)
        val item =
            ObjectEngineResult.of(
                type = world.schema.requireType("Item") as ViaductSchema.Object,
                typeCheckerResult = Promise.of(typeResult),
                values = mapOf(ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Item", "name"), emptyMap()) to "classified"),
            )
        val key = ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Query", "item"), emptyMap())
        val root =
            ObjectEngineResult.of(
                type = world.schema.requireQueryTypeDef(),
                values = mapOf(key to item),
                fieldCheckerResults = mapOf(key to fieldResult),
            )
        val fixture =
            ExecutionTestFixture.fromResolvedRoot(
                schemaSDL = sdl,
                schema = world.schema,
                root = root,
                requestScope = backgroundScope,
            )

        val completed = fixture.runQueryAsync("{ item { name } }").await()
        val resolverRead = root.getCell(key).awaitCheckedValue(isFieldCheckerFinal = false) { it.isErrorForResolver(CheckerResultContext()) }

        assertEquals(mapOf("item" to null), completed.getData())
        assertEquals(listOf("item"), completed.errors.single().path)
        val expected = if (typeOutcome == CheckOutcome.THROWS) typeResult else fieldResult
        assertSame(expected.asError!!.error, assertInstanceOf(ErrorEngineResult::class.java, resolverRead).errorData.cause)
        assertEquals(0, combineCalls)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `completion reports the combined denial in either completion order`(denialFirst: Boolean) =
        runTest {
            val sdl = "type Query { value: Value } type Value { text: String }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val key =
                ObjectEngineResult.GroundKey.of(
                    world.schema.requireObjectField("Query", "value"),
                    emptyMap(),
                )
            val typeDenial = TestCheckerError("type denied", combined = TestCheckerError("combined denied"))
            val value =
                ObjectEngineResult.of(
                    type = world.schema.requireType("Value") as ViaductSchema.Object,
                    typeCheckerResult = Promise.of(typeDenial),
                )
            val root = ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
            val cell = root.reserveCell(key)
            cell.value
            cell.setActivated(true)
            val completions =
                listOf(
                    { cell.fieldCheckerResult.complete(TestCheckerError("field denied")) },
                    { cell.value.set(value) },
                )
            val fixture =
                ExecutionTestFixture.fromResolvedRoot(
                    schemaSDL = sdl,
                    schema = world.schema,
                    root = root,
                    requestScope = backgroundScope,
                )

            val response = fixture.runQueryAsync("{ value { text } }")
            (if (denialFirst) completions else completions.reversed()).forEach { complete ->
                complete()
                // Lets completion observe this slot before the next one completes.
                yield()
            }
            val result = response.await()

            assertEquals(mapOf("value" to null), result.getData())
            assertEquals(listOf("value"), result.errors.single().path)
            assertTrue(result.errors.single().message.contains("combined denied"), result.errors.single().message)
        }

    @Test
    fun `request cancellation releases a denied field that still waits for its value`() =
        runTest {
            val sdl = "type Query { value: Value } type Value { text: String }"
            val world = TestWorld.fromSDL(sdl).assumptions
            val key =
                ObjectEngineResult.GroundKey.of(
                    world.schema.requireObjectField("Query", "value"),
                    emptyMap(),
                )
            val root = ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
            val cell = root.reserveCell(key)
            cell.value
            cell.setActivated(true)
            cell.fieldCheckerResult.complete(TestCheckerError("field denied"))
            val requestJob = Job()
            val fixture =
                ExecutionTestFixture.fromResolvedRoot(
                    schemaSDL = sdl,
                    schema = world.schema,
                    root = root,
                    requestScope = CoroutineScope(coroutineContext + requestJob),
                )
            val response = fixture.runQueryAsync("{ value { text } }")
            testScheduler.runCurrent()
            assertFalse(response.isDone)

            requestJob.cancel()
            testScheduler.runCurrent()

            assertTrue(response.isDone)
            assertFalse(cell.value.isCompleted)
        }

    @Test
    fun `source Node fields complete directly from resolved node results`() =
        runTest {
            val world = TestWorld.fromSDL(NODE_SCHEMA).assumptions
            val user =
                world.engineResultOf("User") {
                    "id" resolvesTo "user-1"
                    "name" resolvesTo "Ada"
                }
            val root =
                world.engineResultOf("Query") {
                    field("node", "id" to "user-1") resolvesTo user
                }
            val fixture =
                ExecutionTestFixture.fromResolvedRoot(
                    schemaSDL = NODE_SCHEMA,
                    schema = world.schema,
                    root = root,
                    requestScope = backgroundScope,
                )

            val result =
                fixture.runQueryAsync(
                    """
                query {
                  node(id: "user-1") {
                    id
                    ... on User {
                      name
                    }
                  }
                }
                    """.trimIndent(),
                ).await()

            assertTrue(result.errors.isEmpty(), result.errors.joinToString { it.message })
            assertEquals(
                mapOf(
                    "node" to
                        mapOf(
                            "id" to "user-1",
                            "name" to "Ada",
                        ),
                ),
                result.getData(),
            )
        }

    private fun Assumptions.items(size: Int): List<ObjectEngineResult> = List(size) { index -> engineResultOf("Item") { "name" resolvesTo "item-$index" } }

    private fun Any?.completedObjects(): List<ObjectEngineResult> = (this as List<*>).map { (it as Runtime2ExecutionSource).objectResult }

    private fun fetchValues(
        sdl: String,
        schema: ViaductSchema,
        root: ObjectEngineResult,
        requestScope: CoroutineScope,
        operation: OperationDefinition.Operation = OperationDefinition.Operation.QUERY,
    ): Any? {
        val sourceSchema = UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(sdl))
        val executable = Runtime2WiringFactory(schema).wire(sourceSchema)
        val field = executable.queryType.getFieldDefinition("values")
        val environment = DataFetchingEnvironmentImpl.newDataFetchingEnvironment()
            .source(Runtime2ExecutionSource(root, requestScope))
            .arguments(emptyMap())
            .fieldDefinition(field)
            .graphQLSchema(executable)
            .executionId(ExecutionId.generate())
            .mergedField(MergedField.newMergedField(Field.newField(field.name).build()).build())
            .operationDefinition(OperationDefinition.newOperationDefinition().operation(operation).build())
            .executionStepInfo(
                ExecutionStepInfo.newExecutionStepInfo()
                    .type(field.type)
                    .path(ResultPath.rootPath().segment("values"))
                    .build(),
            )
            .build()
        return executable.codeRegistry.getDataFetcher(executable.queryType, field).get(environment)
    }

    private companion object {
        const val ITEMS_SCHEMA = "type Query { values: [Item] } type Item { name: String }"

        val SCHEMA =
            """
            enum Role {
              ADMIN
              MEMBER
            }

            type Query {
              user(id: ID!, greeting: String = "hello"): User!
            }

            type User {
              id: ID!
              role: Role!
              tags: [String]
              friends: [User!]!
            }
            """.trimIndent()

        val NODE_SCHEMA =
            """
            interface Node {
              id: ID!
            }

            type User implements Node {
              id: ID!
              name: String!
            }

            type Query {
              node(id: ID!): Node
            }
            """.trimIndent()

        val CHECKER_SCHEMA =
            """
            type Query {
              fieldDenied: String
              typeDenied: Protected
              listTypeDenied: [Protected]
            }

            type Protected {
              text: String
            }
            """.trimIndent()
    }
}

private class TestCheckerError(
    message: String,
    private val resolverError: Boolean = true,
    private val combined: CheckerResult.Error? = null,
) : CheckerResult.Error {
    override val error: Exception = SecurityException(message)

    override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = resolverError

    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = combined ?: this
}
