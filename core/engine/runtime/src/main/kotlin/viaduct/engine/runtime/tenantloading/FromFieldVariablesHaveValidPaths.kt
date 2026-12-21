package viaduct.engine.runtime.tenantloading

import graphql.schema.GraphQLEnumType
import graphql.schema.GraphQLNonNull
import graphql.schema.GraphQLScalarType
import graphql.schema.GraphQLTypeUtil
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.RequiredSelectionSet
import viaduct.engine.api.gj
import viaduct.engine.runtime.select.EngineSelectionSetFactoryImpl
import viaduct.engine.runtime.select.coord
import viaduct.engine.runtime.select.relation
import viaduct.engine.runtime.validation.Validator
import viaduct.graphql.utils.GraphQLTypeRelation
import viaduct.graphql.utils.VariableUsageInfo
import viaduct.graphql.utils.collectAllVariableUsages

class FromFieldVariablesHaveValidPaths(
    private val schema: EngineSchema
) : Validator<RequiredSelectionsValidationCtx> {
    private val engineSelectionSetFactory = EngineSelectionSetFactoryImpl(schema)

    @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
    override fun validate(ctx: RequiredSelectionsValidationCtx) {
        val allSets = if (ctx.fieldName != null) {
            ctx.requiredSelectionSetRegistry.getRequiredSelectionSetsForField(ctx.typeName, ctx.fieldName)
        } else {
            ctx.requiredSelectionSetRegistry.getRequiredSelectionSetsForType(ctx.typeName)
        }
        val coord = ctx.typeName to ctx.fieldName
        allSets.forEach { validateScope(coord, it) }
    }

    // Engines resolve each from-field variable from the selections it carries, so a set's variables are scoped to that set.
    private fun validateScope(
        coord: TypeOrFieldCoordinate,
        rss: RequiredSelectionSet
    ) {
        val variableResolversByName = rss.variablesResolvers
            .mapNotNull { it.asFromFieldVariablesResolver() }
            .associateBy { it.name }
        if (variableResolversByName.isEmpty()) return

        val usagesByName = try {
            rss.selections.selections.collectAllVariableUsages(schema.schema, rss.selections.typeName, rss.selections.fragmentMap)
        } catch (e: Exception) {
            throw IllegalStateException("Variable usage collection failed for RSS with attribution ${rss.attribution}", e)
        }
        usagesByName.forEach { (name, usages) ->
            val resolver = variableResolversByName[name] ?: return@forEach
            val sourceSelections = engineSelectionSetFactory.engineSelectionSet(resolver.requiredSelectionSet.selections, emptyMap())
            usages.forEach { usage ->
                validateFromFieldVariable(
                    coord = coord,
                    variableName = name,
                    selections = sourceSelections,
                    selectionPath = resolver.path,
                    usage = usage
                )
            }
        }
    }

    private fun validateFromFieldVariable(
        coord: TypeOrFieldCoordinate,
        variableName: String,
        selections: EngineSelectionSet,
        selectionPath: List<String>,
        usage: VariableUsageInfo
    ) {
        val locationType = Type(usage)
        val variableType = buildVariableType(
            coord,
            variableName,
            currentType = Type(
                // wrap current type in NonNull, since we will always have an instance of it
                // when we resolve variables
                GraphQLNonNull.nonNull(schema.schema.getTypeAs(selections.type))
            ),
            selections = selections,
            selectionPath,
        )

        if (!areTypesCompatible(locationType, variableType)) {
            throw InvalidVariableException(
                coord,
                variableName,
                "Types not compatible resolvedType $variableType cannot be applied to location $usage at location $selectionPath"
            )
        }
    }

    /**
     * Build a [Type] that describes the effective type of the variable at [selectionPath].
     * A key part of this is that the effective nullability of Type depends on the selections in selectionPath,
     * which will ultimately affect the nullability of the produced variable.
     */
    private tailrec fun buildVariableType(
        coord: TypeOrFieldCoordinate,
        variableName: String,
        currentType: Type,
        selections: EngineSelectionSet,
        selectionPath: List<String>,
        selectionPathIndex: Int = 0
    ): Type {
        val isTerminal = selectionPathIndex == selectionPath.size - 1

        val segment = selectionPath[selectionPathIndex]
        val selection = selections.selections()
            .firstOrNull { it.selectionName == segment }
            ?: throw InvalidVariableException(coord, variableName, "No selection found for $segment in path $selectionPath")

        val selectionType = schema.schema.getFieldDefinition(selection.coord.gj).type
        if (isTerminal) {
            val unwrappedSelectionType = GraphQLTypeUtil.unwrapAll(selectionType)
            if (unwrappedSelectionType !is GraphQLScalarType && unwrappedSelectionType !is GraphQLEnumType) {
                throw InvalidVariableException(coord, variableName, "Path $selectionPath must terminate on a scalar or enum type")
            }
        } else if (selectionType.isListish) {
            throw InvalidVariableException(coord, variableName, "Cannot traverse list type at coordinate ${selection.coord} for variable path $selectionPath")
        }

        // if this selection has a type condition that is narrower than the containing selection set type, then
        // the variable may become null if the runtime type does not match our type condition
        // For simplicity, reject traversals through lossy type conditions.
        when (selections.relation(schema, selection)) {
            GraphQLTypeRelation.Coparent,
            GraphQLTypeRelation.WiderThan ->
                throw InvalidVariableException(
                    coord,
                    variableName,
                    "Cannot traverse a lossy type condition: `${selections.type}` to `${selection.typeCondition}`"
                )
            else -> {}
        }

        val newEffectivelyNullable = currentType.effectivelyNullable || GraphQLTypeUtil.isNullable(selectionType)
        val newResolvedType = Type(selectionType).let {
            if (newEffectivelyNullable) {
                it + Type.Property.NullableTraversalPath
            } else {
                it
            }
        }
        return if (isTerminal) {
            newResolvedType
        } else {
            buildVariableType(
                coord,
                variableName,
                currentType = newResolvedType,
                selections = selections.selectionSetForSelection(selection.typeCondition, selection.selectionName),
                selectionPath = selectionPath,
                selectionPathIndex = selectionPathIndex + 1
            )
        }
    }
}
