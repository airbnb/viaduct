package viaduct.engine.runtime2.execution

import kotlinx.coroutines.ExperimentalCoroutinesApi
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.runtime.execution.NodeResolverContract
import viaduct.graphql.test.assertJson

@ExperimentalCoroutinesApi
class Engine2NodeResolverContractTest : NodeResolverContract, Engine2QueryExecutionContract {
    @Engine2Disabled(
        Engine2DisabledKind.ALT,
        "Production permits a Node-valued field resolver to materialize the Node directly; runtime2 requires every Node value to cross its node resolver"
    )
    override fun `node reference nested inside resolver response`() {
        super<NodeResolverContract>.`node reference nested inside resolver response`()
    }

    @Engine2Disabled(Engine2DisabledKind.NA, "Tests selective data-loader cache coverage and cache-key policy, not runtime2 resolution semantics.")
    override fun `selective node resolver does not read from dataloader cache if selection set does not cover`() {
        super<NodeResolverContract>.`selective node resolver does not read from dataloader cache if selection set does not cover`()
    }

    @Engine2Alternate(original = "node reference nested inside resolver response")
    fun `ALTERNATIVE node reference nested inside resolver response`() {
        runQueryTest(
            EngineTestModule(schemaSDL) {
                field("Query" to "baz") {
                    resolver {
                        fn { _, _, _, _, ctx ->
                            ctx.createNodeReference(
                                "1",
                                requireNotNull(schema.schema.getObjectType("Baz")),
                            )
                        }
                    }
                }
                type("Baz") {
                    nodeUnbatchedExecutor { id, _, ctx ->
                        createEngineObjectData(
                            objectType,
                            when (id) {
                                "1" ->
                                    mapOf(
                                        "x" to 1,
                                        "anotherBaz" to
                                            ctx.createNodeReference(
                                                "2",
                                                requireNotNull(schema.schema.getObjectType("Baz")),
                                            ),
                                    )
                                else -> mapOf("x" to 99)
                            },
                        )
                    }
                }
            }
        ) { runQuery ->
            runQuery("{baz { x anotherBaz { x } }}")
                .assertJson("""{"data": {"baz": {"x": 1, "anotherBaz": {"x": 99}}}}""")
        }
    }
}
