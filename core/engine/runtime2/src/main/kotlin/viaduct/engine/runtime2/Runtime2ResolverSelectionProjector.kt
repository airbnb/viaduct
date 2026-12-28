package viaduct.engine.runtime2

import graphql.language.Field
import graphql.language.FragmentSpread
import graphql.language.InlineFragment
import graphql.language.SelectionSet
import graphql.language.TypeName
import graphql.schema.GraphQLCompositeType
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLTypeUtil
import java.util.concurrent.ConcurrentHashMap
import viaduct.engine.api.Coordinate
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.ResolverType
import viaduct.engine.runtime.DispatcherRegistry
import viaduct.engine.runtime.select.EngineSelectionSetImpl
import viaduct.engine.runtime.typenamePlaceholder
import viaduct.graphql.utils.ParsedSelections

/** Projects selections to fields owned by the current resolver, stopping at dispatcher boundaries. */
// TODO: After integrating engine2 into Treehouse, consolidate this with runtime's pre-existing
// ResolverSelectionProjector implementation.
internal class Runtime2ResolverSelectionProjector(
    private val schema: EngineSchema,
    private val dispatcherRegistry: DispatcherRegistry,
) {
    private val nonBoundaryObjectTypes = ConcurrentHashMap<String, List<GraphQLObjectType>>()

    fun project(
        selectionSet: EngineSelectionSet,
        resolverType: ResolverType,
    ): EngineSelectionSet {
        val type = requireCompositeType(selectionSet.type)
        return when (type) {
            is GraphQLObjectType -> {
                if (isNodeBoundary(type, resolverType, topLevel = true)) {
                    emptySelectionSet(type, selectionSet.variables)
                } else {
                    projectConcrete(selectionSet, type, resolverType, topLevel = true)
                }
            }
            else -> projectAbstract(selectionSet, type, resolverType, topLevel = true)
        }
    }

    private fun projectConcrete(
        selectionSet: EngineSelectionSet,
        parentType: GraphQLObjectType,
        resolverType: ResolverType,
        topLevel: Boolean,
        merged: EngineSelectionSet = selectionSet,
    ): EngineSelectionSet {
        val concrete = selectionSet.selectionSetForType(parentType.name)
        val concreteFields = concrete.toSelectionSet().applicableFields(parentType)
        val mergedFields =
            if (merged === selectionSet) concreteFields else merged.selectionSetForType(parentType.name).toSelectionSet().applicableFields(parentType)
        val mergedOccurrences = mergedFields.filter { it.selectionSet != null }.groupBy { it.resultKey }
        val fields =
            concreteFields.mapNotNull { field ->
                project(field, parentType, resolverType, topLevel, concrete.variables, mergedOccurrences)
            }
        return selectionSet(parentType, SelectionSet(fields), concrete.variables)
    }

    private fun projectAbstract(
        selectionSet: EngineSelectionSet,
        type: GraphQLCompositeType,
        resolverType: ResolverType,
        topLevel: Boolean,
        merged: EngineSelectionSet = selectionSet,
    ): EngineSelectionSet {
        val branches =
            nonBoundaryObjectTypes(type, resolverType, topLevel).mapNotNull { objectType ->
                val concrete = selectionSet.selectionSetForType(objectType.name)
                if (concrete.isEmpty() && concrete.conditionallyExcludedResultKeys().isEmpty()) {
                    return@mapNotNull null
                }
                val mergedConcrete = if (merged === selectionSet) concrete else merged.selectionSetForType(objectType.name)
                val projected = projectConcrete(concrete, objectType, resolverType, topLevel, mergedConcrete)
                InlineFragment.newInlineFragment()
                    .typeCondition(TypeName(objectType.name))
                    .selectionSet(projected.validSelectionSet { projectConcrete(mergedConcrete, objectType, resolverType, topLevel) })
                    .build()
            }
        return selectionSet(type, SelectionSet(branches), selectionSet.variables)
    }

    private fun project(
        field: Field,
        parentType: GraphQLObjectType,
        resolverType: ResolverType,
        topLevel: Boolean,
        variableBindings: Map<String, Any?>,
        mergedOccurrences: Map<String, List<Field>>,
    ): Field? {
        if (field.name.startsWith("__")) return null
        if (isBoundary(parentType.name to field.name)) return null
        if (topLevel && resolverType == ResolverType.NODE && field.name == "id") return null

        val children = field.selectionSet ?: return field
        val fieldDefinition = requireNotNull(parentType.getFieldDefinition(field.name))
        val outputType = GraphQLTypeUtil.unwrapAll(fieldDefinition.type) as? GraphQLCompositeType
            ?: return field
        if (outputType is GraphQLObjectType && isBoundary(outputType.name)) return null

        val childSelectionSet = selectionSet(outputType, children, variableBindings)
        val occurrences = mergedOccurrences.getValue(field.resultKey)
        val mergedChild =
            if (occurrences.size == 1) {
                childSelectionSet
            } else {
                selectionSet(outputType, SelectionSet(occurrences.flatMap { it.selectionSet.selections }), variableBindings)
            }

        fun projectChild(
            child: EngineSelectionSet,
            merged: EngineSelectionSet,
        ): EngineSelectionSet =
            when (outputType) {
                is GraphQLObjectType -> {
                    if (isNodeBoundary(outputType, resolverType, topLevel = false)) {
                        emptySelectionSet(outputType, variableBindings)
                    } else {
                        projectConcrete(child, outputType, resolverType, topLevel = false, merged)
                    }
                }
                else -> projectAbstract(child, outputType, resolverType, topLevel = false, merged)
            }

        val projectedChild = projectChild(childSelectionSet, mergedChild)
        if (outputType !is GraphQLObjectType && projectedChild.isEmpty()) return null
        return field.transform { builder ->
            builder.selectionSet(projectedChild.validSelectionSet { projectChild(mergedChild, mergedChild) })
        }
    }

    private fun nonBoundaryObjectTypes(
        type: GraphQLCompositeType,
        resolverType: ResolverType,
        topLevel: Boolean,
    ): List<GraphQLObjectType> =
        if (topLevel && resolverType == ResolverType.NODE) {
            schema.rels.possibleObjectTypes(type).toList()
        } else {
            nonBoundaryObjectTypes.computeIfAbsent(type.name) {
                schema.rels.possibleObjectTypes(type).filterNot { isBoundary(it.name) }
            }
        }

    private fun SelectionSet.applicableFields(type: GraphQLObjectType): List<Field> =
        selections.flatMap { selection ->
            when (selection) {
                is Field -> listOf(selection)
                is InlineFragment -> {
                    val condition = selection.typeCondition?.name?.let(::requireCompositeType)
                    if (condition == null || schema.rels.isSpreadable(type, condition)) {
                        selection.selectionSet.applicableFields(type)
                    } else {
                        emptyList()
                    }
                }
                is FragmentSpread -> error("EngineSelectionSet.toSelectionSet() must inline fragment spreads")
                else -> error("Unsupported selection ${selection::class.qualifiedName}")
            }
        }

    private fun EngineSelectionSet.validSelectionSet(projectMerged: () -> EngineSelectionSet): SelectionSet =
        if (isEmpty()) {
            val usedResultKeys = projectMerged().selections().mapTo(HashSet()) { it.selectionName }
            SelectionSet(listOf(typenamePlaceholder(usedResultKeys)))
        } else {
            toSelectionSet()
        }

    private fun emptySelectionSet(
        type: GraphQLCompositeType,
        variableBindings: Map<String, Any?>,
    ): EngineSelectionSet = selectionSet(type, SelectionSet(emptyList()), variableBindings)

    private fun selectionSet(
        type: GraphQLCompositeType,
        selections: SelectionSet,
        variableBindings: Map<String, Any?>,
    ): EngineSelectionSet =
        EngineSelectionSetImpl.create(
            parsedSelections =
                ParsedSelections(
                    typeName = type.name,
                    selections = selections,
                    fragmentMap = emptyMap(),
                ),
            variables = variableBindings,
            schema = schema,
        )

    private fun requireCompositeType(name: String): GraphQLCompositeType =
        requireNotNull(schema.schema.getType(name) as? GraphQLCompositeType) {
            "Selection type $name is not a GraphQL composite type"
        }

    private fun isNodeBoundary(
        type: GraphQLObjectType,
        resolverType: ResolverType,
        topLevel: Boolean,
    ): Boolean = (!topLevel || resolverType != ResolverType.NODE) && isBoundary(type.name)

    private fun isBoundary(coordinate: Coordinate): Boolean {
        return dispatcherRegistry.getFieldResolverDispatcher(coordinate.first, coordinate.second) != null
    }

    private fun isBoundary(typeName: String): Boolean {
        return dispatcherRegistry.getNodeResolverDispatcher(typeName) != null
    }
}
