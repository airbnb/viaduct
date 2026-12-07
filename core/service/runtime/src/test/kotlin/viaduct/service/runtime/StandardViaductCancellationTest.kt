@file:Suppress("ForbiddenImport")

package viaduct.service.runtime

import graphql.ExecutionResult
import graphql.execution.ResultPath
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.future.asDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import viaduct.engine.EngineKind
import viaduct.engine.api.Engine
import viaduct.engine.api.PendingEntry
import viaduct.engine.runtime.execution.IncrementalExecutionResultImpl
import viaduct.service.api.ExecutionInput
import viaduct.service.api.ExecutionResult as ServiceExecutionResult
import viaduct.service.api.SchemaId
import viaduct.service.api.spi.FlagManager

/**
 * Each [StandardViaduct] entry point turns its caller's cancellation into one of the two signals of the engine's
 * operation-cancellation contract: cancelling the coroutine that calls [Engine.execute], or cancelling the
 * incremental result it returned. What an engine does with those signals is covered by OperationCancellationContract.
 */
class StandardViaductCancellationTest {
    private val input = ExecutionInput.create("{ __typename ... @defer { test } }", requestContext = Any())

    @Test
    fun `cancelling the coroutine calling execute cancels the engine call`() =
        signalTest {
            val engineCall = SuspendedEngineCall(incrementalExecution = false)
            val execution = async { viaductOver(engineCall.engine).execute(input) }
            engineCall.entered.await()

            execution.cancelAndJoin()

            engineCall.cancelled.await()
            assertTrue(execution.isCancelled)
        }

    @Test
    fun `cancelling the future returned by executeAsync cancels the engine call`() =
        signalTest {
            val threadName = "execute-async-cancellation-test"
            val executor = Executors.newSingleThreadExecutor { Thread(it, threadName) }
            try {
                val engineCall = SuspendedEngineCall(incrementalExecution = false)
                val future = viaductOver(engineCall.engine).executeAsync(input, SchemaId.Base, executor)
                // Coroutine debugging may append a suffix to the thread name.
                assertTrue(engineCall.entered.await().startsWith(threadName))

                assertTrue(future.cancel(false))

                engineCall.cancelled.await()
                assertTrue(future.isCancelled)
            } finally {
                executor.shutdownNow()
            }
        }

    @Test
    fun `cancelling a reactiveExecute collector before the first result cancels the engine call`() =
        signalTest {
            val engineCall = SuspendedEngineCall(incrementalExecution = true)
            var received = 0
            val collection = launch { viaductOver(engineCall.engine).reactiveExecute(input).collect { received++ } }
            engineCall.entered.await()

            collection.cancelAndJoin()

            engineCall.cancelled.await()
            assertTrue(collection.isCancelled)
            assertEquals(0, received)
        }

    enum class EntryPoint { EXECUTE, EXECUTE_ASYNC, REACTIVE_EXECUTE }

