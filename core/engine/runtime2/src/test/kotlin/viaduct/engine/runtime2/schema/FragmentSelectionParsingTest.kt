package viaduct.engine.runtime2.schema

import graphql.GraphQLContext
import graphql.Scalars.GraphQLString
import graphql.language.StringValue
import graphql.parser.Parser
import graphql.schema.Coercing
import graphql.schema.CoercingParseValueException
import graphql.schema.GraphQLArgument
import graphql.schema.GraphQLFieldDefinition
import graphql.schema.GraphQLInputObjectField
import graphql.schema.GraphQLInputObjectType
import graphql.schema.GraphQLInputType
import graphql.schema.GraphQLList
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLScalarType
import graphql.schema.GraphQLSchema
import graphql.schema.GraphQLTypeUtil
import graphql.schema.InputValueWithState
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import graphql.schema.idl.UnExecutableSchemaGenerator
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import viaduct.engine.runtime2.bootstrap.fromObjectField
import viaduct.engine.runtime2.bootstrap.fromQueryField
import viaduct.engine.runtime2.model.ArgumentResolutionError
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.fieldExpressions
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.testing.fromSDL
import viaduct.engine.runtime2.model.usedVariables
import viaduct.graphql.utils.ParsedSelections

class FragmentSelectionParsingTest {
    @Test
    fun `provider type inference preserves nullability allowed by either selection set`() {
        for ((objectType, queryType, expected) in listOf(
            Triple("Float", "Float!", "Float"),
            Triple("Float!", "Float", "Float"),
            Triple("[Float]", "[Float!]!", "[Float]"),
            Triple("[Float!]", "[Float]!", "[Float]"),
            Triple("[[Float]!]", "[[Float!]!]!", "[[Float]!]"),
            Triple("[Float!]!", "[Float!]!", "[Float!]!"),
            Triple("[Float]", "[[Float!]]", null),
            Triple("Float", "String", null),
        )) {
            val schemas = ViaductAndGJSchema.fromSDL(
                "type Query { item: Item echo(value: $queryType): String } type Item { echo(value: $objectType): String }",
            )
            val selections = listOf(
                ParsedSelections.fromDocument("Item", Parser.parse("fragment Main on Item { echo(value: \$v) }")),
                ParsedSelections.fromDocument("Query", Parser.parse("fragment Main on Query { echo(value: \$v) }")),
            )
            val inferred = schemas.inferVariableTypes(selections)["v"]?.let(GraphQLTypeUtil::simplePrint)
            assertEquals(expected, inferred, "$objectType and $queryType")
        }
    }

    @Test
    fun `Time scalar variable bindings normalize strings and preserve canonical values`() {
        val times = ViaductAndGJSchema.fromSDL("type Query { echo(value: Time): String }")
        for (text in listOf("03:04:05Z", "10:15:30.123456789+01:00", "23:59:59.987654321-05:30")) {
            val expected = OffsetTime.parse(text)
            for (value in listOf(text, expected)) {
                val (_, selections) = times.materializeSelectionsFrom(
                    "fragment Input on Query { echo(value: \$value) }",
                    variableBindings = mapOf("value" to value),
                )
                assertEquals(mapOf("value" to expected), selections.single().key.arguments.fieldExpressions())
            }
        }
        assertThrows<CoercingParseValueException> {
            times.materializeSelectionsFrom("fragment Input on Query { echo(value: \$value) }", variableBindings = mapOf("value" to "invalid"))
        }
    }

    @Test
    fun `bound variables normalize dates recursively while retaining canonical input values`() {
        val dates = ViaductAndGJSchema.fromSDL(
            """
            type Query { dates(input: [TripInput!]!): String }
            input TripInput { dateRange: DateRange! }
            input DateRange { start: Date! end: Date! }
            """.trimIndent(),
        )
        val start = LocalDate.of(2026, 11, 19)
        val end = LocalDate.of(2026, 11, 23)
        val expected = mapOf("input" to listOf(mapOf("dateRange" to mapOf("start" to start, "end" to end))))
        for ((startValue, endValue) in listOf(start.toString() to end.toString(), start to end)) {
            val variableBindings = mapOf(
                "input" to listOf(mapOf("dateRange" to mapOf("start" to startValue, "end" to endValue))),
                "start" to startValue,
                "end" to endValue,
            )
            for (selection in listOf("dates(input: \$input)", "dates(input: [{dateRange: {start: \$start, end: \$end}}])")) {
                val fragment = dates.specFragmentFromDocument(
                    Parser.parse("fragment Dates on Query { $selection }"),
                    variableBindings = variableBindings,
                    selectionForestFactory = SelectionForestFactory(),
                ).fragment
                assertEquals(expected, fragment.subselections.single().key.arguments.fieldExpressions())
            }
        }
    }

