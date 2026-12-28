@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.benchmark

import java.util.concurrent.TimeoutException
import kotlinx.coroutines.TimeoutCancellationException

enum class Outcome {
    IDENTICAL,
    SUPPLIED_FIELD,
    CALLS,
    ERROR_MESSAGES,
    ERROR_PATHS,
    DATA,
    NEW_NONDETERMINISTIC,
    OLD_TIMEOUT,
    NEW_TIMEOUT,
    OLD_THREW,
    NEW_THREW,
    BOTH_THREW,
}

data class EngineRun(
    val response: Any?,
    val calls: List<String>,
    val medianMicros: Long?,
)

data class QueryComparison(
    val outcome: Outcome,
    val signature: String,
    val differences: List<String>,
    val old: EngineRun,
    val new: EngineRun,
)

internal data class Classification(
    val outcome: Outcome,
    val signature: String,
    val differences: List<String>,
)

/** A one-line description of why [StoredBatchEngines] could not be built for a batch. */
fun setupFailureSignature(failure: Throwable): String =
    if (failure is EngineSetupFailure) {
        val scope = if (failure.failures.size == BenchmarkEngine.entries.size) "both engines" else "only ${failure.failures.keys.single().name.lowercase()}"
        "$scope: " + failure.failures.entries.joinToString(" / ") { (engine, error) -> "${engine.name.lowercase()} ${error.signature()}" }
    } else {
        "shared: ${failure.signature()}"
    }

internal fun Result<Map<String, Any?>>.describe(): Any? = fold({ it }, { "${it::class.java.name}: ${it.message}" })

/** Decides how the new engine's run of an operation differs from the old engine's, checking failures first, then data, errors and calls. */
internal fun classify(
    old: Result<Map<String, Any?>>,
    new: Result<Map<String, Any?>>,
    oldCalls: List<String>,
    newCalls: List<String>,
    suppliedFieldsPossible: Boolean,
): Classification {
    val calls = callDifferences(oldCalls, newCalls)
    val oldFailure = old.exceptionOrNull()
    val newFailure = new.exceptionOrNull()
    if (oldFailure != null || newFailure != null) return Classification(failureOutcome(oldFailure, newFailure), failureSignature(oldFailure, newFailure), calls)

    val o = old.getOrThrow()
    val n = new.getOrThrow()
    val supplied = if (suppliedFieldsPossible) suppliedField(o, n, newCalls) else null
    return when {
        supplied != null -> Classification(Outcome.SUPPLIED_FIELD, "new used a parent-supplied value for $supplied instead of calling its resolver", calls)
        o["data"] != n["data"] -> Classification(Outcome.DATA, dataSignature(o, n), calls)
        o.errorPaths() != n.errorPaths() -> Classification(Outcome.ERROR_PATHS, errorPathsSignature(o, n), calls)
        o.errorMessages() != n.errorMessages() -> {
            val differing = (o.errorMessages().map(::normalized).toSet() xor n.errorMessages().map(::normalized).toSet()).sorted()
            Classification(Outcome.ERROR_MESSAGES, differing.take(2).joinToString("; "), calls)
        }
        calls.isNotEmpty() -> Classification(Outcome.CALLS, callSignature(oldCalls, newCalls), calls)
        else -> Classification(Outcome.IDENTICAL, "", emptyList())
    }
}

private fun failureOutcome(
    old: Throwable?,
    new: Throwable?,
): Outcome =
    when {
        old != null && new != null -> Outcome.BOTH_THREW
        new?.isTimeout() == true -> Outcome.NEW_TIMEOUT
        old?.isTimeout() == true -> Outcome.OLD_TIMEOUT
        new != null -> Outcome.NEW_THREW
        else -> Outcome.OLD_THREW
    }

private fun failureSignature(
    old: Throwable?,
    new: Throwable?,
): String =
    when {
        old != null && new != null -> "old ${old.signature()} / new ${new.signature()}"
        new?.isTimeout() == true -> "new timed out after ${TimedExecution.QUERY_TIMEOUT}"
        old?.isTimeout() == true -> "old timed out after ${TimedExecution.QUERY_TIMEOUT}"
        else -> requireNotNull(new ?: old).signature()
    }

private fun dataSignature(
    old: Map<String, Any?>,
    new: Map<String, Any?>,
): String {
    val (path, kind) = requireNotNull(firstDifference(old["data"], new["data"]))
    val errorAtPath = new.errors().any { error -> path.startsWith((error["path"] as? List<*>).orEmpty().joinToString("") { if (it is Int) "[$it]" else ".$it" }) }
    return if (errorAtPath) "$kind, new reports an error there" else kind
}

