package viaduct.java.runtime.bridge

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.FullSchema
import viaduct.engine.api.mocks.MockSchema
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.java.api.context.ResolverExecutionContext
import viaduct.java.api.internal.BaseBatchedFieldResolver
import viaduct.java.api.internal.BaseBatchedNodeResolver
import viaduct.java.api.internal.BaseUnbatchedFieldResolver
import viaduct.java.api.internal.BaseUnbatchedNodeResolver
import viaduct.java.api.internal.InternalContext
import viaduct.java.api.internal.ObjectBase
import viaduct.java.api.resolvers.FieldValue
import viaduct.java.api.types.NodeObject
import viaduct.service.api.spi.globalid.GlobalIDCodecDefault

@OptIn(ExperimentalCoroutinesApi::class)
class JavaResolverExecutorLifecycleTest {
    enum class ExecutorKind { FIELD, BATCHED_FIELD, NODE, BATCHED_NODE }

    @ParameterizedTest
    @EnumSource(ExecutorKind::class)
    fun `executor waits for a subquery after the resolver future completes`(kind: ExecutorKind): Unit =
        runTest {
            val finish = CompletableDeferred<EngineObjectData.Sync>()
            val engineContext = subqueryContext { finish.await() }
            val returned = CompletableDeferred<Unit>()
            val data = mockk<EngineObjectData.Sync>()
            lateinit var subquery: CompletableFuture<SubqueryResult>
            val invocation = async {
                invokeResolver(kind, engineContext) { context ->
                    subquery = context.query("value", SubqueryResult::class.java)
                    CompletableFuture.completedFuture(Unit)
                }
                returned.complete(Unit)
            }

            try {
                runCurrent()
                assertFalse(returned.isCompleted)
            } finally {
                finish.complete(data)
            }

            invocation.await()
            assertTrue(subquery.isDone)
            assertSame(data, subquery.join().data)
        }

