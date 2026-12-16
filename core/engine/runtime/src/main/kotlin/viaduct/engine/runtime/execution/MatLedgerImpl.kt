@file:Suppress("DEPRECATION")

package viaduct.engine.runtime.execution

import graphql.schema.GraphQLObjectType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.spi.MaterializedFieldValueReader
import viaduct.engine.api.spi.MaterializedFieldValueReader.ReadResult
import viaduct.engine.runtime.mat.KeyTree
import viaduct.engine.runtime.mat.Mat
import viaduct.engine.runtime.mat.MatLedger
import viaduct.engine.runtime.mat.MatPath
import viaduct.engine.runtime.mat.MatResult
import viaduct.engine.runtime.mat.subtreeAt
import viaduct.engine.runtime.result.ObjectEngineResult

/**
 * Stores the results produced by one [Mat] and reads fields from those results.
 *
 * # Concurrency notes
 * This implementation is safe for concurrent use.
 *
 * Concurrent requests for disjoint KeyTrees will be executed in parallel. This has the effect
 * that keys in a requested KeyTree will be materialized once, though surplus key materializations
 * (ie a resolver materializes fields that were not requested) may be inconsistent.
 * In these cases, the first writer of these fields win.
 *
 * If a requested KeyTree overlaps with concurrent materializations, the request materializes any
 * unreserved keys in parallel, then waits for the overlapping materializations to complete.
 *
 * @param mat The ledger calls this value when it needs to load missing fields.
 * @param fieldValueReader reads each field while walking down to the object at a [MatPath].
 */
