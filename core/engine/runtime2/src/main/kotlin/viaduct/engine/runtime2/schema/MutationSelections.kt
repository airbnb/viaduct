package viaduct.engine.runtime2.schema

import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.MutationSelection
import viaduct.engine.runtime2.model.MutationSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.isMutationNamespaceField
import viaduct.graphql.schema.ViaductSchema

/** Collects grounded operation fields by response key before entering ordered resolution. */
internal fun MaterializeSelectionForest.mutationSelections(
    schema: ViaductSchema,
    type: ViaductSchema.Object,
    selectionForestFactory: SelectionForestFactory,
): MutationSelectionForest {
    val included = filter { selection ->
        require(selection.inclusionCondition === InclusionCondition.Always || selection.inclusionCondition === InclusionCondition.Never) {
            "Mutation operation conditions must be grounded"
        }
        selection.inclusionCondition === InclusionCondition.Always
    }
    return MutationSelectionForest.of(
        schema,
        type,
        included.collect(type).byResponseKey().values.map { selection ->
            val groundKey = selection.key as? ObjectEngineResult.GroundKey
                ?: error("Mutation operation arguments must be grounded")
            if (groundKey.field.isMutationNamespaceField()) {
                val namespaceType = groundKey.field.type.baseTypeDef as ViaductSchema.Object
                MutationSelection.Namespace.of(
                    selection.responseKey,
                    groundKey,
                    selection.subselections.mutationSelections(schema, namespaceType, selectionForestFactory),
                )
            } else {
                MutationSelection.Field.of(selection.responseKey, groundKey, selectionForestFactory.constructionSelections(selection.subselections))
            }
        },
    )
}
