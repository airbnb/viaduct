package viaduct.engine.runtime2.model

import graphql.GraphQLContext
import graphql.execution.CoercedVariables
import graphql.language.OperationDefinition
import graphql.parser.Parser
import graphql.schema.idl.SchemaParser
import graphql.schema.idl.UnExecutableSchemaGenerator
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.schema.GJSelectionParser
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.engine.runtime2.schema.lowering.LOWERED_TYPENAME_FIELD
import viaduct.engine.runtime2.schema.lowering.lowerSchema
import viaduct.engine.runtime2.schema.materializeSelectionsFrom
import viaduct.engine.runtime2.schema.querySelectionsFrom
import viaduct.engine.runtime2.schema.selectionsFrom
import viaduct.graphql.schema.ViaductSchema

class OperationSelectionParsingTest {
    @Test
    fun `public parsing APIs use an existing GraphQL schema without TestWorld`() {
        val sourceSchema =
            UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(ARGUMENT_SCHEMA))
        val schemas = ViaductAndGJSchema.fromGraphQLSchema(sourceSchema)
        val schema = schemas.loweredSchema
        val selections =
            schemas.querySelectionsFrom(
                documentSource =
                    """
                    query Search(${'$'}term: String!) { ...Fields }
                    fragment Fields on Query { result: search(term: ${'$'}term) }
                    """.trimIndent(),
                variables = mapOf("term" to "value"),
            )

        val search = selections.single()
        assertSame(schema.requireField("Query", "search"), search.key.field)
        assertEquals("value", search.key.arguments.fieldExpressions()["term"])
        assertEquals(3, search.key.arguments.fieldExpressions()["limit"])

        val (nominalType, fragment) =
            schemas.selectionsFrom("fragment Input on Query { search }")
        assertSame(schema.requireQueryTypeDef(), nominalType)
        assertSame(schema.requireField("Query", "search"), fragment.single().key.field)

