package viaduct.engine.runtime.execution

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.graphql.test.assertJson

/** A value a resolver supplies for a field that has its own resolver is used, and that resolver is not called. */
@ExperimentalCoroutinesApi
interface PassivelyProvidedActiveFieldContract : QueryExecutionContract {
    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `a field resolver's value for a scalar field with its own resolver is used`(selective: Boolean) {
        val ownResolverCalls = CopyOnWriteArrayList<String>()
        fooModule(selective, ownResolverCalls).runContractTest {
            runQuery("{ foo { count title } }")
                .assertJson("""{data: {foo: {count: 1, title: "Coastal Trail Map"}}}""")
        }
        assertEquals(emptyList<String>(), ownResolverCalls.toList())
    }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `a field resolver's value for an object field with its own resolver is used`(selective: Boolean) {
        val ownResolverCalls = CopyOnWriteArrayList<String>()
        fooModule(selective, ownResolverCalls).runContractTest {
            runQuery("{ foo { count maker { name } } }")
                .assertJson("""{data: {foo: {count: 1, maker: {name: "Tidewater Press"}}}}""")
        }
        assertEquals(emptyList<String>(), ownResolverCalls.toList())
    }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    fun `a node resolver's value for a field with its own resolver is used`(selective: Boolean) {
        val ownResolverCalls = CopyOnWriteArrayList<String>()
        EngineTestModule(
            """
            extend type Query { product: Product @resolver }
            type Product implements Node { id: ID!, sku: String, title: String }
            """.trimIndent(),
        ) {
            field("Query" to "product") {
                resolver {
                    fn { _, _, _, _, ctx -> ctx.createNodeReference("trail-map", schema.schema.getObjectType("Product")) }
                }
            }
            type("Product") {
                nodeBatchedExecutor(selective = selective) { selectors, _ ->
                    selectors.associateWith {
                        Result.success(createEngineObjectData(objectType, mapOf("sku" to "MAP-048", "title" to "Coastal Trail Map")))
                    }
                }
            }
            field("Product" to "title") {
                resolver {
                    fn { _, _, _, _, _ ->
                        ownResolverCalls += "Product.title"
                        "Coastal Trail Map"
                    }
                }
            }
        }.runContractTest {
            runQuery("{ product { sku title } }")
                .assertJson("""{data: {product: {sku: "MAP-048", title: "Coastal Trail Map"}}}""")
        }
        assertEquals(emptyList<String>(), ownResolverCalls.toList())
    }

    private fun fooModule(
        selective: Boolean,
        ownResolverCalls: MutableList<String>,
    ) = EngineTestModule(
        """
        extend type Query { foo: Foo }
        type Foo { count: Int, title: String, maker: Maker }
        type Maker { name: String }
        """.trimIndent(),
    ) {
        field("Query" to "foo") {
            resolverExecutor {
                MockFieldUnbatchedResolverExecutor(
                    isSelective = selective,
                    resolverId = resolverId,
                    unbatchedResolveFn = { _, _, _, _, _ ->
                        createEngineObjectData(
                            requireNotNull(schema.schema.getObjectType("Foo")),
                            mapOf(
                                "count" to 1,
                                "title" to "Coastal Trail Map",
                                "maker" to createEngineObjectData(requireNotNull(schema.schema.getObjectType("Maker")), mapOf("name" to "Tidewater Press")),
                            ),
                        )
                    },
                )
            }
        }
        field("Foo" to "title") {
            resolver {
                fn { _, _, _, _, _ ->
                    ownResolverCalls += "Foo.title"
                    "Coastal Trail Map"
                }
            }
        }
        field("Foo" to "maker") {
            resolver {
                fn { _, _, _, _, _ ->
                    ownResolverCalls += "Foo.maker"
                    createEngineObjectData(requireNotNull(schema.schema.getObjectType("Maker")), mapOf("name" to "Tidewater Press"))
                }
            }
        }
    }
}
