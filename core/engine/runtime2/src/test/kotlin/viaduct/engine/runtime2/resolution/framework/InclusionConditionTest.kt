@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution.framework

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.model.testing.testRoot
import viaduct.graphql.schema.ViaductSchema

class InclusionConditionTest {
    private val world = TestWorld.fromSDL("type Query { value: Boolean! }").assumptions
    private val field = world.schema.requireObjectField("Query", "value")

    @Test
    fun `condition evaluation short circuits without awaiting later alternatives`(): Unit =
        runBlocking {
            val operation = SharedOperationContext.create(world)
            val first = variable("first")
            val second = variable("second")
            operation.variableBindings.bindVariable(requireNotNull(first.instanceId), true)
            val condition =
                InclusionCondition.anyOf(
                    listOf(
                        InclusionCondition.requires(mapOf(first to true)),
                        InclusionCondition.requires(mapOf(second to true)),
                    ),
                )

            assertTrue(condition.fetchIncluded(operation))
        }

    @Test
    fun `conditionally excluded response keys cover only dropped selections of the collected type`(): Unit =
        runBlocking {
            val fixture = TestWorld.fromSDL("type Query { node: Node } interface Node { id: ID } type A implements Node { id: ID a: String } type B implements Node { id: ID b: String }")
            val selections =
                fixture.schemas
                    .fragmentFrom("fragment Input on Node { ... on A { dropped: a @skip(if: true) kept: a @skip(if: true) kept: a } ... on B { b } }")
                    .materializeSelections
            val included = selections.fetchIncluded(SharedOperationContext.create(fixture.assumptions))
            val a = fixture.schema.requireType("A") as ViaductSchema.Object
            val b = fixture.schema.requireType("B") as ViaductSchema.Object

            assertEquals(setOf("dropped"), selections.conditionallyExcludedResponseKeys(included.collect(a)))
            assertEquals(emptySet(), selections.conditionallyExcludedResponseKeys(included.collect(b)))
        }

    @Test
    fun `failed condition variable binding is rejected`() {
        assertInvalidVariableBinding(
            variableBinding = VariableBinding.Error,
            expectedMessage = "Inclusion-condition variable failed",
        )
    }

    @Test
    fun `null condition variable binding is rejected`() {
        assertInvalidVariableBinding(
            variableBinding = VariableBinding.of(null),
            expectedMessage = "Inclusion-condition variable must contain a Boolean",
        )
    }

    @Test
    fun `non-boolean condition variable binding is rejected`() {
        assertInvalidVariableBinding(
            variableBinding = VariableBinding.of(1),
            expectedMessage = "Inclusion-condition variable must contain a Boolean",
        )
    }

    private fun assertInvalidVariableBinding(
        variableBinding: VariableBinding,
        expectedMessage: String,
    ) {
        val operation = SharedOperationContext.create(world)
        val variable = variable("condition")
        operation.variableBindings.bindVariable(requireNotNull(variable.instanceId), variableBinding)
        val condition = InclusionCondition.requires(mapOf(variable to true))

        val failure =
            assertFailsWith<IllegalStateException> {
                runBlocking { condition.fetchIncluded(operation) }
            }

        assertTrue(failure.message.orEmpty().contains(expectedMessage))
    }

    private fun variable(name: String): Arguments.Variable =
        Arguments.Variable.of(field, name).instantiate(
            ResolverOccurrenceId.at(field.testRoot(), emptyList()),
        )
}
