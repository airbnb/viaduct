@file:Suppress("MatchingDeclarationName")

package viaduct.engine.runtime2.schema

import graphql.GraphQLContext
import graphql.execution.CoercedVariables
import graphql.execution.TypeFromAST
import graphql.language.ArrayValue
import graphql.language.EnumValue
import graphql.language.NullValue
import graphql.language.ObjectValue
import graphql.language.Value as GraphQLValue
import graphql.language.VariableReference
import graphql.schema.GraphQLEnumType
import graphql.schema.GraphQLInputObjectType
import graphql.schema.GraphQLInputType
import graphql.schema.GraphQLList
import graphql.schema.GraphQLNamedType
import graphql.schema.GraphQLNonNull
import graphql.schema.GraphQLScalarType
import graphql.schema.GraphQLTypeUtil
import graphql.schema.InputValueWithState
import java.util.Locale
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineInputData
import viaduct.engine.runtime2.model.EngineInputObjectData
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.coerceArgumentExpression
import viaduct.engine.runtime2.model.conformsToScalarInput
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.toEngineInputData
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.utils.ParsedSelections
import viaduct.graphql.utils.collectVariableDefinitions
import viaduct.utils.collections.BitVector

internal fun decodeInputValue(
    type: GraphQLInputType,
    value: InputValueWithState,
    variableValues: Map<String, BoundInputData?>,
    schema: ViaductSchema,
    variableTarget: ResolverTarget? = null,
): Any? =
    when {
        value.isLiteral ->
            decodeArgumentAst(
                type,
                value.value as GraphQLValue<*>,
                variableValues,
                schema,
                variableTarget,
            )
        value.isExternal ->
            coerceArgumentExpression(
                decodeModelInputType(type, schema),
                coerceBoundInput(type, value.value, variableValues, schema),
            )
        value.isInternal -> adaptCoercedInputValue(type, value.value, schema)
        else -> throw IllegalArgumentException("Input value is not set")
    }

internal fun decodeArgumentAst(
    type: GraphQLInputType,
    value: GraphQLValue<*>,
    variableValues: Map<String, BoundInputData?>,
    schema: ViaductSchema,
    variableTarget: ResolverTarget? = null,
): Any? {
    if (value is VariableReference) {
        return if (variableValues.containsKey(value.name)) {
            canonicalizeBoundInputValue(type, variableValues.getValue(value.name), schema)
        } else {
            requireNotNull(variableTarget) {
                "Unbound fragment variable \$${value.name} requires an explicit resolver target"
            }
            Arguments.Variable.of(variableTarget, value.name)
        }
    }
    if (value is NullValue) return null

    return when (type) {
        is GraphQLNonNull ->
            decodeArgumentAst(
                type.wrappedType as GraphQLInputType,
                value,
                variableValues,
                schema,
                variableTarget,
            )
        is GraphQLList -> {
            val values = if (value is ArrayValue) value.values else listOf(value)
            coerceArgumentExpression(
                decodeModelInputType(type, schema),
                values.map {
                    decodeArgumentAst(
                        type.wrappedType as GraphQLInputType,
                        it,
                        variableValues,
                        schema,
                        variableTarget,
                    )
                },
            )
        }
        is GraphQLScalarType ->
            coerceArgumentExpression(
                decodeModelInputType(type, schema),
                decodeScalarLiteral(type, value, variableValues),
            )
        is GraphQLEnumType ->
            coerceArgumentExpression(
                decodeModelInputType(type, schema),
                (value as EnumValue).name,
            )
        is GraphQLInputObjectType ->
            decodeObjectLiteral(type, value as ObjectValue, variableValues, schema, variableTarget)
        else -> error("Unexpected input type: $type")
    }
}

private fun decodeScalarLiteral(
    type: GraphQLScalarType,
    value: GraphQLValue<*>,
    variableValues: Map<String, BoundInputData?>,
): Any =
    requireNotNull(
        type.coercing.parseLiteral(
            value,
            CoercedVariables.of(variableValues),
            GraphQLContext.getDefault(),
            Locale.getDefault(),
        ),
    )

