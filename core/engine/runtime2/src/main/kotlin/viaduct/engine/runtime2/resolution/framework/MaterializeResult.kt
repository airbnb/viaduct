package viaduct.engine.runtime2.resolution.framework

import viaduct.engine.api.CheckerResultContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.FieldDirectives
import viaduct.engine.runtime2.model.EngineObjectDataEntry
import viaduct.engine.runtime2.model.EngineOutputData
import viaduct.engine.runtime2.model.EngineOutputListData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.EngineResultCell
import viaduct.engine.runtime2.model.EngineResultIsPending
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.MutationObjectEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectMaterializeSelection
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.materializeCheckedValue
import viaduct.engine.runtime2.model.materializedEngineObjectDataOf
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.registry.emptyResolverInput
import viaduct.engine.runtime2.model.toEngineOutputData
import viaduct.graphql.schema.ViaductSchema

/**
 * Projects the OER values selected by [selections] into response-keyed [EngineObjectData], preserving
 * aliases, inclusion conditions, and null/error/list structure.
 *
 * Selected cells and value promises must be installed. Their values need not be finished: this
 * call can await unfinished values and selection argument or inclusion-condition variable bindings.
 * Selection variables must already have their occurrence identities.
 *
 * Supports ground keys and contextually grounded symbolic keys. Lookup prefers the exact symbolic
 * key and falls back to a grounded stored key; materialization never rekeys cells.
 *
 * Used by the numbered reference resolvers' input-materialization wrapper, nested `ctx.query` execution, and
 * correctness replay across all resolver families. Replay reconstructs resolver inputs from
 * existing results to re-evaluate deterministic resolver relations; those results can retain
 * symbolic key identities even after their variable bindings are resolved.
 *
 * [reader] is the exact identity of the resolver or checker consuming the materialized value.
 * [cycleChecker] defaults to no-op for nested `ctx.query` results and correctness replay. Runtime
 * resolver-input materialization supplies its checker explicitly, independently of [operation].
 * When [checked] is true, field- and type-checker promises are awaited, combined, and enforced
 * before a selected value can be consumed; a completed null means no checker applies. A false
 * [checked] value is the narrow raw projection used for
 * checker inputs. It skips checker slots but still cycle-checks and awaits each selected value slot.
 * Rawness is confined to this projection; an active resolver that produces a selected value applies
 * ordinary checked semantics to its own inputs.
 */
internal suspend fun ObjectEngineResult.materializeResult(
    operation: SharedOperationContext<*>,
    selections: MaterializeSelectionForest,
    reader: CycleTask,
    cycleChecker: CycleCheckState = CycleCheckState.createNOP(),
    checked: Boolean = true,
): EngineObjectData.Sync = MaterializationLogic(operation, cycleChecker, checked).materialize(this, selections, reader)

