@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime.execution

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.api.Engine
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.ExecutionInput
import viaduct.engine.api.IncrementalExecutionResult
import viaduct.engine.api.ResolveSelectionSetOptions
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.testing.executors.fromDSL

/**
 * The operation-cancellation contract of [Engine]. An operation is cancelled by cancelling the
 * coroutine that calls [Engine.execute], or by cancelling the [IncrementalExecutionResult] it returned.
 */
interface OperationCancellationContract {
    fun runCancellationTest(
        module: EngineTestModule,
        block: suspend CoroutineScope.(Engine) -> Unit,
    )

    /** Kinds of work the engine under test is known not to cancel; a runner that overrides this states why. */
    val sitesNotCancelled: Set<CancellationSite> get() = emptySet()

    /** Whether the engine under test queues batched fields and dispatches them together once no other work is running. */
    val queuesBatches: Boolean get() = true

    @Test
    fun `cancelling the calling coroutine stops an entered resolver and produces no result`() {
        val work = TenantWork()
        runCancellationTest(singleFieldModule { work.run("value") }) { engine ->
            val execution = observeExecution(engine, input("{ test }"))
            try {
                work.entered.await()
                execution.cancelAndAssertNoResult()
                work.cancelled.await()
            } finally {
                execution.job.cancelAndJoin()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `cancelling an incremental result or its updates stops deferred work`(collectUpdates: Boolean) {
        val work = TenantWork()
        runCancellationTest(singleFieldModule { work.run("value") }) { engine ->
            assumeTrue(engine.supportsIncrementalExecution)
            val result = assertInstanceOf(IncrementalExecutionResult::class.java, engine.execute(input("{ __typename ... @defer { test } }")))
            try {
                assertEquals(mapOf("__typename" to "Query"), result.getData())
                assertTrue(result.hasNext)
                work.entered.await()
                if (collectUpdates) {
                    val collection = launch(start = CoroutineStart.UNDISPATCHED) { result.updates.collect() }
                    collection.cancelAndJoin()
                } else {
                    result.cancel()
                }
                work.cancelled.await()
                assertFalse(work.release.isCompleted)
            } finally {
                result.cancel()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Engine.OperationType::class)
    fun `cancellation reaches nested resolution and leaves a concurrent operation running`(nested: Engine.OperationType) {
        val cancelled = NestedControl("cancelled", nested)
        val survivor = NestedControl("survivor", nested)
        runCancellationTest(nestedModule()) { engine ->
            val execution = observeExecution(engine, ExecutionInput("{ outer }", requestContext = cancelled))
            val survivingExecution = async { engine.execute(ExecutionInput("{ outer }", requestContext = survivor)) }
            try {
                cancelled.nested.entered.await()
                survivor.nested.entered.await()

                execution.cancelAndAssertNoResult()
                cancelled.nested.cancelled.await()
                cancelled.outerCancelled.await()

                assertFalse(survivor.nested.cancelled.isCompleted)
                assertFalse(survivingExecution.isCompleted)
                survivor.nested.release.complete(Unit)
                val result = survivingExecution.await()
                assertEquals(emptyList<Any>(), result.errors)
                assertEquals(mapOf("outer" to "survivor"), result.getData<Map<String, Any?>>())
            } finally {
                execution.job.cancelAndJoin()
                survivingExecution.cancelAndJoin()
            }
        }
    }

    @Test
    fun `cancellation interrupts a mutation while response completion waits for it`() {
        val control = NestedControl("mutation", Engine.OperationType.MUTATION)
        runCancellationTest(nestedModule()) { engine ->
            val execution = observeExecution(engine, ExecutionInput("mutation { failed later }", requestContext = control))
            try {
                control.nested.entered.await()
                assertFalse(execution.job.isCompleted)
                execution.cancelAndAssertNoResult()
                control.nested.cancelled.await()
            } finally {
                execution.job.cancelAndJoin()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["fieldChecker", "typeChecker", "variablesProvider", "checkerVariablesProvider", "batchResolver", "nodeBatchResolver"])
    fun `cancellation stops checkers variables providers and batch resolvers`(kind: String) {
        val work = TenantWork()
        val module = EngineTestModule.fromDSL(
            """
            extend type Query {
                checked: String @resolver(script: "'checked'")
                item: Item @resolver(script: "{'x': 1}")
                echo(value: Int): Int @resolver(script: "value")
                consumer: Int
                guarded: String @resolver(script: "'guarded'")
                batched: String
                widget: Widget
            }
            type Item { x: Int }
            type Widget implements Node { id: ID!, x: Int }
            """.trimIndent()
        ) {
            field("Query" to "checked") {
                checker { fn { _, _ -> work.run(Unit) } }
            }
            field("Query" to "guarded") {
                checker {
                    querySelections("echo", "echo(value: \$v)") {
                        variables("v") { _, _ -> work.run(mapOf("v" to 1)) }
                    }
                    fn { _, _ -> }
                }
            }
            type("Item") {
                checker { fn { _, _ -> work.run(Unit) } }
            }
            field("Query" to "consumer") {
                resolver {
                    querySelections("echo(value: \$v)") {
                        variables("v") { _, _ -> work.run(mapOf("v" to 1)) }
                    }
                    fn { _, _, query, _, _ -> query.get("echo") }
                }
            }
            field("Query" to "batched") {
                resolver {
                    fn { selectors, _ -> work.run(selectors.associateWith { Result.success("batched") }) }
                }
            }
            field("Query" to "widget") {
                resolver { fn { _, _, _, _, context -> context.createNodeReference("1", schema.schema.getObjectType("Widget")) } }
            }
            type("Widget") {
                nodeBatchedExecutor { selectors, _ ->
                    work.run(selectors.associateWith { Result.success(createEngineObjectData(objectType, mapOf("x" to 1))) })
                }
            }
        }
        val query = when (kind) {
            "fieldChecker" -> "{ checked }"
            "typeChecker" -> "{ item { x } }"
            "variablesProvider" -> "{ consumer }"
            "checkerVariablesProvider" -> "{ guarded }"
            "nodeBatchResolver" -> "{ widget { x } }"
            else -> "{ batched }"
        }
        runCancellationTest(module) { engine ->
            val execution = observeExecution(engine, input(query))
            try {
                work.entered.await()
                execution.cancelAndAssertNoResult()
                work.cancelled.await()
            } finally {
                execution.job.cancelAndJoin()
            }
        }
    }

    @Test
    fun `cancellation reaches every kind of work in flight and each runs its finally block`() {
        val sites = CancellationSite.values().filterNot { it in sitesNotCancelled }
        val witnesses = CancellationSite.values().associateWith { CleanupWitness() }
        val query = sites.map { it.selection }.distinct().joinToString(" ", "{ ", " }")
        runCancellationTest(everySiteModule(witnesses)) { engine ->
            val execution = observeExecution(engine, input(query))
            try {
                withTimeoutOrNull(2.seconds) { sites.forEach { witnesses.getValue(it).entered.await() } }
                assertEquals(emptyList<CancellationSite>(), sites.filterNot { witnesses.getValue(it).entered.isCompleted }, "sites that were never in flight")

                execution.cancelAndAssertNoResult()

                withTimeoutOrNull(2.seconds) { sites.forEach { witnesses.getValue(it).cleanedUp.await() } }
                assertEquals(emptyList<CancellationSite>(), sites.filterNot { witnesses.getValue(it).cleanedUp.isCompleted }, "sites whose finally block did not run")
            } finally {
                execution.job.cancelAndJoin()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `work whose dependency ends after cancellation never starts`(batched: Boolean) {
        val dependencyEntered = CompletableDeferred<Unit>()
        val dependencyReturned = CompletableDeferred<Unit>()
        val dependentEntered = CompletableDeferred<Unit>()
        val module = EngineTestModule("extend type Query { dependency: String @resolver, dependent: String @resolver }") {
            field("Query" to "dependency") {
                resolver {
                    fn { _, _, _, _, _ ->
                        dependencyEntered.complete(Unit)
                        // Uncooperative tenant code: it swallows cancellation and returns a value.
                        runCatching { awaitCancellation() }
                        dependencyReturned.complete(Unit)
                        "dependency"
                    }
                }
            }
            field("Query" to "dependent") {
                resolver {
                    querySelections("dependency")
                    if (batched) {
                        fn { selectors, _ ->
                            dependentEntered.complete(Unit)
                            selectors.associateWith { Result.success("dependent") }
                        }
                    } else {
                        fn { _, _, _, _, _ ->
                            dependentEntered.complete(Unit)
                            "dependent"
                        }
                    }
                }
            }
        }
        runCancellationTest(module) { engine ->
            val execution = observeExecution(engine, input("{ dependent }"))
            try {
                dependencyEntered.await()
                execution.cancelAndAssertNoResult()
                dependencyReturned.await()
                assertNull(withTimeoutOrNull(250.milliseconds) { dependentEntered.await() }, "dependent work started after cancellation")
            } finally {
                execution.job.cancelAndJoin()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a batch not yet dispatched when its operation is cancelled is never dispatched`(cancel: Boolean) {
        assumeTrue(queuesBatches)
        val blockerEntered = CompletableDeferred<Unit>()
        val releaseBlocker = CountDownLatch(1)
        val batchEntered = CompletableDeferred<Unit>()
        val module = EngineTestModule.fromDSL("extend type Query { batched: String, blocker: String }") {
            field("Query" to "batched") {
                resolver {
                    fn { selectors, _ ->
                        batchEntered.complete(Unit)
                        selectors.associateWith { Result.success("batched") }
                    }
                }
            }
            field("Query" to "blocker") {
                resolver {
                    fn { _, _, _, _, _ ->
                        blockerEntered.complete(Unit)
                        // Runs without suspending: queued batches are dispatched only once no other work is running.
                        releaseBlocker.await(5, TimeUnit.SECONDS)
                        "blocker"
                    }
                }
            }
        }
        runCancellationTest(module) { engine ->
            val observed = if (cancel) observeExecution(engine, input("{ batched blocker }")) else null
            val completing = if (cancel) null else async { engine.execute(input("{ batched blocker }")) }
            try {
                blockerEntered.await()
                // Joining the queue is not observable here, so the wait only makes a queued batch likely. The case holds either way.
                delay(100.milliseconds)
                assertFalse(batchEntered.isCompleted, "the batch was dispatched while other work was running")
                if (observed != null) {
                    observed.job.cancel()
                    releaseBlocker.countDown()
                    observed.cancelAndAssertNoResult()
                    assertNull(withTimeoutOrNull(250.milliseconds) { batchEntered.await() }, "a queued batch was dispatched after cancellation")
                } else {
                    // Without cancellation the same batch is dispatched as soon as the blocker returns.
                    releaseBlocker.countDown()
                    val result = requireNotNull(completing).await()
                    assertTrue(batchEntered.isCompleted)
                    assertEquals(mapOf("batched" to "batched", "blocker" to "blocker"), result.getData<Map<String, Any?>>())
                }
            } finally {
                releaseBlocker.countDown()
                observed?.job?.cancelAndJoin()
                completing?.cancelAndJoin()
            }
        }
    }

    @Test
    fun `work that tenant code launches into its own scope keeps running`() {
        val work = TenantWork()
        val tenantScope = CoroutineScope(Dispatchers.Default + Job())
        val tenantJob = CompletableDeferred<Job>()
        val finishTenantJob = CompletableDeferred<Unit>()
        try {
            runCancellationTest(
                singleFieldModule {
                    tenantJob.complete(tenantScope.launch { finishTenantJob.await() })
                    work.run("value")
                }
            ) { engine ->
                val execution = async { engine.execute(input("{ test }")) }
                try {
                    work.entered.await()
                    execution.cancelAndJoin()
                    work.cancelled.await()

                    val launched = tenantJob.await()
                    assertTrue(launched.isActive)
                    finishTenantJob.complete(Unit)
                    launched.join()
                    assertFalse(launched.isCancelled)
                } finally {
                    execution.cancelAndJoin()
                }
            }
        } finally {
            tenantScope.cancel()
        }
    }

    @Test
    fun `the canceller does not wait for tenant cleanup`() {
        val entered = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val cleanupFinished = CompletableDeferred<Unit>()
        runCancellationTest(
            singleFieldModule {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleanupStarted.complete(Unit)
                        finishCleanup.await()
                        cleanupFinished.complete(Unit)
                    }
                }
            }
        ) { engine ->
            val execution = observeExecution(engine, input("{ test }"))
            try {
                entered.await()
                execution.cancelAndAssertNoResult()

                assertFalse(cleanupFinished.isCompleted)
                cleanupStarted.await()
                finishCleanup.complete(Unit)
                cleanupFinished.await()
            } finally {
                finishCleanup.complete(Unit)
                execution.job.cancelAndJoin()
            }
        }
    }

    @Test
    fun `effects of a mutation field that completed before cancellation remain`() {
        val effects = CopyOnWriteArrayList<String>()
        val work = TenantWork()
        val module = EngineTestModule.fromDSL(
            """
            extend type Query { unused: String @resolver(script: "null") }
            extend type Mutation {
                first: String @resolver(isSelective: false, script: "effects.add('first'); 'first'")
                second: String
            }
            """.trimIndent(),
            scriptBindings = mapOf("effects" to effects),
        ) {
            field("Mutation" to "second") {
                resolver {
                    fn { _, _, _, _, _ ->
                        work.run(Unit)
                        effects += "second"
                        "second"
                    }
                }
            }
        }
        runCancellationTest(module) { engine ->
            val execution = async { engine.execute(input("mutation { first second }")) }
            try {
                work.entered.await()
                execution.cancelAndJoin()
                work.cancelled.await()
                assertEquals(listOf("first"), effects.toList())
            } finally {
                execution.cancelAndJoin()
            }
        }
    }

    @Test
    fun `a CancellationException thrown by tenant code is a field error and does not cancel the operation`() {
        val module = EngineTestModule.fromDSL("""extend type Query { thrown: String, sibling: String @resolver(script: "'sibling'") }""") {
            field("Query" to "thrown") {
                resolver { fn { _, _, _, _, _ -> throw CancellationException("tenant cancelled") } }
            }
        }
        runCancellationTest(module) { engine ->
            val result = engine.execute(input("{ thrown sibling }"))
            assertEquals(mapOf("thrown" to null, "sibling" to "sibling"), result.getData<Map<String, Any?>>())
            assertEquals(listOf(listOf("thrown")), result.errors.map { it.path })
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["fieldResolver", "fieldChecker", "typeChecker", "variablesProvider", "checkerVariablesProvider", "typeCheckerVariablesProvider", "batchResolver", "nodeBatchResolver"]
    )
    fun `tenant code that cancels the coroutine it runs on fails its own field and does not cancel the operation`(kind: String) {
        suspend fun rogue(): Nothing {
            currentCoroutineContext().job.cancel()
            awaitCancellation()
        }
        val module = EngineTestModule.fromDSL(
            """
            extend type Query {
                plain: String
                checked: String @resolver(script: "'checked'")
                item: Item @resolver(script: "{'x': 1}")
                echo(value: Int): Int @resolver(script: "value")
                consumer: Int
                guarded: String @resolver(script: "'guarded'")
                guardedItem: GuardedItem @resolver(script: "{'x': 1}")
                batched: String
                widget: Widget
                sibling: String @resolver(script: "'sibling'")
            }
            type Item { x: Int }
            type GuardedItem { x: Int }
            type Widget implements Node { id: ID!, x: Int }
            """.trimIndent()
        ) {
            field("Query" to "plain") {
                resolver { fn { _, _, _, _, _ -> rogue() } }
            }
            field("Query" to "checked") {
                checker { fn { _, _ -> rogue() } }
            }
            type("Item") {
                checker { fn { _, _ -> rogue() } }
            }
            field("Query" to "consumer") {
                resolver {
                    querySelections("echo(value: \$v)") {
                        variables("v") { _, _ -> rogue() }
                    }
                    fn { _, _, query, _, _ -> query.get("echo") }
                }
            }
            field("Query" to "guarded") {
                checker {
                    querySelections("echo", "echo(value: \$v)") {
                        variables("v") { _, _ -> rogue() }
                    }
                    fn { _, _ -> }
                }
            }
            type("GuardedItem") {
                checker {
                    querySelections("echo", "echo(value: \$v)") {
                        variables("v") { _, _ -> rogue() }
                    }
                    fn { _, _ -> }
                }
            }
            field("Query" to "batched") {
                resolver { fn { _, _ -> rogue() } }
            }
            field("Query" to "widget") {
                resolver { fn { _, _, _, _, context -> context.createNodeReference("1", schema.schema.getObjectType("Widget")) } }
            }
            type("Widget") {
                nodeBatchedExecutor { _, _ -> rogue() }
            }
        }
        val (field, selection) = when (kind) {
            "fieldResolver" -> "plain" to "plain"
            "fieldChecker" -> "checked" to "checked"
            "typeChecker" -> "item" to "item { x }"
            "variablesProvider" -> "consumer" to "consumer"
            "checkerVariablesProvider" -> "guarded" to "guarded"
            "typeCheckerVariablesProvider" -> "guardedItem" to "guardedItem { x }"
            "nodeBatchResolver" -> "widget" to "widget { x }"
            else -> "batched" to "batched"
        }
        runCancellationTest(module) { engine ->
            val result = engine.execute(input("{ $selection sibling }"))
            assertEquals(mapOf(field to null, "sibling" to "sibling"), result.getData<Map<String, Any?>>())
            assertEquals(listOf(listOf(field)), result.errors.map { it.path })
        }
    }

    @Test
    fun `a batch resolver that cancels the coroutine it runs on fails every field in its batch and does not cancel the operation`() {
        val batchSizes = CopyOnWriteArrayList<Int>()
        val module = EngineTestModule.fromDSL(
            """
            extend type Query {
                items: [Item] @resolver(script: "[{'x': 1}, {'x': 2}, {'x': 3}]")
                sibling: String @resolver(script: "'sibling'")
            }
            type Item { x: Int, batched: String }
            """.trimIndent()
        ) {
            field("Item" to "batched") {
                resolver {
                    fn { selectors, _ ->
                        batchSizes += selectors.size
                        currentCoroutineContext().job.cancel()
                        awaitCancellation()
                    }
                }
            }
        }
        runCancellationTest(module) { engine ->
            val result = engine.execute(input("{ items { x batched } sibling }"))
            assertEquals(if (queuesBatches) listOf(3) else listOf(1, 1, 1), batchSizes.toList())
            assertEquals(
                mapOf("items" to (1..3).map { mapOf("x" to it, "batched" to null) }, "sibling" to "sibling"),
                result.getData<Map<String, Any?>>()
            )
            assertEquals(
                (0..2).map { listOf("items", it, "batched") }.toSet(),
                result.errors.map { it.path }.toSet()
            )
            assertEquals(3, result.errors.size)
        }
    }

    @Test
    fun `a node batch resolver that cancels the coroutine it runs on fails every node in its batch and does not cancel the operation`() {
        val batchSizes = CopyOnWriteArrayList<Int>()
        val module = EngineTestModule.fromDSL(
            """
            extend type Query {
                widgets: [Widget]
                sibling: String @resolver(script: "'sibling'")
            }
            type Widget implements Node { id: ID!, x: Int }
            """.trimIndent()
        ) {
            field("Query" to "widgets") {
                resolver {
                    fn { _, _, _, _, context ->
                        (1..3).map { context.createNodeReference(it.toString(), schema.schema.getObjectType("Widget")) }
                    }
                }
            }
            type("Widget") {
                nodeBatchedExecutor { selectors, _ ->
                    batchSizes += selectors.size
                    currentCoroutineContext().job.cancel()
                    awaitCancellation()
                }
            }
        }
        runCancellationTest(module) { engine ->
            val result = engine.execute(input("{ widgets { x } sibling }"))
            assertEquals(if (queuesBatches) listOf(3) else listOf(1, 1, 1), batchSizes.toList())
            assertEquals(
                mapOf("widgets" to listOf(null, null, null), "sibling" to "sibling"),
                result.getData<Map<String, Any?>>()
            )
            assertEquals(
                (0..2).map { listOf("widgets", it) }.toSet(),
                result.errors.map { it.path }.toSet()
            )
            assertEquals(3, result.errors.size)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["fieldChecker", "namespaceTypeChecker"])
    fun `a mutation checker that cancels the coroutine it runs on fails its own mutation and later mutations still run`(kind: String) {
        suspend fun rogue(): Nothing {
            currentCoroutineContext().job.cancel()
            awaitCancellation()
        }
        val effects = CopyOnWriteArrayList<String>()
        val module = EngineTestModule.fromDSL(
            """
            extend type Query { unused: String @resolver(script: "null") }
            extend type Mutation {
                first: String @resolver(isSelective: false, script: "effects.add('first'); 'first'")
                checked: String @resolver(isSelective: false, script: "effects.add('checked'); 'checked'")
                group: Group
                later: String @resolver(isSelective: false, script: "effects.add('later'); 'later'")
            }
            type Group @namespaceType {
                update: String @resolver(isSelective: false, script: "effects.add('update'); 'update'")
            }
            """.trimIndent(),
            scriptBindings = mapOf("effects" to effects),
        ) {
            field("Mutation" to "checked") {
                checker { fn { _, _ -> rogue() } }
            }
            type("Group") {
                checker { fn { _, _ -> rogue() } }
            }
        }
        val (field, selection) = if (kind == "fieldChecker") "checked" to "checked" else "group" to "group { update }"
        runCancellationTest(module) { engine ->
            val result = engine.execute(input("mutation { first $selection later }"))
            assertEquals(mapOf("first" to "first", field to null, "later" to "later"), result.getData<Map<String, Any?>>())
            assertEquals(listOf(listOf(field)), result.errors.map { it.path })
            assertEquals(listOf("first", "later"), effects.toList())
        }
    }

    @Test
    fun `a nested mutation stops before its locally cancelled caller can start another`() {
        val firstStarted = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val firstStopped = CompletableDeferred<Unit>()
        val firstStoppedWhenSecondStarted = CompletableDeferred<Boolean>()
        val module = EngineTestModule("extend type Query { outer: String @resolver } extend type Mutation { first: String @resolver, second: String @resolver }") {
            field("Mutation" to "first") {
                resolver {
                    fn { _, _, _, _, _ ->
                        firstStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                cleanupStarted.complete(Unit)
                                finishCleanup.await()
                                firstStopped.complete(Unit)
                            }
                        }
                    }
                }
            }
            field("Mutation" to "second") {
                resolver {
                    fn { _, _, _, _, _ ->
                        firstStoppedWhenSecondStarted.complete(firstStopped.isCompleted)
                        "second"
                    }
                }
            }
            field("Query" to "outer") {
                resolver {
                    fn { _, _, _, _, context ->
                        coroutineScope {
                            val firstCall = async { context.nestedMutation("first") }
                            firstStarted.await()
                            firstCall.cancelAndJoin()
                        }
                        context.nestedMutation("second")
                    }
                }
            }
        }
        runCancellationTest(module) { engine ->
            val execution = async { engine.execute(input("{ outer }")) }
            try {
                cleanupStarted.await()
                assertNull(
                    withTimeoutOrNull(250.milliseconds) { firstStoppedWhenSecondStarted.await() },
                    "the second mutation started while the first was still cleaning up"
                )
                finishCleanup.complete(Unit)

                assertTrue(firstStoppedWhenSecondStarted.await())
                val result = execution.await()
                assertEquals(emptyList<Any>(), result.errors)
                assertEquals(mapOf("outer" to "second"), result.getData<Map<String, Any?>>())
            } finally {
                finishCleanup.complete(Unit)
                execution.cancelAndJoin()
            }
        }
    }
}

enum class CancellationSite(val selection: String) {
    FIELD_RESOLVER("plain"),
    FIELD_CHECKER("checked"),
    TYPE_CHECKER("item { x }"),
    VARIABLES_PROVIDER("consumer"),
    BATCH_RESOLVER("batched"),
    NESTED_CALLER("outer"),
    NESTED_QUERY("outer"),
}

// A cancelled coroutine reports itself cancelled whatever its body did, so the outcome of the call is recorded.
private class ObservedExecution(scope: CoroutineScope, call: suspend () -> Any?) {
    private val outcome = CompletableDeferred<Result<Any?>>()
    val job: Job = scope.launch { outcome.complete(runCatching { call() }) }

    suspend fun cancelAndAssertNoResult() {
        job.cancelAndJoin()
        val ended = outcome.await()
        assertTrue(ended.exceptionOrNull() is CancellationException, "execute did not end in cancellation: $ended")
    }
}

private fun CoroutineScope.observeExecution(
    engine: Engine,
    input: ExecutionInput
) = ObservedExecution(this) { engine.execute(input) }

private class CleanupWitness {
    val entered = CompletableDeferred<Unit>()
    val cleanedUp = CompletableDeferred<Unit>()

    suspend fun suspendUntilCancelled(): Nothing {
        entered.complete(Unit)
        try {
            awaitCancellation()
        } finally {
            cleanedUp.complete(Unit)
        }
    }
}

private fun everySiteModule(witnesses: Map<CancellationSite, CleanupWitness>): EngineTestModule =
    EngineTestModule.fromDSL(
        """
        extend type Query {
            plain: String
            checked: String @resolver(script: "'checked'")
            item: Item @resolver(script: "{'x': 1}")
            echo(value: Int): Int @resolver(script: "value")
            consumer: Int
            batched: String
            outer: String
            nested: String
        }
        type Item { x: Int }
        """.trimIndent()
    ) {
        field("Query" to "plain") {
            resolver { fn { _, _, _, _, _ -> witnesses.getValue(CancellationSite.FIELD_RESOLVER).suspendUntilCancelled() } }
        }
        field("Query" to "checked") {
            checker { fn { _, _ -> witnesses.getValue(CancellationSite.FIELD_CHECKER).suspendUntilCancelled() } }
        }
        type("Item") {
            checker { fn { _, _ -> witnesses.getValue(CancellationSite.TYPE_CHECKER).suspendUntilCancelled() } }
        }
        field("Query" to "consumer") {
            resolver {
                querySelections("echo(value: \$v)") {
                    variables("v") { _, _ -> witnesses.getValue(CancellationSite.VARIABLES_PROVIDER).suspendUntilCancelled() }
                }
                fn { _, _, query, _, _ -> query.get("echo") }
            }
        }
        field("Query" to "batched") {
            resolver { fn { _, _ -> witnesses.getValue(CancellationSite.BATCH_RESOLVER).suspendUntilCancelled() } }
        }
        field("Query" to "nested") {
            resolver { fn { _, _, _, _, _ -> witnesses.getValue(CancellationSite.NESTED_QUERY).suspendUntilCancelled() } }
        }
        field("Query" to "outer") {
            resolver {
                fn { _, _, _, _, context ->
                    val caller = witnesses.getValue(CancellationSite.NESTED_CALLER)
                    caller.entered.complete(Unit)
                    try {
                        context.engine.resolveSelectionSet(
                            requireNotNull(context.executionHandle),
                            context.engineSelectionSetFactory.engineSelectionSet("Query", "nested", emptyMap()),
                            ResolveSelectionSetOptions.DEFAULT,
                        ).get("nested")
                    } finally {
                        caller.cleanedUp.complete(Unit)
                    }
                }
            }
        }
    }

private class TenantWork {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val cancelled = CompletableDeferred<Unit>()

    suspend fun <T> run(value: T): T {
        entered.complete(Unit)
        try {
            release.await()
        } catch (cancellation: CancellationException) {
            cancelled.complete(Unit)
            throw cancellation
        }
        return value
    }
}

private class NestedControl(val value: String, val nestedType: Engine.OperationType) {
    val nested = TenantWork()
    val outerCancelled = CompletableDeferred<Unit>()
}

private fun input(query: String) = ExecutionInput(query, requestContext = Any())

private fun singleFieldModule(resolve: suspend () -> String): EngineTestModule =
    EngineTestModule("extend type Query { test: String @resolver }") {
        field("Query" to "test") {
            resolver { fn { _, _, _, _, _ -> resolve() } }
        }
    }

private suspend fun EngineExecutionContext.nestedMutation(field: String): Any? =
    engine.resolveSelectionSet(
        requireNotNull(executionHandle),
        engineSelectionSetFactory.engineSelectionSet("Mutation", field, emptyMap()),
        ResolveSelectionSetOptions.MUTATION,
    ).get(field)

private fun nestedModule(): EngineTestModule =
    EngineTestModule.fromDSL(
        """
        extend type Query {
            outer: String
            nested: String
        }
        extend type Mutation {
            failed: Int! @resolver(isSelective: false, script: "throw 'mutation failed';")
            later: String!
        }
        """.trimIndent()
    ) {
        for (coord in listOf("Mutation" to "later", "Query" to "nested")) {
            field(coord) {
                resolver {
                    fn { _, _, _, _, context ->
                        val control = context.requestContext as NestedControl
                        control.nested.run(control.value)
                    }
                }
            }
        }
        field("Query" to "outer") {
            resolver {
                fn { _, _, _, _, context ->
                    val control = context.requestContext as NestedControl
                    val (type, field, options) = when (control.nestedType) {
                        Engine.OperationType.QUERY -> Triple("Query", "nested", ResolveSelectionSetOptions.DEFAULT)
                        Engine.OperationType.MUTATION -> Triple("Mutation", "later", ResolveSelectionSetOptions.MUTATION)
                    }
                    try {
                        context.engine.resolveSelectionSet(
                            requireNotNull(context.executionHandle),
                            context.engineSelectionSetFactory.engineSelectionSet(type, field, emptyMap()),
                            options,
                        ).get(field)
                    } catch (cancellation: CancellationException) {
                        control.outerCancelled.complete(Unit)
                        throw cancellation
                    }
                }
            }
        }
    }