private inline fun decodeInputObjectFields(
    type: GraphQLInputObjectType,
    isFieldSupplied: (String) -> Boolean,
    decodeSupplied: (GraphQLInputType, String) -> Any?,
    variableValues: Map<String, BoundInputData?>,
    schema: ViaductSchema,
): Any {
    val fields =
        buildMap<String, Any?> {
            type.fieldDefinitions.forEach { field ->
                when {
                    isFieldSupplied(field.name) ->
                        put(field.name, decodeSupplied(field.type, field.name))
                    field.hasSetDefaultValue() ->
                        put(
                            field.name,
                            decodeInputValue(
                                field.type,
                                field.inputFieldDefaultValue,
                                variableValues,
                                schema,
                            ),
                        )
                }
            }
        }
    return requireNotNull(
        coerceArgumentExpression(
            ViaductSchema.TypeExpr(
                schema.requireType(type.name) as ViaductSchema.Input,
            ),
            fields,
        ),
    )
}

private fun decodeObjectLiteral(
    type: GraphQLInputObjectType,
    value: ObjectValue,
    variableValues: Map<String, BoundInputData?>,
    schema: ViaductSchema,
    variableTarget: ResolverTarget?,
): Any {
    val suppliedFields = value.objectFields.associateBy { it.name }
    return decodeInputObjectFields(
        type = type,
        isFieldSupplied = suppliedFields::containsKey,
        decodeSupplied = { fieldType, fieldName ->
            decodeArgumentAst(
                fieldType,
                suppliedFields.getValue(fieldName).value,
                variableValues,
                schema,
                variableTarget,
            )
        },
        variableValues = variableValues,
        schema = schema,
    )
}

/** Coerces supplied input forms; engine representation conversion may still be required. */
private fun coerceBoundInput(
    type: GraphQLInputType,
    value: BoundInputData?,
    variableValues: Map<String, BoundInputData?>,
    schema: ViaductSchema,
): BoundInputData? {
    if (value == null) return null

    return when (type) {
        is GraphQLNonNull ->
            coerceBoundInput(type.wrappedType as GraphQLInputType, value, variableValues, schema)
        is GraphQLList -> {
            val values = if (value is Iterable<*>) value.toList() else listOf(value)
            values.map {
                coerceBoundInput(
                    type.wrappedType as GraphQLInputType,
                    it,
                    variableValues,
                    schema,
                )
            }
        }
        is GraphQLScalarType -> coerceScalarInput(type, value)
        is GraphQLEnumType -> value as String
        is GraphQLInputObjectType -> coerceObjectInput(type, value, variableValues, schema)
        else -> error("Unexpected input type: $type")
    }
}

/** Converts a bound value to canonical [EngineInputData] for [type], applying input coercion where needed. */
internal fun canonicalizeBoundInputValue(
    type: GraphQLInputType,
    value: BoundInputData?,
    schema: ViaductSchema,
): EngineInputData? =
    coerceArgumentExpression(
        decodeModelInputType(type, schema),
        coerceBoundInput(type, value, emptyMap(), schema),
    )

/** Infers the type used to canonicalize each provider variable before its arguments are grounded. */
internal fun ViaductAndGJSchema.inferVariableTypes(selections: List<ParsedSelections>): Map<String, GraphQLInputType> {
    val types = selections.map { parsed ->
        parsed.selections.collectVariableDefinitions(graphQLSchema, parsed.typeName, parsed.fragmentMap)
            .associate { it.name to TypeFromAST.getTypeFromAST(graphQLSchema, it.type) as GraphQLInputType }
    }
    return types.flatMap { it.entries }.groupBy({ it.key }, { it.value })
        .mapNotNull { (name, candidates) ->
            var type = candidates.first()
            for (candidate in candidates.drop(1)) {
                type = combineProviderInputTypes(type, candidate) ?: return@mapNotNull null
            }
            name to type
        }.toMap()
}

