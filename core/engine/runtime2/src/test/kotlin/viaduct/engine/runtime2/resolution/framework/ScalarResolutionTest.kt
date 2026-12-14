@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution.framework

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.runtime2.correctresolution.CorrectnessResolverObserver
import viaduct.engine.runtime2.correctresolution.correctResolution
import viaduct.engine.runtime2.execution.ScalarFeatureTest
import viaduct.engine.runtime2.model.BackingDataEngineResult
import viaduct.engine.runtime2.model.IDEngineResult
import viaduct.engine.runtime2.model.JSONEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.invariants.conformsToSchema
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.model.toEngineOutputData
import viaduct.engine.runtime2.resolution.ResolutionDispatcherResource
import viaduct.engine.runtime2.resolution.resolve as resolveProduction
import viaduct.engine.runtime2.resolvers.resolver06.resolve as resolve06
import viaduct.engine.runtime2.resolvers.resolver07.resolve as resolve07
import viaduct.engine.runtime2.resolvers.resolver08.resolve as resolve08
import viaduct.engine.runtime2.resolvers.resolver21.resolve as resolve21
import viaduct.engine.runtime2.resolvers.resolver22.resolve as resolve22
import viaduct.engine.runtime2.resolvers.resolver23.resolve as resolve23
import viaduct.engine.runtime2.schema.operationSelectionsFrom
import viaduct.graphql.schema.ViaductSchema

/** Verifies the same scalar construction and correctness judgment across the maintained ladder. */
class ScalarResolutionTest : ResolutionDispatcherResource {
    private class Subject(
        val name: String,
        val selective: Boolean,
        val resolve: SharedOperationContext<*>.(SelectionForest) -> ObjectEngineResult,
    )

    private val subjects = listOf(
        Subject("Resolver06", false) { resolve06(it) },
        Subject("Resolver07", false) { resolve07(it) },
        Subject("Resolver08", true) { resolve08(it) },
        Subject("Resolver21", false) { resolve21(it) },
        Subject("Resolver22", false) { resolve22(it) },
        Subject("Resolver23", true) { resolve23(it) },
        Subject("Resolution", true) { resolveProduction(it, resolverDispatcher) },
    )