    @Test
    fun `bound variables use schema directed representations for supported scalar inputs`() {
        val date = LocalDate.of(2026, 11, 19)
        val instant = Instant.parse("2026-11-19T12:34:56Z")
        val cases = listOf(
            Triple("Int", 3, 3),
            Triple("Float", 3, 3.0),
            Triple("Float", 3.0, 3.0),
            Triple("Float", 2.5f, 2.5),
            Triple("Float", 16093.44f, 16093.44),
            Triple("Boolean", true, true),
            Triple("String", "text", "text"),
            Triple("ID", 3, "3"),
            Triple("ID", "id", "id"),
            Triple("Byte", "3", 3.toByte()),
            Triple("Byte", 3.toByte(), 3.toByte()),
            Triple("Short", "3", 3.toShort()),
            Triple("Short", 3.toShort(), 3.toShort()),
            Triple("Long", "3", 3L),
            Triple("Long", 3L, 3L),
            Triple("Long", 3, 3L),
            Triple("BigInteger", "12345678901234567890", BigInteger("12345678901234567890")),
            Triple("BigInteger", BigInteger.TEN, BigInteger.TEN),
            Triple("BigDecimal", "1.25", BigDecimal("1.25")),
            Triple("BigDecimal", BigDecimal.TEN, BigDecimal.TEN),
            Triple("Date", date.toString(), date),
            Triple("Date", date, date),
            Triple("DateTime", instant.toString(), instant),
            Triple("DateTime", instant, instant),
            Triple("DateTime", OffsetDateTime.parse("2026-11-19T14:34:56+02:00"), instant),
            Triple("Time", "10:15:30+01:00", OffsetTime.parse("10:15:30+01:00")),
            Triple("Time", OffsetTime.parse("10:15:30+01:00"), OffsetTime.parse("10:15:30+01:00")),
        )
        for ((type, value, expected) in cases) {
            val scalarSchemas = ViaductAndGJSchema.fromSDL("type Query { echo(value: $type): String }")
            val (_, selections) = scalarSchemas.materializeSelectionsFrom(
                "fragment Input on Query { echo(value: \$value) }",
                variableBindings = mapOf("value" to value),
            )
            assertEquals(mapOf("value" to expected), selections.single().key.arguments.fieldExpressions(), "$type: $value")
        }
    }

    @Test
    fun `bound input objects coerce Kotlin Float and Int leaves to their GraphQL scalars`() {
        val requests = ViaductAndGJSchema.fromSDL(
            "type Query { search(request: Request): String } input Request { radius: Float guests: Int priceMin: Long limit: Int }",
        )
        val (_, selections) = requests.materializeSelectionsFrom(
            "fragment Search on Query { search(request: \$request) }",
            variableBindings = mapOf("request" to mapOf("radius" to 16093.44f, "guests" to 2, "priceMin" to 50, "limit" to 16)),
        )
        assertEquals(
            mapOf("request" to mapOf("radius" to 16093.44, "guests" to 2, "priceMin" to 50L, "limit" to 16)),
            selections.single().key.arguments.fieldExpressions(),
        )
    }

    @Test
    fun `bound input objects reject unknown fields and retain defaults and singleton lists`() {
        val inputs = ViaductAndGJSchema.fromSDL(
            "type Query { echo(value: Input): String } input Input { values: [Long!]! label: String = \"default\" }",
        )
        val type = inputs.graphQLSchema.queryType.getFieldDefinition("echo").getArgument("value").type
        assertThrows<IllegalArgumentException> {
            canonicalizeBoundInputValue(type, mapOf("values" to listOf(1L), "unknown" to true), inputs.loweredSchema)
        }
        val (_, selections) = inputs.materializeSelectionsFrom(
            "fragment Input on Query { echo(value: \$value) }",
            variableBindings = mapOf("value" to mapOf("values" to "3")),
        )
        assertEquals(
            mapOf("value" to mapOf("values" to listOf(3L), "label" to "default")),
            selections.single().key.arguments.fieldExpressions(),
        )
    }

    @Test
    fun `bound variables reject invalid dates and non null values`() {
        val dates = ViaductAndGJSchema.fromSDL("type Query { echo(value: Date!): String }")
        assertThrows<CoercingParseValueException> {
            dates.materializeSelectionsFrom("fragment Input on Query { echo(value: \$value) }", variableBindings = mapOf("value" to "not-a-date"))
        }
        assertThrows<ClassCastException> {
            dates.materializeSelectionsFrom("fragment Input on Query { echo(value: \$value) }", variableBindings = mapOf("value" to null))
        }
    }

