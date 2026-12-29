package viaduct.engine.runtime2.model.registry

import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.Fragment
import viaduct.engine.runtime2.model.MaterializeSelection
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.mapVariableTemplates
import viaduct.engine.runtime2.model.materializeSelectionForestOf

internal fun Fragment.mapVariables(
    selectionForestFactory: SelectionForestFactory,
    transform: (Arguments.Variable) -> Arguments.Variable,
): Fragment =
    Fragment.of(
        nominalType = nominalType,
        materializeSelections = materializeSelections.mapVariables(transform),
        selectionForestFactory = selectionForestFactory,
    )

internal fun List<ObjectEngineResult.Key>.mapVariables(transform: (Arguments.Variable) -> Arguments.Variable): List<ObjectEngineResult.Key> =
    map { key ->
        ObjectEngineResult.Key.of(
            field = key.field,
            arguments = key.arguments.mapVariableTemplates(key.field, transform),
        )
    }

private fun MaterializeSelectionForest.mapVariables(transform: (Arguments.Variable) -> Arguments.Variable): MaterializeSelectionForest =
    flatMap { selection ->
        materializeSelectionForestOf(
            MaterializeSelection.of(
                responseKey = selection.responseKey,
                key =
                    ObjectEngineResult.Key.of(
                        field = selection.key.field,
                        arguments =
                            selection.key.arguments.mapVariableTemplates(
                                selection.key.field,
                                transform,
                            ),
                    ),
                possibleTypes = selection.possibleTypes,
                inclusionCondition = selection.inclusionCondition.mapVariables(transform),
                fieldDirectives = selection.fieldDirectives,
                subselections = selection.subselections.mapVariables(transform),
            ),
        )
    }
