package viaduct.engine.runtime2.resolution

import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.FieldDirectives
import viaduct.engine.runtime2.model.EngineObjectDataEntry
import viaduct.engine.runtime2.model.EngineOutputData
import viaduct.engine.runtime2.model.EngineOutputListData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectMaterializeSelection
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.materializedEngineObjectDataOf
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.registry.emptyResolverInput
import viaduct.engine.runtime2.model.toEngineOutputData
import viaduct.engine.runtime2.resolution.framework.CycleCheckState
import viaduct.engine.runtime2.resolution.framework.CycleSlotKind
import viaduct.engine.runtime2.resolution.framework.CycleTask
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.conditionallyExcludedResponseKeys
import viaduct.engine.runtime2.resolution.framework.fetchGroundedArguments
import viaduct.engine.runtime2.resolution.framework.fetchIncluded
import viaduct.engine.runtime2.resolution.framework.materializeCheckedValueForResolver
import viaduct.graphql.schema.ViaductSchema

/**
 * Materializes a Resolution runtime object or declared Query-fragment input by response key,
 * preserving aliases, inclusion conditions, and null/error/list structure.
 *
 * This implementation can reserve symbolic cells and value promises before their producers
 * install them, then await values and argument variable bindings without rekeying the cells. [reader]
 * identifies the consuming resolver; [resultPath] identifies the selected object's occurrence.
 * The caller independently supplies [cycleChecker] for the reads. Claimed field- and type-checker
 * slots are awaited, combined, and enforced before a value is returned; unclaimed slots default
 * open. A field denial returns before the raw value only when no type result can combine with it.
 *
 * A nested `ctx.query` call is distinct from a resolver's declared Query fragment: its result
 * uses [viaduct.engine.runtime2.resolution.framework.materializeResult]. Correctness replay also uses that shared API to
 * reconstruct resolver inputs from existing results, including Resolution's symbolic results.
 */
internal suspend fun ObjectEngineResult.materializeResolverInput(
    operation: SharedOperationContext<*>,
    cycleChecker: CycleCheckState,
    selections: MaterializeSelectionForest,
    reader: CycleTask,
    resultPath: List<PathComponent>,
    checked: Boolean = true,
): EngineObjectData.Sync = ResolverInputMaterializationLogic(operation, cycleChecker, checked).materialize(this, selections, reader, resultPath)

/** Materializes one resolver input, reserving symbolic cells under its operation and selected cycle checker. */
private class ResolverInputMaterializationLogic(
    private val operation: SharedOperationContext<*>,
    private val cycleChecker: CycleCheckState,
    private val checked: Boolean,
) {
    suspend fun materialize(
        result: ObjectEngineResult,
        selections: MaterializeSelectionForest,
        reader: CycleTask,
        resultPath: List<PathComponent>,
    ): EngineObjectData.Sync =
        result.materializeSelectedObject(
            selections = selections,
            reader = reader,
            resultPath = resultPath,
        )

    // Materializes selected OER values at their exact stored paths.
    private suspend fun ObjectEngineResult.materializeSelectedObject(
        selections: MaterializeSelectionForest,
        reader: CycleTask,
        resultPath: List<PathComponent>,
    ): EngineObjectData.Sync {
        if (selections.isEmpty()) return operation.world.resolverRegistry.emptyResolverInput(type)
        val collected = selections.fetchIncluded(operation).collect(type)
        val conditionallyExcluded = selections.conditionallyExcludedResponseKeys(collected)
        if (collected.isEmpty() && conditionallyExcluded.isEmpty()) return operation.world.resolverRegistry.emptyResolverInput(type)
        val selectedValues = ArrayList<EngineObjectDataEntry>(collected.size)
        collected.byResponseKey().forEach { (responseKey, selection) ->
            val storedKey = selection.materializedObjectKey()
            val cell = reserveCell(storedKey)
            cell.value
            val checkedValue =
                cell.materializeValueForConsumer(
                    fieldDirectives = selection.fieldDirectives,
                    reader = reader,
                    isFieldCheckerFinal = operation.world.resolverRegistry.isFieldCheckerFinal(storedKey.field),
                )
            val selectedValue: EngineOutputData? =
                if (checkedValue is ErrorEngineResult) {
                    checkedValue.errorData
                } else {
                    checkedValue.materializeSelectedValue(
                        expectedType = storedKey.field.outputType,
                        selections = selection.subselections,
                        reader = reader,
                        resultPath = resultPath + storedKey,
                        fieldDirectives = selection.fieldDirectives,
                    )
                }
            selectedValues.add(EngineObjectDataEntry.of(responseKey, storedKey.field, selectedValue))
        }
        return materializedEngineObjectDataOf(
            schemaType = type,
            fields = selectedValues,
            conditionallyExcludedSelections = conditionallyExcluded,
        )
    }

    // Awaits every argument variable binding but preserves the selection's symbolic OER-cell identity.
    private suspend fun ObjectMaterializeSelection.materializedObjectKey(): ObjectEngineResult.ObjectKey {
        if (key !is ObjectEngineResult.GroundKey) key.fetchGroundedArguments(operation)
        return key
    }

    // Recursively materializes one selected engine result while preserving null, error, and list shape.
    private suspend fun EngineResult?.materializeSelectedValue(
        expectedType: ViaductSchema.TypeExpr<ViaductSchema.OutputTypeDef>,
        selections: MaterializeSelectionForest,
        reader: CycleTask,
        resultPath: List<PathComponent>,
        fieldDirectives: FieldDirectives?,
    ): EngineOutputData? =
        when (this) {
            null -> null
            is ErrorEngineResult -> errorData
            is ObjectEngineResult -> {
                materializeSelectedObject(
                    selections = selections,
                    reader = reader,
                    resultPath = resultPath,
                )
            }
            is ListEngineResult -> {
                require(expectedType.isList)
                val values: EngineOutputListData =
                    indices.map { index ->
                        val cell = get(index)
                        val checkedValue =
                            cell.materializeValueForConsumer(
                                fieldDirectives = fieldDirectives,
                                reader = reader,
                                isFieldCheckerFinal = false,
                            )
                        if (checkedValue is ErrorEngineResult) {
                            checkedValue.errorData
                        } else {
                            checkedValue.materializeSelectedValue(
                                expectedType = typeExpr,
                                selections = selections,
                                reader = reader,
                                resultPath = resultPath + ListEngineResult.Index.of(index),
                                fieldDirectives = fieldDirectives,
                            )
                        }
                    }
                values
            }
            else -> toEngineOutputData(expectedType.baseTypeDef as ViaductSchema.SimpleTypeDef)
        }

    private suspend fun viaduct.engine.runtime2.model.EngineResultCell.materializeValueForConsumer(
        fieldDirectives: FieldDirectives?,
        reader: CycleTask,
        isFieldCheckerFinal: Boolean,
    ): EngineResult? =
        if (checked) {
            materializeCheckedValueForResolver(fieldDirectives, reader, cycleChecker, isFieldCheckerFinal)
        } else {
            cycleChecker.cycleCheck(reader, this, CycleSlotKind.VALUE)
            value.await()
        }
}