    @Test
    fun `schema defaults distinguish literal external and already coerced values`() {
        val dates = ViaductAndGJSchema.fromSDL("type Query { echo(value: Date): String }")
        val type = dates.graphQLSchema.queryType.getFieldDefinition("echo").getArgument("value").type
        val date = LocalDate.of(2026, 11, 19)
        for (value in listOf(
            InputValueWithState.newLiteralValue(StringValue(date.toString())),
            InputValueWithState.newExternalValue(date.toString()),
            InputValueWithState.newInternalValue(date),
        )) {
            assertEquals(date, decodeInputValue(type, value, emptyMap(), dates.loweredSchema))
        }
        assertThrows<ClassCastException> {
            decodeInputValue(type, InputValueWithState.newInternalValue(date.toString()), emptyMap(), dates.loweredSchema)
        }
        assertThrows<IllegalArgumentException> {
            decodeInputValue(type, InputValueWithState.NOT_SET, emptyMap(), dates.loweredSchema)
        }
    }

    @TestFactory
    fun `programmatic temporal defaults survive schema loading and fragment parsing`(): List<DynamicTest> {
        val cases = listOf(
            Triple("Date", "2026-11-19", LocalDate.of(2026, 11, 19)),
            Triple("DateTime", "2026-11-19T12:34:56.123456789Z", Instant.parse("2026-11-19T12:34:56.123456789Z")),
            Triple("Time", "10:15:30.123456789-05:30", OffsetTime.parse("10:15:30.123456789-05:30")),
        )
        return cases.flatMap { (typeName, text, canonical) ->
            val scalar = ViaductAndGJSchema.fromSDL("type Query { echo(value: $typeName): String }")
                .graphQLSchema.getType(typeName) as GraphQLScalarType
            listOf(text, canonical).flatMap { value ->
                listOf(false, true).map { isList ->
                    val description = "$typeName ${value.javaClass.simpleName} ${if (isList) "list" else "scalar"}"
                    DynamicTest.dynamicTest(description) {
                        val type: GraphQLInputType = if (isList) GraphQLList.list(scalar) else scalar
                        val default: Any = if (isList) listOf(value, null) else value
                        val expected: Any = if (isList) listOf(canonical, null) else canonical
                        val argument = GraphQLArgument.newArgument()
                            .name("value").type(type).defaultValueProgrammatic(default).build()
                        val input = GraphQLInputObjectType.newInputObject().name("Input")
                            .field(
                                GraphQLInputObjectField.newInputObjectField()
                                    .name("value").type(type).defaultValueProgrammatic(default),
                            ).build()
                        val query = GraphQLObjectType.newObject().name("Query")
                            .field(GraphQLFieldDefinition.newFieldDefinition().name("echo").type(GraphQLString).argument(argument))
                            .field(
                                GraphQLFieldDefinition.newFieldDefinition().name("echoInput").type(GraphQLString)
                                    .argument(GraphQLArgument.newArgument().name("input").type(input)),
                            ).build()
                        val source = GraphQLSchema.newSchema().query(query).build()

                        val schemas = ViaductAndGJSchema.fromGraphQLSchema(source)
                        val (_, selections) = schemas.materializeSelectionsFrom("fragment Defaults on Query { echo echoInput(input: {}) }")
                        val arguments = buildMap {
                            selections.forEach { put(it.key.field.name, it.key.arguments.fieldExpressions()) }
                        }

                        assertEquals(mapOf("value" to expected), arguments.getValue("echo"))
                        assertEquals(mapOf("input" to mapOf("value" to expected)), arguments.getValue("echoInput"))
                    }
                }
            }
        }
    }

    @Test
    fun `operation arguments are not parsed again after GraphQL Java variable coercion`() {
        val reference = ViaductAndGJSchema.fromSDL("type Query { echo(value: DateTime): String }")
        val original = reference.graphQLSchema.getType("DateTime") as GraphQLScalarType
        @Suppress("UNCHECKED_CAST")
        val coercing = original.coercing as Coercing<Any, Any>
        val parsed = mutableListOf<Any>()
        val observed = original.transform { scalar ->
            scalar.coercing(object : Coercing<Any, Any> by coercing {
                override fun parseValue(
                    input: Any,
                    graphQLContext: GraphQLContext,
                    locale: Locale
                ): Any? {
                    parsed += input
                    return coercing.parseValue(input, graphQLContext, locale)
                }
            })
        }
        val dates = ViaductAndGJSchema.fromGraphQLSchema(
            SchemaGenerator().makeExecutableSchema(
                SchemaParser().parse("scalar DateTime type Query { echo(value: DateTime): String }"),
                RuntimeWiring.newRuntimeWiring().scalar(observed).build(),
            ),
        )
        val raw = "2026-11-19T14:34:56+02:00"
        val selections = dates.querySelectionsFrom("query(\$value: DateTime) { echo(value: \$value) }", mapOf("value" to raw))
        assertEquals(listOf(raw), parsed)
        assertEquals(mapOf("value" to Instant.parse("2026-11-19T12:34:56Z")), selections.single().key.arguments.fieldExpressions())
    }

