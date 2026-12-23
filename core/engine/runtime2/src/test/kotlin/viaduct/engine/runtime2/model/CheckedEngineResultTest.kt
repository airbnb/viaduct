@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.runtime2.model.testing.TestWorld

class CheckedEngineResultTest {
    @Test
    fun `cell completion includes every cell slot`() {
        val cell = newCell()

        assertFalse(cell.isCompleted)
        cell.value.set("ready")
        assertFalse(cell.isCompleted)

        cell.fieldCheckerResult.complete(null)
        assertTrue(cell.isCompleted)
    }

    @Test
    fun `unfinished value or checker slots produce pending attempts`() {
        val valuePending = newCell()
        valuePending.value
        assertSame(EngineResultIsPending, valuePending.materializeCheckedValue(isFieldCheckerFinal = false) { true })

        val fieldPending = newCell()
        fieldPending.value.set("field")
        fieldPending.fieldCheckerResult
        assertSame(EngineResultIsPending, fieldPending.materializeCheckedValue(isFieldCheckerFinal = false) { true })

        val (typePending, _) = newObjectCell(Promise.ofDeferred())
        typePending.fieldCheckerResult.complete(null)
        assertSame(EngineResultIsPending, typePending.materializeCheckedValue(isFieldCheckerFinal = false) { true })
    }

    @Test
    fun `null checker results leave values open including null`() {
        val valueCell = newCell()
        valueCell.value.set("open")
        valueCell.fieldCheckerResult.complete(null)
        assertSame("open", valueCell.materializeCheckedValue(isFieldCheckerFinal = false) { true })

        val nullCell = newCell()
        nullCell.value.set(null)
        nullCell.fieldCheckerResult.complete(null)
        assertNull(nullCell.materializeCheckedValue(isFieldCheckerFinal = false) { true })
    }

    @Test
    fun `final denial short circuits an unfinished value slot`() {
        val denial = TestCheckerError("denied")
        val cell = newCell()
        cell.value
        cell.setActivated(true)
        assertTrue(cell.fieldCheckerResult.complete(denial))

        val materialized = cell.materializeCheckedValue(isFieldCheckerFinal = true) { true }

        assertSame(denial.error, (materialized as ErrorEngineResult).errorData.cause)
    }

    @Test
    fun `awaiting checked value returns a final denial before the raw value`(): Unit =
        runBlocking {
            val denial = TestCheckerError("asynchronous denial")
            val cell = newCell()
            cell.value
            val checkerPromise = cell.fieldCheckerResult
            cell.setActivated(true)
            val awaiting =
                async(start = CoroutineStart.UNDISPATCHED) {
                    cell.awaitCheckedValue(isFieldCheckerFinal = true) { true }
                }

            assertFalse(awaiting.isCompleted)
            checkerPromise.complete(denial)
            val result = withTimeout(1_000) { awaiting.await() }

            assertSame(denial.error, (result as ErrorEngineResult).errorData.cause)
            assertFalse(cell.value.isCompleted)
        }

    @Test
    fun `final denial does not depend on whether or how the value completes`() {
        val denial = TestCheckerError("denied")
        val rawError = ErrorEngineResult.of(EngineErrorData.of(IllegalStateException("raw")))
        val completions =
            listOf<(EngineResultCell) -> Unit>(
                { },
                { it.value.set("secret") },
                { it.value.set(null) },
                { it.value.set(rawError) },
                {
                    it.value.claim()
                    it.value.fail(IllegalStateException("failed promise"))
                },
            )
        completions.forEach { complete ->
            val cell = newCell()
            cell.value
            cell.setActivated(true)
            cell.fieldCheckerResult.complete(denial)

            complete(cell)

            assertSame(denial.error, (cell.materializeCheckedValue(isFieldCheckerFinal = true) { true } as ErrorEngineResult).errorData.cause)
        }
    }

    @Test
    fun `final denial that does not apply to the consumer still waits for the value`() {
        val cell = newCell()
        cell.value
        cell.setActivated(true)
        cell.fieldCheckerResult.complete(TestCheckerError("exempt"))
        assertSame(EngineResultIsPending, cell.materializeCheckedValue(isFieldCheckerFinal = true) { false })

        cell.value.set("open")

        assertSame("open", cell.materializeCheckedValue(isFieldCheckerFinal = true) { false })
    }

    @Test
    fun `denial that a type result could combine with stays pending until the value completes`() {
        val denial = TestCheckerError("denied")
        val rawError = ErrorEngineResult.of(EngineErrorData.of(IllegalStateException("raw")))
        listOf("secret", null, rawError).forEach { raw ->
            val cell = newCell()
            cell.value
            cell.setActivated(true)
            assertTrue(cell.fieldCheckerResult.complete(denial))
            assertSame(EngineResultIsPending, cell.materializeCheckedValue(isFieldCheckerFinal = false) { true })

            cell.value.set(raw)

            assertSame(denial.error, (cell.materializeCheckedValue(isFieldCheckerFinal = false) { true } as ErrorEngineResult).errorData.cause)
        }
    }

