package viaduct.engine.runtime2.resolution.framework

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.runtime2.model.Promise
import viaduct.errors.DataFailureException
import viaduct.errors.isJvmSignal

internal class FailedCheck(val failure: Exception) : CheckerResult.Error {
    override val error: Exception = AccessDenied()

    override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = true

    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = this

    private class AccessDenied : SecurityException("Access denied"), DataFailureException
}

internal suspend inline fun publishCheckerResult(
    destination: Promise<CheckerResult?>,
    onFailure: () -> Unit = {},
    report: (Throwable) -> Unit = {},
    invoke: () -> CheckerResult?,
): Boolean {
    val result = try {
        invoke()
    } catch (cause: Exception) {
        if (cause.isJvmSignal()) throw cause
        currentCoroutineContext().ensureActive()
        report(cause)
        onFailure()
        check(destination.complete(FailedCheck(cause))) { "Checker failure was published twice" }
        return false
    }
    if (result is CheckerResult.Error) report(result.error)
    check(destination.complete(result)) { "Checker result was completed twice" }
    return result !is CheckerResult.Error
}