    @Test
    fun `shared fragments below fields retain bounded selection structure`() {
        val nestedSchemas = ViaductAndGJSchema.fromSDL("type Query { value: Value } type Value { left: Value right: Value text: String }")
        val depth = 10
        val fragments = (0 until depth).joinToString("\n") { index ->
            "fragment Part$index on Value { left { ...Part${index + 1} } right { ...Part${index + 1} } }"
        } + "\nfragment Part$depth on Value { text }"
        val operation = nestedSchemas.querySelectionsFrom("query { value { ...Part0 } }\n$fragments")
        val fragment = nestedSchemas.specFragmentFromDocument(Parser.parse("fragment Main on Query { value { ...Part0 } }\n$fragments"), selectionForestFactory = SelectionForestFactory()).fragment

        for (selections in listOf(operation, SelectionForestFactory().constructionSelections(fragment.materializeSelections))) {
            val visited = Collections.newSetFromMap(IdentityHashMap<SelectionForest, Boolean>())

            fun visit(
                forest: SelectionForest,
                level: Int
            ) {
                if (!visited.add(forest)) return
                if (level == depth) {
                    assertEquals("text", forest.single().key.field.name)
                } else {
                    assertEquals(setOf("left", "right"), buildSet { forest.forEach { add(it.key.field.name) } })
                    forest.forEach { visit(it.subselections, level + 1) }
                }
            }
            visit(selections.single().subselections, 0)
            assertTrue(visited.size <= 2 * depth + 1, "Shared fragments allocated ${visited.size} distinct child forests")
        }
    }

    @Test
    fun `shared named fragments do not expand into a tree`() {
        val depth = 12
        val fragments = (0 until depth).joinToString("\n") { index ->
            "fragment Part$index on Query { ...Part${index + 1} ...Part${index + 1} }"
        } + "\nfragment Part$depth on Query { echo }"

        val operation = schemas.querySelectionsFrom("query { ...Part0 }\n$fragments")
        val fragment = schemas.specFragmentFromDocument(Parser.parse("fragment Main on Query { ...Part0 }\n$fragments"), selectionForestFactory = SelectionForestFactory()).fragment

        assertEquals(1, operation.size, "Repeated spreads must not duplicate their shared field")
        assertEquals(1, fragment.subselections.size)
        assertEquals("echo", operation.single().key.field.name)
        assertEquals(mapOf("value" to "default"), operation.single().key.arguments.fieldExpressions())
    }

    @Test
    fun `repeated symbolic guards retain bounded fragment expansion`() {
        val depth = 12
        val visible = Arguments.Variable.of(owner, "visible")
        val hidden = Arguments.Variable.of(owner, "hidden")
        val guards = listOf(
            Triple("@include(if: \$visible)", "@include(if: \$visible)", mapOf(visible to true)),
            Triple("@skip(if: \$hidden)", "@skip(if: \$hidden)", mapOf(hidden to false)),
            Triple("@include(if: \$visible) @skip(if: \$hidden)", "@skip(if: \$hidden) @include(if: \$visible)", mapOf(visible to true, hidden to false)),
        )
        for ((first, second, required) in guards) {
            val fragments = (0 until depth).joinToString("\n") { index ->
                "fragment Part$index on Query { ...Part${index + 1} $first ...Part${index + 1} $second }"
            } + "\nfragment Part$depth on Query { echo }"
            val selections = schemas.specFragmentFromDocument(
                Parser.parse("fragment Main on Query { ...Part0 }\n$fragments"),
                variableField = owner,
                selectionForestFactory = SelectionForestFactory(),
            ).fragment.subselections

            assertEquals(1, selections.size, "Equivalent symbolic guards must not duplicate their shared field")
            val selection = selections.single()
            assertEquals("echo", selection.key.field.name)
            assertEquals(required.keys, selections.usedVariables())
            assertTrue(selection.inclusionCondition.include(required))
            required.forEach { (variable, value) ->
                assertEquals(false, selection.inclusionCondition.include(required + (variable to !value)))
            }
        }
    }

