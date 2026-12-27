@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.testing.TestWorld

class VariableBindingDeclarationsTest {
    @Test
    fun `await suspends until the object variable binding domain is declared`(): Unit =
        runBlocking {
            val state = VariableBindingDeclarations()
            val target = target()

            val readiness = async { state.awaitVariableBindingsDeclared(target) }
            assertFalse(readiness.isCompleted)

            state.markVariableBindingsDeclared(target)
            readiness.await()
        }

    @Test
    fun `an object variable binding domain is marked exactly once`() {
        val state = VariableBindingDeclarations()
        val target = target()

        state.markVariableBindingsDeclared(target)
        assertFailsWith<IllegalStateException> { state.markVariableBindingsDeclared(target) }
        runBlocking { state.awaitVariableBindingsDeclared(target) }
    }

    private fun target(): ObjectEngineResult {
        val worldFixture = TestWorld.fromSDL("type Query { value: Int }")
        val world = worldFixture.assumptions
        return ObjectEngineResult.of(world.schema.requireQueryTypeDef(), mutable = true)
    }
}