private fun errorPathsSignature(
    old: Map<String, Any?>,
    new: Map<String, Any?>,
): String {
    val onlyNew = new.errorPaths() - old.errorPaths().toSet()
    val onlyOld = old.errorPaths() - new.errorPaths().toSet()
    val messages =
        (
            new.errors().filter { it["path"].toString() in onlyNew }.map { "new: ${normalized(it["message"]?.toString())}" } +
                old.errors().filter { it["path"].toString() in onlyOld }.map { "old: ${normalized(it["message"]?.toString())}" }
        ).distinct().sorted()
    return "${onlyNew.size} only in new, ${onlyOld.size} only in old; ${messages.take(2).joinToString("; ")}"
}

private val GENERATED_RESOLVER_ERROR = Regex("Generated resolver error at (\\S+)")

// Engine2 by design takes a resolver-backed field from its parent's output when the parent supplies it; the old engine always calls the resolver.
private fun suppliedField(
    old: Map<String, Any?>,
    new: Map<String, Any?>,
    newCalls: List<String>,
): String? {
    val newErrorPaths = new.errorPaths().toSet()
    return old.errors().firstNotNullOfOrNull { error ->
        GENERATED_RESOLVER_ERROR.find(error["message"]?.toString().orEmpty())?.groupValues?.get(1)
            ?.takeIf { key -> error["path"].toString() !in newErrorPaths && newCalls.none { it.startsWith("$key args=") } }
    }
}

// The first point at which two response values differ, as a path and a structural description.
private fun firstDifference(
    old: Any?,
    new: Any?,
    path: String = "",
): Pair<String, String>? =
    when {
        old == new -> null
        old is Map<*, *> && new is Map<*, *> -> {
            val oldKeys = old.keys.map(Any?::toString).toSet()
            val newKeys = new.keys.map(Any?::toString).toSet()
            (oldKeys + newKeys).sorted().firstNotNullOfOrNull { key ->
                when (key) {
                    !in oldKeys -> "$path.$key" to "key only in new"
                    !in newKeys -> "$path.$key" to "key only in old"
                    else -> firstDifference(old[key], new[key], "$path.$key")
                }
            }
        }
        old is List<*> && new is List<*> ->
            if (old.size != new.size) {
                "$path[]" to "list size differs"
            } else {
                old.indices.firstNotNullOfOrNull { index -> firstDifference(old[index], new[index], "$path[$index]") }
            }
        old == null -> path to "null only in old"
        new == null -> path to "null only in new"
        else -> path to "value differs (${old::class.simpleName} vs ${new::class.simpleName})"
    }

// Calls one engine made that the other did not, as a multiset difference.
private fun callDifferences(
    oldCalls: List<String>,
    newCalls: List<String>,
): List<String> {
    val oldCounts = oldCalls.groupingBy { it }.eachCount()
    val newCounts = newCalls.groupingBy { it }.eachCount()
    return (oldCounts.keys + newCounts.keys).sorted().mapNotNull { call ->
        val delta = (newCounts[call] ?: 0) - (oldCounts[call] ?: 0)
        when {
            delta > 0 -> "new +$delta: $call"
            delta < 0 -> "old +${-delta}: $call"
            else -> null
        }
    }
}

// Distinguishes call-count differences per key from same-count calls that received different inputs.
private fun callSignature(
    oldCalls: List<String>,
    newCalls: List<String>,
): String {
    val oldByKey = oldCalls.groupBy { it.substringBefore(' ') }
    val newByKey = newCalls.groupBy { it.substringBefore(' ') }
    val kinds =
        (oldByKey.keys + newByKey.keys).mapNotNull { key ->
            val o = oldByKey[key].orEmpty()
            val n = newByKey[key].orEmpty()
            val kind = if (':' in key) key.substringBefore(':') else "resolver"
            when {
                o.size < n.size -> "$kind called more by new"
                o.size > n.size -> "$kind called more by old"
                o.sorted() != n.sorted() -> "$kind received different inputs"
                else -> null
            }
        }
    return kinds.distinct().sorted().joinToString(", ")
}

private fun Map<String, Any?>.errors(): List<Map<*, *>> = (this["errors"] as? List<*>).orEmpty().map { it as Map<*, *> }

private fun Map<String, Any?>.errorPaths(): List<String> = errors().map { it["path"].toString() }.sorted()

private fun Map<String, Any?>.errorMessages(): List<String> = errors().map { it["message"].toString() }.sorted()

private fun Throwable.isTimeout(): Boolean = generateSequence(this) { it.cause }.any { it is TimeoutCancellationException || it is TimeoutException }

private fun Throwable.signature(): String = generateSequence(this) { it.cause }.last().let { "${it.javaClass.simpleName}: ${normalized(it.message)}" }

// Replaces names and numbers so equivalent differences in different schemas share a signature.
private fun normalized(text: String?): String =
    text.orEmpty().lineSequence().first()
        .replace(Regex("""\b(Object|Query|Interface|Union|Input|Enum|Generated)[A-Za-z]*\d*\b"""), "<T>")
        .replace(Regex("""\b(field|value|arg|alias|query|v)\d+\b"""), "<f>")
        .replace(Regex("""\d+"""), "<n>")
        .take(160)

private infix fun <T> Set<T>.xor(other: Set<T>): Set<T> = (this - other) + (other - this)