private fun combineProviderInputTypes(
    left: GraphQLInputType,
    right: GraphQLInputType,
): GraphQLInputType? {
    val leftType = GraphQLTypeUtil.unwrapNonNull(left) as GraphQLInputType
    val rightType = GraphQLTypeUtil.unwrapNonNull(right) as GraphQLInputType
    val combined = when {
        leftType is GraphQLList && rightType is GraphQLList ->
            GraphQLList.list(
                combineProviderInputTypes(leftType.wrappedType as GraphQLInputType, rightType.wrappedType as GraphQLInputType)
                    ?: return null,
            )
        leftType == rightType -> leftType
        else -> return null
    }
    // A stricter use may be skipped. Grounding checks nullability for each active argument.
    return if (left is GraphQLNonNull && right is GraphQLNonNull) {
        GraphQLNonNull.nonNull(combined)
    } else {
        combined
    }
}

/** Canonicalizes function-provider values like bound `ctx.query` variables, using types from [inferVariableTypes]. */
internal fun ViaductAndGJSchema.canonicalizeProvidedVariables(
    values: Map<String, BoundInputData?>,
    types: Map<String, GraphQLInputType>,
): Map<String, EngineInputData?> =
    values.mapValues { (name, value) ->
        val type = types[name]
        if (value == null || type == null) value else canonicalizeBoundInputValue(type, value, loweredSchema)
    }

private fun coerceScalarInput(
    type: GraphQLScalarType,
    value: BoundInputData,
): BoundInputData =
    when {
        // Viaduct's fixed scalar set admits canonical JVM values as well as external bindings.
        value.conformsToScalarInput(type.name) -> value
        else -> requireNotNull(type.coercing.parseValue(value, GraphQLContext.getDefault(), Locale.getDefault()))
    }

internal fun adaptCoercedInputValue(
    type: GraphQLInputType,
    value: Any?,
    schema: ViaductSchema,
): EngineInputData? = toEngineInputData(decodeModelInputType(type, schema), value)

private fun decodeModelInputType(
    type: GraphQLInputType,
    schema: ViaductSchema,
): ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef> {
    val listNullabilities = mutableListOf<Boolean>()
    var current: graphql.schema.GraphQLType = type
    var nullable = true
    while (true) {
        when (current) {
            is GraphQLNonNull -> {
                nullable = false
                current = current.wrappedType
            }
            is GraphQLList -> {
                listNullabilities += nullable
                nullable = true
                current = current.wrappedType
            }
            is GraphQLNamedType -> {
                val wrappers = BitVector(listNullabilities.size)
                listNullabilities.forEachIndexed { index, wrapperNullable ->
                    if (wrapperNullable) wrappers.set(index)
                }
                return ViaductSchema.TypeExpr(
                    schema.requireType(current.name) as ViaductSchema.InputTypeDef,
                    nullable,
                    wrappers,
                )
            }
            else -> error("Unexpected input type: $current")
        }
    }
}

private fun coerceObjectInput(
    type: GraphQLInputObjectType,
    value: BoundInputData,
    variableValues: Map<String, BoundInputData?>,
    schema: ViaductSchema,
): EngineInputObjectData {
    val valueMap = value as Map<*, *>
    val unknownFields = valueMap.keys - type.fieldDefinitions.map { it.name }.toSet()
    require(unknownFields.isEmpty()) { "Unknown fields for input ${type.name}: $unknownFields" }
    val decoded =
        decodeInputObjectFields(
            type = type,
            isFieldSupplied = valueMap::containsKey,
            decodeSupplied = { fieldType, fieldName ->
                coerceArgumentExpression(
                    decodeModelInputType(fieldType, schema),
                    coerceBoundInput(fieldType, valueMap[fieldName], variableValues, schema),
                )
            },
            variableValues = variableValues,
            schema = schema,
        )
    require(decoded is Map<*, *>)
    @Suppress("UNCHECKED_CAST")
    return decoded as EngineInputObjectData
}