    @Test
    fun `shared fragments retain distinct guards and object positions`() {
        val guarded = schemas.specFragmentFromDocument(
            Parser.parse("fragment Main on Query { ...Shared @skip(if: true) ...Shared ...Shared } fragment Shared on Query { echo }"),
            selectionForestFactory = SelectionForestFactory(),
        ).fragment.subselections
        assertEquals(2, guarded.size)
        assertEquals(setOf(InclusionCondition.Always, InclusionCondition.Never), buildSet { guarded.forEach { add(it.inclusionCondition) } })

        val symbolic = schemas.specFragmentFromDocument(
            Parser.parse("fragment Main on Query { ...Shared @include(if: \$first) ...Shared @include(if: \$second) } fragment Shared on Query { echo }"),
            variableField = owner,
            selectionForestFactory = SelectionForestFactory(),
        ).fragment.subselections
        assertEquals(setOf(Arguments.Variable.of(owner, "first"), Arguments.Variable.of(owner, "second")), symbolic.usedVariables())

        val opposite = schemas.specFragmentFromDocument(
            Parser.parse("fragment Main on Query { ...Shared @include(if: \$visible) ...Shared @skip(if: \$visible) ...Shared @include(if: \$visible) } fragment Shared on Query { echo }"),
            variableField = owner,
            selectionForestFactory = SelectionForestFactory(),
        ).fragment.subselections
        assertEquals(2, opposite.size)
        for (value in listOf(false, true)) {
            var included = 0
            opposite.forEach { if (it.inclusionCondition.include(mapOf(Arguments.Variable.of(owner, "visible") to value))) included++ }
            assertEquals(1, included)
        }

        val nestedSchemas = ViaductAndGJSchema.fromSDL("type Query { first: Value second: Value } type Value { text: String }")
        val nested = nestedSchemas.querySelectionsFrom(
            "query { first { ...Shared } second { ...Shared } } fragment Shared on Value { text }",
        )
        assertEquals(setOf("first", "second"), buildSet { nested.forEach { add(it.key.field.name) } })
        nested.forEach { assertEquals("text", it.subselections.single().key.field.name) }

        val aliased = nestedSchemas.specFragmentFromDocument(
            Parser.parse("fragment Main on Query { first { ...Shared } other: first { ...Shared } } fragment Shared on Value { text }"),
            selectionForestFactory = SelectionForestFactory(),
        ).fragment.materializeSelections
        assertEquals(setOf("first", "other"), buildSet { aliased.forEach { add(it.responseKey) } })
        aliased.forEach { assertEquals("text", it.subselections.single().key.field.name) }
    }

    @Test
    fun `shared fragments retain narrowed type applicability`() {
        val abstractSchemas = ViaductAndGJSchema.fromSDL(
            "type Query { value: Value } interface Value { text: String } type A implements Value { text: String } type B implements Value { text: String }",
        )
        val selections = abstractSchemas.querySelectionsFrom(
            "query { value { ... on A { ...Shared } ... on B { ...Shared } } } fragment Shared on Value { text }",
        ).single().subselections

        assertEquals(setOf(setOf("A"), setOf("B")), buildSet { selections.forEach { add(it.possibleTypes.map { type -> type.name }.toSet()) } })
    }

    @Test
    fun `invalid literal arguments fail during fragment preparation`() {
        for (selection in listOf("echo(value: 1)", "echo(unknown: 1)", "nested(value: {values: [null]})")) {
            val failure = assertThrows<IllegalArgumentException> {
                schemas.materializeSelectionsFrom("fragment Input on Query { $selection }")
            }
            assertTrue(failure.message.orEmpty().contains("Invalid GraphQL fragment"))
        }
    }

    @Test
    fun `JSON input decoding preserves recursive value shapes and JVM numbers`() {
        val jsonSchemas = ViaductAndGJSchema.fromSDL("type Query { echo(value: JSON): JSON }")
        val type = jsonSchemas.graphQLSchema.queryType.getFieldDefinition("echo").getArgument("value").type
        val values = listOf(
            null,
            "text",
            true,
            1,
            2L,
            1.5f,
            2.5,
            BigInteger("12345678901234567890"),
            BigDecimal("1.234567890123456789"),
            mapOf("a" to mapOf("b" to 1)),
            listOf(1, mapOf("a" to 2), null),
            listOf(listOf(1, 2), null),
        )
        for (value in values) {
            assertEquals(value, canonicalizeBoundInputValue(type, value, jsonSchemas.loweredSchema))
            val (_, selections) = jsonSchemas.materializeSelectionsFrom(
                "fragment Json on Query { echo(value: \$value) }",
                variableBindings = mapOf("value" to value),
            )
            assertEquals(mapOf("value" to value), selections.single().key.arguments.fieldExpressions())
        }
    }

