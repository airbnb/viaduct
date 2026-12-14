@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import graphql.incremental.DeferPayload
import graphql.incremental.DelayedIncrementalPartialResult
import graphql.incremental.IncrementalExecutionResult
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.ResolveSelectionSetOptions
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.ResolverType
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.FeatureTest
import viaduct.engine.api.mocks.MockNodeBatchResolverExecutor
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.mocks.runStandardViaductFeatureTest
import viaduct.engine.api.spi.CoroutineInterop
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.engine.runtime.execution.DefaultCoroutineInterop
import viaduct.engine.runtime2.airbnb.Engine2ResolverRegistryFactory
import viaduct.engine.runtime2.bootstrap.dispatcherRegistryInputs
import viaduct.engine.runtime2.bootstrap.resolverRegistryOf
import viaduct.graphql.test.assertJson
import viaduct.service.api.spi.FlagManager
import viaduct.service.runtime.StandardViaduct

class Engine2NodeBatchingTest {
    @ParameterizedTest(name = "ENGINE2_BATCHING={0}")
    @ValueSource(booleans = [false, true])
    fun `node batching preserves each product's selections and result`(batchingEnabled: Boolean) {
        val products = mapOf(
            "p17" to mapOf("url" to "/maps/coastal", "caption" to "Coastal trails"),
            "p42" to mapOf("url" to "/gear/flask"),
        )
        val resolverCalls = mutableListOf<List<ProductRequest>>()

        withSelectiveProductService(
            batchingEnabled = batchingEnabled,
            labelFromCaption = { caption -> "Featured: $caption" },
            resolveBatch = { requests ->
                resolverCalls += requests
                // Return results in reverse order to check that routing follows the request.
                requests.asReversed().associateWith { request ->
                    products.getValue(request.id).filterKeys { it in request.fields }
                }
            },
        ) {
            runQueryWithin("""{ map: product(id: "p17") { url label } flask: product(id: "p42") { url } }""")
                .assertJson(
                    """
                    {data: {
                      map: {url: "/maps/coastal", label: "Featured: Coastal trails"},
                      flask: {url: "/gear/flask"}
                    }}
                    """.trimIndent(),
                )
        }

        assertEquals(
            listOf(
                ProductRequest("p17", setOf("url", "caption")),
                ProductRequest("p42", setOf("url")),
            ),
            resolverCalls.flatten().sortedBy { it.id },
        )
        val expectedBatchSizes = if (batchingEnabled) listOf(2) else listOf(1, 1)
        assertEquals(expectedBatchSizes, resolverCalls.map { it.size })
    }

    @Test
    fun `non-batching node executors retain independent immediate calls`() {
        var calls = 0
        val module = EngineTestModule(
            "extend type Query { product(key: Int!): Product @resolver } type Product implements Node { id: ID!, url: String }",
        ) {
            field("Query" to "product") {
                resolver {
                    fn { _, _, _, _, context -> context.createNodeReference("same-product", schema.schema.getObjectType("Product")) }
                }
            }
            type("Product") {
                nodeUnbatchedExecutor { _, _, _ ->
                    calls += 1
                    createEngineObjectData("Product", mapOf("url" to "url"))
                }
            }
        }

        module.withBatchedEngine { service ->
            service.executeQuery("{ first: product(key: 1) { url } second: product(key: 2) { url } }")
                .assertJson("""{data: {first: {url: "url"}, second: {url: "url"}}}""")
        }
        assertEquals(2, calls, "Immediate node work must retain its own receiver lifetime")
    }

