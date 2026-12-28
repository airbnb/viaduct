package viaduct.engine.runtime

import graphql.language.Field
import graphql.language.InlineFragment
import graphql.language.SelectionSet
import graphql.language.TypeName
import graphql.schema.GraphQLCompositeType
import graphql.schema.GraphQLObjectType
import java.util.concurrent.ConcurrentHashMap
import viaduct.apiannotations.InternalApi
import viaduct.engine.api.Coordinate
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.ResolverType
import viaduct.engine.runtime.select.EngineSelectionSetImpl
import viaduct.engine.runtime.select.FieldSelection
import viaduct.engine.runtime.select.ProjectedEngineSelectionSet
import viaduct.engine.runtime.select.TypedFieldSelection

/** Projects a runtime selection set to fields owned by the current resolver. */
internal class ResolverSelectionProjector(
    private val schema: EngineSchema,
    private val dispatcherRegistry: DispatcherRegistry,
) {
    private val nonBoundaryObjectTypes = ConcurrentHashMap<String, List<GraphQLObjectType>>()

    fun project(
        selectionSet: EngineSelectionSet,
        resolverType: ResolverType,
    ): EngineSelectionSet =
        when (selectionSet) {
            is ResolverOwnedSelectionProjectable ->
                selectionSet.projectOwnedSelections(dispatcherRegistry, resolverType)
            else ->
                project(selectionSet.asImpl(), resolverType, topLevel = true)
        }

    /** [merged] unions the subselections of every occurrence of this response path; placeholders avoid its owned result keys. */
    private fun project(
        selectionSet: EngineSelectionSetImpl,
        resolverType: ResolverType,
        topLevel: Boolean,
        merged: EngineSelectionSetImpl = selectionSet,
    ): EngineSelectionSetImpl =
        when (val type = selectionSet.def) {
            is GraphQLObjectType -> {
                if (isNodeBoundary(type, resolverType, topLevel)) {
                    selectionSet.withProjectedSelections(emptyList())
                } else {
                    project(selectionSet, type, resolverType, topLevel, merged)
                }
            }
            else -> projectAbstract(selectionSet, resolverType, topLevel, merged)
        }

    private fun project(
        selectionSet: EngineSelectionSetImpl,
        parentType: GraphQLObjectType,
        resolverType: ResolverType,
        topLevel: Boolean,
        merged: EngineSelectionSetImpl,
    ): EngineSelectionSetImpl {
        val mergedOccurrences = merged.typedSelections()
            .filter { it.hasSubselections }
            .groupBy({ it.selection.field.resultKey }, { it.selection })
        return selectionSet.withProjectedSelections(
            selectionSet.typedSelections().mapNotNull {
                project(it, parentType, resolverType, topLevel, merged, mergedOccurrences)
            }
        )
    }

    private fun projectAbstract(
        selectionSet: EngineSelectionSetImpl,
        resolverType: ResolverType,
        topLevel: Boolean,
        merged: EngineSelectionSetImpl,
    ): EngineSelectionSetImpl {
        val branches = nonBoundaryObjectTypes(selectionSet.def, resolverType, topLevel)
            .mapNotNull { objectType ->
                val concreteSelectionSet = selectionSet.selectionSetForType(objectType.name).asImpl()
                if (
                    concreteSelectionSet.isEmpty() &&
                    concreteSelectionSet.conditionallyExcludedResultKeys().isEmpty()
                ) {
                    return@mapNotNull null
                }
                val mergedConcreteSelectionSet =
                    if (merged === selectionSet) concreteSelectionSet else merged.selectionSetForType(objectType.name).asImpl()

                InlineFragment.newInlineFragment()
                    .typeCondition(TypeName(objectType.name))
                    .selectionSet(
                        project(
                            concreteSelectionSet,
                            objectType,
                            resolverType,
                            topLevel,
                            mergedConcreteSelectionSet,
                        ).validSelectionSet {
                            project(mergedConcreteSelectionSet, objectType, resolverType, topLevel, mergedConcreteSelectionSet)
                        }
                    )
                    .build()
            }
        val projected = selectionSet.withProjectedSelections(emptyList())
        return if (branches.isEmpty()) projected else projected + SelectionSet(branches)
    }

    private fun project(
        selected: TypedFieldSelection,
        parentType: GraphQLObjectType,
        resolverType: ResolverType,
        topLevel: Boolean,
        merged: EngineSelectionSetImpl,
        mergedOccurrences: Map<String, List<FieldSelection>>,
    ): FieldSelection? {
        if (selected.fieldName.startsWith("__")) return null
        if (isBoundary(parentType.name to selected.fieldName)) return null
        if (
            topLevel &&
            resolverType == ResolverType.NODE &&
            selected.fieldName == "id"
        ) {
            return null
        }
        if (!selected.hasSubselections) return selected.selection

        val outputType = selected.outputType(parentType)
        if (outputType is GraphQLObjectType && isBoundary(outputType.name)) return null

        val child = selected.childSelectionSet(outputType)
        val occurrences = mergedOccurrences.getValue(selected.selection.field.resultKey)
        val mergedChild = if (occurrences.size == 1) child else merged.childSelectionSet(occurrences, outputType)
        val projectedChild = project(child, resolverType, topLevel = false, mergedChild)
        return if (outputType !is GraphQLObjectType && projectedChild.isEmpty()) {
            null
        } else {
            selected.selection.withChildren(
                projectedChild.validSelectionSet { project(mergedChild, resolverType, topLevel = false) }
            )
        }
    }

    private fun nonBoundaryObjectTypes(
        type: GraphQLCompositeType,
        resolverType: ResolverType,
        topLevel: Boolean,
    ): List<GraphQLObjectType> {
        if (topLevel && resolverType == ResolverType.NODE) {
            return schema.rels.possibleObjectTypes(type).toList()
        }
        return nonBoundaryObjectTypes.computeIfAbsent(type.name) {
            schema.rels.possibleObjectTypes(type)
                .filterNot { isBoundary(it.name) }
        }
    }

    private fun isNodeBoundary(
        type: GraphQLObjectType,
        resolverType: ResolverType,
        topLevel: Boolean,
    ): Boolean =
        (!topLevel || resolverType != ResolverType.NODE) &&
            isBoundary(type.name)

    private fun isBoundary(coordinate: Coordinate): Boolean =
        dispatcherRegistry.getFieldResolverDispatcher(
            coordinate.first,
            coordinate.second
        ) != null

    private fun isBoundary(typeName: String): Boolean = dispatcherRegistry.getNodeResolverDispatcher(typeName) != null

    private fun EngineSelectionSetImpl.validSelectionSet(projectMerged: () -> EngineSelectionSetImpl): SelectionSet =
        if (selections.isEmpty()) {
            SelectionSet(listOf(typenamePlaceholder(projectMerged().selections.mapTo(HashSet()) { it.field.resultKey })))
        } else if (def is GraphQLObjectType) {
            SelectionSet(selections.map { it.field })
        } else {
            toSelectionSet()
        }

    private fun FieldSelection.withChildren(children: SelectionSet): FieldSelection = copy(field = field.transform { it.selectionSet(children) })

    private fun EngineSelectionSet.asImpl(): EngineSelectionSetImpl =
        when (this) {
            is EngineSelectionSetImpl -> this
            is ProjectedEngineSelectionSet -> sourceImpl
            else -> error("Cannot project ${this::class.qualifiedName}")
        }
}

/** A `__typename` field whose result key is not in [usedResultKeys], which can include an owned field aliased as `__typename`. */
@InternalApi
fun typenamePlaceholder(usedResultKeys: Set<String>): Field {
    val resultKey = generateSequence(0) { it + 1 }
        .map { if (it == 0) "__typename" else "typename$it" }
        .first { it !in usedResultKeys }
    return Field.newField("__typename").alias(resultKey.takeUnless { it == "__typename" }).build()
}

/** Runtime selection representations that can preserve their native projection metadata. */
internal interface ResolverOwnedSelectionProjectable {
    fun projectOwnedSelections(
        dispatcherRegistry: DispatcherRegistry,
        resolverType: ResolverType,
    ): EngineSelectionSet
}