    @TestFactory
    fun `external Sync objects preserve JSON lists and opaque backing objects`() =
        subjects.map { subject ->
            dynamicTest("${subject.name} external scalar object") {
                val json = listOf(mapOf("value" to 1), null)
                lateinit var backing: ResolvedEngineObjectData
                val world = TestWorld.fromSDL(
                    schemaSDL = "type Query { box: Box } type Box { json: JSON backing: BackingData }",
                    fieldResolvers = { schemas ->
                        val schema = schemas.loweredSchema
                        backing = ResolvedEngineObjectData(schemas.graphQLSchema.queryType, emptyMap())
                        val output = ResolvedEngineObjectData(
                            schemas.graphQLSchema.getObjectType("Box"),
                            mapOf("json" to json, "backing" to backing),
                        )
                        mapOf(
                            schema.requireObjectField("Query", "box") to
                                fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> output },
                        )
                    },
                )
                val operation = SharedOperationContext.create(world.assumptions)
                val selections = world.schemas.operationSelectionsFrom("{ box { json backing } }")
                val result = subject.resolve(operation, selections)
                val box = result.getCell(result.keys.single()).value.get() as ObjectEngineResult
                val values = box.keys.associate { it.field.name to box.getCell(it).value.get() }

                assertEquals(json, (values.getValue("json") as JSONEngineResult).value)
                assertSame(backing, (values.getValue("backing") as BackingDataEngineResult).value)
                assertSame(world.schema.requireType("Box"), box.type)
                assertTrue(result.correctResolution(operation, selections.merge(world.schema.requireQueryTypeDef())))
            }
        }

    @TestFactory
    fun `provider variables nested in JSON literals are bound`() =
        subjects.map { subject ->
            dynamicTest("${subject.name} JSON literal variable") {
                val world = TestWorld.fromSDL(
                    schemaSDL = "type Query { result: JSON echo(value: JSON): JSON }",
                    fieldResolvers = { schemas ->
                        val schema = schemas.loweredSchema
                        mapOf(
                            schema.requireObjectField("Query", "result") to fieldResolverOf(
                                objectFragment = schema.emptyFragmentOf("Query"),
                                queryFragment = schemas.fragmentFrom(
                                    "fragment Input on Query { echo(value: {a: [${'$'}provided], b: \"lit\"}) }",
                                ),
                            ) { _, query, _ -> query.get("echo") }
                                .withVariablesProvider(setOf("provided")) { mapOf("provided" to mapOf("x" to 4)) },
                            schema.requireObjectField("Query", "echo") to
                                fieldResolverOf(schema.emptyFragmentOf("Query")) { _, arguments -> arguments.fieldValues["value"] },
                        )
                    },
                )
                val operation = SharedOperationContext.create(world.assumptions, resolutionObserver = CorrectnessResolverObserver())
                val selections = world.schemas.operationSelectionsFrom("{ result }")
                val result = subject.resolve(operation, selections)
                val value = result.getCell(result.keys.single()).value.get() as JSONEngineResult

                assertEquals(mapOf("a" to listOf(mapOf("x" to 4)), "b" to "lit"), value.value)
                assertTrue(result.correctResolution(operation, selections.merge(world.schema.requireQueryTypeDef())))
            }
        }

    @TestFactory
    fun `correctness replay rejects an equal but distinct backing payload`() =
        subjects.map { subject ->
            dynamicTest("${subject.name} backing payload identity") {
                val payload = mutableMapOf("value" to 1)
                val world = TestWorld.fromSDL(
                    schemaSDL = "type Query { backing: BackingData }",
                    fieldResolvers = { schemas ->
                        val schema = schemas.loweredSchema
                        mapOf(
                            schema.requireObjectField("Query", "backing") to
                                fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> payload },
                        )
                    },
                )
                val operation = SharedOperationContext.create(world.assumptions)
                val selections = world.schemas.operationSelectionsFrom("{ backing }")
                val result = subject.resolve(operation, selections)
                val demand = selections.merge(world.schema.requireQueryTypeDef())
                assertTrue(result.correctResolution(operation, demand))

                val distinctPayload = mutableMapOf("value" to 1)
                assertEquals(payload, distinctPayload)
                val corrupted = ObjectEngineResult.of(
                    result.type,
                    mapOf(result.keys.single() to BackingDataEngineResult.of(distinctPayload)),
                )
                assertFalse(corrupted.correctResolution(operation, demand))
            }
        }

    @TestFactory
    fun `scalars remain leaves through lists references and correctness replay`() =
        subjects.flatMap { subject ->
            val backing = ScalarFeatureTest.ScalarCase("BackingData", "", Any(), Any())
            (ScalarFeatureTest.scalars().toList() + backing).map { scalar ->
                dynamicTest("${subject.name} ${scalar.name}") {
                    val observer = CorrectnessResolverObserver()
                    val world = TestWorld.fromSDL(
                        schemaSDL = "type Query { value: ${scalar.name}! values: [${scalar.name}]! reference: ${scalar.name}! }",
                        fieldResolvers = { schemas ->
                            val schema = schemas.loweredSchema
                            val value = schema.requireObjectField("Query", "value")
                            val empty = schema.emptyFragmentOf("Query")
                            mapOf(
                                value to fieldResolverOf(empty) { _, _ -> scalar.output },
                                schema.requireObjectField("Query", "values") to fieldResolverOf(empty) { _, _ -> listOf(scalar.output, null) },
                                schema.requireObjectField("Query", "reference") to fieldResolverOf(empty) { _, _ -> RootFieldReferenceData.of(listOf(value), emptyMap()) },
                            )
                        },
                    )
                    val operation = SharedOperationContext.create(world.assumptions, resolutionObserver = observer)
                    val selections = world.schemas.operationSelectionsFrom("{ value values reference }")
                    val result = subject.resolve(operation, selections)
                    val type = world.schema.requireObjectField("Query", "value").type.baseTypeDef as ViaductSchema.SimpleTypeDef
                    val values = result.keys.associate { it.field.name to result.getCell(it).value.get() }
                    assertEquals(scalar.output, values.getValue("value")!!.toEngineOutputData(type))
                    assertEquals(scalar.output, values.getValue("reference")!!.toEngineOutputData(type))
                    val list = values.getValue("values") as ListEngineResult
                    assertEquals(scalar.output, list[0].value.get()!!.toEngineOutputData(type))
                    assertEquals(null, list[1].value.get())
                    val scalarResult = values.getValue("value")
                    when (scalar.name) {
                        "JSON" -> assertTrue(scalarResult is JSONEngineResult)
                        "BackingData" -> assertTrue(scalarResult is BackingDataEngineResult)
                        "ID" -> assertTrue(scalarResult is IDEngineResult)
                        else -> assertEquals(scalar.output.javaClass, scalarResult!!.javaClass)
                    }
                    assertTrue(result.conformsToSchema(emptyMap()))
                    assertTrue(result.correctResolution(operation, selections.merge(world.schema.requireQueryTypeDef())))
                    assertEquals(4, observer.invokedResolverOccurrences().size)
                }
            }
        }
}
