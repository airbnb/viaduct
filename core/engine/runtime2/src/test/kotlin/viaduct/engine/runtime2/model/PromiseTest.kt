@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import viaduct.engine.runtime2.model.testing.TestWorld

class PromiseTest {
    @Test
    fun `completed promise returns its value and reports losing completion`(): Unit =
        runBlocking {
            val promise = Promise.of("ready")

            assertTrue(promise.isCompleted)
            assertEquals("ready", promise.get())
            assertEquals("ready", promise.await())
            assertFalse(promise.complete("again"))
        }

    @Test
    fun `deferred promise throws from get and resumes await after completion`(): Unit =
        runBlocking {
            val promise = Promise.ofDeferred<String>()
            val awaited = async { promise.await() }

            assertFalse(promise.isCompleted)
            assertFailsWith<UncompletedPromiseException> {
                promise.get()
            }
            assertFalse(awaited.isCompleted)

            assertTrue(promise.complete("ready"))

            assertTrue(promise.isCompleted)
            assertEquals("ready", awaited.await())
            assertEquals("ready", promise.get())
            assertFalse(promise.complete("again"))
        }

    @Test
    fun `a cancelled reader stops waiting and leaves the promise pending`(): Unit =
        runBlocking {
            val promise = Promise.ofDeferred<String>()
            val reader = async(start = CoroutineStart.UNDISPATCHED) { promise.await() }

            reader.cancelAndJoin()

            assertTrue(reader.isCancelled)
            assertFalse(promise.isCompleted)
            assertTrue(promise.complete("late"))
            assertEquals("late", promise.await())
        }

    @Test
    fun `failed promise throws its cause from get and await`(): Unit =
        runBlocking {
            val promise = Promise.ofDeferred<String>()
            val failure = IllegalStateException("failed")

            assertTrue(promise.fail(failure))

            assertEquals(failure, assertFailsWith<IllegalStateException> { promise.get() })
            assertEquals(failure, assertFailsWith<IllegalStateException> { promise.await() })
            assertFalse(promise.complete("late"))
            assertFalse(promise.fail(IllegalStateException("later")))
        }

    @Test
    fun `complete atomically admits one concurrent caller`(): Unit =
        runBlocking {
            val promise = Promise.ofDeferred<String>()
            val start = CompletableDeferred<Unit>()
            val attempts =
                List(64) { index ->
                    async(Dispatchers.Default) {
                        start.await()
                        promise.complete("value-$index")
                    }
                }

            start.complete(Unit)
            val results = attempts.awaitAll()
            val winner = results.indexOf(true)

            assertTrue(winner >= 0)
            assertEquals(1, results.count { it })
            assertEquals("value-$winner", promise.get())
            assertFalse(promise.complete("late"))
        }

    @Test
    fun `field promise validates before completion`() {
        val schema =
            TestWorld
                .fromSDL(
                    """
                    type Query { required: String! }
                    """.trimIndent(),
                ).schema
        val field =
            ObjectEngineResult.GroundKey.of(
                schema.requireObjectField("Query", "required"),
                emptyMap(),
            )
        val promise =
            ObjectEngineResult
                .of(schema.requireQueryTypeDef(), mutable = true)
                .reserveCell(field)
                .also { cell -> cell.setActivated(true) }
                .value.claim()

        assertFailsWith<IllegalArgumentException> {
            promise.complete(null)
        }
        assertFailsWith<UncompletedPromiseException> {
            promise.get()
        }

        assertTrue(promise.complete("ready"))
        assertEquals("ready", promise.get())
        assertFalse(promise.complete("late"))
        assertFailsWith<IllegalArgumentException> { promise.complete(null) }
    }
}
