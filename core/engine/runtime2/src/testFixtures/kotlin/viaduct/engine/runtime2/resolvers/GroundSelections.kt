package viaduct.engine.runtime2.resolvers

import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelection
import viaduct.engine.runtime2.model.ObjectSelectionForest
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.concatenateSelectionForests
import viaduct.engine.runtime2.model.guardedBy
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.outputValue
import viaduct.engine.runtime2.model.rootFieldReferenceDataOrNull
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.guardedBy
import viaduct.engine.runtime2.resolution.framework.instantiateVariableBindings
import viaduct.engine.runtime2.resolution.framework.merge
import viaduct.graphql.schema.ViaductSchema

/** Grounds top-level keys and coalesces selections whose keys become equal. */
fun ObjectSelectionForest.instantiateVariableBindings(operation: SharedOperationContext<*>): ObjectSelectionForest =
    groundSelections { selection ->
        selection.key.arguments.instantiateVariableBindings(operation, selection.key.field)
    }

/** Specializes this demand to [type] and grounds its top-level keys. */
fun SelectionForest.applicableGroundSelections(
    operation: SharedOperationContext<*>,
    type: ViaductSchema.Object,
): ObjectSelectionForest = merge(type).instantiateVariableBindings(operation)

/** Specializes and grounds checked and unchecked demand independently. */
internal fun Demand<SelectionForest>.applicableGroundSelections(
    operation: SharedOperationContext<*>,
    type: ViaductSchema.Object,
): Demand<ObjectSelectionForest> =
    Demand(
        checked = checked.applicableGroundSelections(operation, type),
        unchecked = unchecked.applicableGroundSelections(operation, type),
        typeCheckDemanded = typeCheckDemanded,
    )

private inline fun ObjectSelectionForest.groundSelections(groundArguments: (ObjectSelection) -> Arguments.Ground): ObjectSelectionForest {
    val selectionsByKey =
        buildMap<ObjectEngineResult.GroundKey, MutableList<ObjectSelection>> {
            byKey().values.forEach { selection ->
                val key =
                    ObjectEngineResult.GroundKey.of(
                        field = selection.key.field,
                        arguments = groundArguments(selection),
                    )
                getOrPut(key, ::mutableListOf).add(selection)
            }
        }
    return ObjectSelectionForest.of(
        type = type,
        selections =
            selectionsByKey.map { (key, selections) ->
                ObjectSelection.of(
                    key = key,
                    possibleTypes = setOf(type),
                    inclusionCondition =
                        InclusionCondition.anyOf(
                            selections.map { selection -> selection.inclusionCondition },
                        ),
                    subselections =
                        selections
                            .map { selection ->
                                selection.subselections.guardedBy(selection.inclusionCondition)
                            }.concatenateSelectionForests(),
                )
            },
    )
}

internal fun referencePassiveFieldKeys(
    source: EngineObjectData.Sync,
    field: ViaductSchema.ObjectField,
    demandedKeys: List<ObjectEngineResult.ObjectKey>?,
    selectiveResolvers: Boolean,
): List<ObjectEngineResult.ObjectKey> {
    if (demandedKeys != null) return demandedKeys
    if (selectiveResolvers) return emptyList()

    fun containsReference(value: Any?): Boolean = value.rootFieldReferenceDataOrNull() != null || value is List<*> && value.any(::containsReference)
    return if (containsReference(source.outputValue(field.name))) emptyList() else listOf(ObjectEngineResult.GroundKey.of(field, emptyMap()))
}