    @Test
    fun `awaited outcome does not depend on slot completion order`(): Unit =
        runBlocking {
            val fieldError = TestCheckerError("field")
            val applicableError = TestCheckerError("combined")
            val exemptError = TestCheckerError("exempt")
            val orders =
                listOf(
                    listOf(Slot.FIELD_CHECK, Slot.VALUE, Slot.TYPE_CHECK),
                    listOf(Slot.FIELD_CHECK, Slot.TYPE_CHECK, Slot.VALUE),
                    listOf(Slot.VALUE, Slot.FIELD_CHECK, Slot.TYPE_CHECK),
                    listOf(Slot.VALUE, Slot.TYPE_CHECK, Slot.FIELD_CHECK),
                    listOf(Slot.TYPE_CHECK, Slot.FIELD_CHECK, Slot.VALUE),
                    listOf(Slot.TYPE_CHECK, Slot.VALUE, Slot.FIELD_CHECK),
                )

            listOf(applicableError, exemptError).forEach { combinedError ->
                val outcomes =
                    orders.associateWith { order ->
                        val typePromise = Promise.ofDeferred<CheckerResult?>()
                        val (cell, value) = newPendingObjectCell(typePromise)
                        val awaiting =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                cell.awaitCheckedValue(isFieldCheckerFinal = false) { error -> error !== exemptError }
                            }
                        order.forEach { slot ->
                            when (slot) {
                                Slot.FIELD_CHECK -> cell.fieldCheckerResult.complete(fieldError)
                                Slot.VALUE -> cell.value.set(value)
                                Slot.TYPE_CHECK -> typePromise.complete(CombiningCheckerError(fieldError, combinedError))
                            }
                            // Lets the reader observe this slot before the next one completes.
                            yield()
                        }
                        when (val result = withTimeout(1_000) { awaiting.await() }) {
                            value -> "allowed"
                            else -> (result as ErrorEngineResult).errorData.cause?.message
                        }
                    }

                val expected = if (combinedError === exemptError) "allowed" else "combined"
                assertEquals(orders.associateWith { expected }, outcomes)
            }
        }

    @Test
    fun `unfinished checker slot takes precedence over a raw error`() {
        val rawError = ErrorEngineResult.of(EngineErrorData.of(IllegalStateException("raw")))
        val cell = newCell()
        cell.value.set(rawError)
        val fieldPromise = cell.fieldCheckerResult

        assertFalse(cell.isCompleted)
        assertSame(EngineResultIsPending, cell.materializeCheckedValue(isFieldCheckerFinal = false) { true })

        fieldPromise.complete(CheckerResult.Success)
        assertSame(rawError, cell.materializeCheckedValue(isFieldCheckerFinal = false) { true })
    }

    @Test
    fun `type and field errors combine before consumer applicability`() {
        val fieldError = TestCheckerError("field")
        val combinedError = TestCheckerError("combined")
        val typeError = CombiningCheckerError(fieldError, combinedError)
        val (cell, value) = newObjectCell(Promise.of(typeError))
        assertTrue(cell.fieldCheckerResult.complete(fieldError))
        var observedError: CheckerResult.Error? = null

        val denied =
            cell.materializeCheckedValue(isFieldCheckerFinal = false) { error ->
                observedError = error
                true
            }

        assertSame(combinedError, observedError)
        assertSame(combinedError.error, (denied as ErrorEngineResult).errorData.cause)
        assertSame(value, cell.materializeCheckedValue(isFieldCheckerFinal = false) { false })
    }

    @Test
    fun `denial by a read failure keeps its cause and shares its report claim`() {
        listOf(IllegalStateException("raw"), null).forEach { cause ->
            listOf(false, true).forEach { isReported ->
                val rawError = if (cause == null) EngineErrorData.of() else EngineErrorData.of(cause)
                if (isReported) assertTrue(rawError.claimReport())
                val cell = newCell()
                cell.value.set("secret")
                cell.fieldCheckerResult.complete(TestCheckerError("denied", EngineErrorDataReadException.of(rawError)))

                val denial = (cell.materializeCheckedValue(isFieldCheckerFinal = false) { true } as ErrorEngineResult).errorData

                assertTrue(denial.isAccessDenial)
                assertFalse(rawError.isAccessDenial)
                assertSame(cause, denial.cause)
                assertFalse(denial.claimReport())
                assertFalse(rawError.claimReport())
            }
        }
    }

    private enum class Slot { FIELD_CHECK, VALUE, TYPE_CHECK }

    private fun newObjectCell(typeCheckerResult: Promise<CheckerResult?>): Pair<EngineResultCell, ObjectEngineResult> =
        newPendingObjectCell(typeCheckerResult).also { (cell, value) -> cell.value.set(value) }

    private fun newPendingObjectCell(typeCheckerResult: Promise<CheckerResult?>): Pair<EngineResultCell, ObjectEngineResult> {
        val schema =
            TestWorld
                .fromSDL(
                    """
                    type Query { value: Value }
                    type Value { text: String }
                    """.trimIndent(),
                ).schema
        val valueType = schema.requireType("Value")
        require(valueType is viaduct.graphql.schema.ViaductSchema.Object)
        val value =
            ObjectEngineResult.of(
                type = valueType,
                typeCheckerResult = typeCheckerResult,
                mutable = true,
            )
        val cell =
            ObjectEngineResult
                .of(schema.requireQueryTypeDef(), mutable = true)
                .reserveCell(
                    ObjectEngineResult.GroundKey.of(
                        schema.requireObjectField("Query", "value"),
                        emptyMap(),
                    ),
                )
        cell.value
        cell.setActivated(true)
        return cell to value
    }

    private fun newCell(): EngineResultCell {
        val schema = TestWorld.fromSDL("type Query { value: String }").schema
        return ObjectEngineResult
            .of(schema.requireQueryTypeDef(), mutable = true)
            .reserveCell(
                ObjectEngineResult.GroundKey.of(
                    schema.requireObjectField("Query", "value"),
                    emptyMap(),
                ),
            )
    }
}

private open class TestCheckerError(
    message: String,
    override val error: Exception = IllegalStateException(message),
) : CheckerResult.Error {
    override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = true

    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = this
}

private class CombiningCheckerError(
    private val expectedFieldError: CheckerResult.Error,
    private val combinedError: CheckerResult.Error,
) : TestCheckerError("type") {
    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error {
        assertSame(expectedFieldError, fieldResult)
        return combinedError
    }
}
