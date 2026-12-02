@file:OptIn(viaduct.apiannotations.InternalApi::class)

package viaduct.engine.runtime2.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.errors.DataFailureException
import viaduct.errors.FrameworkException
import viaduct.errors.TenantResolverException
import viaduct.errors.TenantUsageException
import viaduct.errors.handleAccessorErrors
import viaduct.errors.handleFrameworkErrors
import viaduct.errors.handleFrameworkErrorsSuspend
import viaduct.errors.nullOnDataFailure

class EngineErrorDataReadExceptionTest {
    @Test
    fun `suspend hard reads give unclassified stored faults framework attribution`(): Unit =
        runTest {
            for (error in listOf(EngineErrorData.of(), EngineErrorData.of(IllegalStateException("engine fault")))) {
                val value = objectWithError(error)
                for (optional in listOf(false, true)) {
                    val failure = assertThrows<FrameworkException> {
                        if (optional) value.fetchOrNull("value") else value.fetch("value")
                    }

                    assertSame(error, (failure.cause as EngineErrorDataReadException).errorData)
                }
            }
        }

    @Test
    fun `cause-free stored faults retain framework attribution`() {
        val error = EngineErrorData.of()

        val failure = assertThrows<FrameworkException> {
            handleAccessorErrors("Item.value") { read(error) }
        }

        assertSame(error, (failure.cause as EngineErrorDataReadException).errorData)
    }

    @Test
    fun `soft reads recover from data failures without tenant attribution`() {
        val cause = object : RuntimeException("data unavailable"), DataFailureException {}

        assertNull(nullOnDataFailure { handleAccessorErrors("Item.value") { read(EngineErrorData.of(cause)) } })
    }

    @Test
    fun `unclassified stored faults retain framework attribution`() {
        val cause = IllegalStateException("engine fault")
        val error = EngineErrorData.of(cause)

        val failure = assertThrows<FrameworkException> {
            nullOnDataFailure {
                handleAccessorErrors("Item.value") { read(error) }
            }
        }

        assertSame(cause, failure.cause?.cause)
    }

    @Test
    fun `suspend hard reads preserve stored cancellation identity`(): Unit =
        runTest {
            val cancellation = CancellationException("cancelled dependency")
            val error = EngineErrorData.of(TenantResolverException(cancellation, "Query.value"))
            val value = objectWithError(error)

            for (optional in listOf(false, true)) {
                val failure = assertThrows<CancellationException> {
                    if (optional) value.fetchOrNull("value") else value.fetch("value")
                }

                assertSame(cancellation, failure)
            }
        }

    @Test
    fun `suspend hard reads preserve caller cancellation`(): Unit =
        runTest {
            val requestCancellation = CancellationException("request cancelled")
            val value = objectWithError(EngineErrorData.of(CancellationException("dependency cancelled")))
            var failure: Throwable? = null

            launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel(requestCancellation)
                failure = runCatching {
                    handleFrameworkErrorsSuspend("Item.value") { value.fetch("value") }
                }.exceptionOrNull()
            }.join()

            assertSame(requestCancellation, failure)
        }

    @Test
    fun `framework boundaries preserve stored error identity`() {
        val cause = TenantResolverException(IllegalStateException("resolver failed"), "Query.value")
        val error = EngineErrorData.of(cause)

        val failure = assertThrows<EngineErrorDataReadException> {
            handleFrameworkErrors("Query.value") { read(error) }
        }

        assertSame(error, failure.errorData)
        assertSame(cause, failure.cause)
    }

    @Test
    fun `soft reads propagate stored framework failures`() {
        val cause = FrameworkException("framework failed", IllegalStateException("bug"))
        val error = EngineErrorData.of(cause)

        val failure = assertThrows<EngineErrorDataReadException> {
            nullOnDataFailure {
                handleAccessorErrors("Query.value") { read(error) }
            }
        }

        assertSame(error, failure.errorData)
        assertSame(cause, failure.cause)
    }

    @Test
    fun `soft reads propagate stored usage failures`() {
        val cause = TenantUsageException("invalid field usage")
        val error = EngineErrorData.of(cause)

        val failure = assertThrows<EngineErrorDataReadException> {
            nullOnDataFailure {
                handleAccessorErrors("Query.value") { read(error) }
            }
        }

        assertSame(error, failure.errorData)
        assertSame(cause, failure.cause)
    }

    @Test
    fun `accessor boundaries preserve stored cancellation identity`() {
        val cause = CancellationException("cancelled")
        val error = EngineErrorData.of(cause)

        val failure = assertThrows<CancellationException> {
            nullOnDataFailure {
                handleAccessorErrors("Query.value") { read(error) }
            }
        }

        assertSame(cause, failure)
    }

    private fun read(error: EngineErrorData): Any? = objectWithError(error).get("value")

    private fun objectWithError(error: EngineErrorData): EngineObjectData.Sync {
        val world = TestWorld.fromDSL(
            """
            extend type Query {
                item: Item @resolver(isSelective: false, script: "{'value': failure}")
            }
            type Item { value: String }
            """.trimIndent(),
            scriptBindings = mapOf("failure" to error),
        )
        val field = world.schema.requireObjectField("Query", "item")
        val root = world.resolverRegistry.createRootQueryInput()
        lateinit var output: EngineObjectData.Sync
        runTest {
            output = world.resolverRegistry.resolver(field)(
                input = root,
                queryValue = root,
                arguments = Arguments.Resolved.of(field, emptyMap()),
                selections = selectionForestOf(),
                executionContext = ResolutionExecutionContext.Unsupported,
            ) as EngineObjectData.Sync
        }
        return output
    }
}