        val (materializeType, materializeSelections) =
            schemas.materializeSelectionsFrom(
                "fragment Input on Query { renamed: search __typename }",
                preserveSourceResponseKeys = true,
            )
        assertSame(schema.requireQueryTypeDef(), materializeType)
        val byResponseKey =
            buildMap {
                materializeSelections.forEach { put(it.responseKey, it) }
            }
        assertEquals(setOf("renamed", "__typename"), byResponseKey.keys)
        assertSame(schema.requireField("Query", "search"), byResponseKey.getValue("renamed").key.field)
        assertSame(schema.requireField("Query", LOWERED_TYPENAME_FIELD), byResponseKey.getValue("__typename").key.field)
    }

    @Test
    fun `public operation parsing rejects invalid documents and ambiguous operation selection`() {
        val sourceSchema =
            UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(ARGUMENT_SCHEMA))
        val schemas = ViaductAndGJSchema.fromGraphQLSchema(sourceSchema)

        val invalid =
            assertThrows<IllegalArgumentException> {
                schemas.querySelectionsFrom("{ missing }")
            }
        assertTrue(invalid.message.orEmpty().startsWith("Invalid GraphQL document:"))

        val document = "query First { search(term: \"first\") } query Second { search(term: \"second\") }"
        assertThrows<IllegalArgumentException> {
            schemas.querySelectionsFrom(document)
        }
        assertThrows<IllegalArgumentException> {
            schemas.querySelectionsFrom(document, operationName = "Unknown")
        }
        val selections = schemas.querySelectionsFrom(document, operationName = "Second")
        assertEquals("second", selections.single().key.arguments.fieldExpressions()["term"])
    }

    @Test
    fun `parses selections using a plain lowered schema without a fixture wrapper`() {
        val sourceSchema =
            UnExecutableSchemaGenerator.makeUnExecutableSchema(SchemaParser().parse(ARGUMENT_SCHEMA))
        val schema = lowerSchema(sourceSchema)
        val parser =
            GJSelectionParser(
                sourceSchema = sourceSchema,
                schema = schema,
                variableBindings = emptyMap(),
                preserveSourceResponseKeys = true,
                selectionForestFactory = SelectionForestFactory(),
            )
        val operation =
            Parser.parse("query(${'$'}term: String!) { result: search(term: ${'$'}term) __typename }")
                .getDefinitionsOfType(OperationDefinition::class.java)
                .single()

        val selections =
            parser.selectionsFrom(
                operation = operation,
                variables = CoercedVariables.of(mapOf("term" to "value")),
                graphQLContext = GraphQLContext.getDefault(),
                locale = Locale.ENGLISH,
            )

        val search = assertInstanceOf(SelectionForest::class.java, selections).single()
        assertSame(schema.requireField("Query", "search"), search.key.field)
        assertEquals(
            mapOf(
                "term" to "value",
                "limit" to 3,
                "sort" to "ASC",
                "filter" to mapOf("enabled" to true, "tags" to listOf("all")),
            ),
            search.key.arguments.fieldExpressions(),
        )

        val (nominalType, fragment) =
            parser.materializeSelectionsFrom("fragment Input on Query { __typename }")
        assertSame(schema.requireQueryTypeDef(), nominalType)
        val typename = fragment.single()
        assertEquals("__typename", typename.responseKey)
        assertSame(schema.requireField("Query", LOWERED_TYPENAME_FIELD), typename.key.field)
    }

    @Test
    fun `decodes literals and coerced operation variables to ground keys`() {
        val fixture = Fixture(ARGUMENT_SCHEMA)
        val selections =
            fixture.decode(
                """
                query Search(${'$'}term: String!, ${'$'}limit: Int = 5) {
                  byVariable: search(term: ${'$'}term, limit: ${'$'}limit)
                  byLiteral: search(term: "literal", limit: 7, sort: DESC)
                }
                """.trimIndent(),
                variables = mapOf("term" to "variable"),
            )

        val arguments =
            selections
                .merge(fixture.schema.requireQueryTypeDef())
                .groundKeys()
                .mapTo(linkedSetOf()) { key -> key.arguments.fieldExpressions() }
        val expected: Set<Map<String, Any?>> =
            setOf(
                mapOf(
                    "term" to "variable",
                    "limit" to 5,
                    "sort" to "ASC",
                    "filter" to mapOf("enabled" to true, "tags" to listOf("all")),
                ),
                mapOf(
                    "term" to "literal",
                    "limit" to 7,
                    "sort" to "DESC",
                    "filter" to mapOf("enabled" to true, "tags" to listOf("all")),
                ),
            )

        assertEquals(expected, arguments)
    }

    @Test
    fun `applies field defaults when an optional operation variable is absent`() {
        val fixture = Fixture(ARGUMENT_SCHEMA)
        val selections =
            fixture.decode(
                """
                query Search(${'$'}term: String) {
                  search(term: ${'$'}term)
                }
                """.trimIndent(),
            )

        val key = selections.merge(fixture.schema.requireQueryTypeDef()).groundKeys().single()
        assertEquals(
            mapOf(
                "term" to "fallback",
                "limit" to 3,
                "sort" to "ASC",
                "filter" to mapOf("enabled" to true, "tags" to listOf("all")),
            ),
            key.arguments.fieldExpressions(),
        )
    }

    @Test
    fun `reuses inline fragments for Node operations`() {
        val fixture = Fixture(NODE_SCHEMA)
        val selections =
            fixture.decode(
                """
                query Node(${'$'}id: ID!) {
                  account: node(id: ${'$'}id) {
                    id
                    ... on User {
                      handle
                    }
                  }
                }
                """.trimIndent(),
                variables = mapOf("id" to 42),
            )

        val root = selections.merge(fixture.schema.requireQueryTypeDef()).single()
        assertEquals("node", root.key.field.name)
        assertEquals(
            mapOf("id" to "42"),
            root.key.arguments.fieldExpressions(),
        )

        val userType = fixture.schema.requireType("User") as ViaductSchema.Object
        assertEquals(
            setOf("id", "handle"),
            root.subselections
                .merge(userType)
                .groundKeys()
                .mapTo(linkedSetOf()) { key -> key.field.name },
        )
    }

    @Test
    fun `grounds operation field and fragment-spread inclusion directives`() {
        val fixture = Fixture(ARGUMENT_SCHEMA)
        val included =
            fixture.decode(
                "query(${'$'}show: Boolean!) { search @include(if: ${'$'}show) }",
                variables = mapOf("show" to true),
            )
        val skipped =
            fixture.decode(
                """
                query(${'$'}skip: Boolean!) {
                  ...Search @skip(if: ${'$'}skip)
                }

                fragment Search on Query {
                  search
                }
                """.trimIndent(),
                variables = mapOf("skip" to true),
            )
        val conflicting =
            fixture.decode(
                "query { search @include(if: true) @skip(if: true) }",
            )

        assertSame(InclusionCondition.Always, included.single().inclusionCondition)
        assertSame(InclusionCondition.Never, skipped.single().inclusionCondition)
        assertSame(InclusionCondition.Never, conflicting.single().inclusionCondition)
    }

    @Test
    fun `rejects unsupported operation forms`() {
        val fixture = Fixture(ARGUMENT_SCHEMA)

        assertThrows<IllegalArgumentException> {
            fixture.decodeUnvalidated(
                """
                mutation {
                  search
                }
                """.trimIndent(),
            )
        }
        assertThrows<IllegalArgumentException> {
            fixture.decodeUnvalidated(
                """
                query {
                  ...Search
                }

                fragment Search on Query {
                  search
                }
                """.trimIndent(),
            )
        }
    }

    private class Fixture(
        schemaSDL: String,
    ) {
        private val world = TestWorld.fromSDL(schemaSDL)
        val schema = world.schema
        private val graphQLContext = GraphQLContext.getDefault()
        private val locale = Locale.ENGLISH

        fun decode(
            operationText: String,
            variables: Map<String, Any?> = emptyMap(),
        ): SelectionForest =
            world.schemas.querySelectionsFrom(
                documentSource = operationText,
                variables = variables,
                graphQLContext = graphQLContext,
                locale = locale,
            )

        fun decodeUnvalidated(operationText: String): OperationSelections {
            val document = Parser.parse(operationText)
            val operation = document.getDefinitionsOfType(OperationDefinition::class.java).single()
            return world.assumptions.selectionsFrom(
                sourceSchema = world.schemas.graphQLSchema,
                operation = operation,
                variables = CoercedVariables.emptyVariables(),
                graphQLContext = graphQLContext,
                locale = locale,
            )
        }
    }

    private companion object {
        val ARGUMENT_SCHEMA =
            """
            enum Sort {
              ASC
              DESC
            }

            input Filter {
              enabled: Boolean = true
              tags: [String!]! = ["all"]
            }

            type Query {
              search(
                term: String = "fallback"
                limit: Int = 3
                sort: Sort = ASC
                filter: Filter = {}
              ): String
            }
            """.trimIndent()

        val NODE_SCHEMA =
            """
            interface Node {
              id: ID!
            }

            type User implements Node {
              id: ID!
              handle: String!
            }

            type Query {
              node(id: ID!): Node
            }
            """.trimIndent()
    }
}
