@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.Promise
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.outputValue
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.resolution.framework.CycleCheckState
import viaduct.engine.runtime2.resolution.framework.CycleTask
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.fieldResolverCycleTask
import viaduct.engine.runtime2.resolution.framework.materializeResult
import viaduct.engine.runtime2.resolution.framework.requiresStandardResolution
import viaduct.engine.runtime2.resolution.materializeResolverInput as materializeResolutionInput
import viaduct.engine.runtime2.resolvers.materializeResolverInput as materializeGroundedInput
import viaduct.errors.UnsetFieldException

class MaterializeResolverInputTest {
    @Test
    fun `sharing a layout never shares operation values`(): Unit =
        runBlocking {
            val fixture = TestWorld.fromSDL("type Query { value: Int }")
            val type = fixture.schema.requireQueryTypeDef()
            val key = ObjectEngineResult.GroundKey.of(fixture.schema.requireObjectField("Query", "value"), emptyMap())
            val selections = fixture.schemas.fragmentFrom("fragment Input on Query { alias: value }").materializeSelections
            for (value in listOf(1, 2)) {
                val result = ObjectEngineResult.of(type, values = mapOf(key to value))
                val input = result.materializeResolutionInput(
                    operation = SharedOperationContext.create(fixture.assumptions),
                    cycleChecker = CycleCheckState.createNOP(),
                    selections = selections,
                    reader = result.fieldResolverCycleTask(emptyList()),
                    resultPath = emptyList(),
                    checked = false,
                )
                assertEquals(value, input.get("alias"))
                assertFalse(input.isPresent("value"))
            }
        }

    @Test
    fun `conditionally excluded selections are present and read as null without a stored value`(): Unit =
        runBlocking {
            val fixture = TestWorld.fromSDL("type Query { value: Int other: Int }")
            val type = fixture.schema.requireQueryTypeDef()
            val key = ObjectEngineResult.GroundKey.of(fixture.schema.requireObjectField("Query", "value"), emptyMap())
            val selections = fixture.schemas.fragmentFrom("fragment Input on Query { value dropped: other @skip(if: true) }").materializeSelections
            val result = ObjectEngineResult.of(type, values = mapOf(key to 1))
            val operation = SharedOperationContext.create(fixture.assumptions)
            val reader = result.fieldResolverCycleTask(emptyList())
            val inputs =
                withTimeout(1_000) {
                    listOf(
                        result.materializeResolutionInput(
                            operation = operation,
                            cycleChecker = CycleCheckState.createNOP(),
                            selections = selections,
                            reader = reader,
                            resultPath = emptyList(),
                            checked = false,
                        ),
                        result.materializeResult(
                            operation = operation,
                            selections = selections,
                            reader = reader,
                            checked = false,
                        ),
                    )
                }
            for (input in inputs) {
                assertEquals(1, input.get("value"))
                assertNull(input.get("dropped"))
                assertNull(input.fetch("dropped"))
                assertTrue(input.isPresent("dropped"))
                assertFailsWith<UnsetFieldException> { input.outputValue("dropped") }
                assertFalse(input.isPresent("other"))
                assertEquals(listOf("value"), input.getSelections().toList())
            }
        }

    @Test
    fun `a conditionally excluded selection of a reused input still requires standard resolution`(): Unit =
        runBlocking {
            val fixture = TestWorld.fromSDL("type Query { value: Int other: Int }")
            val type = fixture.schema.requireQueryTypeDef()
            val value = ObjectEngineResult.GroundKey.of(fixture.schema.requireObjectField("Query", "value"), emptyMap())
            val other = ObjectEngineResult.GroundKey.of(fixture.schema.requireObjectField("Query", "other"), emptyMap())
            val result = ObjectEngineResult.of(type, values = mapOf(value to 1))
            val input = result.materializeResolutionInput(
                operation = SharedOperationContext.create(fixture.assumptions),
                cycleChecker = CycleCheckState.createNOP(),
                selections = fixture.schemas.fragmentFrom("fragment Input on Query { value other @skip(if: true) }").materializeSelections,
                reader = result.fieldResolverCycleTask(emptyList()),
                resultPath = emptyList(),
                checked = false,
            )

            assertTrue(input.isPresent("other"))
            assertTrue(input.requiresStandardResolution(other))
            assertFalse(input.requiresStandardResolution(value))
        }

