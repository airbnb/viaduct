@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import graphql.ExecutionResult
import graphql.GraphQL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import viaduct.dataloader.BatchLoaderEnvironment
import viaduct.dataloader.InternalDataLoader
import viaduct.dataloader.MappedBatchLoadFn
import viaduct.dataloader.NextTickDispatcher
import viaduct.engine.airbnb.EngineGraphQLJavaCompat
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockExecutorCodeInjector
import viaduct.engine.runtime.context.CompositeLocalContext
import viaduct.engine.runtime.context.DispatcherLocalContext
import viaduct.engine.runtime.execution.DefaultCoroutineInterop
import viaduct.service.api.ExecutionInput
import viaduct.service.api.SchemaId
import viaduct.service.api.spi.FlagManager
import viaduct.service.runtime.SchemaConfiguration
import viaduct.service.runtime.StandardViaduct
import viaduct.service.runtime.toScopeConfig

/** Batching of one request-scoped loader by the GraphQL executions that a resolver nests in its request. */
class Engine2SharedDispatcherTest {
    /** The dispatcher a host passes to a nested execution. */
    enum class NestedDispatcher { CALLER, HOST_REQUEST }

    /** How the top-level execution starts: with the request's engine context on the base or a scoped schema, or without it. */
    enum class Entry { HOST, SCOPED_HOST, VIADUCT_EXECUTE }

    @ParameterizedTest(name = "nested on {0}, depth {1}")
    @CsvSource("CALLER, 1", "CALLER, 2", "HOST_REQUEST, 1", "HOST_REQUEST, 2")
    fun `sibling nested executions share a batch`(
        nestedDispatcher: NestedDispatcher,
        depth: Int,
    ): Unit =
        runBlocking {
            val request = Request(engine(), nestedDispatcher)

            val result = withTimeout(TIMEOUT_MILLIS) { request.execute("{ siblings(depth: $depth) }") }

            assertEquals(emptyList(), result.errors)
            assertEquals(mapOf("siblings" to "value 1, value 2"), result.getData<Map<String, Any?>>())
            assertEquals(listOf(setOf(1, 2)), request.batches.toList())
            assertEquals(List(2) { request.siblingsDispatcher }, request.loadDispatchers.toList())
        }

    @ParameterizedTest
    @EnumSource
    fun `nested executions share a dispatcher whichever way their request starts`(entry: Entry): Unit =
        runBlocking {
            lateinit var topLevelDispatcher: Any
            val request = Request(
                engine(),
                NestedDispatcher.CALLER,
                entry = entry,
                outer = {
                    topLevelDispatcher = currentCoroutineContext()[ContinuationInterceptor]!!
                    runTogether { executeNested(it) }.joinToString { it.getOrThrow() }
                },
            )

            val data = withTimeout(TIMEOUT_MILLIS) { request.start("{ outer }") }

            if (entry == Entry.SCOPED_HOST) assertNotSame(request.hostEngine, request.fullSchemaEngine)
            assertEquals(mapOf("outer" to "value 1, value 2, value 3"), data)
            assertEquals(listOf(setOf(1, 2, 3)), request.batches.toList())
            assertEquals(List(3) { request.batchDispatchers.single() }, request.loadDispatchers.toList())
            // Viaduct.execute does not see the engine context that the host passes to nested executions.
            assertEquals(entry != Entry.VIADUCT_EXECUTE, request.batchDispatchers.single() === topLevelDispatcher)
        }

    /** The hang is a known limitation of a shared dispatcher (VIADUCT-1485), not a goal: update this test if blocking becomes safe. */
    @ParameterizedTest(name = "nested on {0}, started by {1}")
    @CsvSource("CALLER, HOST", "HOST_REQUEST, HOST", "HOST_REQUEST, SCOPED_HOST", "HOST_REQUEST, VIADUCT_EXECUTE")
    fun `a resolver that blocks on a nested load hangs if they share a dispatcher`(
        nestedDispatcher: NestedDispatcher,
        entry: Entry,
    ): Unit =
        runBlocking {
            val hangs = entry != Entry.VIADUCT_EXECUTE
            val request = Request(
                engine(),
                nestedDispatcher,
                entry = entry,
                outer = {
                    runBlocking {
                        withTimeoutOrNull(if (hangs) 1_000 else TIMEOUT_MILLIS / 2) { executeNested("{ loads(key: 1) }").value("loads") }
                    } ?: "gave up after batches $batches"
                },
            )

            val data = withTimeout(TIMEOUT_MILLIS) { request.start("{ outer }") }

            assertEquals(mapOf("outer" to if (hangs) "gave up after batches []" else "value 1"), data)
        }

