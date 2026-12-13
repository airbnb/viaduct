package viaduct.engine.runtime.execution

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.runtime.Engine1QueryExecutionContract

@ExperimentalCoroutinesApi
class NodeResolverContractTest : NodeResolverContract, Engine1QueryExecutionContract {
    @Test
    fun `node field executes in parallel with node resolver`() {
        val yInvoked = AtomicBoolean()

        runNodeFieldWithFailingNodeResolver(yInvoked = yInvoked)

        assertTrue(yInvoked.get())
    }

    @Test
    fun `node resolver reads from dataloader cache`() {
        val nodeResolverCalls = ConcurrentHashMap<String, AtomicInteger>()

        runRepeatedNodeReference(nodeResolverCalls = nodeResolverCalls)

        assertEquals(mapOf("1" to 1), nodeResolverCalls.mapValues { it.value.get() })
    }

    @Test
    fun `non-selective node resolver reads from dataloader cache for different selection sets`() {
        // Looped to catch concurrency regressions in the dataloader cache.
        repeat(100) {
            val nodeResolverCalls = ConcurrentHashMap<String, AtomicInteger>()

            runRepeatedNodeReferenceWithDifferentSelections(nodeResolverCalls = nodeResolverCalls)

            assertEquals(mapOf("1" to 1), nodeResolverCalls.mapValues { it.value.get() })
        }
    }

    @Test
    fun `node resolver not executed twice for the same query path`() {
        // NodeEngineObjectDataImpl.resolveData() must invoke the node resolver at most once.
        val nodeResolverCalls = AtomicInteger()

        runNodeReadByQuerySelections(nodeResolverCalls = nodeResolverCalls)

        assertEquals(1, nodeResolverCalls.get())
    }
}