    @ParameterizedTest(name = "remote={0}, resolverSupportsBatching={1}")
    @CsvSource(
        "true, true", // Remote resolvers dispatch immediately even if they support batching.
        "false, false", // Local resolvers that do not support batching also dispatch immediately.
    )
    fun `immediate selective node lookups use the ordinary converter`(
        isRemote: Boolean,
        resolverSupportsBatching: Boolean,
    ) {
        var ordinaryProductConversions = 0
        var sharedNodeConversions = 0

        withProductSelectionConverters(
            isRemote = isRemote,
            resolverSupportsBatching = resolverSupportsBatching,
            url = "/gear/flask",
            onOrdinaryProductConversion = { ordinaryProductConversions++ },
            onSharedNodeConversion = { sharedNodeConversions++ },
        ) { viaduct ->
            viaduct.executeQuery("{ product { url } }")
                .assertJson("""{data: {product: {url: "/gear/flask"}}}""")
        }

        // Query.product and the Product node resolver each receive converted selections.
        assertEquals(2, ordinaryProductConversions)
        assertEquals(0, sharedNodeConversions)
    }

    @Test
    fun `remote node resolvers wait for their query callbacks with batching enabled`() {
        val priceLookupStarted = CompletableDeferred<Unit>()
        val releasePriceLookup = CompletableDeferred<Unit>()
        val pricesByProductId = mapOf("camp-mug" to 17, "headlamp" to 29)

        withProductAndPriceService(
            resolveQueryPrice = { productId ->
                priceLookupStarted.complete(Unit)
                releasePriceLookup.await()
                pricesByProductId.getValue(productId)
            },
            resolveRemoteNode = { productId, remoteContext ->
                val callbackResult = remoteContext.awaitQuery("""price(id: "$productId")""")
                mapOf("price" to callbackResult.get("price"))
            },
        ) { viaduct ->
            val response = async {
                viaduct.executeQuery(
                    """{ mug: product(id: "camp-mug") { price } lamp: product(id: "headlamp") { price } }""",
                )
            }

            priceLookupStarted.await()
            try {
                assertFalse(response.isCompleted)
            } finally {
                releasePriceLookup.complete(Unit)
            }
            response.await().assertJson("""{data: {mug: {price: 17}, lamp: {price: 29}}}""")
        }
    }

    @Test
    fun `deferred node lookups share a batch without delaying the initial response`() {
        val prices = mapOf("compass" to 18, "headlamp" to 32)
        val idsInFirstResolverCall = CompletableDeferred<List<String>>()
        val allowNodeResolverToReturn = CompletableDeferred<Unit>()

        withBatchedProductListService(
            status = "ready",
            productIds = listOf("compass", "headlamp"),
            resolveProductBatch = { ids ->
                idsInFirstResolverCall.complete(ids)
                allowNodeResolverToReturn.await()
                ids.asReversed().associateWith { id -> mapOf("price" to prices.getValue(id)) }
            },
        ) { viaduct ->
            // The initial response must arrive while the node resolver is still blocked.
            val initial = viaduct.executeIncrementally("""{ status ... @defer(label: "prices") { products { price } } }""")
            val deferred = try {
                initial.assertDataAndNoErrors(mapOf("status" to "ready"))
                assertEquals(
                    listOf("compass", "headlamp"),
                    idsInFirstResolverCall.await().sorted(),
                    "Both nodes should reach the resolver in one call",
                )

                initial.subscribeToNextPayload().next.also {
                    assertFalse(it.isCompleted, "The deferred response still needs the node results")
                }
            } finally {
                allowNodeResolverToReturn.complete(Unit)
            }

            deferred.await().assertFinalDeferPayload(
                label = "prices",
                path = emptyList(),
                data = mapOf("products" to listOf(mapOf("price" to 18), mapOf("price" to 32))),
            )
        }
    }

