package viaduct.engine.api.spi

import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import viaduct.engine.api.EngineSelectionSet

class NodeResolverExecutorTest {
    @Test
    fun `node selectors support hash lookups without hashing selections`() {
        val first = NodeResolverExecutor.Selector("first", UnhashableSelections("id"))
        val second = NodeResolverExecutor.Selector("second", UnhashableSelections("id"))
        val results = hashMapOf(first to "first result", second to "second result")

        assertEquals("first result", results[NodeResolverExecutor.Selector("first", UnhashableSelections("id"))])
        assertEquals("second result", results[second])
    }

    @Test
    fun `different selections remain distinct despite hash collisions`() {
        val first = NodeResolverExecutor.Selector("node", UnhashableSelections("id"))
        val second = NodeResolverExecutor.Selector("node", UnhashableSelections("name"))
        val results = hashMapOf(first to "first result", second to "second result")

        assertNotEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertEquals(2, results.size)
        assertEquals("first result", results[first])
        assertEquals("second result", results[second])
    }

    private class UnhashableSelections(private val fields: String) : EngineSelectionSet by mockk<EngineSelectionSet>() {
        override fun equals(other: Any?): Boolean = other is UnhashableSelections && fields == other.fields

        override fun hashCode(): Int = error("Selection trees must not be hashed when indexing node selectors")
    }
}