    @ParameterizedTest
    @EnumSource(EntryPoint::class)
    fun `cancelling one call leaves a concurrent call through the same instance running`(entryPoint: EntryPoint) =
        signalTest {
            val entered = List(2) { CompletableDeferred<Unit>() }
            val firstCancelled = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val engine = mockk<Engine>()
            coEvery { engine.execute(any(), incrementalExecution = any()) } coAnswers {
                val call = calls.getAndIncrement()
                entered[call].complete(Unit)
                if (call == 0) {
                    try {
                        awaitCancellation()
                    } finally {
                        firstCancelled.complete(Unit)
                    }
                }
                releaseSecond.await()
                ExecutionResult.newExecutionResult().data(mapOf("__typename" to "Query")).build()
            }
            val viaduct = viaductOver(engine)
            val cancelFirst: suspend () -> Unit
            val second: Deferred<ServiceExecutionResult>
            when (entryPoint) {
                EntryPoint.EXECUTE -> {
                    val first = launch { viaduct.execute(input) }
                    cancelFirst = { first.cancelAndJoin() }
                    entered[0].await()
                    second = async { viaduct.execute(input) }
                }
                EntryPoint.EXECUTE_ASYNC -> {
                    val first = viaduct.executeAsync(input)
                    cancelFirst = { assertTrue(first.cancel(false)) }
                    entered[0].await()
                    second = viaduct.executeAsync(input).asDeferred()
                }
                EntryPoint.REACTIVE_EXECUTE -> {
                    val first = launch { viaduct.reactiveExecute(input).collect { } }
                    cancelFirst = { first.cancelAndJoin() }
                    entered[0].await()
                    second = async { viaduct.reactiveExecute(input).first() }
                }
            }
            entered[1].await()

            cancelFirst()
            firstCancelled.await()
            assertFalse(second.isCompleted)
            releaseSecond.complete(Unit)

            val result = assertInstanceOf(ServiceExecutionResult.Standard::class.java, second.await())
            assertEquals(mapOf("__typename" to "Query"), result.getData())
        }

    enum class CollectionEnd { CANCELLED, TAKES_FIRST_RESULT, FAILS }

    @ParameterizedTest
    @EnumSource(CollectionEnd::class)
    fun `ending reactiveExecute collection after the first result cancels the incremental result`(end: CollectionEnd) =
        signalTest {
            val resultCancelled = CompletableDeferred<Unit>()
            val engine = mockk<Engine>()
            coEvery { engine.execute(any(), incrementalExecution = true) } returns IncrementalExecutionResultImpl(
                initialResult = ExecutionResult.newExecutionResult().data(mapOf("__typename" to "Query")).build(),
                pending = listOf(PendingEntry("0", ResultPath.rootPath(), null)),
                hasNext = true,
                updates = flow { awaitCancellation() },
                cancelExecution = { resultCancelled.complete(Unit) },
            )
            val results = viaductOver(engine).reactiveExecute(input)

            when (end) {
                CollectionEnd.CANCELLED -> {
                    val firstReceived = CompletableDeferred<Unit>()
                    val collection = launch(start = CoroutineStart.UNDISPATCHED) { results.collectFirst { firstReceived.complete(Unit) } }
                    firstReceived.await()
                    assertFalse(resultCancelled.isCompleted)
                    collection.cancelAndJoin()
                }
                CollectionEnd.TAKES_FIRST_RESULT -> assertInstanceOf(ServiceExecutionResult.Initial::class.java, results.first())
                CollectionEnd.FAILS -> {
                    val failure = assertThrows<IllegalStateException> { results.collectFirst { error("collector failed") } }
                    assertEquals("collector failed", failure.message)
                }
            }

            resultCancelled.await()
        }

    private suspend fun Flow<ServiceExecutionResult>.collectFirst(onFirst: () -> Unit) =
        collect {
            assertInstanceOf(ServiceExecutionResult.Initial::class.java, it)
            onFirst()
        }

    private fun signalTest(block: suspend CoroutineScope.() -> Unit): Unit = runBlocking { withTimeout(5.seconds) { block() } }

    private fun viaductOver(engine: Engine): StandardViaduct {
        val registry = mockk<EngineRegistry>()
        every { registry.getEngine(SchemaId.Base, EngineKind.CURRENT) } returns engine
        return StandardViaduct(registry, standardViaductFactory = mockk(), flagManager = FlagManager.Disabled)
    }

    private class SuspendedEngineCall(incrementalExecution: Boolean) {
        /** Completes with the name of the thread the engine call started on. */
        val entered = CompletableDeferred<String>()
        val cancelled = CompletableDeferred<Unit>()
        val engine = mockk<Engine>()

        init {
            coEvery { engine.execute(any(), incrementalExecution = incrementalExecution) } coAnswers {
                entered.complete(Thread.currentThread().name)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
        }
    }
}
