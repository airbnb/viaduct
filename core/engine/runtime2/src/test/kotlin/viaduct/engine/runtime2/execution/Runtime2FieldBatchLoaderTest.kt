@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.execution

import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.dataloader.NextTickDispatcher
import viaduct.engine.api.mocks.MockFieldBatchResolverExecutor
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.runtime.FieldDataLoader
import viaduct.engine.runtime.mocks.ContextMocks

@ExperimentalCoroutinesApi
class Runtime2FieldBatchLoaderTest {
    @Test
    fun `cancelling one receiver preserves its batch sibling and ignores late delivery`() =
        withRequestScope { requestScope ->
            val batchStarted = CompletableDeferred<List<FieldResolverExecutor.Selector>>()
            val releaseBatch = CompletableDeferred<Unit>()
            val resolver = MockFieldBatchResolverExecutor(resolverId = "Query.value") { selectors, _ ->
                batchStarted.complete(selectors)
                releaseBatch.await()
                selectors.associateWith { Result.success(it.arguments["id"]) }
            }
            val loader = FieldDataLoader(resolver)
            val context = ContextMocks().engineExecutionContext
            val firstSelector = selector("A")
            val secondSelector = selector("B")
            var firstReturned = false
            val first = requestScope.async(start = CoroutineStart.UNDISPATCHED) {
                loader.loadByKey(firstSelector, context, null).getOrThrow().also { firstReturned = true }
            }
            val second = requestScope.async(start = CoroutineStart.UNDISPATCHED) {
                loader.loadByKey(secondSelector, context, null).getOrThrow()
            }
            assertEquals(setOf(firstSelector, secondSelector), batchStarted.await().toSet())

            first.cancelAndJoin()
            releaseBatch.complete(Unit)

            assertEquals("B", second.await())
            assertTrue(first.isCancelled)
            assertFalse(firstReturned)
        }

    @Test
    fun `request cancellation stops a shared batch callback and its receivers`() =
        withRequestScope { requestScope ->
            val batchStarted = CompletableDeferred<Int>()
            val batchStopped = CompletableDeferred<Unit>()
            val resolver = MockFieldBatchResolverExecutor(resolverId = "Query.value") { selectors, _ ->
                batchStarted.complete(selectors.size)
                try {
                    awaitCancellation()
                } finally {
                    batchStopped.complete(Unit)
                }
            }
            val loader = FieldDataLoader(resolver)
            val context = ContextMocks().engineExecutionContext
            val first = requestScope.async(start = CoroutineStart.UNDISPATCHED) { loader.loadByKey(selector("A"), context, null) }
            val second = requestScope.async(start = CoroutineStart.UNDISPATCHED) { loader.loadByKey(selector("B"), context, null) }
            assertEquals(2, batchStarted.await())

            requestScope.cancel()

            batchStopped.await()
            first.join()
            second.join()
            assertTrue(first.isCancelled)
            assertTrue(second.isCancelled)
        }

    @Test
    fun `a batch queued when its request is cancelled is never dispatched`(): Unit =
        withRequestScope { requestScope ->
            val batchEntered = CompletableDeferred<Unit>()
            val resolver = MockFieldBatchResolverExecutor(resolverId = "Query.value") { selectors, _ ->
                batchEntered.complete(Unit)
                selectors.associateWith { Result.success(it.arguments["id"]) }
            }
            val loader = FieldDataLoader(resolver)
            val context = ContextMocks().engineExecutionContext
            // The undispatched start returns once the key is queued. The queue is flushed only after this coroutine suspends.
            val load = requestScope.async(start = CoroutineStart.UNDISPATCHED) { loader.loadByKey(selector("A"), context, null) }
            assertFalse(load.isCompleted)

            requestScope.cancel()
            // The request job owns the queue workers and batch callbacks, so nothing can be dispatched once it completes.
            requestScope.coroutineContext.job.join()

            assertTrue(load.isCancelled)
            // The wait catches a dispatch by a queue the request job does not own.
            assertNull(withTimeoutOrNull(250) { batchEntered.await() })
        }

    private fun selector(id: String) =
        FieldResolverExecutor.Selector(
            arguments = mapOf("id" to id),
            selections = null,
            syncObjectValueGetter = { error("No object input is declared") },
            syncQueryValueGetter = { error("No Query input is declared") },
        )

    private fun withRequestScope(block: suspend (CoroutineScope) -> Unit) =
        runBlocking {
            withTimeout(5_000) {
                Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { wrappedDispatcher ->
                    val requestJob = Job()
                    val dispatcher = NextTickDispatcher(wrappedDispatcher, parentJob = requestJob)
                    try {
                        withContext(dispatcher) {
                            block(CoroutineScope(coroutineContext + requestJob))
                        }
                    } finally {
                        requestJob.cancelAndJoin()
                    }
                }
            }
        }
}
