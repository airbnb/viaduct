@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import java.lang.reflect.Proxy
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.runtime2.bootstrap.resolverRegistryOf
import viaduct.engine.runtime2.model.ResolverOutputData
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.encodeNodeReferenceId
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.materializeSelectionForestOf
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.registry.FieldResolverDefinition
import viaduct.engine.runtime2.model.registry.ResolverFragmentTemplates
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.registry.selectiveNodeResolverOf
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.schema.operationSelectionsFrom
import viaduct.graphql.schema.ViaductSchema
import viaduct.service.api.spi.DecodedGlobalID
import viaduct.service.api.spi.GlobalIDCodec

class NodeLookupRootTypesTest : ResolutionDispatcherResource {
    @ParameterizedTest
    @MethodSource("lookups")
    fun `node lookups keep only the types their ids name, or every type when an id names none`(
        fieldName: String,
        arguments: Map<String, Any?>,
        expected: Set<String>?,
    ) {
        val schema = TestWorld.fromSDL(SCHEMA).schema
        val declared = schema.requireObjectField("Query", fieldName).type.baseTypeDef as ViaductSchema.CompositeTypeDef

        val rootTypes = runBlocking {
            schema.requireObjectField("Query", fieldName).nodeLookupRootTypes(declared.possibleObjectTypes, arguments, ColonCodec)
        }

        assertEquals(expected, rootTypes?.mapTo(mutableSetOf()) { it.name })
    }

    @Test
    fun `codec failures do not hide cancellation or JVM signals`() {
        val schema = TestWorld.fromSDL(SCHEMA).schema
        val node = schema.requireObjectField("Query", "node")

        fun lookup(deserialize: () -> DecodedGlobalID) =
            runBlocking {
                coroutineScope {
                    val codec = object : GlobalIDCodec by ColonCodec {
                        override fun deserialize(globalID: String): DecodedGlobalID {
                            if (globalID == "cancel") this@coroutineScope.cancel()
                            return deserialize()
                        }
                    }
                    node.nodeLookupRootTypes(emptySet(), mapOf("id" to "cancel"), codec)
                }
            }

        assertFailsWith<CancellationException> { lookup { error("decode failed") } }
        assertFailsWith<StackOverflowError> { lookup { throw StackOverflowError() } }
    }

    @ParameterizedTest
    @CsvSource("true, A:1, a", "true, garbage, a b c", "true, crash, a b c", "true, error, a b c", "false, A:1, a b c", "true, encoded, b")
    fun `a node lookup requests checker inputs only for the types it can return`(
        returnsTypesNamedByIds: Boolean,
        id: String,
        expected: String,
    ) {
        val argument = if (id == "encoded") encodeNodeReferenceId(TestWorld.fromSDL(CHECKED_SCHEMA).schema.requireType("B") as ViaductSchema.Object, "1") else id

        assertEquals(
            expected.split(" ").filterTo(mutableSetOf()) { it.isNotEmpty() },
            requestedCheckerInputs(returnsTypesNamedByIds, "{ node(id: \"$argument\") { id } }"),
        )
    }

    @ParameterizedTest
    @CsvSource("false, a", "true, a b c")
    fun `a node lookup on a supplied Query object is narrowed only when the object has no resolver context`(
        hasContext: Boolean,
        expected: String,
    ) {
        assertEquals(
            expected.split(" ").toSet(),
            requestedCheckerInputs(true, "{ nested { node(id: \"A:1\") { id } } }", nestedContext = if (hasContext) Any() else null),
        )
    }

