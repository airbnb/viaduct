@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.FromEnvironment
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.includeAnyReadyAlternative
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.testing.TestWorld

class InclusionConditionActivationTest {
    private val schema =
        TestWorld.fromSDL("type Query { value: Boolean! }").schema
    private val field = schema.requireObjectField("Query", "value")
    private val x = Arguments.Variable.of(field, "x")
    private val y = Arguments.Variable.of(field, "y")

    @Test
    fun `fatal variable binding failures terminate activation`(): Unit =
        runBlocking {
            assertFailsWith<AssertionError> {
                withTimeout(1_000) {
                    InclusionCondition.requires(mapOf(x to true)).includeAnyReadyAlternative { throw AssertionError("fatal variable binding") }
                }
            }
        }

    @Test
    fun `ready true alternative does not mask a completed fatal sibling`(): Unit =
        runBlocking {
            val condition = InclusionCondition.requires(mapOf(x to true))
                .or(InclusionCondition.requires(mapOf(y to true)))
            assertFailsWith<AssertionError> {
                withTimeout(1_000) {
                    condition.includeAnyReadyAlternative { variable ->
                        if (variable == x) true else throw AssertionError("fatal sibling")
                    }
                }
            }
        }

    @Test
    fun `staggered false completions leave no pending activation`(): Unit =
        runBlocking {
            val gates = List(32) { CompletableDeferred<Boolean>() }
            val started = CompletableDeferred<Unit>()
            var reads = 0
            val condition = InclusionCondition.anyOf(
                gates.indices.map { index ->
                    InclusionCondition.requires(mapOf(Arguments.Variable.of(field, "pending$index") to true))
                }
            )
            val result = async {
                condition.includeAnyReadyAlternative { variable ->
                    if (++reads == gates.size) started.complete(Unit)
                    gates[variable.variableName.removePrefix("pending").toInt()].await()
                }
            }
            withTimeout(1_000) { started.await() }
            for (index in gates.indices.reversed()) {
                assertFalse(result.isCompleted)
                gates[index].complete(false)
                yield()
            }
            assertFalse(withTimeout(1_000) { result.await() })
        }

    @Test
    fun `ready true alternative does not await suspended sibling`(): Unit =
        runBlocking {
            val suspended = CompletableDeferred<Boolean>()
            val cancelled = CompletableDeferred<Unit>()
            val condition =
                InclusionCondition.requires(mapOf(x to true))
                    .or(InclusionCondition.requires(mapOf(y to true)))

            assertTrue(
                withTimeout(1_000) {
                    condition.includeAnyReadyAlternative { variable ->
                        if (variable == x) {
                            try {
                                suspended.await()
                            } finally {
                                cancelled.complete(Unit)
                            }
                        } else {
                            true
                        }
                    }
                },
            )
            withTimeout(1_000) { cancelled.await() }
        }

    @Test
    fun `ready true alternative masks sibling failure`(): Unit =
        runBlocking {
            val condition =
                InclusionCondition.requires(mapOf(x to true))
                    .or(InclusionCondition.requires(mapOf(y to true)))

            assertTrue(
                condition.includeAnyReadyAlternative { variable ->
                    if (variable == x) error("failed variable binding") else true
                },
            )
        }

    @Test
    fun `activation returns false only when every alternative is false`(): Unit =
        runBlocking {
            val condition =
                InclusionCondition.requires(mapOf(x to true))
                    .or(InclusionCondition.requires(mapOf(y to true)))

            assertFalse(condition.includeAnyReadyAlternative { false })
            assertFailsWith<IllegalStateException> {
                condition.includeAnyReadyAlternative { variable ->
                    if (variable == x) false else error("failed variable binding")
                }
            }
        }

    @Test
    fun `compact activation preserves distributed conjunction failure`(): Unit =
        runBlocking {
            val z = Arguments.Variable.of(field, "z")
            val condition =
                InclusionCondition.requires(mapOf(x to true))
                    .or(InclusionCondition.requires(mapOf(y to true)))
                    .and(InclusionCondition.requires(mapOf(z to true)))

            assertFailsWith<IllegalStateException> {
                condition.includeAnyReadyAlternative { variable ->
                    when (variable) {
                        x -> error("failed variable binding")
                        y -> true
                        z -> false
                        else -> error("unexpected variable")
                    }
                }
            }
        }

    @Test
    fun `contradictory alternative does not propagate a variable binding failure`(): Unit =
        runBlocking {
            val condition =
                InclusionCondition.requires(mapOf(x to true))
                    .or(InclusionCondition.requires(mapOf(y to true)))
                    .and(InclusionCondition.requires(mapOf(x to false)))

            assertFalse(
                condition.includeAnyReadyAlternative { variable ->
                    if (variable == x) error("failed variable binding") else false
                },
            )
        }

    @Test
    fun `contradictory alternative does not await an irrelevant variable binding`(): Unit =
        runBlocking {
            val suspended = CompletableDeferred<Boolean>()
            val condition =
                InclusionCondition.requires(mapOf(x to true))
                    .or(InclusionCondition.requires(mapOf(y to true)))
                    .and(InclusionCondition.requires(mapOf(x to false)))

            assertFalse(
                withTimeout(1_000) {
                    condition.includeAnyReadyAlternative { variable ->
                        if (variable == x) suspended.await() else false
                    }
                },
            )
        }

