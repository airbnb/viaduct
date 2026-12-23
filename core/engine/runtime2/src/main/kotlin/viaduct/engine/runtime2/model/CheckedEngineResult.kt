package viaduct.engine.runtime2.model

import viaduct.engine.api.CheckerResult
import viaduct.engine.api.combine

/**
 * One synchronous attempt to materialize a checked engine-result cell.
 *
 * The semantic union contains nullable [EngineResult] values and [EngineResultIsPending]. The pending
 * sentinel means that at least one required slot promise has not completed. It is not an
 * [EngineResult] and must never be published into a result cell.
 */
typealias EngineResultMaterializationAttempt = Any?

/** A checked cell cannot yet be materialized without suspension. */
data object EngineResultIsPending

/**
 * Returns the checked value currently available from this cell, or [EngineResultIsPending] when a
 * required slot is unfinished.
 *
 * The field result belongs to this cell; when its completed raw value is an object, the type result
 * belongs to that [ObjectEngineResult]. If a checker threw, its [ThrownCheckError] decides, and the
 * type checker's error wins when both threw. Otherwise, when both results exist, the type result
 * combines with the field result through the production [CheckerResult] contract. The consumer
 * decides on the resulting error. An applicable field error therefore waits for the value and its
 * type result unless [isFieldCheckerFinal] says that no type result can combine with it. Then the
 * denial returns without reading the value, so the outcome never depends on which slot completes
 * first. The caller supplies [isFieldCheckerFinal] from the resolver registry for a field's cell. It
 * is false for a list element, which has no field checker. Access failures are represented as
 * [ErrorEngineResult] so downstream materializers handle raw and access-check failures uniformly.
 */
fun EngineResultCell.materializeCheckedValue(
    isFieldCheckerFinal: Boolean,
    isErrorForConsumer: (CheckerResult.Error) -> Boolean,
): EngineResultMaterializationAttempt {
    val fieldPromise = fieldCheckerResult
    if (!fieldPromise.isCompleted) return EngineResultIsPending

    val fieldResult = fieldPromise.get()
    if (isFieldCheckerFinal) {
        val fieldError = fieldResult?.asError
        if (fieldError != null && isErrorForConsumer(fieldError)) return fieldError.toErrorEngineResult()
    }
    val valuePromise = value
    if (!valuePromise.isCompleted) return EngineResultIsPending

    val value = valuePromise.get()
    val typePromise = (value as? ObjectEngineResult)?.typeCheckerResult
    if (typePromise?.isCompleted == false) return EngineResultIsPending
    val typeResult = typePromise?.get()
    val combinedResult =
        when {
            typeResult == null -> fieldResult
            fieldResult == null || typeResult is ThrownCheckError -> typeResult
            fieldResult is ThrownCheckError -> fieldResult
            else -> typeResult.combine(fieldResult)
        }
    val error = combinedResult?.asError
    if (error != null && isErrorForConsumer(error)) return error.toErrorEngineResult()

    return value
}

/** The checker already reported this error, so the denial claims its report. */
private fun CheckerResult.Error.toErrorEngineResult(): ErrorEngineResult = ErrorEngineResult.of(accessDenialOf(error).also { it.claimReport() })

/**
 * Awaits and returns this cell's checked value.
 *
 * The field-checker slot is awaited before the value slot so a final field denial can return
 * without waiting for an unfinished raw value. Any other result waits for the raw value and, when
 * that value is an object, for its type-checker promise.
 */
suspend fun EngineResultCell.awaitCheckedValue(
    isFieldCheckerFinal: Boolean,
    isErrorForConsumer: (CheckerResult.Error) -> Boolean,
): EngineResult? {
    fieldCheckerResult.awaitPreservingTerminalFailure()

    val attempt = materializeCheckedValue(isFieldCheckerFinal, isErrorForConsumer)
    if (attempt !== EngineResultIsPending) return attempt

    val value = value.awaitPreservingTerminalFailure()
    if (value is ObjectEngineResult) {
        value.typeCheckerResult.awaitPreservingTerminalFailure()
    }
    val completed = materializeCheckedValue(isFieldCheckerFinal, isErrorForConsumer)
    check(completed !== EngineResultIsPending) {
        "Completed checked-value slots produced a pending materialization attempt"
    }
    return completed
}

/** The engine's error for a checker that threw. No service policy can weaken it. */
internal interface ThrownCheckError : CheckerResult.Error

private suspend fun <T> Promise<T>.awaitPreservingTerminalFailure(): T =
    try {
        await()
    } catch (failure: Exception) {
        if (isCompleted) {
            try {
                get()
            } catch (terminalFailure: Exception) {
                throw terminalFailure
            }
        }
        throw failure
    }
