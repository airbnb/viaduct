package viaduct.engine.runtime2.resolution

import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.runtime2.contract.validateFromFieldVariableBindings
import viaduct.engine.runtime2.correctresolution.CorrectnessResolverObserver
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.registry.InstantiatedFieldPathDefinition
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.engineResultOf
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext

class ResolverFromFieldVariableBindingOracleTest {
    @Test
    fun `partial from-field variable binding state is rejected`() {
        val fixture = variableBindingFixture()
        fixture.bind(fixture.definitions.first())

        assertFailsWith<AssertionError> {
            fixture.result.validateFromFieldVariableBindings(fixture.operation, setOf(fixture.occurrenceId))
        }
    }

    @Test
    fun `an applied occurrence with no object-path variable bindings is rejected`() {
        val fixture = variableBindingFixture()

        assertFailsWith<AssertionError> {
            fixture.result.validateFromFieldVariableBindings(fixture.operation, setOf(fixture.occurrenceId))
        }
    }

    @Test
    fun `a passive occurrence requires no object-path variable bindings`() {
        val fixture = variableBindingFixture()

        fixture.result.validateFromFieldVariableBindings(fixture.operation, emptySet())
    }

    @Test
    fun `a passive occurrence with an object-path variable binding is rejected`() {
        val fixture = variableBindingFixture()
        fixture.bind(fixture.definitions.first())

        assertFailsWith<AssertionError> {
            fixture.result.validateFromFieldVariableBindings(fixture.operation, emptySet())
        }
    }

    @Test
    fun `object-path variable bindings in a query-fragment root are validated`() {
        val testWorld = variableBindingWorld()
        val world = testWorld.assumptions
        val operation = SharedOperationContext.create(world, resolutionObserver = CorrectnessResolverObserver())
        val primaryResult = world.engineResultOf("Query")
        val queryResult = completedVariableBindingResult(world)
        val queryFixture = variableBindingFixture(operation, queryResult)
        queryFixture.definitions.forEach { definition ->
            operation.variableBindings.bindVariable(
                requireNotNull(definition.variable.instanceId),
                -1,
            )
        }
        operation.resolutionObserver.onQueryFragmentPrepared?.invoke(ResolverOccurrenceId.at(primaryResult, emptyList()), queryResult, null)

        assertFailsWith<AssertionError> {
            primaryResult.validateFromFieldVariableBindings(operation, setOf(queryFixture.occurrenceId))
        }
    }

    @Test
    fun `object-path variable bindings in checker-only Query roots are validated`() {
        listOf(false, true).forEach { typeChecker ->
            val world = variableBindingWorld().assumptions
            val checkerObserver = CorrectnessResolverObserver()
            val operation =
                SharedOperationContext.create(
                    world,
                    resolutionObserver = checkerObserver,
                )
            val primaryResult = world.engineResultOf("Query")
            val queryResult = completedVariableBindingResult(world)
            val queryFixture = variableBindingFixture(operation, queryResult)
            val target =
                if (typeChecker) {
                    ResolverTarget.TypeCheckerTarget(world.schema.requireQueryTypeDef())
                } else {
                    ResolverTarget.FieldCheckerTarget(world.schema.requireObjectField("Query", "result"))
                }
            checkerObserver.onCheckerQueryFragmentPrepared(target, ResolverOccurrenceId.at(primaryResult, emptyList()), queryResult)

            assertThrows<AssertionError> {
                primaryResult.validateFromFieldVariableBindings(operation, setOf(queryFixture.occurrenceId))
            }
            queryFixture.definitions.forEach(queryFixture::bind)
            primaryResult.validateFromFieldVariableBindings(operation, setOf(queryFixture.occurrenceId))
        }
    }
}

private data class VariableBindingFixture(
    val operation: SharedOperationContext<*>,
    val result: ObjectEngineResult,
    val occurrenceId: ResolverOccurrenceId,
    val definitions: List<InstantiatedFieldPathDefinition>,
) {
    fun bind(definition: InstantiatedFieldPathDefinition) {
        val providerField = definition.path.single().key.field.name
        val value =
            when (providerField) {
                "first" -> 11
                "second" -> 13
                else -> error("Unexpected provider field $providerField")
            }
        operation.variableBindings.bindVariable(
            requireNotNull(definition.variable.instanceId),
            value,
        )
    }
}

private fun variableBindingFixture(): VariableBindingFixture {
    val worldFixture = variableBindingWorld()
    val world = worldFixture.assumptions
    return variableBindingFixture(
        SharedOperationContext.create(world, resolutionObserver = CorrectnessResolverObserver()),
        completedVariableBindingResult(world),
    )
}

private fun variableBindingFixture(
    operation: SharedOperationContext<*>,
    result: ObjectEngineResult,
): VariableBindingFixture {
    val world = operation.world
    val resultField = world.schema.requireObjectField("Query", "result")
    val resultKey = ObjectEngineResult.GroundKey.of(resultField, emptyMap())
    val occurrenceId = ResolverOccurrenceId.at(result, listOf(resultKey))
    val resolver = world.resolverRegistry.resolver(resultField)
    val definitions =
        resolver
            .declaredDependencies.instantiateFragmentsAt(result, listOf(resultKey))
            .objectFragment
            .pathVariableDefinitions
    return VariableBindingFixture(
        operation = operation,
        result = result,
        occurrenceId = occurrenceId,
        definitions = definitions,
    )
}

private fun completedVariableBindingResult(world: Assumptions): ObjectEngineResult =
    world.engineResultOf("Query") {
        "first" resolvesTo 11
        "second" resolvesTo 13
        "result" resolvesTo 24
    }

private fun variableBindingWorld(): TestWorld =
    TestWorld.fromDSL(
        schemaSDL =
            """
            extend type Query {
              result: Int!
                @resolver(
                  of: "first second consume(first: ${'$'}firstValue, second: ${'$'}secondValue)"
                  pathVars: [
                    {name: "firstValue", path: ["first"]}
                    {name: "secondValue", path: ["second"]}
                  ]
                  script: "(objectValue.consume == null ? 0 : objectValue.consume)"
                )
              first: Int! @resolver(script: "11")
              second: Int! @resolver(script: "13")
              consume(first: Int!, second: Int!): Int!
                @resolver(script: "first + second")
            }
            """.trimIndent(),
    )
