package viaduct.engine.runtime2.resolution

import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import viaduct.engine.runtime2.resolution.framework.ResolutionTask

class CoroutineTaskDispatcherTest {
    private class RecordingPublication(
        private val body: suspend (CoroutineScope) -> Unit,
    ) : CoroutinePublicationOccurrence {
        override val task = object : ResolutionTask {
            override val creator: ResolutionTask? = null
        }

        override fun dispatch(requestScope: CoroutineScope) {
            requestScope.launch { body(this) }
        }
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queue.addLast(block)
        }

        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private val queue = QueuedDispatcher()
    private val rootScope = CoroutineScope(queue)

    @Test
    fun `tenant code that cancels its own job fails without cancelling the task that called it`() {
        val dispatcher = CoroutineTaskDispatcher(rootScope)
        val events = mutableListOf<String>()
        val publication = RecordingPublication {
            try {
                dispatcher.runTenantCode<Unit> {
                    currentCoroutineContext().job.cancel()
                    awaitCancellation()
                }
            } catch (cause: CancellationException) {
                events += "tenant code failed; calling task active: ${currentCoroutineContext().isActive}"
            }
        }

        dispatcher.dispatchFieldResolver(publication)
        queue.drain()

        assertEquals(listOf("tenant code failed; calling task active: true"), events)
    }

    @Test
    fun `tenant code is not entered once its request is cancelled`() {
        val dispatcher = CoroutineTaskDispatcher(rootScope)
        val events = mutableListOf<String>()
        val publication = RecordingPublication { scope ->
            scope.coroutineContext.job.cancel()
            dispatcher.runTenantCode { events += "entered" }
        }

        dispatcher.dispatchFieldResolver(publication)
        queue.drain()

        assertEquals(emptyList(), events)
    }
}