    private fun requestedCheckerInputs(
        returnsTypesNamedByIds: Boolean,
        query: String,
        nestedContext: Any? = null,
    ): Set<String>? {
        val world = TestWorld.fromSDL(CHECKED_SCHEMA)
        val schema = world.schema
        val queryType = schema.requireQueryTypeDef()
        val node = schema.requireObjectField("Query", "node")
        val types = listOf("A", "B", "C").map { schema.requireType(it) as ViaductSchema.Object }
        var requested: Set<String>? = null

        fun record(demand: SelectionForest): ResolverOutputData? {
            requested = buildSet {
                demand.forEach { selection ->
                    val name = selection.key.field.name
                    if (name != "id") add(name)
                }
            }
            return null
        }
        val lookup = FieldResolverDefinition.ofSelective(schema.emptyFragmentOf("Query"), null) { _, _, _, demand, _, _ -> record(demand) }
        val registry = resolverRegistryOf(
            schema = world.schemas,
            nodeResolvers = mapOf(types[1] to selectiveNodeResolverOf { _, demand -> record(demand) }),
            fieldResolvers = mapOf(
                node to if (returnsTypesNamedByIds) lookup.returningTypesNamedByIds() else lookup,
                schema.requireObjectField("Query", "nested") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ ->
                    engineObjectDataOf(queryType, emptyMap(), additionalContextForResolver = nestedContext)
                },
            ),
            typeCheckers = types.associateWith { type ->
                val input = world.schemas.fragmentFrom("fragment _ on ${type.name} { ${type.name.lowercase()} }").materializeSelections
                TypeCheckerResolver.of(type, queryType, mapOf("input" to ResolverFragmentTemplates(input, materializeSelectionForestOf()))) { _, _ -> CheckerResult.Success }
            },
            variableProviders = emptyMap(),
        )
        val context = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(EngineExecutionContext::class.java)) { _, method, _ ->
            check(method.name == "getGlobalIDCodec")
            ColonCodec
        } as EngineExecutionContext

        SharedOperationContext.create(Assumptions.of(schema, registry), engineExecutionContext = context)
            .resolveWithTestDispatcher(world.schemas.operationSelectionsFrom(query))
        return requested
    }

    private object ColonCodec : GlobalIDCodec {
        override fun serialize(
            typeName: String,
            localID: String
        ): String = "$typeName:$localID"

        override fun deserialize(globalID: String): DecodedGlobalID {
            check(globalID != "crash")
            if (globalID == "error") throw NotImplementedError()
            require(":" in globalID)
            return DecodedGlobalID(globalID.substringBefore(":"), globalID.substringAfter(":"))
        }
    }

    companion object {
        private val SCHEMA =
            """
            type Query {
              node(id: ID!): Node
              nodes(ids: [ID!]!): [Node]!
              other(id: ID!): Node
            }
            interface Node { id: ID! }
            type A implements Node { id: ID! }
            type B implements Node { id: ID! }
            type C implements Node { id: ID! }
            """.trimIndent()

        private val CHECKED_SCHEMA =
            """
            type Query { node(id: ID!): Node nested: Query }
            interface Node { id: ID! }
            type A implements Node { id: ID! a: Int }
            type B implements Node { id: ID! b: Int }
            type C implements Node { id: ID! c: Int }
            """.trimIndent()

        @JvmStatic
        fun lookups(): Stream<Arguments> =
            Stream.of(
                Arguments.of("node", mapOf("id" to "A:1"), setOf("A")),
                Arguments.of("nodes", mapOf("ids" to listOf("A:1", "C:2", "A:3")), setOf("A", "C")),
                Arguments.of("nodes", mapOf("ids" to emptyList<String>()), emptySet<String>()),
                Arguments.of("nodes", mapOf("ids" to listOf("B:1", "garbage")), null),
                Arguments.of("nodes", mapOf("ids" to listOf("B:1", "Missing:2")), null),
                Arguments.of("nodes", mapOf("ids" to listOf("B:1", "crash")), null),
                Arguments.of("nodes", mapOf("ids" to listOf("B:1", null)), null),
                Arguments.of("node", mapOf("id" to 1), null),
                Arguments.of("other", mapOf("id" to "A:1"), null),
            )
    }
}
