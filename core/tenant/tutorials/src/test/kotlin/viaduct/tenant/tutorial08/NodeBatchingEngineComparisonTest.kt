@file:Suppress("ForbiddenImport")

package viaduct.tenant.tutorial08

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.instrumentation.resolver.ViaductResolverInstrumentation
import viaduct.service.api.ExecutionInput
import viaduct.service.api.ExecutionResult
import viaduct.service.api.SchemaId
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.mocks.MockFlagManager

class NodeBatchingEngineComparisonTest : BatchNodeResolverContractTest() {
    @Test
    fun `single product responses match Runtime with batching off and on`() {
        val responses = executeInEachEngine(
            query = "query One(\$id: String!) { product(id: \$id) { name price category } }",
            variables = mapOf("id" to "chair-101"),
        )

        assertSuccessfulResponsesMatchRuntime(responses)
    }

    @Test
    fun `different product selections match Runtime with batching off and on`() {
        val responses = executeInEachEngine(
            """{
                first: product(id: "laptop-123") { name price }
                second: product(id: "phone-456") { name category }
                more: products(ids: ["book-789", "mouse-202"]) { name price }
            }
            """.trimIndent(),
        )

        assertSuccessfulResponsesMatchRuntime(responses)
    }

    @Test
    fun `same product with different selections matches Runtime with batching off and on`() {
        val responses = executeInEachEngine(
            """{
                name: product(id: "laptop-123") { name }
                category: product(id: "laptop-123") { category }
            }
            """.trimIndent(),
        )

        assertSuccessfulResponsesMatchRuntime(responses)
    }

    @Test
    fun `covering product selections match Runtime with batching off and on`() {
        val responses = executeInEachEngine(
            """{
                wide: product(id: "laptop-123") { name price }
                narrow: product(id: "laptop-123") { name }
            }
            """.trimIndent(),
        )

        assertSuccessfulResponsesMatchRuntime(responses)
    }

    @Test
    fun `three products reach the right results through actual tenant batches`() {
        val responses = executeInEachEngine(
            """{ products(ids: ["laptop-123", "phone-456", "book-789"]) { name price category } }""",
        )
        assertSuccessfulResponsesMatchRuntime(responses)

        for ((mode, response) in responses) {
            assertEquals(
                listOf(
                    mapOf("name" to "Gaming Laptop", "price" to 1299.99, "category" to "Electronics"),
                    mapOf("name" to "Smartphone", "price" to 699.99, "category" to "Electronics"),
                    mapOf("name" to "Kotlin Programming", "price" to 49.99, "category" to "Books"),
                ),
                response.result.getData()?.get("products"),
                "$mode must route the three distinct products correctly",
            )
            assertEquals(3, response.batchSizes.sum(), "$mode must resolve three distinct products")
            if (mode != EngineMode.RUNTIME2_BATCHING_OFF) {
                assertTrue(response.batchSizes.any { it > 1 }, "$mode must form a multi-item tenant invocation: ${response.batchSizes}")
            }
        }
    }

    @Test
    fun `missing product errors match Runtime apart from the existing parentType difference`() {
        val responses = executeInEachEngine(
            query = "query Missing(\$id: String!) { product(id: \$id) { name price category } }",
            variables = mapOf("id" to "unknown"),
        )
        val runtime = responses.getValue(EngineMode.RUNTIME).result

        for ((mode, response) in responses) {
            val result = response.result
            assertTrue(result.isDataPresent, "$mode must contain data")
            assertNull(result.getData(), "$mode must propagate the non-null product failure")
            assertFalse(result.errors.isEmpty(), "$mode must report the missing product")
            assertEquals(
                runtime.errors.map { it.copy(extensions = it.extensions - "parentType") },
                result.errors.map { it.copy(extensions = it.extensions - "parentType") },
                "$mode errors differ from Runtime apart from parentType",
            )
        }
        assertEquals(
            responses.getValue(EngineMode.RUNTIME2_BATCHING_OFF).result.errors,
            responses.getValue(EngineMode.RUNTIME2_BATCHING_ON).result.errors,
            "Runtime2 must preserve complete errors when batching is enabled",
        )
        assertTrue(responses.getValue(EngineMode.RUNTIME2_BATCHING_OFF).batchSizes.all { it == 1 })
    }

    private fun assertSuccessfulResponsesMatchRuntime(responses: Map<EngineMode, Response>) {
        val runtime = responses.getValue(EngineMode.RUNTIME).result
        for ((mode, response) in responses) {
            assertTrue(response.result.isDataPresent, "$mode must contain data")
            assertTrue(response.result.errors.isEmpty(), "$mode errors: ${response.result.errors}")
            assertEquals(runtime.getData(), response.result.getData(), "$mode data differs from Runtime")
        }
        assertTrue(responses.getValue(EngineMode.RUNTIME2_BATCHING_OFF).batchSizes.all { it == 1 })
    }

    private enum class EngineMode(val flags: Set<FlagManager.Flag>) {
        RUNTIME(emptySet()),
        RUNTIME2_BATCHING_OFF(setOf(FlagManager.Flags.ENGINE2_ENABLED)),
        RUNTIME2_BATCHING_ON(setOf(FlagManager.Flags.ENGINE2_ENABLED, FlagManager.Flags.ENGINE2_BATCHING)),
    }

    private data class Response(val result: ExecutionResult.Standard, val batchSizes: List<Int>)

    private fun executeInEachEngine(
        query: String,
        variables: Map<String, Any?> = emptyMap(),
    ): Map<EngineMode, Response> =
        runBlocking {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
                EngineMode.entries.associateWith { mode ->
                    val batches = ConcurrentLinkedQueue<Int>()
                    val instrumentation = object : ViaductResolverInstrumentation {
                        override fun onBatchResolverInvocation(
                            metadata: ResolverMetadata,
                            batchSize: Int,
                            state: ViaductResolverInstrumentation.InstrumentationState?,
                        ) {
                            if (metadata.name == BatchNodeResolverFeatureAppTest.ProductNodeResolver::class.java.name) batches.add(batchSize)
                        }
                    }
                    val service = viaductBuilder
                        .withFlagManager(MockFlagManager(mode.flags))
                        .withResolverInstrumentation(instrumentation)
                        .build()
                    val result = withTimeout(5_000) {
                        service.executeAsync(ExecutionInput.create(query, variables = variables), SchemaId.Base, dispatcher.executor).await()
                    }
                    Response(result, batches.toList())
                }
            }
        }
}
