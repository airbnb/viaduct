package viaduct.engine.runtime2.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import viaduct.engine.runtime2.correctresolution.CorrectnessResolverObserver
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineOutputData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.resolution.framework.ResolverInvocationObservation

/**
 * Contract for resolver variables read from exact paths in the defining object fragment.
 */
interface ObjectFragmentFromObjectPathResolverContract :
    ResolverContract,
    DeferredNestedObjectPathDemandResolverContract,
    PassiveObjectPathProviderResolverContract,
    NestedObjectPathUseResolverContract,
    ObjectPathNodeInteractionResolverContract,
    AcyclicVariableDependencyResolverContract {
    @Test
    fun `binds a variable from a direct active scalar provider`() {
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result: Int!
                        @resolver(
                          of: "source consume(value: ${'$'}value)"
                          pathVars: [{name: "value", path: ["source"]}]
                          script: "(objectValue.consume == null ? 0 : objectValue.consume)"
                        )
                      source: Int! @resolver(script: "7")
                      consume(value: Int!): Int!
                        @resolver(script: "value + value")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultField = world.schema.requireObjectField("Query", "result")
        val resultKey = ObjectEngineResult.GroundKey.of(resultField, emptyMap())
        val resolver = world.resolverRegistry.resolver(resultField)
        val resolution = resolveAndValidateObserved(testWorld, "query { result }")
        val resolved = resolution.result
        val boundVariable =
            resolver
                .fieldPathDefinitions(resolved, listOf(resultKey))
                .filter { definition ->
                    definition.providerFragment == ProviderFragment.OBJECT
                }
                .single()
                .variable

        assertEquals(14, resolved.getCell(resultKey).get())
        assertEquals(
            VariableBinding.of(7),
            resolution.operation.variableBindings.getBinding(
                requireNotNull(boundVariable.instanceId),
            ),
        )
    }

    @Test
    fun `grounds an object-path provider argument from the owner argument`() {
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result(seed: Int!): Int!
                        @resolver(
                          of: "source(value: ${'$'}seed) consume(value: ${'$'}provided)"
                          pathVars: [{name: "provided", path: ["source"]}]
                          script: "(objectValue.consume == null ? 0 : objectValue.consume)"
                        )
                      source(value: Int!): Int! @resolver(script: "value")
                      consume(value: Int!): Int! @resolver(script: "value")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultKey =
            ObjectEngineResult.GroundKey.of(
                world.schema.requireObjectField("Query", "result"),
                mapOf("seed" to 7),
            )

        val resolved = resolveAndValidate(testWorld, "query { result(seed: 7) }")

        assertEquals(7, resolved.getCell(resultKey).get())
    }

    @Test
    fun `grounds an object-path provider argument from another object path`() {
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result: Int!
                        @resolver(
                          of: "consume(value: ${'$'}provided) source(value: ${'$'}sourceArg) seed"
                          pathVars: [
                            {name: "provided", path: ["source"]}
                            {name: "sourceArg", path: ["seed"]}
                          ]
                          script: "(objectValue.consume == null ? 0 : objectValue.consume)"
                        )
                      consume(value: Int!): Int! @resolver(script: "value")
                      source(value: Int!): Int! @resolver(script: "value")
                      seed: Int! @resolver(script: "11")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultKey =
            ObjectEngineResult.GroundKey.of(
                world.schema.requireObjectField("Query", "result"),
                emptyMap(),
            )

        val resolved = resolveAndValidate(testWorld, "query { result }")

        assertEquals(11, resolved.getCell(resultKey).get())
    }

    @Test
    fun `grounds a nested provider argument from another object path`() {
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result: Int!
                        @resolver(
                          of: "box { source(value: ${'$'}sourceArg) } consume(value: ${'$'}provided) seed"
                          pathVars: [
                            {name: "provided", path: ["box", "source"]}
                            {name: "sourceArg", path: ["seed"]}
                          ]
                          script: "(objectValue.consume == null ? 0 : objectValue.consume)"
                        )
                      box: Box! @resolver(script: "{:}")
                      consume(value: Int!): Int! @resolver(script: "value")
                      seed: Int! @resolver(script: "13")
                    }

                    type Box {
                      source(value: Int!): Int! @resolver(script: "value")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultKey =
            ObjectEngineResult.GroundKey.of(
                world.schema.requireObjectField("Query", "result"),
                emptyMap(),
            )

        val resolved = resolveAndValidate(testWorld, "query { result }")

        assertEquals(13, resolved.getCell(resultKey).get())
    }

    @Test
    fun `waits for late orchestration of an already published provider object`() {
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      box: Box! @resolver(script: "{'passive': 1}")
                      seed: Int! @resolver(script: "13")
                      result: Int!
                        @resolver(
                          of: "box { source(value: ${'$'}sourceArg) } consume(value: ${'$'}provided) seed"
                          pathVars: [
                            {name: "provided", path: ["box", "source"]}
                            {name: "sourceArg", path: ["seed"]}
                          ]
                          script: "(objectValue.consume == null ? 0 : objectValue.consume)"
                        )
                      consume(value: Int!): Int! @resolver(script: "value")
                    }

                    type Box {
                      passive: Int!
                      source(value: Int!): Int! @resolver(script: "value")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultKey =
            ObjectEngineResult.GroundKey.of(
                world.schema.requireObjectField("Query", "result"),
                emptyMap(),
            )

        val resolved =
            resolveAndValidate(
                testWorld,
                "query { box { passive } result }",
            )

        assertEquals(13, resolved.getCell(resultKey).get())
    }

    @Test
    fun `grounds a nested provider argument from another nested provider`() {
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result: Int!
                        @resolver(
                          of: "box { inner { source(value: ${'$'}sourceArg) } } consume(value: ${'$'}provided) seedBox { seed }"
                          pathVars: [
                            {name: "provided", path: ["box", "inner", "source"]}
                            {name: "sourceArg", path: ["seedBox", "seed"]}
                          ]
                          script: "(objectValue.consume == null ? 0 : objectValue.consume)"
                        )
                      box: Box! @resolver(script: "{'inner': {:}}")
                      consume(value: Int!): Int! @resolver(script: "value")
                      seedBox: SeedBox! @resolver(script: "{:}")
                    }

                    type Box {
                      inner: Inner!
                    }

                    type Inner {
                      source(value: Int!): Int! @resolver(script: "value")
                    }

                    type SeedBox {
                      seed: Int! @resolver(script: "17")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultKey =
            ObjectEngineResult.GroundKey.of(
                world.schema.requireObjectField("Query", "result"),
                emptyMap(),
            )

        val resolved = resolveAndValidate(testWorld, "query { result }")

        assertEquals(17, resolved.getCell(resultKey).get())
    }

    @Test
    fun `binds null from a nullable provider path`() {
        val resolution = resolveNullableProviderPath("null")

        assertEquals<EngineResult?>(null, resolution.value)
        assertEquals(VariableBinding.of(null), resolution.variableBinding)
        assertEquals("consume", resolution.consumedKey)
        assertEquals(true, resolution.observedResultInput)
        assertEquals(null, resolution.consumedValue)
    }

    @Test
    fun `binds an error from a nullable provider path`() {
        val resolution = resolveNullableProviderPath("error")

        assertIs<ErrorEngineResult>(resolution.value)
        assertEquals(VariableBinding.Error, resolution.variableBinding)
        assertEquals("consume", resolution.consumedKey)
        assertEquals(true, resolution.observedResultInput)
        assertIs<EngineErrorData>(resolution.consumedValue)
    }

    private fun resolveNullableProviderPath(dslValue: String): NullableProviderPathResolution {
        var observedResultInput = false
        var consumedKey: String? = null
        var consumedValue: EngineOutputData? = null
        val invocationObserver = object : CorrectnessResolverObserver() {
            override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { observation ->
                super.onResolverInvocation(observation)
                val field = observation.field
                val input = observation.input
                if (
                    field.containingDef.name == "Query" &&
                    field.name == "result"
                ) {
                    val consumed =
                        input.selectionValues().entries
                            .single { (key, _) -> key == "consume" }
                    consumedKey = consumed.key
                    consumedValue = consumed.value
                    observedResultInput = true
                }
            }
        }
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result: Int
                        @resolver(
                          of: "source consume(value: ${'$'}value)"
                          pathVars: [{name: "value", path: ["source"]}]
                          script: "$dslValue"
                        )
                      source: Int @resolver(script: "$dslValue")
                      consume(value: Int): Int @resolver(script: "$dslValue")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultField = world.schema.requireObjectField("Query", "result")
        val resultKey = ObjectEngineResult.GroundKey.of(resultField, emptyMap())
        val resolver = world.resolverRegistry.resolver(resultField)
        val resolution = resolveAndValidateObserved(testWorld, "query { result }", resolutionObserver = invocationObserver)
        val resolved = resolution.result
        val boundVariable =
            resolver
                .fieldPathDefinitions(resolved, listOf(resultKey))
                .filter { definition ->
                    definition.providerFragment == ProviderFragment.OBJECT
                }
                .single()
                .variable

        return NullableProviderPathResolution(
            value = resolved.getCell(resultKey).get(),
            variableBinding = resolution.operation.variableBindings.getBinding(requireNotNull(boundVariable.instanceId)),
            observedResultInput = observedResultInput,
            consumedKey = consumedKey,
            consumedValue = consumedValue,
        )
    }

    @Test
    fun `reads a nested provider after its active ancestor publishes passive content`() {
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result: Int!
                        @resolver(
                          of: "box { value } consume(value: ${'$'}value)"
                          pathVars: [{name: "value", path: ["box", "value"]}]
                          script: "(objectValue.consume == null ? 0 : objectValue.consume)"
                        )
                      box: Box! @resolver(script: "{'value': 9}")
                      consume(value: Int!): Int!
                        @resolver(script: "value")
                    }

                    type Box {
                      value: Int!
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultKey =
            ObjectEngineResult.GroundKey.of(
                world.schema.requireObjectField("Query", "result"),
                emptyMap(),
            )

        val resolved = resolveAndValidate(testWorld, "query { result }")

        assertEquals(9, resolved.getCell(resultKey).get())
    }

    @Test
    fun `converts a terminal scalar list to a ground input list`() {
        val applicationArguments = ResolverApplicationArguments()
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                      result: Int!
                        @resolver(
                          of: "source consume(values: ${'$'}values)"
                          pathVars: [{name: "values", path: ["source"]}]
                          script: "(objectValue.consume == null ? 0 : objectValue.consume)"
                        )
                      source: [Int!]! @resolver(script: "[2, 3, 5]")
                      consume(values: [Int!]!): Int! @resolver(script: "10")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val resultKey =
            ObjectEngineResult.GroundKey.of(
                world.schema.requireObjectField("Query", "result"),
                emptyMap(),
            )

        val resolved = resolveAndValidate(testWorld, "query { result }", resolutionObserver = applicationArguments)

        assertEquals(10, resolved.getCell(resultKey).get())
        applicationArguments.assertArguments(
            world.schema.requireObjectField("Query", "consume"),
            mapOf("values" to listOf(2, 3, 5)),
        )
    }
}

private data class NullableProviderPathResolution(
    val value: EngineResult?,
    val variableBinding: VariableBinding,
    val observedResultInput: Boolean,
    val consumedKey: String?,
    val consumedValue: EngineOutputData?,
)
