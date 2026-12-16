@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.SimplePerformantInstrumentation
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters
import graphql.schema.DataFetcher
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.invocationContextFor
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockExecutorCodeInjector
import viaduct.engine.api.mocks.MockTenantModuleDSL
import viaduct.engine.api.mocks.fetchAs
import viaduct.engine.api.spi.CoroutineInterop
import viaduct.engine.runtime.execution.DefaultCoroutineInterop
import viaduct.engine.runtime.execution.mutation
import viaduct.engine.runtime.execution.query
import viaduct.engine.runtime2.execution.testing.runRuntime2FeatureTest
import viaduct.graphql.test.assertJson
import viaduct.service.api.ExecutionInput
import viaduct.service.api.SchemaId
import viaduct.service.api.spi.FlagManager
import viaduct.service.runtime.SchemaConfiguration
import viaduct.service.runtime.StandardViaduct

@OptIn(ExperimentalCoroutinesApi::class)
class MutationExecutionTest {
    @Test
    fun `the next mutation waits for an unbatched node resolver's child job`(): Unit =
        runTest(timeout = 10.seconds) {
            val versions = mapOf("compass" to 4, "lantern" to 11)
            val nodeChildStarted = CompletableDeferred<Unit>()
            val allowNodeChildToFinish = CompletableDeferred<Unit>()
            val nodeChildFinished = CompletableDeferred<Unit>()
            val nextMutationStarted = CompletableDeferred<Unit>()

            val viaduct = runtime2WithProductMutations(
                dispatcher = StandardTestDispatcher(testScheduler),
                batchNodeLookups = false,
                productIds = listOf("compass", "lantern"),
                resolveProductVersion = { id ->
                    if (id == "compass") {
                        // The resolver returns its version while its child job is still running.
                        CoroutineScope(currentCoroutineContext()).launch {
                            nodeChildStarted.complete(Unit)
                            allowNodeChildToFinish.await()
                            nodeChildFinished.complete(Unit)
                        }
                    }
                    versions.getValue(id)
                },
                sumVersions = { mutationContext ->
                    mutationContext.query("products { version }")
                        .fetchAs<List<EngineObjectData.Sync>>("products")
                        .sumOf { it.fetchAs<Int>("version") }
                },
                checkChild = {
                    nextMutationStarted.complete(Unit)
                    nodeChildFinished.isCompleted
                },
            )

            val response = backgroundScope.async {
                viaduct.executeQuery("mutation { sumVersions childFinished: checkChild }")
            }

            try {
                nodeChildStarted.await()
                runCurrent()
                assertFalse(nextMutationStarted.isCompleted, "The node resolver's child is still running")
            } finally {
                allowNodeChildToFinish.complete(Unit)
            }

            response.await().assertJson("""{data: {sumVersions: 15, childFinished: true}}""")
        }

    @Test
    fun `the next mutation can start while a batched node resolver's child job is running`(): Unit =
        runTest(timeout = 10.seconds) {
            val versions = mapOf("compass" to 4, "lantern" to 11)
            val launchedChild = CompletableDeferred<Job>()
            val allowChildToFinish = CompletableDeferred<Unit>()

            val viaduct = runtime2WithProductMutations(
                dispatcher = StandardTestDispatcher(testScheduler),
                batchNodeLookups = true,
                productIds = listOf("compass", "lantern"),
                resolveProductVersion = { id ->
                    if (id == "compass") {
                        val child = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                            allowChildToFinish.await()
                        }
                        launchedChild.complete(child)
                    }
                    versions.getValue(id)
                },
                sumVersions = { mutationContext ->
                    mutationContext.query("products { version }")
                        .fetchAs<List<EngineObjectData.Sync>>("products")
                        .sumOf { it.fetchAs<Int>("version") }
                },
                checkChild = { launchedChild.await().isActive },
            )

