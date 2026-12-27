package viaduct.engine.runtime2.execution

import graphql.GraphQLContext
import graphql.execution.ValuesResolver
import graphql.language.Argument
import graphql.language.AstPrinter
import graphql.language.BooleanValue
import graphql.language.Directive
import graphql.language.Field
import graphql.language.InlineFragment
import graphql.language.SelectionSet
import graphql.language.TypeName
import graphql.schema.InputValueWithState
import java.util.Locale
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.runtime.select.EngineSelectionSetImpl
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.Selection
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.objectKey
import viaduct.engine.runtime2.schema.lowering.LOWERED_TYPENAME_FIELD
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.utils.ParsedSelections

/**
 * Exposes runtime2 output demand through the Engine API selection-set surface.
 *
 * [SelectionForest] is already a flattened semantic representation: it retains concrete
 * [Selection.possibleTypes] but not the inline-fragment nesting that produced those types. This
 * adapter therefore renders a canonical GraphQL-Java form with one inline fragment per applicable
 * concrete object type and lets the existing Engine API implementation provide its convenience
 * operations.
 *
 * This conversion preserves field coordinates, concrete applicability, nested demand, resolved
 * arguments, and statically excluded result keys. It cannot recover source aliases, named
 * fragments, or directive spelling.
 */
internal fun SelectionForest.toEngineSelectionSet(
    type: ViaductSchema.CompositeTypeDef,
    schema: EngineSchema,
): EngineSelectionSet = toConcreteSelectionSet(schema).toEngineSelectionSet(type, schema)

internal fun SelectionForest.toNodeSelectionSet(
    type: ViaductSchema.CompositeTypeDef,
    schema: EngineSchema,
): NodeDemandSelections {
    val demand = toConcreteSelectionSet(schema)
    return NodeDemandSelections(demand.toEngineSelectionSet(type, schema), demand)
}

private fun SelectionSet.toEngineSelectionSet(
    type: ViaductSchema.CompositeTypeDef,
    schema: EngineSchema,
): EngineSelectionSet {
    require(schema.schema.getType(type.name) != null) {
        "Runtime2 selection type ${type.name} is absent from the Engine schema"
    }
    return EngineSelectionSetImpl.create(
        parsedSelections =
            ParsedSelections(
                typeName = type.name,
                selections = this,
                fragmentMap = emptyMap(),
            ),
        schema = schema,
        variables = emptyMap(),
    )
}

/** Pairs these selections with the self-contained AST and variable bindings they were built from. */
@Deprecated("Airbnb use only")
fun EngineSelectionSet.withNodeDemand(
    demand: SelectionSet,
    variableBindings: Map<String, Any?>,
): NodeDemandSelections = NodeDemandSelections(this, demand, variableBindings.toMap())

/** Selections of one selective node lookup, equal when their demand and variable bindings are. */
class NodeDemandSelections internal constructor(
    selections: EngineSelectionSet,
    demand: SelectionSet,
    variableBindings: Map<String, Any?> = emptyMap(),
) : EngineSelectionSet by selections {
    private val key = Key(selections.schema, selections.type, AstPrinter.printAstCompact(demand), variableBindings)

    override fun equals(other: Any?): Boolean = other is NodeDemandSelections && key == other.key

    override fun hashCode(): Int = key.hashCode()

    private data class Key(
        val schema: EngineSchema,
        val type: String,
        val selections: String,
        val variableBindings: Map<String, Any?>,
    )
}

private fun SelectionForest.toConcreteSelectionSet(schema: EngineSchema): SelectionSet {
    val fieldsByConcreteType = linkedMapOf<String, MutableList<Field>>()
    forEach { selection ->
        selection.possibleTypes
            .sortedBy(ViaductSchema.Object::name)
            .forEach { concreteType ->
                fieldsByConcreteType
                    .getOrPut(concreteType.name, ::mutableListOf)
                    .add(selection.toField(concreteType, schema))
            }
    }

    val fragments =
        fieldsByConcreteType
            .toSortedMap()
            .map { (typeName, fields) ->
                InlineFragment.newInlineFragment()
                    .typeCondition(TypeName(typeName))
                    .selectionSet(
                        SelectionSet(
                            fields.sortedWith(compareBy<Field> { it.name }.thenBy(AstPrinter::printAstCompact)),
                        ),
                    ).build()
            }
    return SelectionSet(fragments)
}

private fun Selection.toField(
    concreteType: ViaductSchema.Object,
    schema: EngineSchema,
): Field {
    val loweredFieldName = key.field.name
    val concreteField = objectKey(concreteType).field
    val sourceObject = requireNotNull(schema.schema.getObjectType(concreteType.name))
    val sourceField = sourceObject.getFieldDefinition(concreteField.name)
    val fieldName =
        if (loweredFieldName == LOWERED_TYPENAME_FIELD) {
            "__typename"
        } else {
            requireNotNull(sourceField) {
                "Runtime2 field ${concreteType.name}.$loweredFieldName is absent from the Engine schema"
            }.name
        }
    val arguments =
        key.arguments as? Arguments.Resolved
            ?: throw IllegalArgumentException(
                "EngineSelectionSet demand requires resolved arguments for " +
                    "${key.field.containingDef.name}.$loweredFieldName",
            )
    val field = Field.newField(fieldName)
    if (inclusionCondition === InclusionCondition.Never) {
        field.directive(
            Directive.newDirective()
                .name("skip")
                .argument(
                    Argument.newArgument()
                        .name("if")
                        .value(BooleanValue.newBooleanValue(true).build())
                        .build(),
                ).build(),
        )
    }
    if (fieldName == "__typename") {
        require(arguments.fieldValues.isEmpty()) {
            "Lowered __typename demand must be argumentless"
        }
        return field.build()
    }
    requireNotNull(sourceField)
    field.arguments(
        arguments.fieldValues
            .toSortedMap()
            .map { (name, value) ->
                val sourceArgument =
                    sourceField.getArgument(name)
                        ?: throw IllegalArgumentException(
                            "Runtime2 argument ${concreteType.name}.$fieldName($name:) " +
                                "is absent from the Engine schema",
                        )
                Argument.newArgument()
                    .name(name)
                    .value(
                        ValuesResolver.valueToLiteral(
                            InputValueWithState.newInternalValue(value),
                            sourceArgument.type,
                            GraphQLContext.getDefault(),
                            Locale.getDefault(),
                        ),
                    ).build()
            },
    )
    val children = subselections.toConcreteSelectionSet(schema)
    if (children.selections.isNotEmpty()) {
        field.selectionSet(children)
    }
    return field.build()
}