    @Test
    fun `an object whose selections are all conditionally excluded reads them as null`(): Unit =
        runBlocking {
            val fixture = TestWorld.fromSDL("type Query { value: Int other: Int }")
            val type = fixture.schema.requireQueryTypeDef()
            val key = ObjectEngineResult.GroundKey.of(fixture.schema.requireObjectField("Query", "value"), emptyMap())
            val selections = fixture.schemas.fragmentFrom("fragment Input on Query { dropped: value @skip(if: true) }").materializeSelections
            val result = ObjectEngineResult.of(type, values = mapOf(key to 1))
            val operation = SharedOperationContext.create(fixture.assumptions)
            val reader = result.fieldResolverCycleTask(emptyList())
            val inputs =
                withTimeout(1_000) {
                    mapOf(
                        "materializeResolverInput" to
                            result.materializeResolutionInput(
                                operation = operation,
                                cycleChecker = CycleCheckState.createNOP(),
                                selections = selections,
                                reader = reader,
                                resultPath = emptyList(),
                                checked = false,
                            ),
                        "materializeResult" to
                            result.materializeResult(
                                operation = operation,
                                selections = selections,
                                reader = reader,
                                checked = false,
                            ),
                    )
                }
            for ((materializer, input) in inputs) {
                assertNull(input.get("dropped"), materializer)
                assertNull(input.fetch("dropped"), materializer)
                assertTrue(input.isPresent("dropped"), materializer)
                assertFailsWith<UnsetFieldException>(materializer) { input.outputValue("dropped") }
                assertFalse(input.isPresent("value"), materializer)
                assertEquals(emptyList(), input.getSelections().toList(), materializer)
                assertFailsWith<UnsetFieldException>(materializer) { input.get("other") }
            }
        }

    @Test
    fun `numbered reference resolver input materialization is driven by checker slot presence`(): Unit =
        runBlocking {
            assertSlotDrivenMaterialization { result, operation, selections, reader ->
                result.materializeGroundedInput(
                    operation = operation,
                    cycleChecker = CycleCheckState.createNOP(),
                    selections = selections,
                    reader = reader,
                )
            }
        }

    @Test
    fun `Resolution input materialization is driven by checker slot presence`(): Unit =
        runBlocking {
            assertSlotDrivenMaterialization { result, operation, selections, reader ->
                result.materializeResolutionInput(
                    operation = operation,
                    cycleChecker = CycleCheckState.createNOP(),
                    selections = selections,
                    reader = reader,
                    resultPath = emptyList(),
                )
            }
        }
}