            try {
                viaduct.executeQuery("mutation { sumVersions childStillRunning: checkChild }")
                    .assertJson("""{data: {sumVersions: 15, childStillRunning: true}}""")
            } finally {
                allowChildToFinish.complete(Unit)
            }
        }

    @Test
    fun `the next mutation waits for the previous resolver's child job`(): Unit =
        runTest(timeout = 10.seconds) {
            val launchedJob = CompletableDeferred<Job>()
            val allowJobToFinish = CompletableDeferred<Unit>()
            val nextMutationStarted = CompletableDeferred<Unit>()

            val viaduct = runtime2WithWorkMutations(
                dispatcher = StandardTestDispatcher(testScheduler),
                startWork = {
                    val job = CoroutineScope(currentCoroutineContext()).launch {
                        allowJobToFinish.await()
                    }
                    launchedJob.complete(job)
                    "submitted"
                },
                checkWorkFinished = {
                    nextMutationStarted.complete(Unit)
                    val job = launchedJob.await()
                    job.isCompleted && !job.isCancelled
                },
            )

            val response = backgroundScope.async {
                viaduct.executeQuery("mutation { startWork checkWorkFinished }")
            }

            try {
                launchedJob.await()
                runCurrent()
                assertFalse(nextMutationStarted.isCompleted, "The first mutation's child job is still running")
            } finally {
                allowJobToFinish.complete(Unit)
            }

            response.await().assertJson("""{data: {startWork: "submitted", checkWorkFinished: true}}""")
        }

    @Test
    fun `reads in the first large payload finish before the next mutation writes to the same node`(): Unit =
        runTest(timeout = 10.seconds) {
            var storedVersion = 0
            var readCount = 0
            val writtenVersions = mutableListOf<Int>()
            val resolvedPayloadVersions = mutableSetOf<Int>()
            val payloadVersionsAtFetch = mutableListOf<Set<Int>>()
            val completionObserver = object : SimplePerformantInstrumentation() {
                override fun instrumentDataFetcher(
                    dataFetcher: DataFetcher<*>,
                    parameters: InstrumentationFieldFetchParameters,
                    state: InstrumentationState?,
                ): DataFetcher<*> {
                    if (parameters.field.name != "setVersion") return dataFetcher
                    return DataFetcher { environment ->
                        payloadVersionsAtFetch += resolvedPayloadVersions.toSet()
                        dataFetcher.get(environment)
                    }
                }
            }
            val firstPayloadReadStarted = CompletableDeferred<Unit>()
            val allowFirstPayloadRead = CompletableDeferred<Unit>()
            val module = versionedProductMutations(
                // Both mutations return this product; its first version read must finish before the second write.
                nodeId = "same-product",
                writeVersion = { value ->
                    storedVersion = value
                    writtenVersions += value
                },
                readVersion = {
                    readCount += 1
                    if (readCount == 1) {
                        firstPayloadReadStarted.complete(Unit)
                        allowFirstPayloadRead.await()
                    }
                    storedVersion.also { resolvedPayloadVersions.add(it) }
                },
            )
            val execution = backgroundScope.async {
                module.engine2Viaduct(StandardTestDispatcher(testScheduler), instrumentation = completionObserver).execute(
                    ExecutionInput.create(
                        """
                        mutation {
                          first: setVersion(value: 1) { version }
                          second: setVersion(value: 2) { version }
                        }
                        """.trimIndent(),
                    ),
                    SchemaId.Base,
                )
            }

            try {
                firstPayloadReadStarted.await()
                runCurrent()
                assertEquals(listOf(1), writtenVersions, "The second mutation must wait for the first payload")
                assertEquals(emptyList<Set<Int>>(), payloadVersionsAtFetch, "GraphQL fetched a mutation field during Resolution")
                assertFalse(execution.isCompleted)
            } finally {
                allowFirstPayloadRead.complete(Unit)
            }
            val result = execution.await()
            assertEquals(
                listOf(setOf(1, 2), setOf(1, 2)),
                payloadVersionsAtFetch,
                "Both payload versions must be resolved before GraphQL fetches either mutation field",
            )
            assertEquals(
                mapOf(
                    "first" to List(COMPLETION_LIST_FAN_OUT_MIN_SIZE) { mapOf("version" to 1) },
                    "second" to List(COMPLETION_LIST_FAN_OUT_MIN_SIZE) { mapOf("version" to 2) },
                ),
                result.getData(),
            )
            assertEquals(0, result.errors.size, result.errors.toString())
            assertEquals(listOf(1, 2), writtenVersions)
        }

    @Test
    fun `the mutation payload and later reads see the new node version`(): Unit =
        runTest(timeout = 10.seconds) {
            val productId = "p1"
            var productVersion = 7
            var versionSeenByMutationResolver: Int? = null

            val viaduct = runtime2WithProductVersionMutation(
                dispatcher = StandardTestDispatcher(testScheduler),
                productId = productId,
                resolveProductVersion = { productVersion },
                setVersion = { newVersion, mutationContext ->
                    versionSeenByMutationResolver = mutationContext.queryProductVersion()
                    productVersion = newVersion
                    mutationContext.productReference(productId)
                },
                versionsAcrossMutation = { queryContext ->
                    val before = queryContext.queryProductVersion()
                    val mutation = queryContext.mutation("setVersion(value: 13) { version }")
                    val payload = mutation.fetchAs<EngineObjectData.Sync>("setVersion")
                    val after = queryContext.queryProductVersion()

                    mapOf("before" to before, "payload" to payload.fetchAs<Int>("version"), "after" to after)
                },
            )

            val result = viaduct.executeQuery("{ versionsAcrossMutation { before payload after } }")

            assertEquals(7, versionSeenByMutationResolver)
            result.assertJson("""{data: {versionsAcrossMutation: {before: 7, payload: 13, after: 13}}}""")
        }

    @Test
    fun `an outer query sees a nested mutation's write to a previously loaded node`(): Unit =
        runTest(timeout = 10.seconds) {
            val productId = "p1"
            var productVersion = 7

            val viaduct = runtime2WithUpdatedProduct(
                dispatcher = StandardTestDispatcher(testScheduler),
                productId = productId,
                resolveProductVersion = { productVersion },
                setVersion = { newVersion ->
                    productVersion = newVersion
                    newVersion
                },
                updatedProductQuerySelections = "product { version }",
                resolveUpdatedProduct = { requiredQuery, context ->
                    val productBeforeWrite = requiredQuery.fetchAs<EngineObjectData>("product")
                    assertEquals(7, productBeforeWrite.fetchAs<Int>("version"))

                    context.mutation("setVersion(value: 13)")
                    context.productReference(productId)
                },
            )

            viaduct.executeQuery("{ product { version } updatedProduct { version } }")
                .assertJson("""{data: {product: {version: 7}, updatedProduct: {version: 13}}}""")
        }

    @Test
    fun `a mutation resolver and its payload can query the node the resolver just updated`(): Unit =
        runTest(timeout = 10.seconds) {
            var productVersion = 7

            val viaduct = runtime2WithVersionedProductPayload(
                dispatcher = StandardTestDispatcher(testScheduler),
                productId = "p1",
                resolveProductVersion = { productVersion },
                setVersion = { newVersion, mutationContext ->
                    val beforeWrite = mutationContext.queryProductVersion()
                    productVersion = newVersion
                    val afterWrite = mutationContext.queryProductVersion()

                    mapOf("beforeWrite" to beforeWrite, "afterWrite" to afterWrite)
                },
                resolvePayloadVersion = { payloadContext ->
                    payloadContext.queryProductVersion()
                },
            )

            viaduct.executeQuery("mutation { setVersion(value: 13) { beforeWrite afterWrite payloadVersion } }")
                .assertJson("""{data: {setVersion: {beforeWrite: 7, afterWrite: 13, payloadVersion: 13}}}""")
        }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `a mutation resolves its payload nodes in one batch`(selective: Boolean): Unit =
        runTest(timeout = 10.seconds) {
            val resolverCalls = mutableListOf<List<String>>()
            val viaduct = runtime2WithProductListMutation(
                dispatcher = StandardTestDispatcher(testScheduler),
                productIds = listOf("p1", "p2", "p3"),
                selective = selective,
                onResolverCall = { resolverCalls += it },
            )

            viaduct.executeQuery("mutation { returnProducts { name } }")
                .assertJson("""{data: {returnProducts: [{name: "p1"}, {name: "p2"}, {name: "p3"}]}}""")

            assertEquals(listOf(listOf("p1", "p2", "p3")), resolverCalls.map { it.sorted() })
        }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `a nested mutation resolves both payload nodes in one batch`(selective: Boolean): Unit =
        runTest(timeout = 10.seconds) {
            val nodeBatches = mutableListOf<List<String>>()
            val viaduct = runtime2WithProductListMutation(
                dispatcher = StandardTestDispatcher(testScheduler),
                selective = selective,
                productNamesById = mapOf("map-11" to "Trail Map", "tent-29" to "Ridge Tent"),
                onResolverCall = { nodeBatches += it },
                resolveNamesFromMutation = { queryContext ->
                    val payload = queryContext.mutation("returnProducts { name }")
                    payload.fetchAs<List<EngineObjectData.Sync>>("returnProducts")
                        .map { it.fetchAs<String>("name") }
                },
            )

            viaduct.executeQuery("{ namesFromMutation }")
                .assertJson("""{data: {namesFromMutation: ["Trail Map", "Ridge Tent"]}}""")

            val expectedBatch = listOf("map-11", "tent-29")
            assertEquals(listOf(expectedBatch), nodeBatches.map { it.sorted() })
        }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `a node listed twice in a mutation payload is requested once in its batch`(selective: Boolean): Unit =
        runTest(timeout = 10.seconds) {
            val resolverCalls = mutableListOf<List<String>>()
            val viaduct = runtime2WithProductListMutation(
                dispatcher = StandardTestDispatcher(testScheduler),
                productIds = listOf("p1", "p1", "p2"),
                selective = selective,
                onResolverCall = { resolverCalls += it },
            )

            viaduct.executeQuery("mutation { returnProducts { name } }")
                .assertJson("""{data: {returnProducts: [{name: "p1"}, {name: "p1"}, {name: "p2"}]}}""")

            assertEquals(listOf(listOf("p1", "p2")), resolverCalls.map { it.sorted() })
        }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `a mutation resolves two selections of the same node in one engine batch`(selective: Boolean): Unit =
        runTest(timeout = 10.seconds) {
            val productId = "tent-29"
            val requestedFieldsByBatch = mutableListOf<List<Set<String>>>()
            val viaduct = runtime2WithProductPairMutation(
                dispatcher = StandardTestDispatcher(testScheduler),
                selective = selective,
                summaryProductId = productId,
                detailsProductId = productId,
                productFields = mapOf("name" to "Ridge Tent", "sku" to "RT-204"),
                onNodeExecutorCall = { requestedFieldsByBatch += it },
            )

            viaduct.executeQuery(
                """
                mutation {
                  returnProductPair {
                    summary { name }
                    details { name sku }
                  }
                }
                """.trimIndent(),
            ).assertJson(
                """
                {data: {returnProductPair: {
                  summary: {name: "Ridge Tent"},
                  details: {name: "Ridge Tent", sku: "RT-204"}
                }}}
                """.trimIndent(),
            )

            assertEquals(1, requestedFieldsByBatch.size)
            val selectors = requestedFieldsByBatch.single()
            if (selective) {
                assertEquals(
                    mapOf(setOf("name") to 1, setOf("name", "sku") to 1),
                    selectors.groupingBy { it }.eachCount(),
                )
            } else {
                assertEquals(1, selectors.size, "The non-selective resolver receives one selector for the shared ID")
            }
        }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `node lookups batch within each mutation payload and reflect intervening writes`(selective: Boolean): Unit =
        runTest(timeout = 10.seconds) {
            val versionsById = mutableMapOf<String, Int>()
            val nodeBatches = mutableListOf<List<String>>()
            val viaduct = runtime2WithVersionedProductListMutation(
                dispatcher = StandardTestDispatcher(testScheduler),
                selective = selective,
                writeVersions = { updates -> versionsById.putAll(updates) },
                readVersion = versionsById::getValue,
                onNodeExecutorCall = { nodeBatches += it },
            )

            viaduct.executeQuery(
                """
                mutation {
                  firstWrite: setProductVersions(updates: [
                    {productId: "map-11", version: 7}
                    {productId: "tent-29", version: 13}
                  ]) { version }
                  secondWrite: setProductVersions(updates: [
                    {productId: "map-11", version: 21}
                    {productId: "tent-29", version: 34}
                  ]) { version }
                }
                """.trimIndent(),
            ).assertJson(
                """
                {data: {
                  firstWrite: [{version: 7}, {version: 13}],
                  secondWrite: [{version: 21}, {version: 34}]
                }}
                """.trimIndent(),
            )

            val expectedBatch = listOf("map-11", "tent-29")
            assertEquals(listOf(expectedBatch, expectedBatch), nodeBatches.map { it.sorted() })
        }

    @Test
    fun `ctx mutation preserves namespace order aliases conditions and independent calls`() {
        var count = 0
        val events = mutableListOf<String>()
        EngineTestModule(
            """
            extend type Query { trigger: String @resolver }
            extend type Mutation { group: MutationGroup, update(amount: Int!): Int @resolver }
            type MutationGroup @namespaceType { update(amount: Int!): Int @resolver, nested: NestedMutations }
            type NestedMutations @namespaceType { update(amount: Int!): Int @resolver }
            """.trimIndent(),
        ) {
            for (type in listOf("Mutation", "MutationGroup", "NestedMutations")) {
                field(type to "update") {
                    resolver {
                        fn { arguments, _, _, _, _ ->
                            events += "start:$type"
                            yield()
                            count += arguments["amount"] as Int
                            events += "end:$type"
                            count
                        }
                    }
                }
            }
            field("Query" to "trigger") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val selections = ctx.engineSelectionSetFactory.engineSelectionSet(
                            "Mutation",
                            """
                            group {
                                first: update(amount: ${'$'}amount)
                                nested {
                                    skipped: update(amount: 99) @include(if: ${'$'}include)
                                    middle: update(amount: ${'$'}amount)
                                }
                                last: update(amount: ${'$'}amount)
                                first: update(amount: ${'$'}amount)
                            }
                            tail: update(amount: ${'$'}amount)
                            """.trimIndent(),
                            mapOf("amount" to 1, "include" to false),
                        )
                        (1..2).map {
                            val result = ctx.mutation(selections)
                            val group = result.fetchAs<EngineObjectData>("group")
                            val nested = group.fetchAs<EngineObjectData>("nested")
                            listOf(
                                group.fetchAs<Int>("first"),
                                nested.fetchAs<Int>("middle"),
                                group.fetchAs<Int>("last"),
                                result.fetchAs<Int>("tail"),
                            ).joinToString(":")
                        }.joinToString("|")
                    }
                }
            }
        }.runRuntime2FeatureTest {
            runQuery("{ trigger }").assertJson("""{"data":{"trigger":"1:2:3:4|5:6:7:8"}}""")
        }
        val types = listOf("MutationGroup", "NestedMutations", "MutationGroup", "Mutation")
        assertEquals((types + types).flatMap { listOf("start:$it", "end:$it") }, events)
        assertEquals(8, count)
    }

    @Test
    fun `ctx mutation finishes payloads before advancing nested and outer mutations`() {
        var count = 0
        val events = mutableListOf<String>()
        EngineTestModule(
            """
            extend type Mutation { outer: String @resolver, update: Payload @resolver, later: Int @resolver }
            type Payload { observed: Int @resolver }
            """.trimIndent(),
        ) {
            field("Mutation" to "outer") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        events += "outer:start"
                        val selections = ctx.engineSelectionSetFactory.engineSelectionSet("Mutation", "first: update { observed } second: update { observed }", emptyMap())
                        val result = ctx.mutation(selections)
                        events += "outer:end"
                        val first = result.fetchAs<EngineObjectData>("first").fetchAs<Int>("observed")
                        val second = result.fetchAs<EngineObjectData>("second").fetchAs<Int>("observed")
                        "$first:$second"
                    }
                }
            }
            field("Mutation" to "update") {
                resolver {
                    fn { _, _, _, _, _ ->
                        events += "update:${++count}"
                        mapOf<String, Any?>()
                    }
                }
            }
            field("Payload" to "observed") {
                resolver {
                    fn { _, _, _, _, _ ->
                        yield()
                        events += "payload:$count"
                        count
                    }
                }
            }
            field("Mutation" to "later") {
                resolver {
                    fn { _, _, _, _, _ ->
                        events += "later"
                        ++count
                    }
                }
            }
        }.runRuntime2FeatureTest {
            runQuery("mutation { outer later }").assertJson("""{"data":{"outer":"1:2","later":3}}""")
        }
        assertEquals(listOf("outer:start", "update:1", "payload:1", "update:2", "payload:2", "outer:end", "later"), events)
    }

    @Test
    fun `ctx mutation finishes later effects after nonnull failures`() {
        for (nullResult in listOf(false, true)) {
            var count = 0
            EngineTestModule("extend type Query { trigger: Int @resolver } extend type Mutation { update: Int! @resolver }") {
                field("Mutation" to "update") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            if (++count == 1) {
                                if (nullResult) null else error("nested mutation failed")
                            } else {
                                yield()
                                count
                            }
                        }
                    }
                }
                field("Query" to "trigger") {
                    resolver {
                        fn { _, _, _, _, ctx ->
                            val selections = ctx.engineSelectionSetFactory.engineSelectionSet("Mutation", "failed: update middle: update last: update", emptyMap())
                            ctx.mutation(selections).fetchAs<Int>("last")
                        }
                    }
                }
            }.runRuntime2FeatureTest {
                runQuery("{ trigger }").assertJson("""{"data":{"trigger":3}}""")
            }
            assertEquals(3, count, "nullResult=$nullResult")
        }
    }

    @Test
    fun `a nonnull mutation failure preserves later mutation effects`() {
        for (nullResult in listOf(false, true)) {
            var calls = 0
            EngineTestModule("extend type Mutation { update: Int! @resolver }") {
                field("Mutation" to "update") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            if (++calls == 1) {
                                if (nullResult) null else error("mutation failed")
                            } else {
                                yield()
                                calls
                            }
                        }
                    }
                }
            }.runRuntime2FeatureTest {
                val result = runQuery("mutation { first: update second: update }")
                assertNull(result.getData<Any?>())
                assertEquals(1, result.errors.size)
                assertEquals(listOf("first"), result.errors.first().path)
            }
            assertEquals(2, calls, "nullResult=$nullResult")
        }
    }

    @Test
    fun `nonnull failures preserve namespace and later mutation effects`() {
        var calls = 0
        EngineTestModule(
            """
                extend type Mutation { group: MutationGroup, update: Int @resolver }
                type MutationGroup @namespaceType { update: Int! @resolver }
            """.trimIndent(),
        ) {
            field("MutationGroup" to "update") {
                resolver {
                    fn { _, _, _, _, _ ->
                        if (++calls == 1) error("mutation failed")
                        yield()
                        calls
                    }
                }
            }
            field("Mutation" to "update") {
                resolver { fn { _, _, _, _, _ -> ++calls } }
            }
        }.runRuntime2FeatureTest {
            val result = runQuery("mutation { group { first: update second: update } last: update }")
            assertEquals(mapOf("group" to null, "last" to 3), result.getData())
            assertEquals(1, result.errors.size)
            assertEquals(listOf("group", "first"), result.errors.single().path)
        }
        assertEquals(3, calls)
    }

    @Test
    fun `nonnull payload failures preserve later effects regardless of propagation`() {
        for (payloadType in listOf("Payload", "Payload!", "[Payload]", "[Payload!]", "[Payload!]!")) {
            var calls = 0
            EngineTestModule(
                """
                extend type Mutation { update: $payloadType @resolver }
                type Payload { value: Int! @resolver }
                """.trimIndent(),
            ) {
                field("Mutation" to "update") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            ++calls
                            if (payloadType.startsWith("[")) listOf(mapOf<String, Any?>()) else mapOf<String, Any?>()
                        }
                    }
                }
                field("Payload" to "value") {
                    resolver { fn { _, _, _, _, _ -> error("payload failed") } }
                }
            }.runRuntime2FeatureTest {
                val result = runQuery("mutation { first: update { value } second: update { value } }")
                if (payloadType.endsWith("!")) assertNull(result.getData<Any?>())
                val firstPath: List<Any> = if (payloadType.startsWith("[")) listOf("first", 0, "value") else listOf("first", "value")
                assertEquals(firstPath, result.errors.first().path)
            }
            assertEquals(2, calls, payloadType)
        }
    }

    @Test
    fun `mutation aliases and nested namespaces complete in execution order`() {
        var count = 0
        val events = mutableListOf<String>()
        EngineTestModule(
            """
            extend type Mutation { group: MutationGroup, update: Int @resolver }
            type MutationGroup @namespaceType { update: Int @resolver, nested: NestedMutations }
            type NestedMutations @namespaceType { update: Int @resolver }
            """.trimIndent(),
        ) {
            for (type in listOf("Mutation", "MutationGroup", "NestedMutations")) {
                field(type to "update") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            events += "start:$type"
                            yield()
                            events += "end:$type"
                            ++count
                        }
                    }
                }
            }
        }.runRuntime2FeatureTest {
            runQuery("mutation { group { a: update nested { update } b: update } first: update second: update first: update }")
                .assertJson("""{"data":{"group":{"a":1,"nested":{"update":2},"b":3},"first":4,"second":5}}""")
        }
        assertEquals(listOf("MutationGroup", "NestedMutations", "MutationGroup", "Mutation", "Mutation").flatMap { listOf("start:$it", "end:$it") }, events)
    }

    @Test
    fun `mutation resolvers can execute ctx query against current state`() {
        var count = 0
        EngineTestModule("extend type Query { current: Int @resolver } extend type Mutation { update: Int @resolver }") {
            field("Query" to "current") {
                resolver { fn { _, _, _, _, _ -> count } }
            }
            field("Mutation" to "update") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        ++count
                        val selections = ctx.engineSelectionSetFactory.engineSelectionSet("Query", "current", emptyMap())
                        ctx.query(selectionSet = selections).fetchAs<Int>("current")
                    }
                }
            }
        }.runRuntime2FeatureTest {
            runQuery("mutation { first: update second: update }")
                .assertJson("""{"data":{"first":1,"second":2}}""")
        }
    }

    @Test
    fun `a failing or null mutation does not prevent later mutations`() {
        var count = 0
        EngineTestModule("extend type Mutation { update: Int @resolver }") {
            field("Mutation" to "update") {
                resolver {
                    fn { _, _, _, _, _ ->
                        when (++count) {
                            1 -> error("mutation failed")
                            2 -> null
                            else -> count
                        }
                    }
                }
            }
        }.runRuntime2FeatureTest {
            val result = runQuery("mutation { failed: update empty: update success: update }")
            assertEquals(mapOf("failed" to null, "empty" to null, "success" to 3), result.getData())
            assertEquals(1, result.errors.size)
            assertEquals(listOf("failed"), result.errors.single().path)
        }
        assertEquals(3, count)
    }

    private fun runtime2WithProductMutations(
        dispatcher: CoroutineDispatcher,
        batchNodeLookups: Boolean,
        productIds: List<String>,
        resolveProductVersion: suspend (String) -> Int,
        sumVersions: suspend (EngineExecutionContext) -> Int,
        checkChild: suspend () -> Boolean,
    ): StandardViaduct =
        EngineTestModule(
            """
            extend type Query { products: [Product] @resolver }
            extend type Mutation { sumVersions: Int @resolver, checkChild: Boolean @resolver }
            type Product implements Node { id: ID!, version: Int }
            """.trimIndent(),
        ) {
            field("Query" to "products") {
                resolver { fn { _, _, _, _, ctx -> productIds.map { ctx.productReference(it) } } }
            }
            field("Mutation" to "sumVersions") {
                resolver { fn { _, _, _, _, ctx -> sumVersions(ctx) } }
            }
            field("Mutation" to "checkChild") {
                resolver { fn { _, _, _, _, _ -> checkChild() } }
            }
            type("Product") {
                if (batchNodeLookups) {
                    nodeBatchedExecutor { selectors, _ ->
                        selectors.associateWith {
                            Result.success(createEngineObjectData("Product", mapOf("version" to resolveProductVersion(it.id))))
                        }
                    }
                } else {
                    nodeUnbatchedExecutor { id, _, _ ->
                        createEngineObjectData("Product", mapOf("version" to resolveProductVersion(id)))
                    }
                }
            }
        }.engine2Viaduct(dispatcher)

    private fun runtime2WithWorkMutations(
        dispatcher: CoroutineDispatcher,
        startWork: suspend () -> String,
        checkWorkFinished: suspend () -> Boolean,
    ): StandardViaduct =
        EngineTestModule("extend type Query { unused: Int @resolver } extend type Mutation { startWork: String @resolver, checkWorkFinished: Boolean @resolver }") {
            fieldWithValue("Query" to "unused", 0)
            field("Mutation" to "startWork") {
                resolver { fn { _, _, _, _, _ -> startWork() } }
            }
            field("Mutation" to "checkWorkFinished") {
                resolver { fn { _, _, _, _, _ -> checkWorkFinished() } }
            }
        }.engine2Viaduct(dispatcher)

    private fun runtime2WithProductVersionMutation(
        dispatcher: CoroutineDispatcher,
        productId: String,
        resolveProductVersion: suspend () -> Int,
        setVersion: suspend (Int, EngineExecutionContext) -> Any?,
        versionsAcrossMutation: suspend (EngineExecutionContext) -> Map<String, Int>,
    ): StandardViaduct =
        versionedProductFixture(
            """
            extend type Query { product: Product @resolver, versionsAcrossMutation: VersionReads @resolver }
            extend type Mutation { setVersion(value: Int!): Product @resolver }
            type VersionReads { before: Int, payload: Int, after: Int }
            """.trimIndent(),
            productId,
            resolveProductVersion,
        ) {
            field("Mutation" to "setVersion") {
                resolver { fn { args, _, _, _, context -> setVersion(args.getValue("value") as Int, context) } }
            }
            field("Query" to "versionsAcrossMutation") {
                resolver { fn { _, _, _, _, context -> createEngineObjectData("VersionReads", versionsAcrossMutation(context)) } }
            }
        }.engine2Viaduct(dispatcher)

    private fun runtime2WithUpdatedProduct(
        dispatcher: CoroutineDispatcher,
        productId: String,
        resolveProductVersion: suspend () -> Int,
        setVersion: (Int) -> Int,
        updatedProductQuerySelections: String,
        resolveUpdatedProduct: suspend (EngineObjectData.Sync, EngineExecutionContext) -> Any?,
    ): StandardViaduct =
        versionedProductFixture(
            """
            extend type Query { product: Product @resolver, updatedProduct: Product @resolver }
            extend type Mutation { setVersion(value: Int!): Int @resolver }
            """.trimIndent(),
            productId,
            resolveProductVersion,
        ) {
            field("Mutation" to "setVersion") {
                resolver { fn { args, _, _, _, _ -> setVersion(args.getValue("value") as Int) } }
            }
            field("Query" to "updatedProduct") {
                resolver {
                    querySelections(updatedProductQuerySelections)
                    fn { _, _, requiredQuery, _, context -> resolveUpdatedProduct(requiredQuery, context) }
                }
            }
        }.engine2Viaduct(dispatcher)

    private fun runtime2WithVersionedProductPayload(
        dispatcher: CoroutineDispatcher,
        productId: String,
        resolveProductVersion: suspend () -> Int,
        setVersion: suspend (Int, EngineExecutionContext) -> Map<String, Int>,
        resolvePayloadVersion: suspend (EngineExecutionContext) -> Int,
    ): StandardViaduct =
        versionedProductFixture(
            """
            extend type Query { product: Product @resolver }
            extend type Mutation { setVersion(value: Int!): Payload @resolver }
            type Payload { beforeWrite: Int, afterWrite: Int, payloadVersion: Int @resolver }
            """.trimIndent(),
            productId,
            resolveProductVersion,
        ) {
            field("Mutation" to "setVersion") {
                resolver {
                    fn { args, _, _, _, context ->
                        createEngineObjectData("Payload", setVersion(args.getValue("value") as Int, context))
                    }
                }
            }
            field("Payload" to "payloadVersion") {
                resolver { fn { _, _, _, _, context -> resolvePayloadVersion(context) } }
            }
        }.engine2Viaduct(dispatcher)

    private fun runtime2WithProductListMutation(
        dispatcher: CoroutineDispatcher,
        selective: Boolean,
        productNamesById: Map<String, String> = emptyMap(),
        productIds: List<String> = productNamesById.keys.toList(),
        onResolverCall: (List<String>) -> Unit,
        resolveNamesFromMutation: (suspend (EngineExecutionContext) -> List<String>)? = null,
    ): StandardViaduct {
        val querySchema = if (resolveNamesFromMutation != null) "extend type Query { namesFromMutation: [String] @resolver }" else ""
        return EngineTestModule(
            """
            $querySchema
            extend type Mutation { returnProducts: [Product] @resolver }
            type Product implements Node { id: ID!, name: String }
            """.trimIndent(),
        ) {
            field("Mutation" to "returnProducts") {
                resolver { fn { _, _, _, _, context -> productIds.map { context.productReference(it) } } }
            }
            if (resolveNamesFromMutation != null) {
                field("Query" to "namesFromMutation") {
                    resolver { fn { _, _, _, _, context -> resolveNamesFromMutation(context) } }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = selective) { selectors, _ ->
                    onResolverCall(selectors.map { it.id })
                    selectors.associateWith { selector ->
                        val name = productNamesById[selector.id] ?: selector.id
                        Result.success(createEngineObjectData("Product", mapOf("name" to name)))
                    }
                }
            }
        }.engine2Viaduct(dispatcher)
    }

    private fun runtime2WithProductPairMutation(
        dispatcher: CoroutineDispatcher,
        selective: Boolean,
        summaryProductId: String,
        detailsProductId: String,
        productFields: Map<String, String>,
        onNodeExecutorCall: (List<Set<String>>) -> Unit,
    ): StandardViaduct =
        EngineTestModule(
            """
            extend type Mutation { returnProductPair: ProductPair @resolver }
            type ProductPair { summary: Product, details: Product }
            type Product implements Node { id: ID!, name: String, sku: String }
            """.trimIndent(),
        ) {
            field("Mutation" to "returnProductPair") {
                resolver {
                    fn { _, _, _, _, context ->
                        createEngineObjectData(
                            "ProductPair",
                            mapOf(
                                "summary" to context.productReference(summaryProductId),
                                "details" to context.productReference(detailsProductId),
                            ),
                        )
                    }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = selective) { selectors, _ ->
                    onNodeExecutorCall(
                        selectors.map { selector ->
                            selector.selections.selections().map { it.fieldName }.toSet().intersect(productFields.keys)
                        },
                    )
                    selectors.associateWith { Result.success(createEngineObjectData("Product", productFields)) }
                }
            }
        }.engine2Viaduct(dispatcher)

    private fun runtime2WithVersionedProductListMutation(
        dispatcher: CoroutineDispatcher,
        selective: Boolean,
        writeVersions: (Map<String, Int>) -> Unit,
        readVersion: (String) -> Int,
        onNodeExecutorCall: (List<String>) -> Unit,
    ): StandardViaduct =
        EngineTestModule(
            """
            extend type Mutation { setProductVersions(updates: [ProductVersionUpdate!]!): [Product] @resolver }
            input ProductVersionUpdate { productId: String!, version: Int! }
            type Product implements Node { id: ID!, version: Int }
            """.trimIndent(),
        ) {
            field("Mutation" to "setProductVersions") {
                resolver {
                    fn { arguments, _, _, _, context ->
                        val updates = (arguments.getValue("updates") as List<*>).associate { update ->
                            val fields = update as Map<*, *>
                            (fields["productId"] as String) to (fields["version"] as Int)
                        }
                        writeVersions(updates)
                        updates.keys.map { context.productReference(it) }
                    }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = selective) { selectors, _ ->
                    onNodeExecutorCall(selectors.map { it.id })
                    selectors.associateWith { selector ->
                        Result.success(createEngineObjectData("Product", mapOf("version" to readVersion(selector.id))))
                    }
                }
            }
        }.engine2Viaduct(dispatcher)

    private fun versionedProductFixture(
        sdl: String,
        productId: String,
        resolveProductVersion: suspend () -> Int,
        configure: MockTenantModuleDSL<Unit>.() -> Unit,
    ): EngineTestModule =
        EngineTestModule(sdl + "\ntype Product implements Node { id: ID!, version: Int }") {
            field("Query" to "product") {
                resolver { fn { _, _, _, _, context -> context.productReference(productId) } }
            }
            type("Product") {
                nodeBatchedExecutor(selective = true) { selectors, _ ->
                    selectors.associateWith { Result.success(createEngineObjectData("Product", mapOf("version" to resolveProductVersion()))) }
                }
            }
            configure()
        }

    private fun EngineExecutionContext.productReference(id: String) = createNodeReference(id, fullSchema.schema.getObjectType("Product"))

    private suspend fun EngineExecutionContext.query(selections: String): EngineObjectData.Sync = query(engineSelectionSetFactory.engineSelectionSet("Query", selections, emptyMap()))

    private suspend fun EngineExecutionContext.mutation(selections: String): EngineObjectData.Sync = mutation(engineSelectionSetFactory.engineSelectionSet("Mutation", selections, emptyMap()))

    private suspend fun EngineExecutionContext.queryProductVersion(): Int = query("product { version }").fetchAs<EngineObjectData.Sync>("product").fetchAs<Int>("version")

    private fun versionedProductMutations(
        nodeId: String,
        writeVersion: suspend (Int) -> Unit,
        readVersion: suspend () -> Int,
    ): EngineTestModule =
        EngineTestModule(
            """
            extend type Mutation {
                setVersion(value: Int!): [Product!]! @resolver
            }
            type Product implements Node {
                id: ID!
                version: Int
            }
            """.trimIndent(),
        ) {
            field("Mutation" to "setVersion") {
                resolver {
                    fn { selectors, context ->
                        selectors.associateWith { selector ->
                            writeVersion(selector.arguments.getValue("value") as Int)
                            val productReference = context.invocationContextFor(selector).createNodeReference(
                                nodeId,
                                schema.schema.getObjectType("Product"),
                            )
                            Result.success(List(COMPLETION_LIST_FAN_OUT_MIN_SIZE) { productReference })
                        }
                    }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = true) { selectors, _ ->
                    selectors.associateWith {
                        Result.success(createEngineObjectData("Product", mapOf("version" to readVersion())))
                    }
                }
            }
        }

    private fun EngineTestModule.engine2Viaduct(
        dispatcher: CoroutineDispatcher,
        instrumentation: SimplePerformantInstrumentation? = null,
    ): StandardViaduct =
        StandardViaduct.Builder()
            .withSchemaConfiguration(SchemaConfiguration.fromSchema(fullSchema))
            .withTenantModuleInjectorFactory(MockExecutorCodeInjector(mockExecutorRegistry))
            .withExecutorRegistryConfigSources(listOf(toModuleConfigSource()))
            .withLenientResolverValidation()
            .withInstrumentation(instrumentation)
            .withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
            })
            .withCoroutineInterop(object : CoroutineInterop by DefaultCoroutineInterop {
                override fun <T> enterThreadLocalCoroutineContext(
                    callerContext: CoroutineContext,
                    block: suspend CoroutineScope.() -> T,
                ): CompletableFuture<T> =
                    DefaultCoroutineInterop.enterThreadLocalCoroutineContext(callerContext) {
                        withContext(dispatcher, block)
                    }
            })
            .build()
}