internal class MatLedgerImpl(
    private val mat: Mat,
    private val fieldValueReader: MaterializedFieldValueReader,
) : MatLedger {
    /**
     * Guards the ledger's materialization state.
     *
     * Materialization runs outside this mutex. In-flight reservations serialize ordinary callers
     * while allowing nested execution to materialize disjoint selections.
     */
    private val mutex = Mutex()

    @Volatile
    private var state: State = State()

    /**
     * Records the result available when this ledger is created.
     *
     * Initialization is optional, may happen at most once, and must precede materialization.
     */
    fun initialize(result: MatResult) {
        // Nothing else can hold the mutex yet, because the ledger is initialized before it is shared.
        check(mutex.tryLock()) { "Mat ledger for $mat is already in use" }
        try {
            checkUninitializedUnsafe()
            state = state.record(result)
        } finally {
            mutex.unlock()
        }
        result.launchAfterRecord()
    }

    /**
     * Invokes [mat] to create and record this ledger's first result.
     *
     * Unlike [initialize], this keeps the initial invocation behind the same boundary used by
     * later materializations.
     */
    suspend fun materializeInitial(
        requested: KeyTree,
        selectionHandle: EngineExecutionContext.ExecutionHandle,
    ): MatResult {
        val reservation = mutex.withLock {
            checkUninitializedUnsafe()
            reserveUnsafe(requested)
        }
        return invokeAndRecord(reservation, selectionHandle)
    }

    /**
     * Invokes [mat] outside [mutex], then publishes the result and wakes waiting callers.
     *
     * A Mat may re-enter this ledger through nested graph work, so invoking it while holding the
     * mutex can deadlock.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun invokeAndRecord(
        reservation: Pending,
        selectionHandle: EngineExecutionContext.ExecutionHandle,
    ): MatResult {
        val result = try {
            mat(reservation.requested, selectionHandle)
        } catch (failure: Exception) {
            completeFailure(reservation, failure)
            throw failure
        }
        completeSuccess(reservation, result)
        return result
    }

    /** Publishes a completed materialization, starts its follow-up work, and wakes its waiters. */
    private suspend fun completeSuccess(
        reservation: Pending,
        result: MatResult,
    ) {
        /**
         * A Mat may finish at the same moment its request is canceled.
         *
         * For example:
         * 1. Callers A and B both call ensureCoverage. Caller A starts the Mat while caller B waits.
         * 2. The Mat returns a result.
         * 3. Caller A's coroutine is canceled before the result is saved.
         *
         * In this case, we must still save the result and wake caller B. NonCancellable lets this
         * block finish even though caller A was canceled.
         */
        withContext(NonCancellable) {
            mutex.withLock {
                check(state.pendings.any { it === reservation })
                state = state.record(result).remove(reservation)
            }
            try {
                result.launchAfterRecord()
            } finally {
                reservation.completion.complete(Unit)
            }
        }
    }

    /** Clears a failed materialization and wakes its waiters. See [completeSuccess]. */
    private suspend fun completeFailure(
        reservation: Pending,
        failure: Throwable,
    ) {
        withContext(NonCancellable) {
            mutex.withLock {
                check(state.pendings.any { it === reservation })
                state = state.remove(reservation)
            }
            reservation.completion.completeExceptionally(failure)
        }
    }

    /**
     * Materializes any uncovered parts of a KeyTree.
     *
     * If [mat] returns failed coverage, later reads of that coverage rethrow the materialization
     * error from the field that consumes it. Exceptions thrown directly by [mat] propagate to
     * the caller.
     *
     * @param requested is the selection shape requested at the ledger root.
     * @param selectionHandle is the execution scope that supplied the requested selections.
     * @throws Exception when [mat] throws instead of returning a [MatResult].
     */
    override suspend fun ensureCoverage(
        requested: KeyTree,
        selectionHandle: EngineExecutionContext.ExecutionHandle,
    ) {
        while (true) {
            if (!covers(requested)) inspectReturnedCoverage()
            val action = mutex.withLock {
                buildCoverageActionUnsafe(requested)
            }
            when (action) {
                CoverageAction.Complete -> return
                is CoverageAction.Await -> action.promise.await()
                is CoverageAction.Invoke -> invokeAndRecord(action.pending, selectionHandle)
            }
        }
    }

    override fun covers(requested: KeyTree): Boolean = requested.isCoveredBy(state.coverage)

    /** Chooses the next coverage action after the caller has locked [mutex]. */
    private fun buildCoverageActionUnsafe(requested: KeyTree): CoverageAction {
        val missing = requested - state.coverage
        if (missing.isEmpty()) {
            return CoverageAction.Complete
        }

        val unreserved = state.pendings.fold(missing) { remaining, pending ->
            remaining - pending.requested
        }
        if (!unreserved.isEmpty()) {
            return CoverageAction.Invoke(reserveUnsafe(unreserved))
        }

        val overlapping = checkNotNull(
            state.pendings.firstOrNull { missing - it.requested != missing }
        )
        return CoverageAction.Await(overlapping.completion)
    }

    /**
     * Adds the selections that recorded results returned without being asked for. Returns false
     * when every result was already inspected.
     *
     * The walk can suspend on lazily read data, so it runs outside [mutex]; holding the mutex
     * would block [completeSuccess] from publishing a result the walk may be waiting for. A walk
     * that fails adds no coverage, so one broken field does not fail reads of other fields.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun inspectReturnedCoverage(): Boolean {
        if (state.results.none { it.needsInspection }) return false
        val uninspected = state.results.filter { it.needsInspection }
        val walked = uninspected.map { recorded ->
            val returned = try {
                recorded.result.returnedCoverage?.invoke() ?: KeyTree.empty
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KeyTree.empty
            }
            recorded.result to returned
        }
        return mutex.withLock {
            val current = state
            var coverage = current.coverage
            var changed = false
            val results = current.results.map { recorded ->
                val returned = walked.firstOrNull { it.first === recorded.result }?.second
                if (returned == null || !recorded.needsInspection) {
                    recorded
                } else {
                    changed = true
                    coverage += returned
                    Recorded(recorded.result, returned)
                }
            }
            if (changed) state = current.copy(results = results, coverage = coverage)
            changed
        }
    }

    /** Registers one [Pending] after the caller has locked [mutex]. */
    private fun reserveUnsafe(requested: KeyTree): Pending {
        check(!requested.isEmpty())
        val pending = Pending(requested)
        state = state.add(pending)
        return pending
    }

    /** Verifies initial materialization has not begun after the caller has locked [mutex]. */
    private fun checkUninitializedUnsafe() {
        check(state.results.isEmpty() && state.pendings.isEmpty()) {
            "Mat ledger for $mat is already initialized"
        }
    }

    /**
     * Finds the object to read [key] from.
     *
     * The ledger can hold several results for its root object; this uses one that includes [key].
     * Throws if that result failed.
     *
     * @param path is the path from the ledger's root object to the object that holds [key].
     * @param key is the field to read.
     */
    override suspend fun resolveSource(
        path: MatPath,
        key: ObjectEngineResult.Key,
    ): MatLedger.Source {
        var snapshot = state
        val expectedRootType = snapshot.rootType ?: path.rootType
        requireMaterializedType(path.rootType, expectedRootType)

        // The first result in order wins, including one that only returned the key without being
        // asked. Returned coverage is inspected only when an earlier result might hold the key.
        if (needsInspection(snapshot, path, key)) {
            inspectReturnedCoverage()
            snapshot = state
        }
        val result = requireMaterializedNotNull(resultFor(snapshot, path, key)) {
            "no mat result of $mat covers key `$key` at path ${path.segments.map { it.key }}"
        }
        return checkNotNull(
            readSource(result, path, expectedRootType) { source, field ->
                fieldValueReader.read(source, field.name, field.responseKey)
            }
        )
    }

    override fun resolveSourceIfReady(
        path: MatPath,
        key: ObjectEngineResult.Key
    ): MatLedger.Source? {
        val snapshot = state
        val expectedRootType = snapshot.rootType ?: path.rootType
        requireMaterializedType(path.rootType, expectedRootType)
        if (needsInspection(snapshot, path, key)) return null
        val result = resultFor(snapshot, path, key) ?: return null
        return readSource(result, path, expectedRootType) { source, field ->
            fieldValueReader.readIfReady(source, field.name, field.responseKey)
        }
    }

    private fun needsInspection(
        snapshot: State,
        path: MatPath,
        key: ObjectEngineResult.Key
    ): Boolean {
        val firstAsked = snapshot.results.indexOfFirst { it.result.coverage.subtreeAt(path).containsKey(path.terminalType, key) }
        val earlier = if (firstAsked < 0) snapshot.results else snapshot.results.subList(0, firstAsked)
        return earlier.any { it.needsInspection }
    }

    private fun resultFor(
        snapshot: State,
        path: MatPath,
        key: ObjectEngineResult.Key
    ): MatResult? =
        snapshot.results.firstOrNull { recorded ->
            recorded.result.coverage.subtreeAt(path).containsKey(path.terminalType, key) ||
                recorded.returned?.subtreeAt(path)?.containsKey(path.terminalType, key) == true
        }?.result

    private inline fun readSource(
        matResult: MatResult,
        path: MatPath,
        expectedRootType: GraphQLObjectType,
        read: (EngineObjectData, ObjectEngineResult.Key) -> ReadResult?,
    ): MatLedger.Source? {
        var source: Any? = matResult.source.getOrThrow() ?: return MatLedger.Source.Resolved(null)
        var expectedType = expectedRootType
        for (segment in path.segments) {
            val eod = requireMaterializedNotNull(source as? EngineObjectData) {
                "mat result of $mat diverged: expected object " +
                    "at `${segment.key.responseKey}`, found ${source?.let { it::class.simpleName }}"
            }
            requireMaterializedType(eod, expectedType)
            val value = read(eod, segment.key) ?: return null
            if (value.fieldIsMissing) return MatLedger.Source.Missing
            source = value.value
            for (index in segment.indices) {
                val list = requireMaterializedNotNull(source as? List<*>) {
                    "mat result of $mat diverged: expected list at `${segment.key.responseKey}`"
                }
                if (index >= list.size) {
                    throw materializationException(
                        "mat result of $mat diverged: list at " +
                            "`${segment.key.responseKey}` has ${list.size} items, expected index $index"
                    )
                }
                source = list[index]
            }
            if (source == null) return MatLedger.Source.Resolved(null)
            expectedType = segment.type
        }
        val eod = requireMaterializedNotNull(source as? EngineObjectData) {
            "mat result of $mat diverged: expected object, " +
                "found ${source?.let { it::class.simpleName }}"
        }
        requireMaterializedType(eod, expectedType)
        return MatLedger.Source.Resolved(eod)
    }

    private fun requireMaterializedType(
        source: EngineObjectData,
        expectedType: GraphQLObjectType,
    ) = requireMaterializedType(source.type, expectedType)

    private fun requireMaterializedType(
        actualType: GraphQLObjectType,
        expectedType: GraphQLObjectType,
    ) {
        if (actualType.name != expectedType.name) {
            throw materializationException(
                "mat result of $mat diverged: expected object of type " +
                    "`${expectedType.name}`, found `${actualType.name}`"
            )
        }
    }

    /**
     * Returns the selection subtree available at a member path, unioned across mat results.
     *
     * @param path is the path to the object whose available selections should be returned.
     */
    override suspend fun subtreeAt(path: MatPath): KeyTree {
        inspectReturnedCoverage()
        return state.coverage.subtreeAt(path)
    }

    /** A recorded result, and the selections it returned without being asked once they are known. */
    private class Recorded(
        val result: MatResult,
        val returned: KeyTree? = null,
    ) {
        val needsInspection: Boolean get() = returned == null && result.returnedCoverage != null
    }

    private data class State(
        val results: List<Recorded> = emptyList(),
        val coverage: KeyTree = KeyTree.empty,
        val rootType: GraphQLObjectType? = null,
        val pendings: List<Pending> = emptyList(),
    ) {
        fun record(result: MatResult): State =
            copy(
                results = results + Recorded(result),
                coverage = coverage + result.coverage,
                rootType = rootType ?: result.source.getOrNull()?.type,
            )

        fun remove(pending: Pending): State = copy(pendings = pendings.filterNot { it === pending })

        fun add(pending: Pending): State = copy(pendings = pendings + pending)
    }

    private class Pending(
        val requested: KeyTree,
        val completion: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private sealed interface CoverageAction {
        data object Complete : CoverageAction

        data class Await(val promise: CompletableDeferred<Unit>) : CoverageAction

        data class Invoke(val pending: Pending) : CoverageAction
    }
}
