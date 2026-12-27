@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution.framework

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.UncompletedPromiseException
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.testRoot

class VariableBindingsStateTest {
    @Test
    fun `variable bindings distinguish undeclared incomplete and bound to null`(): Unit =
        runBlocking {
            val state = VariableBindingsState()
            val variable = variableAt(emptyList())

            assertFalse(state.isBound(variable))
            assertFailsWith<IllegalStateException> { state.getBinding(variable) }

            state.declareBinding(variable)
            val fetched = async { state.fetchBinding(variable) }
            assertFalse(state.isBound(variable))
            assertFalse(fetched.isCompleted)
            assertFailsWith<UncompletedPromiseException> { state.getBinding(variable) }

            assertTrue(state.completeBinding(variable, null))
            assertTrue(state.isBound(variable))
            assertEquals(VariableBinding.of(null), state.getBinding(variable))
            assertEquals(VariableBinding.of(null), fetched.await())
            assertFalse(state.isBound(variableAt(listOf(ListEngineResult.Index.of(0)))))
        }

    @Test
    fun `declared variable bindings complete exactly once`() {
        val state = VariableBindingsState()
        val variable = variableAt(emptyList())

        state.declareBinding(variable)
        assertFailsWith<IllegalStateException> { state.declareBinding(variable) }
        assertTrue(state.completeBinding(variable, 1))
        assertFalse(state.completeBinding(variable, 2))
        assertEquals(VariableBinding.of(1), state.getBinding(variable))
    }

    @Test
    fun `variable bindings can be installed immediately exactly once`(): Unit =
        runBlocking {
            val state = VariableBindingsState()
            val variable = variableAt(emptyList())

            state.bindVariable(variable, 1)
            assertTrue(state.isBound(variable))
            assertEquals(VariableBinding.of(1), state.getBinding(variable))
            assertEquals(VariableBinding.of(1), state.fetchBinding(variable))
            assertFailsWith<IllegalStateException> { state.bindVariable(variable, 2) }
            assertFailsWith<IllegalStateException> { state.declareBinding(variable) }
        }

    @Test
    fun `immediate variable binding rejects a previously declared variable`() {
        val state = VariableBindingsState()
        val variable = variableAt(emptyList())
        state.declareBinding(variable)
        assertFailsWith<IllegalStateException> { state.bindVariable(variable, null) }
    }

    private fun variableAt(path: List<viaduct.engine.runtime2.model.PathComponent>): viaduct.engine.runtime2.model.VariableInstanceId {
        val schema = TestWorld.fromSDL("type Query { value(seed: Int): Int }").schema
        val field = schema.requireObjectField("Query", "value")
        return requireNotNull(
            Arguments.Variable.of(field, "seed")
                .instantiate(ResolverOccurrenceId.at(schema.testRoot(), path))
                .instanceId,
        )
    }
}