    @Test
    fun `fragment documents require explicit owners for unbound variables in named spreads`() {
        val document = Parser.parse("fragment Main on Query { ...Input } fragment Input on Query { echo(value: \$value) }")
        assertThrows<IllegalArgumentException> { schemas.specFragmentFromDocument(document, selectionForestFactory = SelectionForestFactory()) }
        val owned = schemas.specFragmentFromDocument(document, variableField = owner, selectionForestFactory = SelectionForestFactory()).fragment
        assertEquals(setOf(Arguments.Variable.of(owner, "value")), owned.subselections.usedVariables())
        val bound = schemas.specFragmentFromDocument(document, variableBindings = mapOf("value" to "bound"), selectionForestFactory = SelectionForestFactory()).fragment
        assertEquals(mapOf("value" to "bound"), bound.subselections.single().key.arguments.fieldExpressions())
    }

    @Test
    fun `fragment documents preserve explicit resolver variable ownership`() {
        val document = Parser.parse("fragment Main on Query { ...Input } fragment Input on Query { echo(value: \$value) }")
        val target = ResolverTarget.FieldCheckerTarget(owner)

        val fragment = schemas.specFragmentFromDocument(document, variableTarget = target, selectionForestFactory = SelectionForestFactory()).fragment

        assertSame(target, fragment.subselections.usedVariables().single().target)
    }

    @Test
    fun `named resolver fragments retain typename selections and source response keys`() {
        val document = Parser.parse(
            "fragment Main on Query { ...Input } fragment Input on Query { __typename kind: __typename }",
        )

        val fragment = schemas.specFragmentFromDocument(document, selectionForestFactory = SelectionForestFactory()).fragment

        assertEquals(2, fragment.materializeSelections.size)
        assertEquals(
            setOf("__typename", "kind"),
            buildSet {
                fragment.materializeSelections.forEach { selection ->
                    add(selection.responseKey)
                    assertEquals("_viaduct_internal__typename", selection.key.field.name)
                }
            }
        )
    }

    @Test
    fun `from field helpers preserve typename source response keys`() {
        val source = "fragment Input on Query { __typename kind: __typename }"

        for (responseKey in listOf("__typename", "kind")) {
            val providers = listOf(
                schemas.fromObjectField(source, listOf(responseKey)),
                schemas.fromQueryField(source, listOf(responseKey)),
            )
            for (provider in providers) {
                assertEquals(listOf(responseKey), provider.responsePath)
                assertEquals("_viaduct_internal__typename", provider.keyPath.single().field.name)
            }
        }
    }

    @Test
    fun `fragment metadata still requires valid directives and arguments`() {
        val metadataSchemas = ViaductAndGJSchema.fromGraphQLSchema(
            UnExecutableSchemaGenerator.makeUnExecutableSchema(
                SchemaParser().parse(
                    """
                    directive @metadata(id: String!) repeatable on FRAGMENT_DEFINITION
                    type Query { echo: String }
                    """.trimIndent(),
                ),
            ),
        )
        for (directive in listOf("@unknown", "@metadata", "@metadata(id: 1)", "@metadata(id: \"valid\", unknown: true)")) {
            val failure = assertThrows<IllegalArgumentException> {
                metadataSchemas.specFragmentFromDocument(Parser.parse("fragment Main on Query $directive { echo }"), selectionForestFactory = SelectionForestFactory())
            }
            assertTrue(failure.message.orEmpty().contains("Invalid GraphQL fragment"))
        }
    }

    @Test
    fun `GraphQL validation rejects misplaced conditional directives`() {
        for (directive in listOf("@include(if: true)", "@skip(if: false)")) {
            for (source in listOf(
                "fragment Main on Query $directive { echo }",
                "fragment Main on Query { ...Input } fragment Input on Query $directive { echo }",
            )) {
                val failure = assertThrows<IllegalArgumentException> { schemas.specFragmentFromDocument(Parser.parse(source), selectionForestFactory = SelectionForestFactory()) }
                assertTrue(failure.message.orEmpty().startsWith("Invalid GraphQL fragment"))
            }
        }
    }