    private fun withProductSelectionConverters(
        isRemote: Boolean,
        resolverSupportsBatching: Boolean,
        url: String,
        onOrdinaryProductConversion: () -> Unit,
        onSharedNodeConversion: () -> Unit,
        test: suspend CoroutineScope.(StandardViaduct) -> Unit,
    ) {
        val fields = EngineTestModule(
            "extend type Query { product: Product @resolver } type Product implements Node { id: ID!, url: String }",
        ) {
            field("Query" to "product") {
                resolver {
                    fn { _, _, _, _, context -> context.createNodeReference("p1", schema.schema.getObjectType("Product")) }
                }
            }
        }
        val product = fields.fullSchema.schema.getObjectType("Product")
        val productExecutor = MockNodeBatchResolverExecutor("Product", isSelective = true) { selectors, _ ->
            selectors.associateWith { Result.success(createEngineObjectData(product, mapOf("url" to url))) }
        }
        val executor = object : NodeResolverExecutor by productExecutor {
            override val isBatching = resolverSupportsBatching
            override val metadata = ResolverMetadata.forModern("Product", ResolverType.NODE).copy(isRemote = isRemote)
        }
        val factory = Engine2ResolverRegistryFactory { fullSchema, schemas, dispatchers, selectivity ->
            val inputs = dispatcherRegistryInputs(
                fullSchema,
                schemas,
                dispatchers,
                selectivity,
                selectionSetConverter = { demand, type, _ ->
                    if (type.name == "Product") onOrdinaryProductConversion()
                    demand.toEngineSelectionSet(type, fullSchema)
                },
                nodeSelectionSetConverter = { demand, type, _ ->
                    onSharedNodeConversion()
                    demand.toNodeSelectionSet(type, fullSchema)
                },
            )
            resolverRegistryOf(
                schema = schemas,
                fieldResolvers = inputs.fieldResolvers,
                nodeResolvers = inputs.nodeResolvers,
                fieldCheckers = inputs.fieldCheckers,
                typeCheckers = inputs.typeCheckers,
                variableProviders = inputs.variableProviders,
            )
        }

        EngineTestModule(
            fullSchema = fields.fullSchema,
            fieldResolverExecutors = fields.fieldResolverExecutors,
            nodeResolverExecutors = listOf("Product" to executor),
        ).withBatchedEngine(configure = { withEngine2ResolverRegistryFactory(factory) }, block = test)
    }

    private data class ProductRequest(val id: String, val fields: Set<String>)

