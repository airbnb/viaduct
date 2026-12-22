package viaduct.engine.runtime2.execution

import graphql.schema.GraphQLObjectType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.runtime2.execution.testing.ExecutionTestFixtureResource
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.testing.TestWorld

class NullAndErrorCompletionTest : ExecutionTestFixtureResource {
    @Test
    fun `malformed passive values report their own response positions and preserve siblings`() {
        val sdl = """
            type Query { item: Item }
            type Item { label: String numbers: [Int] strict: [Int!] children: [Child] tags: [String] state: State id: ID }
            type Child { name: String! }
            enum State { ACTIVE }
        """.trimIndent()
        val world = TestWorld.fromSDL(
            sdl,
            fieldResolvers = { schemas ->
                val schema = schemas.loweredSchema
                val item = schemas.graphQLSchema.getObjectType("Item")
                val child = schemas.graphQLSchema.getObjectType("Child")
                val output = ResolvedEngineObjectData(
                    item,
                    mapOf(
                        "label" to "kept",
                        "numbers" to listOf(1, "bad", 3),
                        "strict" to listOf(1, null, 3),
                        "children" to listOf(
                            ResolvedEngineObjectData(child, mapOf("name" to "kept")),
                            42,
                            ResolvedEngineObjectData(item, emptyMap()),
                            ResolvedEngineObjectData(child, mapOf("name" to null)),
                            ResolvedEngineObjectData(GraphQLObjectType.newObject().name("Unknown").build(), emptyMap()),
                        ),
                        "tags" to "not a list",
                        "state" to "UNKNOWN",
                        "id" to 42,
                    ),
                )
                mapOf(schema.requireObjectField("Query", "item") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> output })
            },
        )

        val result = fixtureFromWorld(sdl, world).runQuery("{ item { label numbers strict children { name } tags status: state id } }")

        assertEquals(
            mapOf(
                "item" to mapOf(
                    "label" to "kept",
                    "numbers" to listOf(1, null, 3),
                    "strict" to null,
                    "children" to listOf(mapOf("name" to "kept"), null, null, null, null),
                    "tags" to null,
                    "status" to null,
                    "id" to null,
                ),
            ),
            result.getData(),
        )
        assertEquals(
            listOf("item.children.1", "item.children.2", "item.children.3.name", "item.children.4", "item.id", "item.numbers.1", "item.status", "item.strict.1", "item.tags"),
            result.errors.map { assertNotNull(it.path).joinToString(".") }.sorted(),
        )
    }

    @Test
    fun `malformed elements of a list resolved on its own task report their own indexes`() {
        val sdl = """
            type Query { item: Item }
            type Item { children: [Child] }
            type Child { name: String! }
        """.trimIndent()
        val size = 20
        val world = TestWorld.fromSDL(
            sdl,
            fieldResolvers = { schemas ->
                val schema = schemas.loweredSchema
                val item = schemas.graphQLSchema.getObjectType("Item")
                val child = schemas.graphQLSchema.getObjectType("Child")
                val children = List(size) { index ->
                    when (index) {
                        3 -> 42
                        17 -> ResolvedEngineObjectData(item, emptyMap())
                        18 -> ResolvedEngineObjectData(child, mapOf("name" to null))
                        else -> ResolvedEngineObjectData(child, mapOf("name" to "kept$index"))
                    }
                }
                val output = ResolvedEngineObjectData(item, mapOf("children" to children))
                mapOf(schema.requireObjectField("Query", "item") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> output })
            },
        )

        val result = fixtureFromWorld(sdl, world).runQuery("{ item { children { name } } }")

        assertEquals(
            mapOf("item" to mapOf("children" to List(size) { index -> if (index in setOf(3, 17, 18)) null else mapOf("name" to "kept$index") })),
            result.getData(),
        )
        assertEquals(
            listOf("item.children.17", "item.children.18.name", "item.children.3"),
            result.errors.map { assertNotNull(it.path).joinToString(".") }.sorted(),
        )
    }

    @Test
    fun `completes nullable fields and list elements without errors`() {
        val fixture =
            fixtureFromResolverDSL(
                schemaSDL = SCHEMA,
                resolverSchemaSDL = RESOLVERS,
            )

        val result =
            fixture.runQuery(
                """
                {
                  healthy
                  nullValue
                  user {
                    requiredValue
                    optionalNote
                  }
                  items
                }
                """.trimIndent(),
            )

        assertTrue(result.errors.isEmpty(), result.errors.joinToString { it.message })
        assertEquals(
            mapOf(
                "healthy" to 1,
                "nullValue" to null,
                "user" to
                    mapOf(
                        "requiredValue" to 7,
                        "optionalNote" to null,
                    ),
                "items" to listOf(1, null, 3),
            ),
            result.getData(),
        )
    }

    @Test
    fun `reports errors and applies GraphQL null bubbling`() {
        val fixture =
            fixtureFromResolverDSL(
                schemaSDL = SCHEMA,
                resolverSchemaSDL = RESOLVERS,
            )

        val result =
            fixture.runQuery(
                """
                {
                  healthy
                  failedValue
                  failedUser {
                    requiredValue
                  }
                  failedItems
                  strictItems
                }
                """.trimIndent(),
            )

        assertEquals(
            mapOf(
                "healthy" to 1,
                "failedValue" to null,
                "failedUser" to null,
                "failedItems" to listOf(1, null, 3),
                "strictItems" to null,
            ),
            result.getData(),
        )
        assertEquals(4, result.errors.size)
        assertEquals(
            setOf<List<Any>>(
                listOf("failedValue"),
                listOf("failedUser", "requiredValue"),
                listOf("failedItems", 1),
                listOf("strictItems", 1),
            ),
            result.errors.mapTo(linkedSetOf()) { error -> assertNotNull(error.path) },
        )
        assertTrue(
            result.errors.all { error ->
                error.message.contains("Runtime2 field resolution failed")
            },
        )
    }

    private companion object {
        val SCHEMA =
            """
            type Query {
              healthy: Int!
              nullValue: Int
              user: User!
              items: [Int]
              failedValue: Int
              failedUser: User
              failedItems: [Int]
              strictItems: [Int!]
            }

            type User {
              requiredValue: Int!
              optionalNote: Int
            }
            """.trimIndent()

        val RESOLVERS =
            """
            extend type Query {
              healthy: Int! @resolver(script: "1")
              nullValue: Int @resolver(script: "null")
              user: User!
                @resolver(script: "{'requiredValue': 7, 'optionalNote': null}")
              items: [Int] @resolver(script: "[1, null, 3]")
              failedValue: Int @resolver(script: "error")
              failedUser: User
                @resolver(script: "{'requiredValue': error}")
              failedItems: [Int] @resolver(script: "[1, error, 3]")
              strictItems: [Int!] @resolver(script: "[1, error, 3]")
            }

            type User {
              requiredValue: Int!
              optionalNote: Int
            }
            """.trimIndent()
    }
}