    @Test
    fun `fragment documents reject missing duplicate and cyclic definitions`() {
        for (source in listOf(
            "fragment Main on Query { ...Missing }",
            "fragment Main on Query { echo } fragment Main on Query { unrelated }",
            "fragment Main on Query { ...Child } fragment Child on Query { ...Main }",
            "query { echo }",
        )) {
            assertThrows<IllegalArgumentException> { schemas.specFragmentFromDocument(Parser.parse(source), selectionForestFactory = SelectionForestFactory()) }
        }
    }

    private val schemas =
        ViaductAndGJSchema.fromGraphQLSchema(
            UnExecutableSchemaGenerator.makeUnExecutableSchema(
                SchemaParser().parse(
                    """
                    type Query {
                      unrelated: String
                      result: String
                      echo(value: String = "default"): String
                      enabled(value: Boolean): Boolean
                      nested(value: Input): String
                      required(value: String!): String
                      optional(value: OptionalInput): String
                    }
                    input Input { values: [String!]! }
                    input OptionalInput { note: String = "field default", tags: [String] }
                    """.trimIndent(),
                ),
            ),
        )
    private val owner = schemas.loweredSchema.requireObjectField("Query", "result")

    @Test
    fun `unbound argument and directive variables require explicit owners`() {
        for (selection in listOf(
            "echo(value: \$value)",
            "nested(value: {values: [\$value]})",
            "echo @include(if: \$value)",
            "... @skip(if: \$value) { echo }",
        )) {
            val source = "fragment Input on Query { $selection }"
            val failure = assertThrows<IllegalArgumentException> { schemas.materializeSelectionsFrom(source) }
            assertTrue(failure.message.orEmpty().contains("Unbound fragment variable \$value requires an explicit resolver target"))
            assertThrows<IllegalArgumentException> { schemas.selectionsFrom(source) }
        }
    }

    @Test
    fun `subquery variables the caller left out are absent arguments and input fields`() {
        fun arguments(
            selection: String,
            variableBindings: Map<String, Any?> = emptyMap(),
        ) = schemas.subqueryFragmentFromDocument(Parser.parse("fragment Main on Query { $selection }"), variableBindings, selectionForestFactory = SelectionForestFactory())
            .fragment.materializeSelections.single().key.arguments.fieldExpressions()

        assertEquals(mapOf("value" to "default"), arguments("echo(value: \$v)"))
        assertEquals(emptyMap<String, Any?>(), arguments("enabled(value: \$v)"))
        assertEquals(mapOf("value" to null), arguments("enabled(value: \$v)", mapOf("v" to null)))
        assertEquals(mapOf("value" to mapOf("note" to "field default")), arguments("optional(value: {note: \$v, tags: \$v})"))
        assertEquals(mapOf("value" to mapOf("note" to "field default", "tags" to listOf(null))), arguments("optional(value: {tags: [\$v]})"))
    }

    @Test
    fun `subquery variables the caller left out are rejected where a value is required`() {
        for ((selection, position) in listOf(
            "required(value: \$v)" to "argument 'value' of type String!",
            "nested(value: {values: \$v})" to "input field 'values' of type [String!]!",
            "nested(value: {values: [\$v]})" to "a list element of type String!",
            "echo @include(if: \$v)" to "@include(if:)",
            "... @skip(if: \$v) { echo }" to "@skip(if:)",
        )) {
            val failure = assertThrows<IllegalArgumentException> {
                schemas.subqueryFragmentFromDocument(Parser.parse("fragment Main on Query { $selection }"), emptyMap(), selectionForestFactory = SelectionForestFactory())
            }
            assertEquals("Subquery variable \$v was not supplied, but $position requires a value", failure.message)
        }
    }

    @Test
    fun `arguments and conditions retain each kind of explicit resolver target`() {
        val targets =
            listOf(
                ResolverTarget.FieldValueResolverTarget(owner),
                ResolverTarget.FieldCheckerTarget(owner),
                ResolverTarget.TypeCheckerTarget(schemas.loweredSchema.requireQueryTypeDef()),
            )
        for (target in targets) {
            val (_, selections) =
                schemas.materializeSelectionsFrom(
                    "fragment Input on Query { enabled(value: \$value) @include(if: \$value) }",
                    variableTarget = target,
                )
            val selection = selections.single()
            val argument = selection.key.arguments.usedVariables().single()
            val condition = selection.inclusionCondition.usedVariables().single()

            assertSame(target, argument.target)
            assertEquals(argument, condition)
            assertEquals("value", argument.variableName)
        }
    }

