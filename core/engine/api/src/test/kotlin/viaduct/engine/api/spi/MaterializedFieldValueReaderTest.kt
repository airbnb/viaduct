@file:Suppress("ForbiddenImport", "DEPRECATION")

package viaduct.engine.api.spi

import graphql.schema.GraphQLObjectType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.ResolutionPolicy
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.spi.MaterializedFieldValueReader.ReadResult

class MaterializedFieldValueReaderTest {
    @Test
    fun `ready reads preserve values nulls and missing fields`() {
        val type = mockk<GraphQLObjectType>()
        val source = ResolvedEngineObjectData(type, mapOf("name" to "Ada", "present" to null))

        assertEquals(ReadResult("Ada", false), MaterializedFieldValueReader.Default.readIfReady(source, "name", "alias"))
        assertEquals(ReadResult(null, false), MaterializedFieldValueReader.Default.readIfReady(source, "present", "alias"))
        assertEquals(ReadResult(null, true), MaterializedFieldValueReader.Default.readIfReady(source, "missing", "alias"))
    }

    @Test
    fun `ready reads defer asynchronous sources and readers that have not opted in`() {
        val source = mockk<EngineObjectData>()
        val custom = MaterializedFieldValueReader { _, _, _ -> error("Must not invoke suspending read") }

        assertNull(MaterializedFieldValueReader.Default.readIfReady(source, "name", "alias"))
        assertNull(custom.readIfReady(source, "name", "alias"))
        coVerify(exactly = 0) { source.fetchOrNull(any()) }
    }

    @Test
    fun `ready reads propagate getter failure and cancellation`() {
        val source = mockk<EngineObjectData.Sync>()
        for (failure in listOf(IllegalStateException("getter"), CancellationException("cancelled"))) {
            every { source.getOrNull("name") } throws failure
            assertSame(failure, assertThrows<Exception> { MaterializedFieldValueReader.Default.readIfReady(source, "name", "alias") })
        }
    }

    @Test
    fun `ready reads tolerate enumeration failures but propagate cancellation`() {
        val source = mockk<EngineObjectData.Sync>()
        every { source.getOrNull("name") } returns null
        every { source.getSelections() } throws UnsupportedOperationException()
        assertEquals(ReadResult(null, false), MaterializedFieldValueReader.Default.readIfReady(source, "name", "alias"))

        val cancellation = CancellationException("cancelled")
        every { source.getSelections() } throws cancellation
        assertSame(cancellation, assertThrows<CancellationException> { MaterializedFieldValueReader.Default.readIfReady(source, "name", "alias") })
    }

    @Test
    fun `default coverage policy preserves inherited ownership`() {
        val source = mockk<EngineObjectData>()

        for (inherited in ResolutionPolicy.entries) {
            assertEquals(inherited, MaterializedFieldValueReader.Default.resolutionPolicy(source, inherited))
        }
    }

    @Test
    fun `default reads schema name without enumerating selections for a value`(): Unit =
        runBlocking {
            val source = mockk<EngineObjectData>()
            coEvery { source.fetchOrNull("name") } returns "Ada"

            assertEquals(ReadResult("Ada", fieldIsMissing = false), MaterializedFieldValueReader.Default.read(source, "name", "selected"))
            coVerify(exactly = 0) { source.fetchSelections() }
        }

    @Test
    fun `default distinguishes explicit null from missing field`(): Unit =
        runBlocking {
            val source = mockk<EngineObjectData>()
            coEvery { source.fetchOrNull(any()) } returns null
            coEvery { source.fetchSelections() } returns listOf("name")

            assertEquals(ReadResult(null, fieldIsMissing = false), MaterializedFieldValueReader.Default.read(source, "name", "selected"))
            assertEquals(ReadResult(null, fieldIsMissing = true), MaterializedFieldValueReader.Default.read(source, "missing", "selected"))
        }

    @Test
    fun `default tolerates unavailable selection enumeration`(): Unit =
        runBlocking {
            val source = mockk<EngineObjectData>()
            coEvery { source.fetchOrNull("name") } returns null
            coEvery { source.fetchSelections() } throws UnsupportedOperationException()

            assertEquals(ReadResult(null, fieldIsMissing = false), MaterializedFieldValueReader.Default.read(source, "name", "selected"))
        }

    @Test
    fun `default propagates cancellation from selection enumeration`() {
        val source = mockk<EngineObjectData>()
        val cancellation = CancellationException("Cancelled read")
        coEvery { source.fetchOrNull("name") } returns null
        coEvery { source.fetchSelections() } throws cancellation

        assertSame(
            cancellation,
            assertThrows<CancellationException> {
                runBlocking { MaterializedFieldValueReader.Default.read(source, "name", "selected") }
            }
        )
    }

    @Test
    fun `default propagates field read failures`() {
        val source = mockk<EngineObjectData>()
        val failure = IllegalStateException("Resolution failed")
        coEvery { source.fetchOrNull("name") } throws failure

        assertSame(
            failure,
            assertThrows<IllegalStateException> {
                runBlocking { MaterializedFieldValueReader.Default.read(source, "name", "selected") }
            }
        )
        assertSame(
            failure,
            assertThrows<IllegalStateException> {
                runBlocking { MaterializedFieldValueReader.Default.readForCoverage(source, "name", "selected") }
            }
        )
    }
}