    @Test
    fun `wide activation is stack safe`(): Unit =
        runBlocking {
            val condition =
                InclusionCondition.anyOf(
                    (0 until 10_000).map { index ->
                        InclusionCondition.requires(mapOf(Arguments.Variable.of(field, "x$index") to true))
                    },
                )

            assertFalse(condition.includeAnyReadyAlternative { false })
        }

    @Test
    fun `nested contradictory alternatives do not propagate failed variable bindings`(): Unit =
        runBlocking {
            for (condition in nestedContradictions()) {
                assertFalse(
                    condition.includeAnyReadyAlternative { variable ->
                        if (variable == x) error("irrelevant failed variable binding") else false
                    }
                )
            }
        }

    @Test
    fun `nested contradictory alternatives do not await irrelevant variable bindings`(): Unit =
        runBlocking {
            val unresolved = CompletableDeferred<Boolean>()
            for (condition in nestedContradictions()) {
                assertFalse(
                    withTimeout(1_000) {
                        condition.includeAnyReadyAlternative { variable ->
                            if (variable == x) unresolved.await() else false
                        }
                    }
                )
            }
        }

    @Test
    fun `nested pruning retains failures from an explicit left guard`(): Unit =
        runBlocking {
            val alternatives = InclusionCondition.requires(mapOf(x to true))
                .or(InclusionCondition.requires(mapOf(y to true)))
                .or(InclusionCondition.requires(mapOf(Arguments.Variable.of(field, "z") to true)))
            val condition = InclusionCondition.requires(mapOf(x to false)).and(alternatives)
            assertFailsWith<IllegalStateException> {
                condition.includeAnyReadyAlternative { variable ->
                    if (variable == x) error("required left guard failed") else false
                }
            }
        }

    private fun nestedContradictions(): List<InclusionCondition> {
        val xRequired = InclusionCondition.requires(mapOf(x to true))
        val yRequired = InclusionCondition.requires(mapOf(y to true))
        val zRequired = InclusionCondition.requires(mapOf(Arguments.Variable.of(field, "z") to true))
        val wRequired = InclusionCondition.requires(mapOf(Arguments.Variable.of(field, "w") to true))
        val guard = InclusionCondition.requires(mapOf(x to false))
        return listOf(
            xRequired.or(yRequired).or(zRequired),
            yRequired.or(zRequired.or(xRequired)),
            xRequired.and(wRequired).or(yRequired).or(zRequired),
            xRequired.or(yRequired).or(zRequired).and(wRequired.or(yRequired)),
        ).map { it.and(guard) }
    }

    @Test
    fun `equal guarded alternatives exclude demand without reading a failed variable binding`(): Unit =
        runBlocking {
            val z = Arguments.Variable.of(field, "z")
            val xRequired = InclusionCondition.requires(mapOf(x to true))
            val zRequired = InclusionCondition.requires(mapOf(z to true))
            val condition = zRequired.and(xRequired).or(xRequired).and(zRequired)
            assertFalse(
                condition.includeAnyReadyAlternative { variable ->
                    check(variable == z) { "Excluded demand read a failed variable binding" }
                    false
                },
            )
        }

    @Test
    fun `equal guarded alternatives exclude demand without awaiting a pending variable binding`(): Unit =
        runBlocking {
            val z = Arguments.Variable.of(field, "z")
            val xRequired = InclusionCondition.requires(mapOf(x to true))
            val zRequired = InclusionCondition.requires(mapOf(z to true))
            val condition = zRequired.and(xRequired).or(xRequired).and(zRequired)
            val unresolved = CompletableDeferred<Boolean>()
            assertFalse(
                withTimeout(1_000) {
                    condition.includeAnyReadyAlternative { if (it == z) false else unresolved.await() }
                },
            )
        }

    @Test
    fun `cancelling activation cancels variable binding evaluation`(): Unit =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val condition = InclusionCondition.requires(mapOf(x to true))
            val evaluation =
                async {
                    condition.includeAnyReadyAlternative {
                        started.complete(Unit)
                        suspendCancellableCoroutine<Boolean> { }
                    }
                }
            started.await()
            evaluation.cancelAndJoin()
            assertTrue(evaluation.isCancelled)
        }

    @Test
    fun `request-context leaf decides activation without reading bindings`(): Unit =
        runBlocking {
            val requirement = InclusionCondition.requires(mapOf(x to true))

            assertTrue(FromEnvironment { true }.includeAnyReadyAlternative { error("No binding is needed") })
            assertTrue(FromEnvironment { true }.and(requirement).includeAnyReadyAlternative { true })
            assertFalse(FromEnvironment { false }.and(requirement).includeAnyReadyAlternative { true })
        }

    @Test
    fun `ready true alternative masks a failing request-context leaf`(): Unit =
        runBlocking {
            val failing = FromEnvironment { throw IllegalStateException("Request context unavailable") }

            assertTrue(failing.or(InclusionCondition.requires(mapOf(x to true))).includeAnyReadyAlternative { true })
            assertFailsWith<IllegalStateException> { failing.includeAnyReadyAlternative { true } }
        }
}