/** Materializes existing result cells for one call using its operation and independently selected cycle checker. */
private class MaterializationLogic(
    private val operation: SharedOperationContext<*>,
    private val cycleChecker: CycleCheckState,
    private val checked: Boolean,
) {
    suspend fun materialize(
        result: ObjectEngineResult,
        selections: MaterializeSelectionForest,
        reader: CycleTask,
    ): EngineObjectData.Sync =
        result.materializeSelectedObjectValue(
            selections = selections,
            reader = reader,
            resultPath = reader.path.dropLast(1),
        )

    // Materializes a selection forest rooted at one exact OER path.
    private suspend fun ObjectEngineResult.materializeSelectedObjectValue(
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
            val selectedKey = selection.materializedSymbolicKey()
            val candidateKey = if (this is MutationObjectEngineResult) {
                ObjectEngineResult.MutationKey.of(selectedKey as ObjectEngineResult.GroundKey, responseKey)
            } else {
                selectedKey
            }
            val storedKey = findStoredKey(operation, candidateKey) ?: candidateKey
            val cell = getCell(storedKey)
            val value =
                cell.materializeValueForConsumer(
                    fieldDirectives = selection.fieldDirectives,
                    reader = reader,
                    isFieldCheckerFinal = operation.world.resolverRegistry.isFieldCheckerFinal(storedKey.field),
                )
            val selectedValue =
                if (value is ErrorEngineResult) {
                    value.errorData
                } else {
                    value
                        .materializeEngineResultValue(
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

    private suspend fun ObjectMaterializeSelection.materializedSymbolicKey(): ObjectEngineResult.ObjectKey {
        if (key !is ObjectEngineResult.GroundKey) key.fetchGroundedArguments(operation)
        return key
    }

    // Recursively materializes one selected result while retaining its exact stored path.
    private suspend fun EngineResult?.materializeEngineResultValue(
        expectedType: ViaductSchema.TypeExpr<ViaductSchema.OutputTypeDef>,
        selections: MaterializeSelectionForest,
        reader: CycleTask,
        resultPath: List<PathComponent>,
        fieldDirectives: FieldDirectives?,
    ): EngineOutputData? =
        when (this) {
            null -> null
            is ErrorEngineResult -> errorData
            is ObjectEngineResult ->
                materializeSelectedObjectValue(
                    selections = selections,
                    reader = reader,
                    resultPath = resultPath,
                )
            is ListEngineResult -> {
                require(expectedType.isList)
                materializeValues(
                    selections = selections,
                    reader = reader,
                    resultPath = resultPath,
                    fieldDirectives = fieldDirectives,
                )
            }
            else -> toEngineOutputData(expectedType.baseTypeDef as ViaductSchema.SimpleTypeDef)
        }

    // Materializes each list element at a path containing its concrete list index.
    private suspend fun ListEngineResult.materializeValues(
        selections: MaterializeSelectionForest,
        reader: CycleTask,
        resultPath: List<PathComponent>,
        fieldDirectives: FieldDirectives?,
    ): EngineOutputListData {
        val materialized = mutableListOf<EngineOutputData?>()
        indices.forEach { index ->
            val cell = get(index)
            val value =
                cell.materializeValueForConsumer(
                    fieldDirectives = fieldDirectives,
                    reader = reader,
                    isFieldCheckerFinal = false,
                )
            materialized +=
                if (value is ErrorEngineResult) {
                    value.errorData
                } else {
                    value.materializeEngineResultValue(
                        expectedType = typeExpr,
                        selections = selections,
                        reader = reader,
                        resultPath = resultPath + ListEngineResult.Index.of(index),
                        fieldDirectives = fieldDirectives,
                    )
                }
        }
        return materialized
    }

    private suspend fun EngineResultCell.materializeValueForConsumer(
        fieldDirectives: FieldDirectives?,
        reader: CycleTask,
        isFieldCheckerFinal: Boolean,
    ): EngineResult? =
        if (checked) {
            materializeCheckedValueForResolver(
                fieldDirectives = fieldDirectives,
                reader = reader,
                cycleChecker = cycleChecker,
                isFieldCheckerFinal = isFieldCheckerFinal,
            )
        } else {
            cycleChecker.cycleCheck(reader, this, CycleSlotKind.VALUE)
            value.await()
        }
}

/** Awaits and materializes one checked resolver input while preserving cycle-read edges. */
internal suspend fun EngineResultCell.materializeCheckedValueForResolver(
    fieldDirectives: FieldDirectives?,
    reader: CycleTask,
    cycleChecker: CycleCheckState,
    isFieldCheckerFinal: Boolean,
): EngineResult? {
    cycleChecker.cycleCheck(reader, this, CycleSlotKind.FIELD_CHECKER)
    fieldCheckerResult.await()

    fun materialize() =
        materializeCheckedValue(isFieldCheckerFinal) { error ->
            error.isErrorForResolver(CheckerResultContext(fieldDirectives))
        }

    cycleChecker.cycleCheck(reader, this, CycleSlotKind.VALUE)
    // Only a final field denial can return before the value and its type check are read.
    var attempt = if (isFieldCheckerFinal) materialize() else EngineResultIsPending
    if (attempt === EngineResultIsPending) {
        val value = value.await()
        if (value is ObjectEngineResult) {
            cycleChecker.cycleCheck(reader, value, CycleSlotKind.TYPE_CHECKER)
            value.typeCheckerResult.await()
        }
        attempt = materialize()
    }
    check(attempt !== EngineResultIsPending) {
        "Completed resolver-input slots produced a pending materialization attempt"
    }
    return attempt
}