    @ParameterizedTest(name = "nested on {0}, started by {1}")
    @CsvSource("CALLER, HOST", "HOST_REQUEST, HOST", "CALLER, VIADUCT_EXECUTE", "HOST_REQUEST, VIADUCT_EXECUTE")
    fun `concurrent requests keep separate dispatchers`(
        nestedDispatcher: NestedDispatcher,
        entry: Entry,
    ): Unit =
        runBlocking {
            val engine = engine()
            val requests = List(2) { Request(engine, nestedDispatcher, entry = entry) }

            withTimeout(TIMEOUT_MILLIS) { requests.map { async { it.start("{ siblings(depth: 1) }") } }.awaitAll() }

            requests.forEach { assertEquals(listOf(setOf(1, 2)), it.batches.toList()) }
            val (first, second) = requests.map { it.batchDispatchers.single() }
            assertNotSame(first, second)
        }

    @Test
    fun `an execution can still load after the execution that opened the dispatcher ends`(): Unit =
        runBlocking {
            val request = Request(engine(), NestedDispatcher.HOST_REQUEST)

            val result = withTimeout(TIMEOUT_MILLIS) {
                val opener = async { request.execute("{ opener }") }
                request.openerStarted.await()
                val other = async { request.execute("{ afterOpener }") }
                request.otherStarted.await()
                opener.await()
                request.openerEnded.complete(Unit)
                other.await()
            }

            assertEquals(emptyList(), result.errors)
            assertEquals(mapOf("afterOpener" to "value 1"), result.getData<Map<String, Any?>>())
        }

    @Test
    fun `the dispatcher ends with the last execution, and the next execution opens another`() {
        val shared = SharedRequestDispatcher()
        val owners = mutableListOf<Job>()

        fun join(execution: Job) = shared.join(execution, fail = { throw it }) { owner -> NextTickDispatcher(parentJob = owner).also { owners += owner } }
        val (first, second, later) = List(3) { Job() }

        val dispatcher = join(first)
        assertSame(dispatcher, join(second))
        first.cancel()
        assertTrue(owners.single().isActive)
        second.cancel()
        assertTrue(owners.single().isCancelled)

        assertNotSame(dispatcher, join(later))
        assertTrue(owners.last().isActive)
        later.cancel()
        assertTrue(owners.last().isCancelled)
    }

    @Test
    fun `a failure under a closed dispatcher fails the execution that reopened it and every later one`() {
        val shared = SharedRequestDispatcher()
        val dispatchers = mutableListOf<NextTickDispatcher>()
        val release = CompletableDeferred<Unit>()
        lateinit var callback: Job

        fun join(
            execution: Job,
            received: MutableList<Throwable>,
        ) = shared.join(execution, fail = { received += it }) { owner ->
            if (dispatchers.isEmpty()) {
                callback = CoroutineScope(owner).launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { release.await() } }
            }
            NextTickDispatcher(parentJob = owner).also { dispatchers += it }
        }
        val (opener, reopener, later) = List(3) { Job() }
        val (openerFailures, reopenerFailures, laterFailures) = List(3) { mutableListOf<Throwable>() }
        val failure = AssertionError(FAILURE)

        join(opener, openerFailures)
        opener.cancel()
        join(reopener, reopenerFailures)
        shared.failExecutions(callback, failure)
        reopener.cancel()
        join(later, laterFailures)