private suspend fun assertSlotDrivenMaterialization(
    materialize: suspend (
        ObjectEngineResult,
        SharedOperationContext<*>,
        MaterializeSelectionForest,
        CycleTask,
    ) -> EngineObjectData.Sync,
) {
    val worldFixture = TestWorld
        .fromSDL(
            """
                type Query {
                  value: Value!
                  values: [Value!]!
                  scalar: String!
                }

                type Value {
                  text: String!
                }
            """.trimIndent(),
            typeCheckers = { schema ->
                val value = schema.loweredSchema.requireType("Value") as viaduct.graphql.schema.ViaductSchema.Object
                mapOf(value to TypeCheckerResolver.of(value, schema.loweredSchema.requireQueryTypeDef()) { _, _ -> CheckerResult.Success })
            },
        )
    val world = worldFixture.assumptions
    val operation = SharedOperationContext.create(world)
    val valueType = world.schema.requireType("Value")
    require(valueType is viaduct.graphql.schema.ViaductSchema.Object)
    val textKey =
        ObjectEngineResult.GroundKey.of(
            world.schema.requireObjectField("Value", "text"),
            emptyMap(),
        )

    fun valueResult(text: String): ObjectEngineResult =
        ObjectEngineResult.of(
            type = valueType,
            values = mapOf(textKey to text),
        )

    fun valueResult(
        text: String,
        typeCheckerResult: CheckerResult,
    ): ObjectEngineResult =
        ObjectEngineResult.of(
            type = valueType,
            typeCheckerResult = Promise.of(typeCheckerResult),
            values = mapOf(textKey to text),
        )
    val key =
        ObjectEngineResult.GroundKey.of(
            world.schema.requireObjectField("Query", "value"),
            emptyMap(),
        )
    val selections =
        worldFixture.schemas
            .fragmentFrom("fragment ignored on Query { value { text } }")
            .materializeSelections

    val openResult =
        ObjectEngineResult.of(
            type = world.schema.requireQueryTypeDef(),
            values = mapOf(key to valueResult("open")),
            fieldCheckerResults = emptyMap(),
        )
    val openInput =
        materialize(
            openResult,
            operation,
            selections,
            openResult.fieldResolverCycleTask(listOf(key)),
        )

    assertNull(openResult.getCell(key).fieldCheckerResult.get())
    assertEquals("open", assertIs<EngineObjectData.Sync>(openInput.get("value")).get("text"))

    val denial = ResolverInputDenial("field denied")
    val deniedResult =
        ObjectEngineResult.of(
            type = world.schema.requireQueryTypeDef(),
            values = mapOf(key to valueResult("field denied")),
            fieldCheckerResults = mapOf(key to denial),
        )
    val deniedInput =
        materialize(
            deniedResult,
            operation,
            selections,
            deniedResult.fieldResolverCycleTask(listOf(key)),
        )

    assertSame(denial.error, assertIs<EngineErrorData>(deniedInput.outputValue("value")).cause)

    val typeDenial = ResolverInputDenial("type denied")
    val typeDeniedResult =
        ObjectEngineResult.of(
            type = world.schema.requireQueryTypeDef(),
            values = mapOf(key to valueResult("type denied", typeDenial)),
            fieldCheckerResults = emptyMap(),
        )
    val typeDeniedInput =
        materialize(
            typeDeniedResult,
            operation,
            selections,
            typeDeniedResult.fieldResolverCycleTask(listOf(key)),
        )

    assertSame(typeDenial.error, assertIs<EngineErrorData>(typeDeniedInput.outputValue("value")).cause)

    val fieldDenial = ResolverInputDenial("combined field denial")
    val combinedDenial = ResolverInputDenial("combined denial")
    val combiningTypeDenial = CombiningTypeDenial(fieldDenial, combinedDenial)
    val multiplyDeniedResult =
        ObjectEngineResult.of(
            type = world.schema.requireQueryTypeDef(),
            values =
                mapOf(
                    key to valueResult("multiply denied", combiningTypeDenial),
                ),
            fieldCheckerResults = mapOf(key to fieldDenial),
        )
    val multiplyDeniedInput =
        materialize(
            multiplyDeniedResult,
            operation,
            selections,
            multiplyDeniedResult.fieldResolverCycleTask(listOf(key)),
        )

    assertSame(
        combinedDenial.error,
        assertIs<EngineErrorData>(multiplyDeniedInput.outputValue("value")).cause,
    )

    val valuesKey =
        ObjectEngineResult.GroundKey.of(
            world.schema.requireObjectField("Query", "values"),
            emptyMap(),
        )
    val listItemDenial = ResolverInputDenial("list item type denied")
    val listResult =
        ListEngineResult.of(
            typeExpr = valuesKey.field.outputType.unwrapList()!!,
            values = listOf(valueResult("list item", listItemDenial)),
        )
    val listedResult =
        ObjectEngineResult.of(
            type = world.schema.requireQueryTypeDef(),
            values = mapOf(valuesKey to listResult),
            fieldCheckerResults = emptyMap(),
        )
    val listedSelections =
        worldFixture.schemas
            .fragmentFrom("fragment ignored on Query { values { text } }")
            .materializeSelections
    val listedInput =
        materialize(
            listedResult,
            operation,
            listedSelections,
            listedResult.fieldResolverCycleTask(listOf(valuesKey)),
        )

    val listedValues = assertIs<List<*>>(listedInput.outputValue("values"))
    assertSame(listItemDenial.error, assertIs<EngineErrorData>(listedValues.single()).cause)

    val rawFailure = EngineErrorData.of(IllegalStateException("raw failure"))
    val failedResult = ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
    val failedCell = failedResult.reserveCell(key)
    failedCell.value.set(ErrorEngineResult.of(rawFailure))
    failedCell.fieldCheckerResult.complete(CheckerResult.Success)
    val failedInput =
        withTimeout(1_000) {
            materialize(
                failedResult,
                operation,
                selections,
                failedResult.fieldResolverCycleTask(listOf(key)),
            )
        }

    assertSame(rawFailure, failedInput.outputValue("value"))

    val scalarKey = ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Query", "scalar"), emptyMap())
    val scalarSelections = worldFixture.schemas.fragmentFrom("fragment ignored on Query { scalar }").materializeSelections
    val shortCircuitDenial = ResolverInputDenial("short circuit")
    val shortCircuitedResult = ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
    val shortCircuitedCell = shortCircuitedResult.reserveCell(scalarKey)
    shortCircuitedCell.value
    shortCircuitedCell.setActivated(true)
    shortCircuitedCell.fieldCheckerResult.complete(shortCircuitDenial)
    val shortCircuitedInput =
        withTimeout(1_000) {
            materialize(
                shortCircuitedResult,
                operation,
                scalarSelections,
                shortCircuitedResult.fieldResolverCycleTask(listOf(scalarKey)),
            )
        }

    assertSame(
        shortCircuitDenial.error,
        assertIs<EngineErrorData>(shortCircuitedInput.outputValue("scalar")).cause,
    )
    assertFalse(shortCircuitedCell.value.isCompleted)

    shortCircuitedCell.value.claim()
    shortCircuitedCell.value.fail(IllegalStateException("failed value promise"))
    val failedValueInput =
        materialize(
            shortCircuitedResult,
            operation,
            scalarSelections,
            shortCircuitedResult.fieldResolverCycleTask(listOf(scalarKey)),
        )
    assertSame(
        shortCircuitDenial.error,
        assertIs<EngineErrorData>(failedValueInput.outputValue("scalar")).cause,
    )

    val firstDenial = ResolverInputDenial("field denial")
    val applicableDenial = ResolverInputDenial("combined denial")
    val exemptDenial = ResolverInputDenial("exempt denial", applicable = false)
    listOf(applicableDenial, exemptDenial).forEach { combined ->
        listOf(true, false).forEach { denialFirst ->
            val pendingResult = ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
            val pendingCell = pendingResult.reserveCell(key)
            pendingCell.value
            pendingCell.setActivated(true)
            val completions =
                listOf(
                    { pendingCell.fieldCheckerResult.complete(firstDenial) },
                    { pendingCell.value.set(valueResult("late", CombiningTypeDenial(firstDenial, combined))) },
                )
            val input =
                coroutineScope {
                    val reading =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            materialize(
                                pendingResult,
                                operation,
                                selections,
                                pendingResult.fieldResolverCycleTask(listOf(key)),
                            )
                        }
                    (if (denialFirst) completions else completions.reversed()).forEach { complete ->
                        complete()
                        // Lets the reader observe this slot before the next one completes.
                        yield()
                    }
                    withTimeout(1_000) { reading.await() }
                }

            val order = "denialFirst=$denialFirst"
            val value = input.outputValue("value")
            if (combined === exemptDenial) {
                assertEquals("late", assertIs<EngineObjectData.Sync>(value, order).get("text"), order)
            } else {
                assertSame(combined.error, assertIs<EngineErrorData>(value, order).cause, order)
            }
        }
    }
}

private class ResolverInputDenial(message: String, private val applicable: Boolean = true) : CheckerResult.Error {
    override val error: Exception = IllegalStateException(message)

    override fun isErrorForResolver(ctx: CheckerResultContext): Boolean {
        val directives = checkNotNull(ctx.fieldDirectives)
        check(!directives.hasDirective("testDirective"))
        return applicable
    }

    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = this
}

private class CombiningTypeDenial(
    private val expectedFieldResult: CheckerResult.Error,
    private val combinedResult: CheckerResult.Error,
) : CheckerResult.Error {
    override val error: Exception = IllegalStateException("uncombined type denial")

    override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = error("The combined result must determine resolver applicability")

    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error {
        assertSame(expectedFieldResult, fieldResult)
        return combinedResult
    }
}