    @ParameterizedTest
    @EnumSource(ExecutorKind::class)
    fun `owner cancellation waits for in-flight subquery cleanup`(kind: ExecutorKind): Unit =
        runTest {
            val started = CompletableDeferred<Unit>()
            val cleaningUp = CompletableDeferred<Unit>()
            val finishCleanup = CompletableDeferred<Unit>()
            val engineContext = subqueryContext {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleaningUp.complete(Unit)
                        finishCleanup.await()
                    }
                }
            }
            lateinit var subquery: CompletableFuture<SubqueryResult>
            val invocation = async {
                invokeResolver(kind, engineContext) { context ->
                    subquery = context.query("value", SubqueryResult::class.java)
                    CompletableFuture()
                }
            }
            started.await()
            invocation.cancel()

            try {
                runCurrent()
                assertTrue(cleaningUp.isCompleted)
                assertFalse(invocation.isCompleted)
            } finally {
                finishCleanup.complete(Unit)
                if (!cleaningUp.isCompleted) subquery.cancel(false)
            }

            invocation.join()
            assertTrue(subquery.isCancelled)
        }

    @ParameterizedTest
    @EnumSource(ExecutorKind::class)
    fun `cancelling the subquery future stops its coroutine without cancelling the executor`(kind: ExecutorKind): Unit =
        runTest {
            val started = CompletableDeferred<Unit>()
            val cleanedUp = CompletableDeferred<Unit>()
            val engineContext = subqueryContext {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    cleanedUp.complete(Unit)
                }
            }
            val resolverResult = CompletableFuture<Unit>()
            lateinit var subquery: CompletableFuture<SubqueryResult>
            val invocation = async {
                invokeResolver(kind, engineContext) { context ->
                    subquery = context.query("value", SubqueryResult::class.java)
                    resolverResult
                }
            }
            started.await()

            try {
                assertTrue(subquery.cancel(false))
                runCurrent()
                assertTrue(cleanedUp.isCompleted)
                assertTrue(invocation.isActive)
            } finally {
                resolverResult.complete(Unit)
            }

            invocation.await()
        }

    @ParameterizedTest
    @EnumSource(ExecutorKind::class)
    fun `handling the future cannot suppress interruption or fatal JVM failures`(kind: ExecutorKind): Unit =
        runTest {
            for (signal in listOf(InterruptedException("interrupted"), InternalError("fatal"))) {
                val engineContext = subqueryContext {
                    yield()
                    throw signal
                }

                val failure = assertThrows<Throwable> {
                    invokeResolver(kind, engineContext) { context ->
                        context.query("value", SubqueryResult::class.java).handle<Unit> { _, _ -> }
                    }
                }

                assertEquals(signal.javaClass, failure.javaClass)
                assertEquals(signal.message, failure.message)
                assertTrue(currentCoroutineContext().isActive)
            }
        }

    private suspend fun invokeResolver(
        kind: ExecutorKind,
        context: EngineExecutionContext,
        resolve: (ResolverExecutionContext) -> CompletableFuture<Unit>,
    ) {
        val results = when (kind) {
            ExecutorKind.FIELD -> {
                val resolver = BaseUnbatchedFieldResolver { ctx -> resolve(ctx).thenApply { "field" } }
                val executor = JavaFieldResolverExecutorImpl(Provider { resolver }, "Query.field", "FieldResolver")
                executor.batchResolve(listOf(fieldSelector()), context).values
            }
            ExecutorKind.BATCHED_FIELD -> {
                val resolver = BaseBatchedFieldResolver { contexts ->
                    val ctx = contexts.single()
                    resolve(ctx).thenApply { mapOf(ctx to "field") }
                }
                val executor = FieldBatchResolverExecutorImpl(Provider { resolver }, "Query.field", "BatchFieldResolver")
                executor.batchResolve(listOf(fieldSelector()), context).values
            }
            ExecutorKind.NODE -> {
                val resolver = BaseUnbatchedNodeResolver { ctx -> resolve(ctx).thenApply { TestNode(mockk()) } }
                val executor = JavaNodeResolverExecutorImpl(Provider { resolver }, "TestNode", "NodeResolver")
                executor.resolve(listOf(nodeSelector()), context).values
            }
            ExecutorKind.BATCHED_NODE -> {
                val resolver = BaseBatchedNodeResolver<TestNode> { contexts ->
                    val ctx = contexts.single()
                    resolve(ctx).thenApply { mapOf(ctx to FieldValue.ofValue(TestNode(mockk()))) }
                }
                val executor = NodeBatchResolverExecutorImpl(Provider { resolver }, "TestNode", "BatchNodeResolver")
                executor.resolve(listOf(nodeSelector()), context).values
            }
        }
        results.single().getOrThrow()
    }

    private fun fieldSelector() = FieldResolverExecutor.Selector(emptyMap(), null, { error("No object selections") }, { error("No query selections") })

    private fun nodeSelector() = NodeResolverExecutor.Selector(GlobalIDCodecDefault.serialize("TestNode", "1"), mockk())

    private class TestNode(data: EngineObjectData.Sync) : ObjectBase(null, data), NodeObject
}

internal class SubqueryResult(
    val context: InternalContext,
    val data: EngineObjectData.Sync,
)

internal fun subqueryContext(resolve: suspend () -> EngineObjectData.Sync): EngineExecutionContext {
    val schema = FullSchema(MockSchema.mk("extend type Query { value: Int }"))
    return mockk {
        every { requestContext } returns null
        every { activeSchema } returns schema
        every { fullSchema } returns schema
        every { globalIDCodec } returns GlobalIDCodecDefault
        every { engineSelectionSetFactory.engineSelectionSet("Query", "value", emptyMap()) } returns mockk()
        coEvery { resolveSelectionSet(any(), any()) } coAnswers { resolve() }
    }
}