    private fun withSelectiveProductService(
        batchingEnabled: Boolean,
        labelFromCaption: (String) -> String,
        resolveBatch: (List<ProductRequest>) -> Map<ProductRequest, Map<String, Any?>>,
        test: FeatureTest.() -> Unit,
    ) {
        EngineTestModule(
            """
            extend type Query { product(id: ID!): Product @resolver }
            type Product implements Node { id: ID!, url: String, caption: String, label: String @resolver }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { arguments, _, _, _, context ->
                        context.createNodeReference(arguments.getValue("id") as String, schema.schema.getObjectType("Product"))
                    }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = true) { selectors, _ ->
                    val requests = selectors.map { selector ->
                        ProductRequest(selector.id, selector.selections.selections().map { it.fieldName }.toSet().intersect(setOf("url", "caption")))
                    }
                    val selectorsByRequest = requests.zip(selectors).toMap()
                    resolveBatch(requests).mapKeys { (request, _) -> selectorsByRequest.getValue(request) }
                        .mapValues { (_, fields) -> Result.success(createEngineObjectData(objectType, fields)) }
                }
            }
            field("Product" to "label") {
                resolver {
                    objectSelections("caption")
                    fn { _, product, _, _, _ -> labelFromCaption(product.get("caption") as String) }
                }
            }
        }.withNodeBatching(batchingEnabled, test)
    }

    private fun withProductAndPriceService(
        resolveQueryPrice: suspend (String) -> Int,
        resolveRemoteNode: suspend (String, EngineExecutionContext) -> Map<String, Any?>,
        test: suspend CoroutineScope.(StandardViaduct) -> Unit,
    ) {
        val fields = EngineTestModule(
            """
            extend type Query { product(id: ID!): Product @resolver price(id: ID!): Int @resolver }
            type Product implements Node { id: ID!, price: Int }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { arguments, _, _, _, context ->
                        context.createNodeReference(arguments.getValue("id") as String, schema.schema.getObjectType("Product"))
                    }
                }
            }
            field("Query" to "price") {
                resolver { fn { args, _, _, _, _ -> resolveQueryPrice(args.getValue("id") as String) } }
            }
        }
        val product = fields.fullSchema.schema.getObjectType("Product")
        val callbackExecutor = MockNodeBatchResolverExecutor("Product") { selectors, context ->
            selectors.associateWith { selector ->
                Result.success(createEngineObjectData(product, resolveRemoteNode(selector.id, context)))
            }
        }
        val remoteExecutor = object : NodeResolverExecutor by callbackExecutor {
            override val metadata = ResolverMetadata.forModern("Product", ResolverType.NODE).copy(isRemote = true)
        }
        EngineTestModule(
            fullSchema = fields.fullSchema,
            fieldResolverExecutors = fields.fieldResolverExecutors,
            nodeResolverExecutors = listOf("Product" to remoteExecutor),
        ).withBatchedEngine(block = test)
    }

    private suspend fun EngineExecutionContext.awaitQuery(query: String) =
        resolveSelectionSet(engineSelectionSetFactory.engineSelectionSet("Query", query, emptyMap()), ResolveSelectionSetOptions.DEFAULT)

    private fun withBatchedProductListService(
        status: String,
        productIds: List<String>,
        resolveProductBatch: suspend (List<String>) -> Map<String, Map<String, Any?>>,
        test: suspend CoroutineScope.(StandardViaduct) -> Unit,
    ) {
        EngineTestModule(
            """
            extend type Query { status: String @resolver products: [Product!]! @resolver }
            type Product implements Node { id: ID!, price: Int }
            """.trimIndent(),
        ) {
            fieldWithValue("Query" to "status", status)
            field("Query" to "products") {
                resolver {
                    fn { _, _, _, _, context ->
                        productIds.map { id -> context.createNodeReference(id, schema.schema.getObjectType("Product")) }
                    }
                }
            }
            type("Product") {
                nodeBatchedExecutor { selectors, _ ->
                    val selectorsById = selectors.associateBy { it.id }
                    resolveProductBatch(selectors.map { it.id }).mapKeys { (id, _) -> selectorsById.getValue(id) }
                        .mapValues { (_, fields) -> Result.success(createEngineObjectData(objectType, fields)) }
                }
            }
        }.withBatchedEngine(block = test)
    }

    private fun IncrementalExecutionResult.assertDataAndNoErrors(data: Map<String, Any?>) {
        assertTrue(errors.isEmpty(), errors.toString())
        assertEquals(data, getData<Map<String, Any?>>())
    }

    private fun DelayedIncrementalPartialResult.assertFinalDeferPayload(
        label: String,
        path: List<Any>,
        data: Map<String, Any?>,
    ) {
        val payload = assertInstanceOf(DeferPayload::class.java, incremental.single())
        assertTrue(payload.errors.isEmpty(), payload.errors.toString())
        assertEquals(label, payload.label)
        assertEquals(path, payload.path)
        assertEquals(data, payload.getData<Map<String, Any?>>())
        assertFalse(hasNext())
    }

    private fun EngineTestModule.withNodeBatching(
        batchingEnabled: Boolean,
        block: FeatureTest.() -> Unit,
    ) {
        val defaults = EngineConfiguration.featureTestDefault
        val flags = object : FlagManager by defaults.flagManager {
            override fun isEnabled(flag: FlagManager.Flag): Boolean = if (flag == FlagManager.Flags.ENGINE2_BATCHING) batchingEnabled else defaults.flagManager.isEnabled(flag)
        }
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val interop = object : CoroutineInterop by DefaultCoroutineInterop {
                override fun <T> enterThreadLocalCoroutineContext(
                    callerContext: CoroutineContext,
                    block: suspend CoroutineScope.() -> T,
                ): CompletableFuture<T> = DefaultCoroutineInterop.enterThreadLocalCoroutineContext(dispatcher.executor, callerContext, block)
            }
            runStandardViaductFeatureTest(
                engine2Enabled = true,
                engineConfig = defaults.copy(flagManager = flags, coroutineInterop = interop),
            ) { block() }
        }
    }
}