        assertEquals(3, dispatchers.distinct().size)
        assertEquals(emptyList(), openerFailures)
        assertSame(failure, reopenerFailures.single())
        assertSame(failure, laterFailures.single())
        later.cancel()
        release.complete(Unit)
    }

    @Test
    fun `only a failure under the shared dispatcher's own job fails the joined executions`() {
        val shared = SharedRequestDispatcher()
        val executions = List(2) { Job() }
        val failures = List(2) { mutableListOf<Throwable>() }
        lateinit var owner: Job
        executions.zip(failures) { execution, received ->
            shared.join(execution, fail = { received += it }) { NextTickDispatcher(parentJob = it).also { _ -> owner = it } }
        }
        val failure = AssertionError(FAILURE)

        shared.failExecutions(Job(executions.first()), failure)
        assertTrue(failures.all { it.isEmpty() }, failures.toString())

        shared.failExecutions(Job(SupervisorJob(owner)), failure)
        failures.forEach { assertSame(failure, it.single()) }

        executions.forEach { it.cancel() }
    }

    @ParameterizedTest
    @EnumSource
    fun `an ordinary batch exception fails every caller in the batch and a later batch still runs`(nestedDispatcher: NestedDispatcher): Unit =
        runBlocking {
            val request = Request(
                engine(),
                nestedDispatcher,
                onBatch = { keys -> if (4 !in keys) throw IllegalStateException(FAILURE) },
                outer = {
                    val outcomes = runTogether { executeNested(it) }
                    outcomes.forEach { assertTrue(it.exceptionOrNull()?.message.orEmpty().contains(FAILURE), it.toString()) }
                    executeNested("{ loads(key: 4) }").value("loads")
                },
            )

            val result = withTimeout(TIMEOUT_MILLIS) { request.execute("{ outer }") }

            assertEquals(emptyList(), result.errors)
            assertEquals(mapOf("outer" to "value 4"), result.getData<Map<String, Any?>>())
            assertEquals(listOf(setOf(1, 2, 3), setOf(4)), request.batches.toList())
            assertEquals(1, request.batchDispatchers.distinct().size)
        }

    @ParameterizedTest(name = "nested on {0}, opener leaves first {1}")
    @CsvSource("CALLER, false", "CALLER, true", "HOST_REQUEST, false", "HOST_REQUEST, true")
    fun `an uncaught batch failure ends the request when its resolver handles each nested execution separately`(
        nestedDispatcher: NestedDispatcher,
        openerLeaves: Boolean,
    ): Unit =
        runBlocking {
            val release = CompletableDeferred<Unit>()
            val request = Request(
                engine(),
                nestedDispatcher,
                onBatch = {
                    release.await()
                    throw AssertionError(FAILURE)
                },
                outer = {
                    runTogether(openerLeaves, release) { executeNested(it) }
                    "handled"
                },
            )

            val result = withTimeout(TIMEOUT_MILLIS) { runCatching { supervisorScope { request.execute("{ outer }") } } }

            assertTrue(result.exceptionOrNull().isBatchError(), result.toString())
            assertEquals(listOf(setOf(1, 2, 3)), request.batches.toList())
            assertEquals(4, request.executions.size)
            withTimeout(TIMEOUT_MILLIS) { request.executions.forEach { execution -> runCatching { execution.await() } } }
        }

    @ParameterizedTest(name = "opener leaves first {0}")
    @ValueSource(booleans = [false, true])
    fun `an uncaught batch failure fails every execution on the dispatcher, nested or not`(openerLeaves: Boolean): Unit =
        runBlocking {
            val release = CompletableDeferred<Unit>()
            val request = Request(engine(), NestedDispatcher.HOST_REQUEST, onBatch = {
                release.await()
                throw AssertionError(FAILURE)
            })

            val outcomes = withTimeout(TIMEOUT_MILLIS) { request.runTogether(openerLeaves, release) { request.execute(it) } }

            assertEquals(listOf(setOf(1, 2, 3)), request.batches.toList())
            val (left, failed) = outcomes.partition { it.isSuccess }
            assertEquals(if (openerLeaves) listOf("left") else emptyList(), left.map { it.getOrThrow() })
            failed.forEach { assertTrue(it.exceptionOrNull().isBatchError(), it.toString()) }

            // The request's loader still caches the keys of the failed batch, so waiting for one would never end.
            val later = runCatching { withTimeout(TIMEOUT_MILLIS / 2) { supervisorScope { request.execute("{ loads(key: 1) }") } } }
            assertTrue(later.exceptionOrNull().isBatchError(), later.toString())
            assertEquals(1, request.batches.size)
        }

    @Test
    fun `an execution that starts after every execution left a failing batch does not wait for its keys`(): Unit =
        runBlocking {
            val batchStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val request = Request(engine(), NestedDispatcher.HOST_REQUEST, onBatch = {
                batchStarted.complete(Unit)
                withContext(NonCancellable) { release.await() }
                throw AssertionError(FAILURE)
            })

            val later = withTimeout(TIMEOUT_MILLIS) {
                val opener = launch { request.execute("{ loads(key: 1) }") }
                batchStarted.await()
                opener.cancelAndJoin()
                release.complete(Unit)
                runCatching { supervisorScope { request.execute("{ loads(key: 1) }") } }
            }

            assertTrue(later.exceptionOrNull().isBatchError(), later.toString())
        }

    @Test
    fun `a batch that fails after its dispatcher closed fails the execution that reopened it and a later one`(): Unit =
        runBlocking {
            val batchStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val request = Request(engine(), NestedDispatcher.HOST_REQUEST, onBatch = {
                batchStarted.complete(Unit)
                withContext(NonCancellable) { release.await() }
                throw AssertionError(FAILURE)
            })

            val outcomes = withTimeout(TIMEOUT_MILLIS) {
                val opener = launch { request.execute("{ loads(key: 1) }") }
                batchStarted.await()
                opener.cancelAndJoin()
                val reopener = async { runCatching { supervisorScope { request.execute("{ afterOpener }") } } }
                request.otherStarted.await()
                release.complete(Unit)
                listOf(reopener.await(), runCatching { supervisorScope { request.execute("{ loads(key: 2) }") } })
            }

            assertNotSame(request.batchDispatchers.single(), request.otherStarted.await())
            outcomes.forEach { assertTrue(it.exceptionOrNull().isBatchError(), it.toString()) }
        }

    @Test
    fun `an uncaught batch failure does not affect a concurrent request`(): Unit =
        runBlocking {
            val engine = engine()
            val otherBatchStarted = CompletableDeferred<Unit>()
            val failed = CompletableDeferred<Unit>()
            val failing = Request(engine, NestedDispatcher.HOST_REQUEST, onBatch = {
                otherBatchStarted.await()
                throw AssertionError(FAILURE)
            })
            val other = Request(engine, NestedDispatcher.HOST_REQUEST, onBatch = {
                otherBatchStarted.complete(Unit)
                failed.await()
            })

            withTimeout(TIMEOUT_MILLIS) {
                val otherOutcomes = async { other.runTogether { other.execute(it) } }
                assertTrue(failing.runTogether { failing.execute(it) }.all { it.exceptionOrNull().isBatchError() })
                failed.complete(Unit)
                assertEquals(listOf("value 1", "value 2", "value 3"), otherOutcomes.await().map { it.getOrThrow() })
            }
        }

    @ParameterizedTest
    @EnumSource
    fun `cancelling the execution that opened a batch leaves its siblings running`(nestedDispatcher: NestedDispatcher): Unit =
        runBlocking {
            val batchStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val request = Request(
                engine(),
                nestedDispatcher,
                onBatch = {
                    batchStarted.complete(Unit)
                    release.await()
                },
                outer = {
                    coroutineScope {
                        val opener = async { executeNested("{ opens(leave: false) }") }
                        val siblings = listOf(2, 3).map { async { executeNested("{ joins(key: $it) }").value("joins") } }
                        batchStarted.await()
                        opener.cancelAndJoin()
                        release.complete(Unit)
                        siblings.awaitAll().joinToString()
                    }
                },
            )

            val result = withTimeout(TIMEOUT_MILLIS) { request.execute("{ outer }") }

            assertEquals(emptyList(), result.errors)
            assertEquals(mapOf("outer" to "value 2, value 3"), result.getData<Map<String, Any?>>())
            assertEquals(listOf(setOf(1, 2, 3)), request.batches.toList())
        }

    @ParameterizedTest
    @EnumSource
    fun `cancelling the outermost execution cancels a batch that nested executions share`(nestedDispatcher: NestedDispatcher): Unit =
        runBlocking {
            val batchStarted = CompletableDeferred<Unit>()
            val batchCancelled = CompletableDeferred<Unit>()
            val request = Request(engine(), nestedDispatcher, onBatch = {
                batchStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    batchCancelled.complete(Unit)
                }
            })

            withTimeout(TIMEOUT_MILLIS) {
                val execution = launch { request.execute("{ siblings(depth: 2) }") }
                batchStarted.await()
                execution.cancelAndJoin()
                batchCancelled.await()
            }
        }

    private fun engine(): StandardViaduct =
        StandardViaduct.Builder()
            .withTenantModuleInjectorFactory(MockExecutorCodeInjector(module.mockExecutorRegistry))
            .withExecutorRegistryConfigSources(listOf(module.toModuleConfigSource()))
            .withSchemaConfiguration(SchemaConfiguration.fromSdl(SDL, setOf(SchemaConfiguration.ScopeConfig.Base, SCOPED.toScopeConfig())))
            .withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_ENABLED
            }).build()

    private val module = EngineTestModule(SDL) {
        field("Query" to "siblings") {
            resolver {
                fn { arguments, _, _, _, context ->
                    val request = context.requestContext as Request
                    request.siblingsDispatcher = currentCoroutineContext()[ContinuationInterceptor]
                    val depth = arguments.getValue("depth") as Int
                    if (depth > 1) {
                        request.executeNested("{ siblings(depth: ${depth - 1}) }").value("siblings")
                    } else {
                        coroutineScope {
                            listOf("first", "second").map { async { request.executeNested("{ $it }").value(it) } }.awaitAll().joinToString()
                        }
                    }
                }
            }
        }
        field("Query" to "first") {
            resolver { fn { _, _, _, _, context -> (context.requestContext as Request).loadFirst() } }
        }
        field("Query" to "second") {
            resolver { fn { _, _, _, _, context -> (context.requestContext as Request).loadSecond() } }
        }
        field("Query" to "outer") {
            resolver { fn { _, _, _, _, context -> (context.requestContext as Request).run { outer() } } }
        }
        field("Query" to "opens") {
            resolver { fn { arguments, _, _, _, context -> (context.requestContext as Request).openBatch(arguments.getValue("leave") as Boolean) } }
        }
        field("Query" to "joins") {
            resolver { fn { arguments, _, _, _, context -> (context.requestContext as Request).joinBatch(arguments.getValue("key") as Int) } }
        }
        field("Query" to "loads") {
            resolver { fn { arguments, _, _, _, context -> (context.requestContext as Request).load(arguments.getValue("key") as Int) } }
        }
        field("Query" to "opener") {
            resolver {
                fn { _, _, _, _, context ->
                    val request = context.requestContext as Request
                    request.openerStarted.complete(Unit)
                    request.otherStarted.await()
                    "opened"
                }
            }
        }
        field("Query" to "afterOpener") {
            resolver {
                fn { _, _, _, _, context ->
                    val request = context.requestContext as Request
                    request.otherStarted.complete(currentCoroutineContext()[ContinuationInterceptor])
                    request.openerEnded.await()
                    request.load(1)
                }
            }
        }
    }

    /** A host request: one engine context, dispatcher and loader for every GraphQL execution in it. */
    private class Request(
        private val viaduct: StandardViaduct,
        private val nestedDispatcher: NestedDispatcher,
        private val entry: Entry = Entry.HOST,
        private val onBatch: suspend (Set<Int>) -> Unit = {},
        val outer: suspend Request.() -> String = { error("No outer resolver") },
    ) {
        var siblingsDispatcher: ContinuationInterceptor? = null
        val loadDispatchers = CopyOnWriteArrayList<ContinuationInterceptor?>()
        val batches = CopyOnWriteArrayList<Set<Int>>()
        val executions = CopyOnWriteArrayList<CompletableFuture<ExecutionResult>>()
        val batchDispatchers = CopyOnWriteArrayList<Any?>()
        val openerStarted = CompletableDeferred<Unit>()
        val otherStarted = CompletableDeferred<ContinuationInterceptor?>()
        val openerEnded = CompletableDeferred<Unit>()

        private val hostDispatcher = NextTickDispatcher()
        private val engineContext: EngineExecutionContext = viaduct.createEngineExecutionContext(if (entry == Entry.SCOPED_HOST) SCOPED else SchemaId.Base, this)
        val hostEngine: GraphQL = (engineContext.engine as EngineGraphQLJavaCompat).getGraphQL()
        val fullSchemaEngine: GraphQL = viaduct.engineRegistry.getFullSchemaGraphQLEngine_DONOTUSE()
        private val joiners = AtomicInteger()
        private val joinersStarted = CompletableDeferred<Unit>()
        private val batchOpened = CompletableDeferred<Unit>()
        private val secondStarted = CompletableDeferred<Unit>()
        private val firstQueued = CompletableDeferred<Unit>()
        private val loader = InternalDataLoader.newMappedLoader<Int, String, Int>(
            object : MappedBatchLoadFn<Int, String> {
                override suspend fun load(
                    keys: Set<Int>,
                    env: BatchLoaderEnvironment<Int>,
                ): Map<Int, String?> {
                    batchDispatchers += currentCoroutineContext()[ContinuationInterceptor]
                    batches += keys.toSet()
                    onBatch(keys)
                    return keys.associateWith { "value $it" }
                }
            },
        )

        suspend fun start(query: String): Map<String, Any?>? =
            if (entry == Entry.VIADUCT_EXECUTE) {
                viaduct.execute(ExecutionInput.create(query, requestContext = this), SchemaId.Base).also { assertEquals(emptyList(), it.errors) }.getData()
            } else {
                execute(query).also { assertEquals(emptyList(), it.errors) }.getData()
            }

        suspend fun execute(query: String): ExecutionResult =
            DefaultCoroutineInterop.enterThreadLocalCoroutineContext(currentCoroutineContext()) { executeOn(hostDispatcher, query, hostEngine) }.await()

        suspend fun executeNested(query: String): ExecutionResult =
            executeOn(
                when (nestedDispatcher) {
                    NestedDispatcher.CALLER -> currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
                    NestedDispatcher.HOST_REQUEST -> hostDispatcher
                },
                query,
                fullSchemaEngine,
            )

        /**
         * Runs three executions that load keys 1 to 3 at the same time and returns how each ended. If [openerLeaves], the one
         * that opens the batch gives up its load and ends before [release] completes.
         */
        suspend fun runTogether(
            openerLeaves: Boolean = false,
            release: CompletableDeferred<Unit> = CompletableDeferred(),
            execute: suspend (String) -> ExecutionResult,
        ): List<Result<String>> =
            supervisorScope {
                val opener = async { runCatching { supervisorScope { execute("{ opens(leave: $openerLeaves) }") }.value("opens") } }
                val joiners = listOf(2, 3).map { async { runCatching { supervisorScope { execute("{ joins(key: $it) }") }.value("joins") } } }
                if (openerLeaves) opener.await()
                release.complete(Unit)
                (listOf(opener) + joiners).awaitAll()
            }

        suspend fun openBatch(leave: Boolean): String? {
            joinersStarted.await()
            return coroutineScope {
                val value = async(start = CoroutineStart.UNDISPATCHED) { load(1) }
                batchOpened.complete(Unit)
                if (leave) {
                    value.cancel()
                    "left"
                } else {
                    value.await()
                }
            }
        }

        suspend fun joinBatch(key: Int): String? {
            if (joiners.incrementAndGet() == 2) joinersStarted.complete(Unit)
            batchOpened.await()
            return load(key)
        }

        private suspend fun executeOn(
            dispatcher: CoroutineDispatcher,
            query: String,
            engine: GraphQL,
        ): ExecutionResult =
            engine.executeAsync(
                graphql.ExecutionInput.newExecutionInput()
                    .query(query)
                    .context(this)
                    .localContext(CompositeLocalContext.withContexts(engineContext, DispatcherLocalContext(dispatcher)))
                    .build(),
            ).also { executions += it }
                .thenApply { it } // Cancelling the caller must not complete the recorded future.
                .await()

        suspend fun load(key: Int): String? {
            loadDispatchers += currentCoroutineContext()[ContinuationInterceptor]
            return loader.load(key)
        }

        suspend fun loadFirst(): String? {
            secondStarted.await()
            return coroutineScope {
                val value = async(start = CoroutineStart.UNDISPATCHED) { load(1) }
                firstQueued.complete(Unit)
                value.await()
            }
        }

        suspend fun loadSecond(): String? {
            secondStarted.complete(Unit)
            firstQueued.await()
            return load(2)
        }
    }

    private companion object {
        val SCOPED = SchemaId.Scoped("scoped", setOf("scoped"))
        const val TIMEOUT_MILLIS = 10_000L
        const val FAILURE = "batch failed"
        const val SDL =
            """
            extend type Query @scope(to: ["scoped"]) {
                siblings(depth: Int!): String @resolver
                first: String @resolver
                second: String @resolver
                outer: String @resolver
                opens(leave: Boolean!): String @resolver
                joins(key: Int!): String @resolver
                loads(key: Int!): String @resolver
                opener: String @resolver
                afterOpener: String @resolver
            }
            """

        fun Throwable?.isBatchError() = generateSequence(this) { it.cause }.any { it is AssertionError && it.message == FAILURE }

        fun ExecutionResult.value(field: String): String {
            check(errors.isEmpty()) { errors.toString() }
            return getData<Map<String, Any?>>().getValue(field) as String
        }
    }
}
