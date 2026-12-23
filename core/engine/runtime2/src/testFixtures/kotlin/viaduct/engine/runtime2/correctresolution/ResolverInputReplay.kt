@file:Suppress("MatchingDeclarationName")

package viaduct.engine.runtime2.correctresolution

import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.ResolverOutputData
import viaduct.engine.runtime2.model.outputValue
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext

class ResolverReplayInputs(
    val objectValue: EngineObjectData.Sync,
    val queryValue: EngineObjectData.Sync,
)

/**
 * One resolver input reconstructed from the completed result. [checked] is the value that the resolver
 * should have seen. [raw] is the same projection without access checks, and tells a denial apart from
 * an error that the selected cell itself holds.
 */
class ReconstructedResolverInput(
    val checked: EngineObjectData.Sync,
    reconstructRaw: () -> EngineObjectData.Sync = { checked },
) {
    val raw: EngineObjectData.Sync by lazy(reconstructRaw)
}

/**
 * Validates observed projections against completed results before using them for relation replay.
 * A checked read does not depend on the order in which slots complete, so every observed input must
 * make the reconstructed grant or denial at each selection. A grant must also have the reconstructed
 * value. Two denials agree even when their exceptions differ, because `combine` may create a new
 * exception on every read. A denial never agrees with the cell's own error, even when both have the
 * same cause. The returned inputs are the observed ones, so the replayed resolver sees the exceptions
 * that the original one saw.
 */
fun SharedOperationContext<*>.resolverInputsForReplay(
    occurrenceId: ResolverOccurrenceId,
    expectedObjectValue: ReconstructedResolverInput,
    expectedQueryValue: ReconstructedResolverInput,
): ResolverReplayInputs? {
    val observer = resolutionObserver as? CorrectnessResolverObserver
    if (observer == null || !observer.hasResolverInvocations()) {
        return ResolverReplayInputs(expectedObjectValue.checked, expectedQueryValue.checked)
    }
    val invocations = observer.resolverInvocations(occurrenceId)
    val first = invocations.firstOrNull() ?: return null
    if (invocations.any { invocation ->
            !invocation.input.agreesWith(expectedObjectValue) || !invocation.queryValue.agreesWith(expectedQueryValue)
        }
    ) {
        return null
    }
    return ResolverReplayInputs(first.input, first.queryValue)
}

private fun EngineObjectData.Sync.agreesWith(expected: ReconstructedResolverInput): Boolean = sameAccessAndValueAs(expected.checked, expected.raw)

private fun ResolverOutputData?.sameAccessAndValueAs(
    expected: ResolverOutputData?,
    raw: ResolverOutputData?,
): Boolean =
    when {
        this is EngineErrorData && expected is EngineErrorData -> {
            val isDenial = isDenialOf(raw)
            isDenial == expected.isDenialOf(raw) && (isDenial || sameMaterializedValueAs(expected))
        }
        this is EngineObjectData.Sync && expected is EngineObjectData.Sync && raw is EngineObjectData.Sync ->
            schemaType == expected.schemaType &&
                getSelections().toSet() == expected.getSelections().toSet() &&
                getSelections().all { outputValue(it).sameAccessAndValueAs(expected.outputValue(it), raw.outputValue(it)) }
        this is List<*> && expected is List<*> && raw is List<*> ->
            size == expected.size && indices.all { this[it].sameAccessAndValueAs(expected[it], raw[it]) }
        else -> sameMaterializedValueAs(expected)
    }

/**
 * A resolver that rethrows a denied read stores that denial as its own cell's raw error. Reading it
 * there keeps the instance, and is not a denial of that cell.
 */
private fun EngineErrorData.isDenialOf(raw: ResolverOutputData?): Boolean = isAccessDenial && this !== raw

internal fun EngineObjectData.Sync.sameMaterializedValueAs(other: EngineObjectData.Sync): Boolean {
    if (schemaType != other.schemaType) return false
    val selections = getSelections().toSet()
    if (selections != other.getSelections().toSet()) return false
    return selections.all { selection -> outputValue(selection).sameMaterializedValueAs(other.outputValue(selection)) }
}

private fun ResolverOutputData?.sameMaterializedValueAs(other: ResolverOutputData?): Boolean =
    when {
        this is EngineErrorData && other is EngineErrorData -> cause === other.cause || cause == null && other.cause == null
        this is EngineObjectData.Sync && other is EngineObjectData.Sync -> sameMaterializedValueAs(other)
        this is List<*> && other is List<*> -> size == other.size && indices.all { this[it].sameMaterializedValueAs(other[it]) }
        else -> this == other
    }