    @Test
    fun `literal and fully bound fragments need no owner`() {
        val (_, literal) = schemas.materializeSelectionsFrom("fragment Input on Query { echo(value: \"ERROR\") }")
        assertEquals("ERROR", literal.single().key.arguments.fieldExpressions().getValue("value"))

        val (_, bound) =
            schemas.materializeSelectionsFrom(
                "fragment Input on Query { echo(value: \$value) @include(if: \$show) }",
                variableBindings = mapOf("value" to "ERROR", "show" to true),
            )
        assertEquals("ERROR", bound.single().key.arguments.fieldExpressions().getValue("value"))
        assertEquals(InclusionCondition.Always, bound.single().inclusionCondition)
        assertTrue(bound.single().key.arguments.usedVariables().isEmpty())
    }

    @Test
    fun `missing variables stay distinct from null variable bindings and argument defaults`() {
        val source = "fragment Input on Query { echo(value: \$value) }"
        assertThrows<IllegalArgumentException> { schemas.materializeSelectionsFrom(source) }
        val (_, bound) = schemas.materializeSelectionsFrom(source, variableBindings = mapOf("value" to null))
        assertEquals(mapOf("value" to null), bound.single().key.arguments.fieldExpressions())
        val (_, defaulted) = schemas.materializeSelectionsFrom("fragment Input on Query { echo }")
        assertEquals(mapOf("value" to "default"), defaulted.single().key.arguments.fieldExpressions())
        assertThrows<IllegalArgumentException> {
            schemas.materializeSelectionsFrom("fragment Input on Query { echo @include(if: \$show) }", variableBindings = mapOf("show" to null))
        }
    }

    @Test
    fun `variable bindings accept input data not symbolic variables or argument errors`() {
        for (invalid in listOf(ArgumentResolutionError, Arguments.Variable.of(owner, "other"))) {
            assertThrows<CoercingParseValueException> {
                schemas.materializeSelectionsFrom("fragment Input on Query { echo(value: \$value) }", variableBindings = mapOf("value" to invalid))
            }
            assertThrows<CoercingParseValueException> {
                schemas.materializeSelectionsFrom(
                    "fragment Input on Query { nested(value: \$value) }",
                    variableBindings = mapOf("value" to mapOf("values" to listOf(invalid))),
                )
            }
        }
    }

    @Test
    fun `JSON literals keep bound values and require owners for unbound variables`() {
        val jsonSchemas = ViaductAndGJSchema.fromSDL("type Query { echo(value: JSON): JSON }")
        val source = "fragment Json on Query { echo(value: {bound: \$bound, free: [\$free]}) }"
        val failure = assertThrows<IllegalArgumentException> {
            jsonSchemas.materializeSelectionsFrom(source, variableBindings = mapOf("bound" to 1))
        }
        assertEquals("Unbound fragment variable \$free requires an explicit resolver target", failure.message)
        val (_, selections) = jsonSchemas.materializeSelectionsFrom(source, variableBindings = mapOf("bound" to 1), variableField = owner)
        assertEquals(
            mapOf("value" to mapOf("bound" to 1, "free" to listOf(Arguments.Variable.of(owner, "free")))),
            selections.single().key.arguments.fieldExpressions(),
        )
    }

    @Test
    fun `parsing a literal fragment does not establish an implicit owner for later fragments`() {
        val parser = GJSelectionParser(schemas.graphQLSchema, schemas.loweredSchema, emptyMap(), selectionForestFactory = SelectionForestFactory())
        parser.materializeSelectionsFrom("fragment Literal on Query { echo }")
        assertThrows<IllegalArgumentException> {
            parser.materializeSelectionsFrom("fragment Symbolic on Query { echo(value: \$value) }")
        }
    }

    @Test
    fun `provider paths require owners only for unbound variables`() {
        val source = "fragment Input on Query { alias: echo(value: \$value) }"
        assertThrows<IllegalArgumentException> { schemas.fromObjectField(source, listOf("alias")) }
        assertThrows<IllegalArgumentException> { schemas.fromQueryField(source, listOf("alias")) }
        val objectProvider = schemas.fromObjectField(source, listOf("alias"), variableField = owner)
        val queryProvider = schemas.fromQueryField(source, listOf("alias"), variableField = owner)
        for ((provider, expectedFragment) in listOf(objectProvider to ProviderFragment.OBJECT, queryProvider to ProviderFragment.QUERY)) {
            assertEquals(expectedFragment, provider.providerFragment)
            assertEquals(listOf("alias"), provider.responsePath)
            assertEquals(setOf(Arguments.Variable.of(owner, "value")), provider.keyPath.single().arguments.usedVariables())
        }
        val bound = schemas.fromObjectField(source, listOf("alias"), variableBindings = mapOf("value" to "bound"))
        assertEquals(mapOf("value" to "bound"), bound.keyPath.single().arguments.fieldExpressions())
    }
}
