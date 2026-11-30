package viaduct.engine.runtime2.execution

import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.runtime.execution.ResolveSelectionSetContract
import viaduct.graphql.test.assertJson

class Engine2ResolveSelectionSetContractTest : ResolveSelectionSetContract, Engine2QueryExecutionContract {
    @Test
    fun `resolveSelectionSet normalizes nested bound dates before invoking resolvers`() {
        val start = LocalDate.of(2026, 11, 19)
        val end = LocalDate.of(2026, 11, 23)
        EngineTestModule(
            """
            extend type Query { result: Boolean consume(input: [TripInput!]!): Boolean }
            input TripInput { dateRange: DateRange! }
            input DateRange { start: Date! end: Date! }
            """.trimIndent(),
        ) {
            field("Query" to "consume") {
                resolver {
                    fn { args, _, _, _, _ ->
                        assertEquals(
                            listOf(mapOf("dateRange" to mapOf("start" to start, "end" to end))),
                            args["input"],
                        )
                        true
                    }
                }
            }
            field("Query" to "result") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val selections = ctx.engineSelectionSetFactory.engineSelectionSet(
                            "Query",
                            "consume(input: \$input)",
                            mapOf("input" to listOf(mapOf("dateRange" to mapOf("start" to start.toString(), "end" to end.toString())))),
                        )
                        ctx.resolveSelectionSet(selections).get("consume")
                    }
                }
            }
        }.runContractTest {
            runQuery("{ result }").assertJson("{data: {result: true}}")
        }
    }

    @Test
    fun `resolveSelectionSet coerces Kotlin Float and Int leaves before invoking resolvers`() {
        EngineTestModule(
            """
            extend type Query { result: Boolean search(request: SearchRequest, radius: Float, priceMax: Long, scale: Float): Boolean }
            input SearchRequest { radius: Float guests: Int priceMin: Long limit: Int }
            """.trimIndent(),
        ) {
            field("Query" to "search") {
                resolver {
                    fn { args, _, _, _, _ ->
                        assertEquals(mapOf("radius" to 16093.44, "guests" to 2, "priceMin" to 50L, "limit" to 16), args["request"])
                        assertEquals(16093.44, args["radius"])
                        assertEquals(500L, args["priceMax"])
                        assertEquals(3.0, args["scale"])
                        true
                    }
                }
            }
            field("Query" to "result") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val selections = ctx.engineSelectionSetFactory.engineSelectionSet(
                            "Query",
                            "search(request: \$request, radius: \$radius, priceMax: \$priceMax, scale: \$scale)",
                            mapOf(
                                "request" to mapOf("radius" to 16093.44f, "guests" to 2, "priceMin" to 50, "limit" to 16),
                                "radius" to 16093.44f,
                                "priceMax" to 500,
                                "scale" to 3,
                            ),
                        )
                        ctx.resolveSelectionSet(selections).get("search")
                    }
                }
            }
        }.runContractTest {
            runQuery("{ result }").assertJson("{data: {result: true}}")
        }
    }
}
