package viaduct.graphql.schema.graphqljava

import graphql.Scalars.GraphQLString
import graphql.language.ArrayValue
import graphql.language.BooleanValue
import graphql.language.EnumValue
import graphql.language.FloatValue
import graphql.language.IntValue
import graphql.language.NullValue
import graphql.language.ObjectField
import graphql.language.ObjectValue
import graphql.language.ScalarValue
import graphql.language.StringValue
import graphql.language.Value
import graphql.schema.GraphQLArgument
import graphql.schema.GraphQLFieldDefinition
import graphql.schema.GraphQLInputObjectField
import graphql.schema.GraphQLInputType
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLSchema
import graphql.schema.InputValueWithState
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.validation.InvalidSchemaException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import viaduct.graphql.Scalars
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.schema.graphqljava.extensions.fromGraphQLSchema

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class ValueConverterTest {
    companion object {
        private val schema = """
            type Query { empty: String }

            # Custom scalars
            scalar Long
            scalar Short
            scalar Date
            scalar DateTime
            scalar Time

            enum EnumA { A B }

            input Input {
              f1: Long
              f2: [Short]
            }

            # Preserve builtin scalars (ID, Float)
            type Keep {
              id: ID
              float: Float
            }

            input SubjectConstants {
              boolean: Boolean = true
              float: Float! = 3.14159
              int: Int = 2
              long: Long = 3
              short: Short = 4
              string: String = "hello"
              rstring: String! = "world"
              longList: [[Long]] = [[1, 2, 3]]
              in: Input = { f1: 1, f2: [2, 3] }
              enumA: EnumA = A
              explicitNull: String = null
            }

            type SubjectConstantsArgs {
              field(
                boolean: Boolean = true,
                float: Float! = 1,
                int: Int = 2,
                long: Long = 3,
                short: Short = 4,
                string: String = "hello",
                rstring: String! = "world",
                longList: [[Long]] = [[1, 2, 3]],
                in: Input = { f1: 1, f2: [2, 3] },
                enumA: EnumA = A
              ): String
            }
        """.trimIndent()

        private val NULL_STANDIN = Any()

        /** Extension to get the path key for a field or field arg. */
        private val ViaductSchema.HasDefaultValue.key: String
            get() = when (this) {
                is ViaductSchema.Field -> "${containingDef.name}.$name"
                is ViaductSchema.FieldArg -> "${containingDef.containingDef.name}.${containingDef.name}.$name"
                else -> error("Unexpected type: $this")
            }

        /** Get all fields and field args from Subject* types. */
        private fun ViaductSchema.cases(allElements: Boolean = false): List<ViaductSchema.HasDefaultValue> =
            types.values.filter { it.name.startsWith("Subject") }.flatMap { typeDef ->
                typeDef as ViaductSchema.Record
                typeDef.fields.mapNotNull { field ->
                    if (!allElements && !field.hasEffectiveDefault) return@mapNotNull null
                    field
                } + typeDef.fields.flatMap { field ->
                    field.args.mapNotNull { arg ->
                        if (!allElements && !arg.hasEffectiveDefault) return@mapNotNull null
                        arg
                    }
                }
            }

        /** Helper for comparing Value objects (which use reference equality). */
        private fun assertValueEquals(
            a: Value<*>?,
            b: Value<*>?
        ) {
            when (a) {
                null -> assertNull(b)
                is NullValue, is ScalarValue<*>, is EnumValue -> assert(a.isEqualTo(b))
                is ArrayValue -> {
                    assert(b is ArrayValue)
                    b as ArrayValue
                    assertEquals(a.values.size, b.values.size)
                    a.values.zip(b.values).forEach { (av, bv) -> assert(av == bv) }
                }
                is ObjectValue -> {
                    assert(b is ObjectValue)
                    b as ObjectValue
                    val aMap = a.objectFields.associateBy({ it.name }, { it.value })
                    val bMap = b.objectFields.associateBy({ it.name }, { it.value })
                    assertEquals(aMap.keys, bMap.keys)
                    aMap.forEach { (k, v) -> assert(v == bMap[k]) }
                }
                else -> fail("Unexpected value: $a")
            }
        }
    }

    private lateinit var viaductSchema: ViaductSchema
    private lateinit var defaultValues: Map<String, Any?>
    private lateinit var effectiveDefaultValues: Map<String, Any?>

    @BeforeAll
    fun setup() {
        val registry = readTypes(schema)
        val graphQLSchema = SchemaGenerator().makeExecutableSchema(
            registry,
            RuntimeWiring.newRuntimeWiring().apply { Scalars.viaductStandardScalars.forEach { scalar(it) } }.build(),
        )
        viaductSchema = ViaductSchema.fromGraphQLSchema(graphQLSchema)

        defaultValues = mapOf(
            "SubjectConstants.boolean" to BooleanValue.of(true),
            "SubjectConstants.float" to FloatValue.of(3.14159),
            "SubjectConstants.int" to IntValue.of(2),
            "SubjectConstants.long" to IntValue.of(3),
            "SubjectConstants.short" to IntValue.of(4),
            "SubjectConstants.string" to StringValue.of("hello"),
            "SubjectConstants.rstring" to StringValue.of("world"),
            "SubjectConstants.longList" to ArrayValue(listOf(ArrayValue(listOf(IntValue.of(1), IntValue.of(2), IntValue.of(3))))),
            "SubjectConstants.in" to ObjectValue(
                listOf(
                    ObjectField("f1", IntValue.of(1)),
                    ObjectField("f2", ArrayValue(listOf(IntValue.of(2), IntValue.of(3))))
                )
            ),
            "SubjectConstants.enumA" to EnumValue("A"),
            "SubjectConstants.explicitNull" to NullValue.of(),
            "SubjectConstantsArgs.field.enumA" to EnumValue("A"),
            "SubjectConstantsArgs.field.boolean" to BooleanValue.of(true),
            "SubjectConstantsArgs.field.float" to FloatValue.of(1.0),
            "SubjectConstantsArgs.field.int" to FloatValue.of(2.0),
            "SubjectConstantsArgs.field.long" to IntValue.of(3),
            "SubjectConstantsArgs.field.short" to IntValue.of(4),
            "SubjectConstantsArgs.field.string" to StringValue.of("hello"),
            "SubjectConstantsArgs.field.rstring" to StringValue.of("world"),
            "SubjectConstantsArgs.field.longList" to ArrayValue(listOf(ArrayValue(listOf(IntValue.of(1), IntValue.of(2), IntValue.of(3))))),
            "SubjectConstantsArgs.field.in" to ObjectValue(
                listOf(
                    ObjectField("f1", IntValue.of(1)),
                    ObjectField("f2", ArrayValue(listOf(IntValue.of(2), IntValue.of(3))))
                )
            )
        )

        // Compute effective defaults: add null for nullable fields without explicit default
        effectiveDefaultValues = defaultValues + viaductSchema.cases()
            .filter { !defaultValues.containsKey(it.key) && it.type.isNullable }
            .associate { it.key to null }
    }

    /**
     * Transform Value objects into comparable forms since graphql-java Value.equals()
     * uses reference equality, not value equality.
     * Also handles ViaductSchema.Literal types which are now returned from defaultValue.
     */
    private fun xform(value: Any?): Any? {
        // Handle ViaductSchema.Literal types (returned from defaultValue, effectiveDefaultValue)
        return when (value) {
            null -> value
            is ViaductSchema.NullLiteral -> NULL_STANDIN
            is ViaductSchema.TrueLiteral -> true
            is ViaductSchema.FalseLiteral -> false
            is ViaductSchema.IntLiteral -> value.value.toDouble()
            is ViaductSchema.FloatLiteral -> value.value.toDouble()
            is ViaductSchema.StringLiteral -> "StringValue{${value.value}}"
            is ViaductSchema.EnumLit -> "EnumValue{${value.value}}"
            is ViaductSchema.ListLiteral -> value.map { xform(it) }
            is ViaductSchema.ObjectLiteral -> value.entries.associate { it.key to xform(it.value) }
            // Handle graphql.language.Value types (from test inputs)
            is ArrayValue -> value.values.map { xform(it) }
            is BooleanValue -> value.isValue
            is EnumValue -> "EnumValue{${value.name}}"
            is FloatValue -> value.value.toDouble()
            is IntValue -> value.value.toDouble()
            is NullValue -> NULL_STANDIN
            is ObjectValue -> value.objectFields.associate { it.name to xform(it.value) }
            is StringValue -> "StringValue{${value.value}}"
            is Value<*> -> throw IllegalArgumentException("Unknown graphql.language.Value type: ${value::class.java}")
            else -> value
        }
    }

    private fun assertValuesEqual(
        expected: Any?,
        actual: Any?
    ) {
        assertEquals(xform(expected), xform(actual))
    }

    private fun typeOf(key: String): GraphQLInputType =
        when (val definition = viaductSchema.cases(allElements = true).find { it.key == key }!!) {
            is ViaductSchema.Field -> (definition.gjDef as GraphQLInputObjectField).type
            is ViaductSchema.FieldArg -> (definition.gjDef as GraphQLArgument).type
            else -> error("Unexpected default: $key")
        }

    private fun expr(name: String): GraphQLInputType = viaductSchema.types[name]!!.gjDef as GraphQLInputType

    @TestFactory
    fun `test default and effective-default functions`(): List<DynamicTest> =
        viaductSchema.cases(allElements = true).map { case ->
            DynamicTest.dynamicTest(case.key) {
                if (defaultValues.containsKey(case.key)) {
                    assert(case.hasDefault)
                    assertValuesEqual(defaultValues[case.key], case.defaultValue)
                } else {
                    assert(!case.hasDefault)
                    assertThrows(NoSuchElementException::class.java) { case.defaultValue }
                }
                if (effectiveDefaultValues.containsKey(case.key)) {
                    assert(case.hasEffectiveDefault)
                    assertValuesEqual(effectiveDefaultValues[case.key], case.effectiveDefaultValue)
                } else {
                    assert(!case.hasEffectiveDefault)
                    assertThrows(NoSuchElementException::class.java) { case.effectiveDefaultValue }
                }
            }
        }

    @TestFactory
    fun `convert literal values`(): List<DynamicTest> {
        val inputs = mapOf(
            "SubjectConstants.boolean" to BooleanValue.of(true),
            "SubjectConstants.float" to FloatValue.of(3.14159),
            "SubjectConstants.int" to IntValue.of(2),
            "SubjectConstants.long" to IntValue.of(3),
            "SubjectConstants.short" to IntValue.of(4),
            "SubjectConstants.string" to StringValue.of("hello"),
            "SubjectConstants.rstring" to StringValue.of("world"),
            "SubjectConstants.longList" to ArrayValue(listOf(ArrayValue((1..3).map(IntValue::of)))),
            "SubjectConstants.in" to ObjectValue(
                listOf(
                    ObjectField("f1", IntValue.of(1)),
                    ObjectField("f2", ArrayValue(listOf(IntValue.of(2), IntValue.of(3))))
                )
            ),
            "SubjectConstants.enumA" to EnumValue.of("A")
        )
        return inputs.map { (coord, literal) ->
            DynamicTest.dynamicTest(coord) {
                val type = typeOf(coord)
                val converted = ValueConverter.convert(type, InputValueWithState.newLiteralValue(literal))
                assertValuesEqual(defaultValues[coord], converted)
            }
        }
    }

    @TestFactory
    fun `convert external values`(): List<DynamicTest> {
        val inputs = mapOf(
            "SubjectConstants.boolean" to true,
            "SubjectConstants.float" to 3.14159,
            "SubjectConstants.int" to 2,
            "SubjectConstants.long" to 3,
            "SubjectConstants.short" to 4,
            "SubjectConstants.string" to "hello",
            "SubjectConstants.rstring" to "world",
            "SubjectConstants.longList" to listOf(listOf(1L, 2L, 3L)),
            "SubjectConstants.in" to mapOf("f1" to 1L, "f2" to listOf(2.toShort(), 3.toShort())),
            "SubjectConstants.enumA" to "A",
            "SubjectConstants.explicitNull" to null,
        )
        return inputs.map { (coord, external) ->
            DynamicTest.dynamicTest(coord) {
                val type = typeOf(coord)
                val converted = ValueConverter.convert(type, InputValueWithState.newExternalValue(external))
                assertValuesEqual(defaultValues[coord], converted)
            }
        }
    }

    @Test
    fun `convert external scalar values using registered coercers`() {
        fun assertConverts(
            typeName: String,
            value: Any?,
            expected: Value<*>
        ) {
            val type = expr(typeName)
            assertValueEquals(expected, ValueConverter.convert(type, InputValueWithState.newExternalValue(value))!!.toGraphQLJavaValue())
        }

        assertConverts("String", null, NullValue.of())
        assertConverts("String", "a", StringValue("a"))
        assertConverts("Boolean", true, BooleanValue(true))
        LocalDate.MAX.let { date ->
            assertConverts("Date", date, StringValue(date.toString()))
        }
        assertConverts("Date", "2026-11-19", StringValue("2026-11-19"))
        Instant.parse("2026-11-19T12:34:56.123456789Z").let { instant ->
            assertConverts("DateTime", instant, StringValue(instant.toString()))
        }
        assertConverts("DateTime", "2026-11-19T14:34:56.123456789+02:00", StringValue("2026-11-19T14:34:56.123456789+02:00"))
        assertConverts("Float", 3.14, FloatValue.of(3.14))
        assertConverts("Int", 42, IntValue.of(42))
        assertConverts("Long", 42L, IntValue.of(42))
        assertConverts("Short", 42.toShort(), IntValue.of(42))
        assertConverts("ID", "a", StringValue.of("a"))
        OffsetTime.MAX.let { time ->
            assertConverts("Time", time, StringValue(time.toString()))
        }
        assertConverts("Time", "10:15:30.123456789-05:30", StringValue("10:15:30.123456789-05:30"))
    }

    @Test
    fun `GraphQL Java validates programmatic temporal defaults`() {
        for (typeName in listOf("Date", "DateTime", "Time")) {
            for (value in listOf("invalid", 123)) {
                val query = GraphQLObjectType.newObject().name("Query")
                    .field(
                        GraphQLFieldDefinition.newFieldDefinition().name("echo").type(GraphQLString)
                            .argument(GraphQLArgument.newArgument().name("value").type(expr(typeName)).defaultValueProgrammatic(value)),
                    ).build()
                assertThrows(InvalidSchemaException::class.java) {
                    GraphQLSchema.newSchema().query(query).build()
                }
            }
        }
    }

    @Test
    fun `convert distinguishes unset null literal external and internal defaults`() {
        val type = expr("String")
        assertNull(ValueConverter.convert(type, InputValueWithState.NOT_SET))
        assertEquals(ViaductSchema.NULL, ValueConverter.convert(type, InputValueWithState.newExternalValue(null)))
        assertEquals(ViaductSchema.NULL, ValueConverter.convert(type, InputValueWithState.newInternalValue(null)))
        for (value in listOf(
            InputValueWithState.newLiteralValue(StringValue("hello")),
            InputValueWithState.newExternalValue("hello"),
            InputValueWithState.newInternalValue("hello"),
        )) {
            assertEquals(ViaductSchema.StringLiteral.of("hello"), ValueConverter.convert(type, value))
        }
    }
}
