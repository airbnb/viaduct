@file:Suppress("DEPRECATION")

package viaduct.engine.runtime2.execution

import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.runtime2.execution.testing.runRuntime2FeatureTest
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.globalid.GlobalIDCodecDefault
import viaduct.service.api.spi.mocks.MockFlagManager

/**
 * A resolver that reports a built-in node lookup's identity but breaks its guarantee must fail closed. The checker on `Secret`
 * denies access when `blocked` is set, so it would grant access if it read an input that was never requested as null.
 */
class UnexpectedNodeTypeTest {
    private val publicId = GlobalIDCodecDefault.serialize("Public", "raw-id")
    private val checkerRuns = AtomicInteger()

    @ParameterizedTest
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `node fails before the checker when the type is not the one its id names`(
        inline: Boolean,
        missingFieldErrors: Boolean,
    ) {
        run("{ node(id: \"$publicId\") { id } }", missingFieldErrors, ResolverMetadata.QUERY_NODE, listOf("Secret"), inline) { data, errors ->
            assertEquals(mapOf("node" to null), data)
            assertRejected(errors, listOf("node"))
        }
    }

    @ParameterizedTest
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `nodes fails only the element whose type no id names`(
        inline: Boolean,
        missingFieldErrors: Boolean,
    ) {
        val types = listOf("Public", "Secret", null)
        run("{ nodes(ids: [\"$publicId\"]) { __typename } }", missingFieldErrors, ResolverMetadata.QUERY_NODES, types, inline) { data, errors ->
            assertEquals(mapOf("nodes" to listOf(mapOf("__typename" to "Public"), null, null)), data)
            assertRejected(errors, listOf("nodes", 1))
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a lookup that is not narrowed checks any type with its inputs`(inline: Boolean) {
        val lookups = listOf(
            ResolverMetadata.QUERY_NODE to "malformed",
            ResolverMetadata.forModern("query-node-resolver") to publicId,
        )
        for ((metadata, id) in lookups) {
            checkerRuns.set(0)
            run("{ node(id: \"$id\") { id } }", missingFieldErrors = false, metadata, listOf("Secret"), inline) { data, errors ->
                assertEquals(mapOf("node" to null), data)
                assertEquals(1, checkerRuns.get())
                assertTrue(errors.single().second.contains("blocked is set"), errors.toString())
            }
        }
    }

    private fun assertRejected(
        errors: List<Pair<List<Any>, String>>,
        path: List<Any>
    ) {
        val (errorPath, message) = errors.single()
        assertEquals(path, errorPath)
        assertTrue(message.contains("Node lookup returned type Secret, which its ids do not name"), message)
        assertFalse("raw-id" in message || publicId in message, message)
        assertEquals(0, checkerRuns.get())
    }

    /** Runs [query] against a lookup that returns an object of each type in [returnedTypes], whatever its ids say. */
    private fun run(
        query: String,
        missingFieldErrors: Boolean,
        lookupMetadata: ResolverMetadata,
        returnedTypes: List<String?>,
        inline: Boolean,
        verify: (Map<String, Any?>?, List<Pair<List<Any>, String>>) -> Unit,
    ) {
        val isList = "nodes(" in query
        val module = EngineTestModule(
            "extend type Query { unused: Int } type Public implements Node { id: ID! } type Secret implements Node { id: ID! blocked: Int }",
        ) {
            fun secret(selections: EngineSelectionSet?) =
                createEngineObjectData(
                    schema.schema.getObjectType("Secret"),
                    mapOf("id" to "raw-id") + if (selections!!.containsField("Secret", "blocked")) mapOf("blocked" to 1) else emptyMap(),
                )
            field("Query" to if (isList) "nodes" else "node") {
                resolverExecutor {
                    val lookup = MockFieldUnbatchedResolverExecutor(resolverId = resolverId, isSelective = true) { _, _, _, selections, context ->
                        val values = returnedTypes.map { name ->
                            val type = name?.let { schema.schema.getObjectType(it) }
                            when {
                                type == null -> null
                                !inline -> context.createNodeReference("raw-id", type)
                                name == "Secret" -> secret(selections)
                                else -> createEngineObjectData(type, mapOf("id" to "raw-id"))
                            }
                        }
                        if (isList) values else values.single()
                    }
                    object : FieldResolverExecutor by lookup {
                        override val metadata = lookupMetadata
                    }
                }
            }
            type("Public") { nodeUnbatchedExecutor { _, _, _ -> createEngineObjectData(objectType, emptyMap()) } }
            type("Secret") {
                nodeUnbatchedExecutor(selective = true) { _, selections, _ -> secret(selections) }
                checker {
                    objectSelections("key", "fragment _ on Secret { blocked }")
                    fn { _, objectDataMap ->
                        checkerRuns.incrementAndGet()
                        if (objectDataMap["key"]!!.fetch("blocked") != null) throw SecurityException("blocked is set")
                    }
                }
            }
        }
        val flags = listOfNotNull(
            FlagManager.Flags.ENGINE2_ENABLED,
            FlagManager.Flags.ENABLE_RESOLVER_OUTPUT_MISSING_FIELD_ERRORS.takeIf { missingFieldErrors },
        )
        module.runRuntime2FeatureTest(
            withoutDefaultQueryNodeResolvers = true,
            engineConfig = EngineConfiguration.featureTestDefault.copy(flagManager = MockFlagManager.create(*flags.toTypedArray())),
        ) {
            val result = runQuery(query)
            verify(result.getData(), result.errors.map { it.path to it.message })
        }
    }
}
