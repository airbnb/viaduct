package viaduct.graphql.schema.graphqljava

import graphql.GraphQLContext
import graphql.execution.ValuesResolver
import graphql.language.ArrayValue
import graphql.language.BooleanValue
import graphql.language.EnumValue
import graphql.language.FloatValue
import graphql.language.IntValue
import graphql.language.NullValue
import graphql.language.ObjectField
import graphql.language.ObjectValue
import graphql.language.StringValue
import graphql.language.Value
import graphql.schema.GraphQLInputType
import graphql.schema.InputValueWithState
import java.util.Locale
import viaduct.graphql.schema.ViaductSchema

// =========================================================================
// Conversion functions between graphql.language.Value and ViaductSchema.Literal
// =========================================================================

/**
 * Converts a graphql-java [Value] to a [ViaductSchema.Literal].
 */
fun Value<*>.toViaductValue(): ViaductSchema.Literal =
    when (this) {
        is NullValue -> ViaductSchema.NULL
        is BooleanValue -> if (isValue) ViaductSchema.TRUE else ViaductSchema.FALSE
        is StringValue -> ViaductSchema.StringLiteral.of(value)
        is IntValue -> ViaductSchema.IntLiteral.of(value.toString())
        is FloatValue -> ViaductSchema.FloatLiteral.of(value.toString())
        is EnumValue -> ViaductSchema.EnumLit.of(name)
        is ArrayValue -> ViaductSchema.ListLiteral.of(values.map { it.toViaductValue() })
        is ObjectValue -> ViaductSchema.ObjectLiteral.of(
            objectFields.associate { it.name to it.value.toViaductValue() }
        )
        else -> throw IllegalArgumentException("Unknown Value type: ${this::class.java}")
    }

/**
 * Converts a [ViaductSchema.Literal] to a graphql-java [Value].
 */
fun ViaductSchema.Literal.toGraphQLJavaValue(): Value<*> =
    when (this) {
        is ViaductSchema.NullLiteral -> NullValue.of()
        is ViaductSchema.TrueLiteral -> BooleanValue.newBooleanValue(true).build()
        is ViaductSchema.FalseLiteral -> BooleanValue.newBooleanValue(false).build()
        is ViaductSchema.StringLiteral -> StringValue.newStringValue(value).build()
        is ViaductSchema.IntLiteral -> IntValue.newIntValue(value).build()
        is ViaductSchema.FloatLiteral -> FloatValue.newFloatValue(value).build()
        is ViaductSchema.EnumLit -> EnumValue.newEnumValue(value).build()
        is ViaductSchema.ListLiteral -> ArrayValue.newArrayValue()
            .values(map { it.toGraphQLJavaValue() })
            .build()
        is ViaductSchema.ObjectLiteral -> ObjectValue.newObjectValue()
            .objectFields(entries.map { ObjectField(it.key, it.value.toGraphQLJavaValue()) })
            .build()
    }

// =========================================================================
// ValueConverter - converts InputValueWithState to ViaductSchema.Literal
// =========================================================================

/**
 * Converts graphql-java [InputValueWithState] and [Value] objects found in schema definitions
 * (default values, applied-directive arguments) into [ViaductSchema.Literal] representations.
 */
internal object ValueConverter {
    /**
     * Convert an [InputValueWithState] to a [ViaductSchema.Literal].
     * Uses the registered GraphQL coercers for programmatic defaults and directive arguments.
     *
     * Returns null for unset values (indicating no default), or a [ViaductSchema.Literal] for set values.
     */
    fun convert(
        type: GraphQLInputType,
        valueWithState: InputValueWithState,
    ): ViaductSchema.Literal? =
        if (valueWithState.isNotSet) {
            null
        } else {
            ValuesResolver.valueToLiteral(
                valueWithState,
                type,
                GraphQLContext.getDefault(),
                Locale.getDefault(),
            ).toViaductValue()
        }

    /**
     * Convert a literal graphql-java [Value] to a [ViaductSchema.Literal].
     */
    fun convert(
        @Suppress("UNUSED_PARAMETER") type: ViaductSchema.TypeExpr<*>,
        value: Value<*>
    ): ViaductSchema.Literal = value.toViaductValue()

    /**
     * Returns the expected Java class for a converted value of the given type.
     * Used by [GJSchemaCheck] to validate that conversions produce expected types.
     *
     * Returns ViaductSchema.Literal classes rather than graphql.language.Value classes.
     */
    fun javaClassFor(type: ViaductSchema.TypeExpr<*>): Class<*> =
        when {
            type.isList -> ViaductSchema.ListLiteral::class.java
            type.baseTypeDef is ViaductSchema.Enum -> ViaductSchema.EnumLit::class.java
            type.baseTypeDef is ViaductSchema.Input -> ViaductSchema.ObjectLiteral::class.java
            type.baseTypeDef is ViaductSchema.Scalar -> scalarValueClass(type.baseTypeDef.name)
            else -> throw IllegalArgumentException("Bad type for default (${type.baseTypeDef}).")
        }

    /**
     * Returns the expected ViaductSchema.Literal subclass for a scalar type name.
     *
     * For built-in GraphQL scalars, returns the specific value class.
     * For custom scalars, returns [ViaductSchema.Literal] as the base class since custom
     * scalars can use any GraphQL literal syntax in SDL - not just scalar
     * literals (Int, Float, String, Boolean) but also Object literals
     * (for JSON-like scalars), Array literals, and Enum literals.
     */
    private fun scalarValueClass(scalarName: String): Class<out ViaductSchema.Literal> =
        when (scalarName) {
            // Built-in GraphQL scalars have specific value types
            "Boolean" -> ViaductSchema.BooleanLiteral::class.java
            "Float" -> ViaductSchema.FloatLiteral::class.java
            "Int" -> ViaductSchema.IntLiteral::class.java
            "ID", "String" -> ViaductSchema.StringLiteral::class.java
            // Custom scalars can use any GraphQL literal syntax
            else -> ViaductSchema.Literal::class.java
        }
}
