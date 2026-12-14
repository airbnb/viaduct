@file:OptIn(viaduct.apiannotations.InternalApi::class)

package viaduct.engine.runtime.execution

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.invocationContextFor
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.fetchAs
import viaduct.graphql.test.assertJson

@ExperimentalCoroutinesApi
interface BatchNodeResolverContract : QueryExecutionContract {
    /** Whether ready lookups of one node type share a batch resolver call and its results. */
    val sharesNodeBatches: Boolean get() = true

    companion object {
        val schemaSDL = """
            extend type Query {
                baz: Baz
                bazList: [Baz!]!
            }
            type Baz implements Node {
                id: ID!
                x: Int
                x2: String
                anotherBaz: Baz
            }
        """.trimIndent()
    }

    @Test
    fun `node batch resolver returns value`() {
        EngineTestModule(schemaSDL) {
            field("Query" to "baz") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        ctx.createNodeReference("1", schema.schema.getObjectType("Baz"))
                    }
                }
            }
            type("Baz") {
                nodeBatchedExecutor { selectors, _ ->
                    assert(selectors.size == 1) { "Expected exactly 1 ctx" }
                    selectors.associateWith { selector ->
                        Result.success(
                            createEngineObjectData(
                                objectType,
                                mapOf("id" to selector.id, "x" to 20)
                            )
                        )
                    }
                }
            }
        }.runContractTest {
            runQuery("{baz {x}}")
                .assertJson("""{"data": {"baz": {"x": 20}}}""")
        }
    }

    @Test
    fun `node batch resolver batches`() {
        EngineTestModule(schemaSDL) {
            field("Query" to "bazList") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        (1..3).map { i ->
                            ctx.createNodeReference(i.toString(), schema.schema.getObjectType("Baz"))
                        }
                    }
                }
            }
            type("Baz") {
                nodeBatchedExecutor { selectors, _ ->
                    selectors.associateWith { selector ->
                        Result.success(
                            createEngineObjectData(
                                objectType,
                                mapOf(
                                    "id" to selector.id,
                                    "x" to selectors.size // x is the number of items in the batch, x > 1 indicates successful batching
                                )
                            )
                        )
                    }
                }
            }
        }.runContractTest {
            runQuery("{bazList {id x}}")
                .assertJson("""{"data": {"bazList": [{"id":"1", "x":3}, {"id":"2", "x":3}, {"id":"3", "x":3}]}}""")
        }
    }

    @Test
    fun `node batch resolver throws`() {
        EngineTestModule(schemaSDL) {
            field("Query" to "bazList") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        (1..3).map { i ->
                            ctx.createNodeReference(i.toString(), schema.schema.getObjectType("Baz"))
                        }
                    }
                }
            }
            type("Baz") {
                nodeBatchedExecutor { _, _ ->
                    throw RuntimeException("baz fail")
                }
            }
        }.runContractTest {
            val result = runQuery("{ bazList { x }}")
            assertEquals(null as Any?, result.getData())
            assertEquals(3, result.errors.size)
            result.errors.forEachIndexed { idx, error ->
                assertEquals(listOf("bazList", idx), error.path)
                assertTrue(error.message.contains("baz fail"))
                assertEquals("DataFetchingException", error.errorType.toString())
            }
        }
    }

    @Test
    fun `node batch resolver returns partial errors`() {
        EngineTestModule(schemaSDL) {
            field("Query" to "bazList") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        (1..3).map { i ->
                            ctx.createNodeReference(i.toString(), schema.schema.getObjectType("Baz"))
                        }
                    }
                }
            }
            type("Baz") {
                nodeBatchedExecutor { selectors, _ ->
                    selectors.associateWith { selector ->
                        if (selector.id == "2") {
                            Result.failure(IllegalArgumentException("Odd idx for ID: ${selector.id}"))
                        } else {
                            Result.success(
                                createEngineObjectData(
                                    objectType,
                                    mapOf("id" to selector.id)
                                )
                            )
                        }
                    }
                }
            }
        }.runContractTest {
            val result = runQuery("{ bazList { id }}")
            assertEquals(null as Any?, result.getData())
            assertEquals(1, result.errors.size)
            val error = result.errors[0]
            assertEquals(listOf("bazList", 1), error.path)
            assertTrue(error.message.contains("Odd idx for ID: 2"))
            assertEquals("DataFetchingException", error.errorType.toString())
        }
    }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `repeated references to a node reuse its batch result`(selective: Boolean) {
        val calls = CopyOnWriteArrayList<String>()
        EngineTestModule(
            "extend type Query { product(key: Int!): Product @resolver } type Product implements Node { id: ID!, url: String }",
        ) {
            field("Query" to "product") {
                resolver {
                    fn { _, _, _, _, ctx -> ctx.createNodeReference("same-product", schema.schema.getObjectType("Product")) }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = selective) { selectors, _ ->
                    calls += selectors.map { it.id }
                    selectors.associateWith { Result.success(createEngineObjectData(objectType, mapOf("url" to "shared-url"))) }
                }
            }
        }.runContractTest {
            runQuery("{ first: product(key: 1) { url } second: product(key: 2) { url } }")
                .assertJson("""{"data": {"first": {"url": "shared-url"}, "second": {"url": "shared-url"}}}""")
        }
        if (sharesNodeBatches) assertEquals(listOf("same-product"), calls.toList())
    }

    @Test
    fun `a failed selective node result is not reused for a narrower request`() {
        EngineTestModule(
            """
            extend type Query { product(id: ID!, key: Int!): Product @resolver }
            type Product implements Node { id: ID!, title: String, expensive: String }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { args, _, _, _, ctx -> ctx.createNodeReference(args.getValue("id") as String, schema.schema.getObjectType("Product")) }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = true) { selectors, _ ->
                    selectors.associateWith { selector ->
                        if (selector.selections.containsField("Product", "expensive")) {
                            Result.failure(IllegalStateException("expensive data unavailable"))
                        } else {
                            Result.success(createEngineObjectData(objectType, mapOf("title" to "title-${selector.id}")))
                        }
                    }
                }
            }
        }.runContractTest {
            val result = runQuery("""{ wide: product(id: "1", key: 1) { title expensive } narrow: product(id: "1", key: 2) { title } other: product(id: "2", key: 3) { title } }""")

            assertEquals(mapOf("wide" to null, "narrow" to mapOf("title" to "title-1"), "other" to mapOf("title" to "title-2")), result.getData())
            assertEquals(listOf(listOf("wide")), result.errors.map { it.path })
            assertTrue(result.errors.single().message.contains("expensive data unavailable"))
        }
    }

    @Test
    fun `an item failure in a node batch leaves sibling nodes and other fields intact`() {
        val calls = CopyOnWriteArrayList<List<String>>()
        EngineTestModule(
            """
            extend type Query { product(id: ID!): Product @resolver healthy: String @resolver }
            type Product implements Node { id: ID!, value: Int }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { args, _, _, _, ctx -> ctx.createNodeReference(args.getValue("id") as String, schema.schema.getObjectType("Product")) }
                }
            }
            type("Product") {
                nodeBatchedExecutor { selectors, _ ->
                    calls += selectors.map { it.id }
                    selectors.reversed().associateWith { selector ->
                        if (selector.id == "2") {
                            Result.failure(IllegalStateException("node 2 failed"))
                        } else {
                            Result.success(createEngineObjectData(objectType, mapOf("value" to selector.id.toInt() * 10)))
                        }
                    }
                }
            }
            fieldWithValue("Query" to "healthy", "healthy")
        }.runContractTest {
            val result = runQuery("""{ first: product(id: "1") { value } middle: product(id: "2") { value } last: product(id: "3") { value } healthy }""")

            assertEquals(mapOf("first" to mapOf("value" to 10), "middle" to null, "last" to mapOf("value" to 30), "healthy" to "healthy"), result.getData())
            assertEquals(listOf(listOf("middle")), result.errors.map { it.path })
            assertTrue(result.errors.single().message.contains("node 2 failed"))
        }
        if (sharesNodeBatches) assertTrue(calls.any { "2" in it && it.toSet().size > 1 }, "The failing node must belong to a shared call: $calls")
    }

    @ParameterizedTest(name = "cancellation thrown by the resolver={0}")
    @ValueSource(booleans = [false, true])
    fun `a thrown node batch failure fails each node and leaves other fields intact`(throwsCancellation: Boolean) {
        val failure = if (throwsCancellation) CancellationException("node batch cancelled itself") else IllegalStateException("node batch failed")
        val calls = CopyOnWriteArrayList<List<String>>()
        EngineTestModule(
            """
            extend type Query { product(id: ID!): Product @resolver healthy: String @resolver }
            type Product implements Node { id: ID!, value: Int }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { args, _, _, _, ctx -> ctx.createNodeReference(args.getValue("id") as String, schema.schema.getObjectType("Product")) }
                }
            }
            type("Product") {
                nodeBatchedExecutor { selectors, _ ->
                    calls += selectors.map { it.id }
                    throw failure
                }
            }
            fieldWithValue("Query" to "healthy", "healthy")
        }.runContractTest {
            val result = runQuery("""{ first: product(id: "1") { value } second: product(id: "2") { value } healthy }""")

            assertEquals(mapOf("first" to null, "second" to null, "healthy" to "healthy"), result.getData())
            assertEquals(setOf(listOf("first"), listOf("second")), result.errors.map { it.path }.toSet())
            assertEquals(2, result.errors.size)
            assertTrue(result.errors.all { it.message.contains(requireNotNull(failure.message)) })
        }
        if (sharesNodeBatches) assertTrue(calls.any { it.toSet().size > 1 }, "The failure must originate in a shared call: $calls")
    }

    @Test
    fun `node batch items run nested queries through distinct execution handles`() {
        val componentByKit = mapOf("trail-kit" to "compass", "camp-kit" to "lantern")
        val componentPrices = mapOf("compass" to 18, "lantern" to 32)
        val assemblyFee = 5
        val resolverCalls = CopyOnWriteArrayList<List<String>>()
        val kitExecutionHandles = ConcurrentHashMap<String, EngineExecutionContext.ExecutionHandle>()

        withProductNodeBatch(
            resolveBatch = { items ->
                resolverCalls += items.map { it.id }
                items.associateWith { item ->
                    val componentId = componentByKit[item.id]
                    val price = if (componentId == null) {
                        componentPrices.getValue(item.id)
                    } else {
                        kitExecutionHandles[item.id] = requireNotNull(item.context.executionHandle)
                        val component = item.context.query("""product(id: "$componentId") { price }""")
                            .fetchAs<EngineObjectData.Sync>("product")
                        component.fetchAs<Int>("price") + assemblyFee
                    }
                    mapOf("price" to price)
                }
            },
        ) {
            withTimeout(
                """{ trailKit: product(id: "trail-kit") { price } campKit: product(id: "camp-kit") { price } }""",
                timeoutMillis = 2_000,
            ).assertJson("""{data: {trailKit: {price: 23}, campKit: {price: 37}}}""")
        }

        assertEquals(listOf("camp-kit", "compass", "lantern", "trail-kit"), resolverCalls.flatten().sorted())
        assertNotSame(kitExecutionHandles.getValue("trail-kit"), kitExecutionHandles.getValue("camp-kit"))

        if (sharesNodeBatches) {
            assertTrue(
                resolverCalls.any { it.containsAll(listOf("trail-kit", "camp-kit")) },
                "Both kit lookups should reach the resolver in one call",
            )
        }
    }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `a nested query can resolve a node still pending in the outer batch`(selective: Boolean) {
        val outerQuery = """
            {
              kit: product(id: "trail-kit") { price }
              directCompass: product(id: "compass") { price }
            }
        """.trimIndent()
        val innerQueryFromKit = """product(id: "compass") { price }"""
        val nodeBatches = CopyOnWriteArrayList<Set<String>>()

        withProductNodeBatch(
            selective = selective,
            resolveBatch = { items ->
                nodeBatches += items.map { it.id }.toSet()
                items.associateWith { item ->
                    when (item.id) {
                        "trail-kit" -> {
                            val compass = item.context.query(innerQueryFromKit)
                                .fetchAs<EngineObjectData.Sync>("product")
                            mapOf("price" to compass.fetchAs<Int>("price"))
                        }
                        "compass" -> mapOf("price" to 18)
                        else -> error("Unexpected product ID ${item.id}")
                    }
                }
            },
        ) {
            withTimeout(outerQuery, timeoutMillis = 2_000)
                .assertJson("""{data: {kit: {price: 18}, directCompass: {price: 18}}}""")
        }

        if (sharesNodeBatches) {
            val outerQueryBatch = setOf("trail-kit", "compass")
            val innerQueryBatch = setOf("compass")
            val actualBatchCounts = nodeBatches.groupingBy { it }.eachCount()

            assertEquals(mapOf(outerQueryBatch to 1, innerQueryBatch to 1), actualBatchCounts)
        }
    }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `node reads after a nested mutation observe its write`(selective: Boolean) {
        var storedVersion = 1
        EngineTestModule(
            """
            extend type Query { product: Product @resolver, versions: [Int] @resolver }
            extend type Mutation { setVersion(value: Int!): Product @resolver }
            type Product implements Node { id: ID!, version: Int }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { _, _, _, _, ctx -> ctx.createNodeReference("same-product", schema.schema.getObjectType("Product")) }
                }
            }
            field("Mutation" to "setVersion") {
                resolver {
                    fn { args, _, _, _, ctx ->
                        storedVersion = args.getValue("value") as Int
                        ctx.createNodeReference("same-product", schema.schema.getObjectType("Product"))
                    }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = selective) { selectors, _ ->
                    selectors.associateWith { Result.success(createEngineObjectData(objectType, mapOf("version" to storedVersion))) }
                }
            }
            field("Query" to "versions") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val query = ctx.engineSelectionSetFactory.engineSelectionSet("Query", "product { version }", emptyMap())
                        val mutation = ctx.engineSelectionSetFactory.engineSelectionSet("Mutation", "setVersion(value: 2) { version }", emptyMap())
                        val readBeforeMutation = (ctx.query(query).get("product") as EngineObjectData.Sync).get("version")
                        val mutationPayload = (ctx.mutation(mutation).get("setVersion") as EngineObjectData.Sync).get("version")
                        val readAfterMutation = (ctx.query(query).get("product") as EngineObjectData.Sync).get("version")
                        listOf(readBeforeMutation, mutationPayload, readAfterMutation)
                    }
                }
            }
        }.runContractTest {
            runQuery("{ versions }").assertJson("""{"data": {"versions": [1, 2, 2]}}""")
        }
    }

    @Test
    fun `a narrower selective request gets its own result after a partial wider result`() {
        val products = mapOf(
            "trail-map" to mapOf("sku" to "MAP-048", "title" to "Coastal Trail Map", "details" to "Waterproof"),
            "compass" to mapOf("sku" to "NAV-091"),
        )
        val titleFallbackReached = CompletableDeferred<Unit>()
        val nodeBatches = CopyOnWriteArrayList<Set<String>>()

        withProductNodeBatch(
            selective = true,
            beforeProductReference = { waitForFallbackTitle ->
                if (waitForFallbackTitle) titleFallbackReached.await()
            },
            resolveTitleField = {
                titleFallbackReached.complete(Unit)
                "Uncatalogued map"
            },
            resolveBatch = { items ->
                nodeBatches += items.map { it.id }.toSet()
                items.associateWith { item ->
                    // When asked for details, the node leaves title to the field resolver.
                    val suppliedFields = if ("details" in item.fields) item.fields - "title" else item.fields
                    products.getValue(item.id).filterKeys { it in suppliedFields }
                }
            },
        ) {
            withTimeout(
                """
                {
                  wide: product(id: "trail-map") { sku details title }
                  narrow: product(id: "trail-map", waitForFallbackTitle: true) { sku title }
                  other: product(id: "compass") { sku }
                }
                """.trimIndent(),
                timeoutMillis = 2_000,
            ).assertJson(
                """
                {data: {
                  wide: {sku: "MAP-048", details: "Waterproof", title: "Uncatalogued map"},
                  narrow: {sku: "MAP-048", title: "Coastal Trail Map"},
                  other: {sku: "NAV-091"}
                }}
                """.trimIndent(),
            )
        }

        if (sharesNodeBatches) {
            assertTrue(
                nodeBatches.any { it.containsAll(listOf("trail-map", "compass")) },
                "The wide lookup and the other product should reach the node resolver in one call",
            )
        }
    }

    @Test
    fun `excluded selection metadata distinguishes selective node requests`() {
        EngineTestModule(
            """
            extend type Query { product(slot: Int!): Product @resolver }
            type Product implements Node { id: ID!, title: String, notes: String }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { _, _, _, _, ctx -> ctx.createNodeReference("same-product", schema.schema.getObjectType("Product")) }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = true) { selectors, _ ->
                    selectors.associateWith { selector ->
                        val title = if ("notes" in selector.selections.conditionallyExcludedResultKeys()) "notes skipped" else "notes absent"
                        Result.success(createEngineObjectData(objectType, mapOf("title" to title)))
                    }
                }
            }
        }.runContractTest {
            runQuery("{ absent: product(slot: 1) { title } skipped: product(slot: 2) { title notes @skip(if: true) } }")
                .assertJson("""{"data": {"absent": {"title": "notes absent"}, "skipped": {"title": "notes skipped"}}}""")
        }
    }

    @Test
    fun `a field batch can read a node that depends on another item in that batch`() {
        val readyReads = AtomicInteger()
        val bothFieldInputsReady = CompletableDeferred<Unit>()
        val sourcesInEachBatch = CopyOnWriteArrayList<Set<FieldValueSource>>()

        val readNodeValue: suspend (EngineExecutionContext) -> Int = { context ->
            context.query("product { value }")
                .fetchAs<EngineObjectData.Sync>("product")
                .fetchAs<Int>("value")
        }

        withNodeAndFieldBatch(
            productId = "p1",
            resolveDirectNodeRead = readNodeValue,
            resolveNodeValue = { context ->
                context.query("value(source: RETURN_CONSTANT)").fetchAs<Int>("value")
            },
            valueQuerySelections = "ready",
            resolveReady = {
                // Hold each field invocation here until both have reached their required read.
                if (readyReads.incrementAndGet() == 2) bothFieldInputsReady.complete(Unit)
                bothFieldInputsReady.await()
                true
            },
            resolveValueBatch = { items ->
                sourcesInEachBatch += items.map { it.source }.toSet()
                items.associateWith { item ->
                    when (item.source) {
                        FieldValueSource.READ_NODE -> readNodeValue(item.context)
                        FieldValueSource.RETURN_CONSTANT -> 47
                    }
                }
            },
        ) {
            withTimeout(
                "{ directNodeRead batchedNodeRead: value(source: READ_NODE) }",
                timeoutMillis = 2_000,
            ).assertJson("""{data: {directNodeRead: 47, batchedNodeRead: 47}}""")
        }

        if (sharesNodeBatches) {
            assertEquals(
                setOf(FieldValueSource.READ_NODE, FieldValueSource.RETURN_CONSTANT),
                sourcesInEachBatch.first(),
                "The node read and the value it depends on should be in the same field batch",
            )
        }
    }

    @Test
    fun `concurrent top-level executions never combine node tenant inputs`() {
        val calls = CopyOnWriteArrayList<List<Pair<String, String>>>()
        val enteredRequests = ConcurrentHashMap.newKeySet<String>()
        val bothRequestsEntered = CompletableDeferred<Unit>()
        EngineTestModule(
            """
            extend type Query { product(id: ID!): Product @resolver }
            type Product implements Node { id: ID!, label: String }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { args, _, _, _, ctx -> ctx.createNodeReference(args.getValue("id") as String, schema.schema.getObjectType("Product")) }
                }
            }
            type("Product") {
                nodeBatchedExecutor { selectors, context ->
                    val inputs = selectors.map { selector -> (context.invocationContextFor(selector).requestContext as String) to selector.id }
                    calls += inputs
                    enteredRequests += inputs.map { it.first }
                    if (enteredRequests.size == 2) bothRequestsEntered.complete(Unit)
                    bothRequestsEntered.await()
                    selectors.associateWith { selector ->
                        Result.success(createEngineObjectData(objectType, mapOf("label" to "${context.invocationContextFor(selector).requestContext}-${selector.id}")))
                    }
                }
            }
        }.runContractTest {
            val (first, second) = runConcurrently("""{ one: product(id: "1") { label } two: product(id: "2") { label } }""", requestContexts = listOf("A", "B"))
            first.assertJson("""{"data": {"one": {"label": "A-1"}, "two": {"label": "A-2"}}}""")
            second.assertJson("""{"data": {"one": {"label": "B-1"}, "two": {"label": "B-2"}}}""")
        }
        assertTrue(calls.all { call -> call.map { it.first }.toSet().size == 1 }, "Node tenant calls must contain one request: $calls")
        if (sharesNodeBatches) {
            assertTrue(calls.any { call -> call.size > 1 && call.all { it.first == "A" } }, "Request A must form a node batch: $calls")
            assertTrue(calls.any { call -> call.size > 1 && call.all { it.first == "B" } }, "Request B must form a node batch: $calls")
        }
    }

    private fun withProductNodeBatch(
        selective: Boolean = false,
        beforeProductReference: suspend (Boolean) -> Unit = {},
        resolveTitleField: (() -> String)? = null,
        resolveBatch: suspend (List<ProductBatchItem>) -> Map<ProductBatchItem, Map<String, Any?>>,
        test: QueryRunner.() -> Unit,
    ) {
        val titleDirective = if (resolveTitleField == null) "" else " @resolver"
        EngineTestModule(
            """
            extend type Query { product(id: ID!, waitForFallbackTitle: Boolean = false): Product @resolver }
            type Product implements Node { id: ID!, price: Int, sku: String, details: String, title: String$titleDirective }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { arguments, _, _, _, context ->
                        beforeProductReference(arguments["waitForFallbackTitle"] == true)
                        context.createNodeReference(arguments.getValue("id") as String, schema.schema.getObjectType("Product"))
                    }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = selective) { selectors, context ->
                    val items = selectors.map { selector ->
                        ProductBatchItem(
                            selector.id,
                            selector.selections.selections().map { it.fieldName }.toSet(),
                            context.invocationContextFor(selector),
                        )
                    }
                    val selectorsByItem = items.zip(selectors).toMap()
                    resolveBatch(items).mapKeys { (item, _) -> selectorsByItem.getValue(item) }
                        .mapValues { (_, fields) -> Result.success(createEngineObjectData(objectType, fields)) }
                }
            }
            if (resolveTitleField != null) {
                field("Product" to "title") {
                    resolver { fn { _, _, _, _, _ -> resolveTitleField() } }
                }
            }
        }.runContractTest(block = test)
    }

    private fun withNodeAndFieldBatch(
        productId: String,
        resolveDirectNodeRead: suspend (EngineExecutionContext) -> Int,
        resolveNodeValue: suspend (EngineExecutionContext) -> Int,
        valueQuerySelections: String,
        resolveReady: suspend () -> Boolean,
        resolveValueBatch: suspend (List<ValueBatchItem>) -> Map<ValueBatchItem, Int>,
        test: QueryRunner.() -> Unit,
    ) {
        EngineTestModule(
            """
            extend type Query {
              directNodeRead: Int @resolver
              product: Product @resolver
              value(source: ValueSource!): Int @resolver
              ready: Boolean @resolver
            }
            enum ValueSource { READ_NODE RETURN_CONSTANT }
            type Product implements Node { id: ID!, value: Int }
            """.trimIndent(),
        ) {
            field("Query" to "directNodeRead") {
                resolver { fn { _, _, _, _, context -> resolveDirectNodeRead(context) } }
            }
            field("Query" to "product") {
                resolver {
                    fn { _, _, _, _, context ->
                        context.createNodeReference(productId, schema.schema.getObjectType("Product"))
                    }
                }
            }
            field("Query" to "ready") {
                resolver { fn { _, _, _, _, _ -> resolveReady() } }
            }
            field("Query" to "value") {
                resolver {
                    querySelections(valueQuerySelections)
                    fn { selectors, context ->
                        val items = selectors.map { selector ->
                            ValueBatchItem(
                                FieldValueSource.valueOf(selector.arguments.getValue("source") as String),
                                context.invocationContextFor(selector),
                            )
                        }
                        val values = resolveValueBatch(items)
                        selectors.zip(items).associate { (selector, item) -> selector to Result.success(values.getValue(item)) }
                    }
                }
            }
            type("Product") {
                nodeBatchedExecutor { selectors, context ->
                    selectors.associateWith { selector ->
                        val value = resolveNodeValue(context.invocationContextFor(selector))
                        Result.success(createEngineObjectData(objectType, mapOf("value" to value)))
                    }
                }
            }
        }.runContractTest(block = test)
    }

    private suspend fun EngineExecutionContext.query(selections: String): EngineObjectData.Sync = query(engineSelectionSetFactory.engineSelectionSet("Query", selections, emptyMap()))
}

private data class ProductBatchItem(val id: String, val fields: Set<String>, val context: EngineExecutionContext)

private enum class FieldValueSource { READ_NODE, RETURN_CONSTANT }

private data class ValueBatchItem(val source: FieldValueSource, val context: EngineExecutionContext)
