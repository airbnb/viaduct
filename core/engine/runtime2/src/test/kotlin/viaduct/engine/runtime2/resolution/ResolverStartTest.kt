@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.contract.assertPreserved
import viaduct.engine.runtime2.contract.get
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.Promise
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.registry.FieldCheckerResolver
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.requireField
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.emptyFragmentOf
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.resolution.framework.CycleCheckState
import viaduct.engine.runtime2.resolution.framework.CycleSlotKind
import viaduct.engine.runtime2.resolution.framework.DeferredCycleCheckState
import viaduct.engine.runtime2.resolution.framework.MutationOrchestrationTask
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.ResolutionObserver
import viaduct.engine.runtime2.resolution.framework.ResolutionTask
import viaduct.engine.runtime2.resolution.framework.ResolverInvocationObservation
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.fieldResolverCycleTask
import viaduct.engine.runtime2.schema.mutationSelections
import viaduct.engine.runtime2.schema.operationSelectionsFrom
import viaduct.graphql.schema.ViaductSchema

class ResolverStartTest : ResolutionDispatcherResource {
    @Test
    fun `await waits for query and mutation task children without waiting for unrelated request work`(): Unit =
        runBlocking {
            for (type in listOf("Query", "Mutation")) {
                val childStarted = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val childFinished = CompletableDeferred<Unit>()
                val world = TestWorld.fromSDL(
                    "type Query { value: Int } type Mutation { value: Int }",
                    fieldResolvers = { schemas ->
                        val schema = schemas.loweredSchema
                        mapOf(
                            schema.requireObjectField(type, "value") to fieldResolverOf(schema.emptyFragmentOf(type)) { _, _, context ->
                                assertIs<FieldResolverTask>(context).fieldTaskScope.launch {
                                    childStarted.complete(Unit)
                                    release.await()
                                    childFinished.complete(Unit)
                                }
                                1
                            },
                        )
                    },
                )
                val requestJob = Job()
                val requestScope = CoroutineScope(resolverDispatcher + requestJob)
                try {
                    val unrelated = requestScope.launch { awaitCancellation() }
                    val operation = if (type == "Mutation") "mutation { value }" else "{ value }"
                    val resolution = SharedOperationContext.create(world.assumptions).startResolution(
                        world.schemas.operationSelectionsFrom(operation),
                        requestScope,
                    )
                    withTimeout(5_000) { childStarted.await() }
                    assertEquals(1, withTimeout(5_000) { resolution.root.getCell(resolution.root.keys.single()).value.await() })
                    val waiter = async(start = CoroutineStart.UNDISPATCHED) { resolution.await() }
                    assertFalse(waiter.isCompleted, type)
                    release.complete(Unit)
                    withTimeout(5_000) { waiter.await() }
                    assertTrue(childFinished.isCompleted, type)
                    assertTrue(unrelated.isActive, type)
                    assertTrue(requestJob.isActive, type)
                } finally {
                    requestJob.cancelAndJoin()
                }
            }
        }

    @Test
    fun `await propagates request cancellation for queries and mutations`(): Unit =
        runBlocking {
            for (type in listOf("Query", "Mutation")) {
                val started = CompletableDeferred<Unit>()
                val world = TestWorld.fromSDL(
                    "type Query { value: Int } type Mutation { value: Int }",
                    fieldResolvers = { schemas ->
                        val schema = schemas.loweredSchema
                        mapOf(
                            schema.requireObjectField(type, "value") to fieldResolverOf(schema.emptyFragmentOf(type)) { _, _ ->
                                started.complete(Unit)
                                awaitCancellation()
                            },
                        )
                    },
                )
                val requestJob = Job()
                try {
                    val operation = if (type == "Mutation") "mutation { value }" else "{ value }"
                    val resolution = SharedOperationContext.create(world.assumptions).startResolution(
                        world.schemas.operationSelectionsFrom(operation),
                        CoroutineScope(resolverDispatcher + requestJob),
                    )
                    withTimeout(5_000) { started.await() }
                    requestJob.cancelAndJoin()
                    assertFailsWith<CancellationException> { withTimeout(5_000) { resolution.await() } }
                } finally {
                    requestJob.cancelAndJoin()
                }
            }
        }

    @Test
    fun `await propagates fatal failures without swallowing the request exception handler`(): Unit =
        runBlocking {
            val failure = AssertionError("fatal resolver failure")
            val reported = CompletableDeferred<Throwable>()
            val world = TestWorld.fromSDL(
                "type Query { value: Int }",
                fieldResolvers = { schemas ->
                    val schema = schemas.loweredSchema
                    mapOf(schema.requireObjectField("Query", "value") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> throw failure })
                },
            )
            val requestJob = Job()
            try {
                val resolution = SharedOperationContext.create(world.assumptions).startResolution(
                    world.schemas.operationSelectionsFrom("{ value }"),
                    CoroutineScope(resolverDispatcher + requestJob + CoroutineExceptionHandler { _, cause -> reported.complete(cause) }),
                )
                val observed = assertFailsWith<AssertionError> { withTimeout(5_000) { resolution.await() } }
                assertPreserved(failure, observed)
                assertPreserved(failure, withTimeout(5_000) { reported.await() })
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `synchronous startup failures terminate the resolution job`(): Unit =
        runBlocking {
            for (failure in listOf(IllegalStateException("startup failure"), AssertionError("fatal startup failure"))) {
                val requestJob = Job()
                try {
                    assertSame(failure, assertFails { startResolutionFailingWith(failure, requestJob) })

                    withTimeout(5_000) { requestJob.children.forEach { it.join() } }
                    assertTrue(requestJob.children.none())
                    assertTrue(requestJob.isCancelled)
                } finally {
                    requestJob.cancelAndJoin()
                }
            }
        }

    private fun startResolutionFailingWith(
        failure: Throwable,
        requestJob: Job,
    ): StartedResolution {
        val world = TestWorld.fromSDL("type Query { value: Int }")
        val queryType = world.schema.requireQueryTypeDef()
        val rootThatThrowsWhenCompared = object : ViaductSchema.Object by queryType {
            override fun equals(other: Any?): Boolean = throw failure

            override fun hashCode(): Int = queryType.hashCode()
        }
        return SharedOperationContext.create(world.assumptions).startResolution(
            world.schemas.operationSelectionsFrom("{ value }"),
            CoroutineScope(resolverDispatcher + requestJob),
            rootType = rootThatThrowsWhenCompared,
        )
    }

    @Test
    fun `nested execution retains observer but only query fragment emits preparation`() {
        val observer = InvocationRecordingObserver()
        val testWorld = TestWorld.fromDSL(
            """
            extend type Query {
              outer: Int @resolver(script: "query('{ inner }').inner")
              inner: Int @resolver(qf: "dependency", script: "queryValue.dependency")
              dependency: Int @resolver(script: "7")
            }
            """.trimIndent(),
        )
        val operation = SharedOperationContext.create(testWorld.assumptions, resolutionObserver = observer)
        val root = operation.resolveWithTestDispatcher(
            testWorld.schemas.operationSelectionsFrom("{ outer }"),
        )
        val byField = observer.events.associateBy { it.field.name }
        assertEquals(setOf("outer", "inner", "dependency"), byField.keys)
        assertEquals(3, observer.events.size)
        val outer = byField.getValue("outer").resolverOccurrenceId
        val inner = byField.getValue("inner").resolverOccurrenceId
        val dependency = byField.getValue("dependency").resolverOccurrenceId
        assertEquals(ResolverOccurrenceId.at(root, byField.getValue("outer").occurrencePath), outer)
        assertNotEquals(ResolverOccurrenceId.at(root, byField.getValue("inner").occurrencePath), inner)
        assertEquals(setOf(inner), observer.allQueryFragmentResults().keys)
        val queryRoot = observer.queryFragmentResults(inner).single()
        assertEquals(ResolverOccurrenceId.at(queryRoot, byField.getValue("dependency").occurrencePath), dependency)
        assertEquals(7, root.getCell(root.keys.single()).get())
    }

    @Test
    fun `successful nested query retains its caller dependency in the operation checker`(): Unit =
        runBlocking {
            lateinit var observedChecker: CycleCheckState
            lateinit var innerRoot: ObjectEngineResult
            val testWorld =
                TestWorld.fromSDL(
                    schemaSDL = "type Query { outer: Int!, inner: Int! }",
                    fieldResolvers = { schema ->
                        val outer = schema.loweredSchema.requireObjectField("Query", "outer")
                        val inner = schema.loweredSchema.requireObjectField("Query", "inner")
                        val nested = schema.fragmentFrom("fragment Nested on Query { inner }")
                        mapOf(
                            outer to
                                fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _, executionContext ->
                                    observedChecker =
                                        assertIs<FieldResolverTask>(executionContext)
                                            .publication
                                            .operation
                                            .cycleChecker
                                    executionContext
                                        .resolveSelectionSet(nested.materializeSelections)
                                        .get("inner")
                                },
                            inner to
                                fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _, executionContext ->
                                    innerRoot =
                                        assertIs<FieldResolverTask>(executionContext)
                                            .publication
                                            .oerOccurrence
                                            .root
                                    7
                                },
                        )
                    },
                )
            val operation = SharedOperationContext.create(testWorld.assumptions)
            val result =
                operation.resolveWithTestDispatcher(
                    testWorld.schemas.operationSelectionsFrom("query { outer }"),
                )
            val outerKey =
                ObjectEngineResult.GroundKey.of(
                    operation.world.schema.requireObjectField("Query", "outer"),
                    emptyMap(),
                )
            val innerKey =
                ObjectEngineResult.GroundKey.of(
                    operation.world.schema.requireObjectField("Query", "inner"),
                    emptyMap(),
                )
            val outerCell = result.getCell(outerKey)
            assertEquals(7, outerCell.value.await())

            observedChecker.cycleCheck(
                reader = innerRoot.fieldResolverCycleTask(listOf(innerKey)),
                owner = outerCell,
                kind = CycleSlotKind.VALUE,
            )
            val cycle = checkNotNull(assertIs<DeferredCycleCheckState>(observedChecker).findCycle())
            assertEquals(cycle.first(), cycle.last())
            assertEquals(
                setOf(result.fieldResolverCycleTask(listOf(outerKey)), innerRoot.fieldResolverCycleTask(listOf(innerKey))),
                cycle.dropLast(1).toSet(),
            )
        }

    @Test
    fun `equal resolver paths in distinct nested Query roots do not form a cycle`(): Unit =
        runBlocking {
            val invocations = AtomicInteger()
            val testWorld =
                TestWorld.fromDSL(
                    """
                    extend type Query {
                      recursive: Int! @resolver(script: "invocations.incrementAndGet() > 1 ? 7 : query('{ recursive }').recursive")
                    }
                    """.trimIndent(),
                    scriptBindings = mapOf("invocations" to invocations),
                )
            val operation = SharedOperationContext.create(testWorld.assumptions)
            val result =
                operation.resolveWithTestDispatcher(
                    testWorld.schemas.operationSelectionsFrom("query { recursive }"),
                )
            val key =
                ObjectEngineResult.GroundKey.of(
                    operation.world.schema.requireObjectField("Query", "recursive"),
                    emptyMap(),
                )

            assertEquals(2, invocations.get())
            assertEquals(7, result.getCell(key).value.await())
        }

    @Test
    fun `request cancellation records entered producer but not waiting consumer`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val observer = InvocationRecordingObserver()
            val testWorld = TestWorld.fromSDL(
                schemaSDL = "type Query { consumer: Int slow: Int }",
                fieldResolvers = { schema ->
                    mapOf(
                        schema.loweredSchema.requireObjectField("Query", "consumer") to fieldResolverOf(
                            schema.fragmentFrom("fragment Input on Query { slow }"),
                        ) { _, _ -> error("consumer must not enter") },
                        schema.loweredSchema.requireObjectField("Query", "slow") to fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ ->
                            entered.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                stopped.complete(Unit)
                            }
                        },
                    )
                },
            )
            val job = Job()
            try {
                val operation = SharedOperationContext.create(testWorld.assumptions, resolutionObserver = observer)
                operation.startResolve(
                    testWorld.schemas.operationSelectionsFrom("{ consumer }"),
                    CoroutineScope(resolverDispatcher + job),
                )
                withTimeout(5000) { entered.await() }
                job.cancelAndJoin()
                withTimeout(5000) { stopped.await() }
                assertEquals(listOf("slow"), observer.events.map { it.field.name })
                assertEquals(observer.events.map { it.resolverOccurrenceId }.toSet(), observer.invokedResolverOccurrences())
            } finally {
                job.cancelAndJoin()
            }
        }

    @Test
    fun `nested selection execution is owned by the calling field task`(): Unit =
        runBlocking {
            val nestedStarted = CompletableDeferred<Unit>()
            val nestedStopped = CompletableDeferred<Unit>()
            val outerJob = CompletableDeferred<Job>()
            val gate = CompletableDeferred<Unit>()
            val world =
                TestWorld.fromSDL(
                    schemaSDL =
                        """
                        type Query {
                          outer: Int!
                          slow: Int!
                        }
                        """.trimIndent(),
                    fieldResolvers = { schema ->
                        val outer = schema.loweredSchema.requireObjectField("Query", "outer")
                        val slow = schema.loweredSchema.requireObjectField("Query", "slow")
                        val nestedFragment =
                            schema.fragmentFrom("fragment Nested on Query { slow }")
                        mapOf(
                            outer to
                                fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _, executionContext ->
                                    val task = assertIs<FieldResolverTask>(executionContext)
                                    val publication = task.publication
                                    val operation: OperationContext = publication
                                    assertSame(task.publication.operation.dispatcher, operation.dispatcher)
                                    val childOperation = operation.forChildScope(task.fieldTaskScope)
                                    assertNotSame(operation.dispatcher, childOperation.dispatcher)
                                    assertSame(task.publication.operation.world, childOperation.world)
                                    assertSame(
                                        task.publication.operation.variableBindings,
                                        childOperation.variableBindings,
                                    )
                                    assertSame(
                                        task.publication.operation.resolutionObserver,
                                        childOperation.resolutionObserver,
                                    )
                                    assertSame(
                                        task.publication.operation.cycleChecker,
                                        childOperation.cycleChecker,
                                    )
                                    assertSame(
                                        task.publication.operation.variableBindingDeclarations,
                                        childOperation.variableBindingDeclarations,
                                    )
                                    outerJob.complete(currentCoroutineContext().job)
                                    executionContext
                                        .resolveSelectionSet(nestedFragment.materializeSelections)
                                        .get("slow")
                                },
                            slow to
                                fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ ->
                                    nestedStarted.complete(Unit)
                                    try {
                                        gate.await()
                                        2
                                    } finally {
                                        nestedStopped.complete(Unit)
                                    }
                                },
                        )
                    },
                )
            val selections = world.schemas.operationSelectionsFrom("query { outer }")
            val requestJob = Job()
            val requestScope = CoroutineScope(resolverDispatcher + requestJob)

            try {
                val root =
                    SharedOperationContext.create(world.assumptions).startResolve(selections, requestScope)
                withTimeout(5_000) { nestedStarted.await() }
                assertTrue(withTimeout(5_000) { outerJob.await() }.isActive)
                withTimeout(5_000) { requestJob.cancelAndJoin() }

                assertTrue(nestedStopped.isCompleted, "Cancelling the request must stop nested selection work")
                assertFalse(root.cell("outer").value.isCompleted)
                assertFalse(gate.isCompleted)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cancelled nested mutation finishes cleanup before its caller can start another mutation`() =
        runTest {
            val owner = CompletableDeferred<FieldResolverTask>()
            val firstStarted = CompletableDeferred<Unit>()
            val cleanupStarted = CompletableDeferred<Unit>()
            val finishCleanup = CompletableDeferred<Unit>()
            val firstStopped = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val world = TestWorld.fromSDL(
                "type Query { idle: Int } type Mutation { outer: Int first: Int second: Int }",
                fieldResolvers = { schemas ->
                    val schema = schemas.loweredSchema
                    mapOf(
                        schema.requireObjectField("Mutation", "outer") to fieldResolverOf(schema.emptyFragmentOf("Mutation")) { _, _, context ->
                            owner.complete(assertIs<FieldResolverTask>(context))
                            awaitCancellation()
                        },
                        schema.requireObjectField("Mutation", "first") to fieldResolverOf(schema.emptyFragmentOf("Mutation")) { _, _ ->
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
                        },
                        schema.requireObjectField("Mutation", "second") to fieldResolverOf(schema.emptyFragmentOf("Mutation")) { _, _ ->
                            secondStarted.complete(Unit)
                            2
                        },
                    )
                },
            )

            suspend fun mutate(field: String): EngineObjectData.Sync {
                val selections = world.schemas.fragmentFrom("fragment Nested on Mutation { $field }").materializeSelections
                return owner.await().resolveMutationSelectionSet(
                    selections,
                    selections.mutationSelections(world.schemas.loweredSchema, requireNotNull(world.schemas.loweredSchema.mutationTypeDef), selectionForestFactory = SelectionForestFactory()),
                )
            }
            val requestJob = Job()
            try {
                SharedOperationContext.create(world.assumptions).startResolve(
                    world.schemas.operationSelectionsFrom("mutation { outer }"),
                    CoroutineScope(StandardTestDispatcher(testScheduler) + requestJob),
                )
                val firstCaller = async { mutate("first") }
                runCurrent()
                assertTrue(firstStarted.isCompleted)

                val followingMutation = async {
                    firstCaller.cancelAndJoin()
                    mutate("second")
                }
                runCurrent()

                assertTrue(cleanupStarted.isCompleted)
                assertFalse(secondStarted.isCompleted, "The next mutation must wait while the first is still cleaning up")

                finishCleanup.complete(Unit)
                runCurrent()

                assertTrue(firstStopped.isCompleted)
                assertEquals(2, followingMutation.await().get("second"))
            } finally {
                finishCleanup.complete(Unit)
                requestJob.cancelAndJoin()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a resolver whose nested mutation times out cannot start another until the first finishes cleanup`() =
        runTest {
            val cleanupStarted = CompletableDeferred<Unit>()
            val finishCleanup = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val outerValue = CompletableDeferred<Any?>()
            lateinit var world: TestWorld

            suspend fun FieldResolverTask.mutate(field: String): EngineObjectData.Sync {
                val selections = world.schemas.fragmentFrom("fragment Nested on Mutation { $field }").materializeSelections
                return resolveMutationSelectionSet(
                    selections,
                    selections.mutationSelections(world.schemas.loweredSchema, requireNotNull(world.schemas.loweredSchema.mutationTypeDef), selectionForestFactory = SelectionForestFactory()),
                )
            }
            world = TestWorld.fromSDL(
                "type Query { idle: Int } type Mutation { outer: Int first: Int second: Int }",
                fieldResolvers = { schemas ->
                    val schema = schemas.loweredSchema
                    mapOf(
                        schema.requireObjectField("Mutation", "outer") to fieldResolverOf(schema.emptyFragmentOf("Mutation")) { _, _, context ->
                            val task = assertIs<FieldResolverTask>(context)
                            assertFailsWith<TimeoutCancellationException> { withTimeout(10) { task.mutate("first") } }
                            task.mutate("second").get("second").also(outerValue::complete)
                        },
                        schema.requireObjectField("Mutation", "first") to fieldResolverOf(schema.emptyFragmentOf("Mutation")) { _, _ ->
                            try {
                                awaitCancellation()
                            } finally {
                                withContext(NonCancellable) {
                                    cleanupStarted.complete(Unit)
                                    finishCleanup.await()
                                }
                            }
                        },
                        schema.requireObjectField("Mutation", "second") to fieldResolverOf(schema.emptyFragmentOf("Mutation")) { _, _ ->
                            secondStarted.complete(Unit)
                            2
                        },
                    )
                },
            )
            val requestJob = Job()
            try {
                SharedOperationContext.create(world.assumptions).startResolve(
                    world.schemas.operationSelectionsFrom("mutation { outer }"),
                    CoroutineScope(StandardTestDispatcher(testScheduler) + requestJob),
                )
                advanceTimeBy(10)
                runCurrent()

                assertTrue(cleanupStarted.isCompleted)
                assertFalse(secondStarted.isCompleted, "The next mutation must wait while the first is still cleaning up")

                finishCleanup.complete(Unit)
                runCurrent()

                assertEquals(2, outerValue.await())
                assertTrue(requestJob.isActive)
            } finally {
                finishCleanup.complete(Unit)
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `nested mutation interruption fails its owner even when shared work catches it`(): Unit = assertNestedMutationFailure(InterruptedException("nested mutation interrupted"), failsRequest = true)

    @Test
    fun `nested mutation ordinary failure reaches shared work without failing its owner`(): Unit =
        assertNestedMutationFailure(IllegalStateException("nested mutation startup failed"), failsRequest = false)

    private fun assertNestedMutationFailure(
        failure: Exception,
        failsRequest: Boolean
    ): Unit =
        runBlocking {
            val owner = CompletableDeferred<FieldResolverTask>()
            val reported = CompletableDeferred<Throwable>()
            val world = TestWorld.fromSDL(
                "type Query { outer: Int sibling: Int } type Mutation { update: Int }",
                fieldResolvers = { schemas ->
                    val schema = schemas.loweredSchema
                    mapOf(
                        schema.requireObjectField("Query", "outer") to
                            fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _, context ->
                                owner.complete(assertIs<FieldResolverTask>(context))
                                awaitCancellation()
                            },
                        schema.requireObjectField("Query", "sibling") to
                            fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> 7 },
                        schema.requireObjectField("Mutation", "update") to
                            fieldResolverOf(schema.emptyFragmentOf("Mutation")) { _, _ -> 1 },
                    )
                },
            )
            val observer = object : ResolutionObserver {
                override val onTaskPrepared: (ResolutionTask) -> Unit = { task ->
                    if (task is MutationOrchestrationTask<*>) throw failure
                }
            }
            val requestJob = Job()
            val requestScope = CoroutineScope(resolverDispatcher + requestJob + CoroutineExceptionHandler { _, cause -> reported.complete(cause) })
            try {
                val root = SharedOperationContext.create(world.assumptions, resolutionObserver = observer).startResolve(
                    world.schemas.operationSelectionsFrom("query { outer sibling }"),
                    requestScope,
                )
                val task = withTimeout(5_000) { owner.await() }
                assertEquals(7, root.cell("sibling").value.await())
                val selections = world.schemas.fragmentFrom("fragment Update on Mutation { update }").materializeSelections
                val mutations = selections.mutationSelections(
                    world.schemas.loweredSchema,
                    requireNotNull(world.schemas.loweredSchema.mutationTypeDef),
                    selectionForestFactory = SelectionForestFactory(),
                )

                // Shared work catches the returned failure, so only the nested task can fail its owner.
                val caught = assertFails { task.resolveMutationSelectionSet(selections, mutations) }
                assertSame(failure, caught.originalBeforeStackTraceRecovery())

                if (failsRequest) {
                    assertSame(failure, withTimeout(5_000) { reported.await() }.originalBeforeStackTraceRecovery())
                    withTimeout(5_000) { requestJob.join() }
                    assertTrue(requestJob.isCancelled)
                } else {
                    assertTrue(requestJob.isActive)
                    assertTrue(task.fieldTaskScope.coroutineContext.job.isActive)
                    assertFalse(reported.isCompleted)
                }
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `nested mutation called from shared work retains its field task owner`() =
        runBlocking {
            val owner = CompletableDeferred<FieldResolverTask>()
            val nestedStarted = CompletableDeferred<Unit>()
            val nestedStopped = CompletableDeferred<Unit>()
            val mutationGate = CompletableDeferred<Unit>()
            val world = TestWorld.fromSDL(
                "type Query { outer: Int sibling: Int } type Mutation { update: Int }",
                fieldResolvers = { schemas ->
                    val schema = schemas.loweredSchema
                    mapOf(
                        schema.requireObjectField("Query", "outer") to
                            fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _, context ->
                                owner.complete(assertIs<FieldResolverTask>(context))
                                awaitCancellation()
                            },
                        schema.requireObjectField("Query", "sibling") to
                            fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> 7 },
                        schema.requireObjectField("Mutation", "update") to
                            fieldResolverOf(schema.emptyFragmentOf("Mutation")) { _, _ ->
                                nestedStarted.complete(Unit)
                                try {
                                    mutationGate.await()
                                    1
                                } finally {
                                    nestedStopped.complete(Unit)
                                }
                            },
                    )
                },
            )
            val requestJob = Job()
            val requestScope = CoroutineScope(resolverDispatcher + requestJob)
            try {
                val unrelated = requestScope.launch { awaitCancellation() }
                val root = SharedOperationContext.create(world.assumptions).startResolve(
                    world.schemas.operationSelectionsFrom("query { outer sibling }"),
                    requestScope,
                )
                val task = withTimeout(5_000) { owner.await() }
                val selections = world.schemas.fragmentFrom("fragment Update on Mutation { update }").materializeSelections
                val mutations = selections.mutationSelections(
                    world.schemas.loweredSchema,
                    requireNotNull(world.schemas.loweredSchema.mutationTypeDef),
                    selectionForestFactory = SelectionForestFactory(),
                )
                val sharedCall = requestScope.async {
                    task.resolveMutationSelectionSet(selections, mutations)
                }
                withTimeout(5_000) { nestedStarted.await() }
                assertEquals(7, withTimeout(5_000) { root.cell("sibling").value.await() })

                withTimeout(5_000) { requestJob.cancelAndJoin() }

                assertTrue(nestedStopped.isCompleted, "Cancelling the request must stop a nested mutation started from shared work")
                assertTrue(sharedCall.isCancelled)
                assertTrue(unrelated.isCancelled)
                assertFalse(root.cell("outer").value.isCompleted)
                assertFalse(mutationGate.isCompleted)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `startResolve publishes root shape before resolver values complete`(): Unit =
        runBlocking {
            val providerStarted = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val world = delayedWorld(providerStarted, gate)
            val selections = world.schemas.operationSelectionsFrom("query { fast slow }")
            val requestJob = Job()
            val requestScope = CoroutineScope(resolverDispatcher + requestJob)

            try {
                val root =
                    SharedOperationContext.create(world.assumptions).startResolve(selections, requestScope)
                val fast = root.cell("fast")
                val slow = root.cell("slow")

                assertFalse(slow.value.isCompleted)
                withTimeout(5_000) { providerStarted.await() }
                assertEquals(1, withTimeout(5_000) { fast.value.await() })
                assertFalse(slow.value.isCompleted)

                gate.complete(Unit)
                assertEquals(2, withTimeout(5_000) { slow.value.await() })
                assertTrue(slow.value.isCompleted)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `cancelling the request scope cancels resolver work`(): Unit =
        runBlocking {
            val providerStarted = CompletableDeferred<Unit>()
            val providerStopped = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val world = delayedWorld(providerStarted, gate, providerStopped)
            val selections = world.schemas.operationSelectionsFrom("query { slow }")
            val requestJob = Job()
            val requestScope = CoroutineScope(resolverDispatcher + requestJob)

            val root =
                SharedOperationContext.create(world.assumptions).startResolve(selections, requestScope)
            withTimeout(5_000) { providerStarted.await() }

            requestJob.cancelAndJoin()

            withTimeout(5_000) { providerStopped.await() }
            assertFalse(root.cell("slow").value.isCompleted)
            assertFalse(gate.isCompleted)
        }

    @Test
    fun `task-local cancellation becomes the affected field error`(): Unit =
        runBlocking {
            val providerStarted = CompletableDeferred<Unit>()
            val world =
                TestWorld.fromSDL(
                    schemaSDL = SCHEMA,
                    fieldResolvers = { schema ->
                        val slow = schema.loweredSchema.requireObjectField("Query", "slow")
                        mapOf(
                            slow to
                                fieldResolverOf(
                                    schema.fragmentFrom(
                                        "fragment Slow on Query { " +
                                            "dependency @include(if: ${'$'}ready) }",
                                        variableField = slow,
                                    ),
                                ) { _, _ -> 2 }
                                    .withVariablesProvider(setOf("ready")) {
                                        providerStarted.complete(Unit)
                                        throw CancellationException("provider cancelled")
                                    },
                        )
                    },
                )
            val selections = world.schemas.operationSelectionsFrom("query { slow }")
            val requestJob = Job()
            val requestScope = CoroutineScope(resolverDispatcher + requestJob)

            try {
                val root =
                    SharedOperationContext.create(world.assumptions).startResolve(selections, requestScope)
                val slow = root.cell("slow")

                withTimeout(5_000) { providerStarted.await() }
                assertTrue(requestJob.isActive)
                val error = assertIs<ErrorEngineResult>(slow.value.await())

                assertTrue(slow.value.isCompleted)
                assertEquals(
                    "provider cancelled",
                    assertIs<CancellationException>(error.errorData.cause).message,
                )
                assertTrue(requestJob.isActive)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `task-local cancellation becomes field errors without cancelling the request`(): Unit =
        runBlocking {
            val providerStarted = CompletableDeferred<Unit>()
            val world =
                TestWorld.fromSDL(
                    schemaSDL = SCHEMA,
                    fieldResolvers = { schema ->
                        val slow = schema.loweredSchema.requireObjectField("Query", "slow")
                        val dependent = schema.loweredSchema.requireObjectField("Query", "dependent")
                        mapOf(
                            slow to
                                fieldResolverOf(
                                    schema.fragmentFrom(
                                        "fragment Slow on Query { " +
                                            "dependency @include(if: ${'$'}ready) }",
                                        variableField = slow,
                                    ),
                                ) { _, _ -> 2 }
                                    .withVariablesProvider(setOf("ready")) {
                                        providerStarted.complete(Unit)
                                        throw CancellationException("provider cancelled")
                                    },
                            dependent to
                                fieldResolverOf(
                                    schema.fragmentFrom("fragment Dependent on Query { slow }"),
                                ) { _, _ -> error("dependent resolver should not execute") },
                        )
                    },
                )
            val selections = world.schemas.operationSelectionsFrom("query { dependent }")
            val requestJob = Job()
            val requestScope = CoroutineScope(resolverDispatcher + requestJob)

            try {
                val root =
                    SharedOperationContext.create(world.assumptions).startResolve(selections, requestScope)

                withTimeout(5_000) { providerStarted.await() }
                val slowError =
                    assertIs<ErrorEngineResult>(
                        withTimeout(5_000) { root.cell("slow").value.await() },
                    )
                assertIs<CancellationException>(slowError.errorData.cause)
                assertIs<ErrorEngineResult>(
                    withTimeout(5_000) { root.cell("dependent").value.await() },
                )
                assertTrue(requestJob.isActive)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `a resolver that cancels its own job publishes a field error and leaves its sibling alone`(): Unit =
        runBlocking {
            val world = TestWorld.fromSDL(
                "type Query { selfCancelling: Int sibling: Int }",
                fieldResolvers = { schemas ->
                    val schema = schemas.loweredSchema
                    mapOf(
                        schema.requireObjectField("Query", "selfCancelling") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ ->
                            currentCoroutineContext().job.cancel()
                            awaitCancellation()
                        },
                        schema.requireObjectField("Query", "sibling") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> 7 },
                    )
                },
            )
            val requestJob = Job()
            try {
                val root = SharedOperationContext.create(world.assumptions).startResolve(
                    world.schemas.operationSelectionsFrom("{ selfCancelling sibling }"),
                    CoroutineScope(resolverDispatcher + requestJob),
                )

                val error = assertIs<ErrorEngineResult>(withTimeout(5_000) { root.cell("selfCancelling").value.await() })
                assertIs<CancellationException>(error.errorData.cause)
                assertEquals(7, withTimeout(5_000) { root.cell("sibling").value.await() })
                assertTrue(requestJob.isActive)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `provider contract exception becomes a field error`(): Unit =
        runBlocking {
            val world =
                TestWorld.fromSDL(
                    schemaSDL = SCHEMA,
                    fieldResolvers = { schema ->
                        val slow = schema.loweredSchema.requireObjectField("Query", "slow")
                        mapOf(
                            slow to
                                fieldResolverOf(
                                    schema.fragmentFrom(
                                        "fragment Slow on Query { " +
                                            "dependency @include(if: ${'$'}ready) }",
                                        variableField = slow,
                                    ),
                                ) { _, _ -> 2 }
                                    .withVariablesProvider(setOf("ready")) { emptyMap() },
                        )
                    },
                )
            val selections = world.schemas.operationSelectionsFrom("query { slow }")
            val requestJob = Job()
            val requestScope = CoroutineScope(resolverDispatcher + requestJob)

            try {
                val root =
                    SharedOperationContext.create(world.assumptions).startResolve(selections, requestScope)
                val error =
                    assertIs<ErrorEngineResult>(
                        withTimeout(5_000) { root.cell("slow").value.await() },
                    )
                val publicationFailure = assertIs<IllegalStateException>(error.errorData.cause)

                assertTrue(
                    publicationFailure.message.orEmpty().contains(
                        "VariablesProvider returned invalid variables. Missing keys: ready",
                    ),
                )
                assertTrue(requestJob.isActive)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `interruption from a field resolver fails resolution instead of becoming a field error`() {
        val interruption = InterruptedException("interrupted")
        val world = TestWorld.fromSDL(
            SCHEMA,
            fieldResolvers = { schema ->
                val fast = schema.loweredSchema.requireObjectField("Query", "fast")
                mapOf(fast to fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ -> throw interruption })
            },
        )

        val thrown = assertFailsWith<InterruptedException> { resolveFastAndSlow(world) }
        assertSame(interruption, thrown.originalBeforeStackTraceRecovery())
    }

    @Test
    fun `interruption from a variables provider fails resolution instead of becoming a field error`() {
        val interruption = InterruptedException("interrupted")
        val world = TestWorld.fromSDL(
            SCHEMA,
            fieldResolvers = { schema ->
                val slow = schema.loweredSchema.requireObjectField("Query", "slow")
                val fragment = schema.fragmentFrom("fragment Slow on Query { dependency @include(if: ${'$'}ready) }", variableField = slow)
                mapOf(slow to fieldResolverOf(fragment) { _, _ -> 2 }.withVariablesProvider(setOf("ready")) { throw interruption })
            },
        )

        val thrown = assertFailsWith<InterruptedException> { resolveFastAndSlow(world) }
        assertSame(interruption, thrown.originalBeforeStackTraceRecovery())
    }

    @Test
    fun `interruption from a field checker fails resolution instead of becoming a checker failure`() {
        val interruption = InterruptedException("interrupted")
        val world = TestWorld.fromSDL(
            SCHEMA,
            fieldCheckers = { schema ->
                val fast = schema.loweredSchema.requireObjectField("Query", "fast")
                mapOf(fast to FieldCheckerResolver.of(fast, schema.loweredSchema.requireQueryTypeDef()) { _, _, _ -> throw interruption })
            },
        )

        val thrown = assertFailsWith<InterruptedException> { resolveFastAndSlow(world) }
        assertSame(interruption, thrown.originalBeforeStackTraceRecovery())
    }

    @Test
    fun `interruption from a type checker fails resolution instead of becoming a checker failure`() {
        val interruption = InterruptedException("interrupted")
        val world = TestWorld.fromSDL(
            "type Query { item: Item } type Item { value: Int }",
            fieldResolvers = { schema ->
                mapOf(
                    schema.loweredSchema.requireObjectField("Query", "item") to fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ ->
                        viaduct.engine.runtime2.model.engineObjectDataOf(schema.loweredSchema.requireType("Item") as ViaductSchema.Object)
                    }
                )
            },
            typeCheckers = { schema ->
                val query = schema.loweredSchema.requireType("Item") as ViaductSchema.Object
                mapOf(query to TypeCheckerResolver.of(query, schema.loweredSchema.requireQueryTypeDef()) { _, _ -> throw interruption })
            },
        )

        val thrown = assertFailsWith<InterruptedException> { SharedOperationContext.create(world.assumptions).resolveWithTestDispatcher(world.schemas.operationSelectionsFrom("{ item { value } }")) }
        assertSame(interruption, thrown.originalBeforeStackTraceRecovery())
    }

    @Test
    fun `field exception does not cancel queued sibling producers`(): Unit =
        runBlocking {
            ResolutionDispatcherFactory.create(1).use { dispatcher ->
                val siblingStarted = CompletableDeferred<Unit>()
                val world =
                    TestWorld.fromSDL(
                        schemaSDL = SCHEMA,
                        fieldResolvers = { schema ->
                            val fast = schema.loweredSchema.requireObjectField("Query", "fast")
                            val slow = schema.loweredSchema.requireObjectField("Query", "slow")
                            mapOf(
                                fast to
                                    fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ ->
                                        throw NullPointerException("tenant bug")
                                    },
                                slow to
                                    fieldResolverOf(
                                        schema.fragmentFrom(
                                            "fragment Slow on Query { " +
                                                "dependency @include(if: ${'$'}ready) }",
                                            variableField = slow,
                                        ),
                                    ) { _, _ -> 2 }
                                        .withVariablesProvider(setOf("ready")) {
                                            siblingStarted.complete(Unit)
                                            mapOf("ready" to false)
                                        },
                            )
                        },
                    )
                val selections =
                    world.schemas.operationSelectionsFrom("query { fast slow }")
                val requestJob = Job()
                val requestScope = CoroutineScope(dispatcher + requestJob)

                try {
                    val root =
                        SharedOperationContext.create(world.assumptions).startResolve(selections, requestScope)
                    val fastError =
                        assertIs<ErrorEngineResult>(
                            withTimeout(5_000) { root.cell("fast").value.await() },
                        )
                    val slowValue = withTimeout(5_000) { root.cell("slow").value.await() }

                    assertEquals(
                        "tenant bug",
                        assertIs<NullPointerException>(fastError.errorData.cause).message,
                    )
                    assertEquals(2, slowValue)
                    withTimeout(5_000) { siblingStarted.await() }
                    assertTrue(requestJob.isActive)
                } finally {
                    requestJob.cancelAndJoin()
                }
            }
        }

    @Test
    fun `request cancellation before coroutine entry never starts the resolver`(): Unit =
        runBlocking {
            ResolutionDispatcherFactory.create(1).use { dispatcher ->
                val blockerStarted = CountDownLatch(1)
                val releaseBlocker = CountDownLatch(1)
                val resolverStarted = AtomicBoolean()
                dispatcher.executor.execute {
                    blockerStarted.countDown()
                    releaseBlocker.await()
                }
                assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))

                val world =
                    TestWorld.fromSDL(
                        schemaSDL = SCHEMA,
                        fieldResolvers = { schema ->
                            val fast = schema.loweredSchema.requireObjectField("Query", "fast")
                            mapOf(
                                fast to
                                    fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ ->
                                        resolverStarted.set(true)
                                        1
                                    },
                            )
                        },
                    )
                val requestJob = Job()
                val requestScope = CoroutineScope(dispatcher + requestJob)

                try {
                    val root =
                        SharedOperationContext.create(world.assumptions).startResolve(
                            world.schemas.operationSelectionsFrom("query { fast }"),
                            requestScope,
                        )
                    requestJob.cancel(CancellationException("cancelled before dispatch"))
                    releaseBlocker.countDown()

                    withTimeout(5_000) { requestJob.join() }
                    assertFalse(root.cell("fast").value.isCompleted)
                    assertFalse(resolverStarted.get())
                } finally {
                    releaseBlocker.countDown()
                    requestJob.cancelAndJoin()
                }
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a pending source argument delays dependent resolvers while healthy work finishes`(): Unit =
        runTest {
            val providedValue = CompletableDeferred<Int>()
            val providerStarted = CompletableDeferred<Unit>()
            val resolverCalls = mutableListOf<String>()
            val world = variableDependentQuery(
                // result requires source, whose value argument waits for the suspended variable provider.
                resultRequiredSelections = "source(value: \$provided)",
                provideVariables = {
                    providerStarted.complete(Unit)
                    mapOf("provided" to providedValue.await())
                },
                resolveSource = { value ->
                    resolverCalls += "source"
                    value
                },
                resolveResult = { input ->
                    resolverCalls += "result"
                    input.get("source")
                },
                healthyValue = 42,
            )
            val result = SharedOperationContext.create(world.assumptions).startResolve(
                world.schemas.operationSelectionsFrom("{ result healthy }"),
                backgroundScope,
            )
            runCurrent()
            assertTrue(providerStarted.isCompleted)
            assertEquals(42, result.cell("healthy").value.get())
            assertEquals(emptyList<String>(), resolverCalls)
            assertFalse(result.cell("result").value.isCompleted)

            providedValue.complete(7)
            runCurrent()
            assertEquals(listOf("source", "result"), resolverCalls)
            assertEquals(7, result.cell("result").value.get())
        }

    private fun resolveFastAndSlow(world: TestWorld) = SharedOperationContext.create(world.assumptions).resolveWithTestDispatcher(world.schemas.operationSelectionsFrom("query { fast slow }"))

    private fun Throwable.originalBeforeStackTraceRecovery(): Throwable = generateSequence(this) { it.cause }.last()

    private fun variableDependentQuery(
        resultRequiredSelections: String,
        provideVariables: suspend () -> Map<String, Any?>,
        resolveSource: suspend (Int) -> Any?,
        resolveResult: suspend (EngineObjectData.Sync) -> Any?,
        healthyValue: Int,
    ): TestWorld =
        TestWorld.fromSDL(
            "type Query { source(value: Int!): Int result: Int healthy: Int }",
            fieldResolvers = { schemas ->
                val schema = schemas.loweredSchema
                val result = schema.requireObjectField("Query", "result")
                mapOf(
                    schema.requireObjectField("Query", "source") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, arguments ->
                        resolveSource(arguments.fieldValues.getValue("value") as Int)
                    },
                    result to fieldResolverOf(
                        schemas.fragmentFrom("fragment ResultInput on Query { $resultRequiredSelections }", variableField = result),
                    ) { input, _ ->
                        resolveResult(input)
                    }.withVariablesProvider(setOf("provided")) {
                        provideVariables()
                    },
                    schema.requireObjectField("Query", "healthy") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> healthyValue },
                )
            },
        )

    private fun queryWithOwnedValueResolver(resolveValue: suspend (CoroutineScope) -> Any?): TestWorld =
        TestWorld.fromSDL(
            "type Query { value: Int }",
            fieldResolvers = { schemas ->
                val schema = schemas.loweredSchema
                mapOf(
                    schema.requireObjectField("Query", "value") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _, context ->
                        resolveValue(assertIs<FieldResolverTask>(context).fieldTaskScope)
                    },
                )
            },
        )

    private fun delayedWorld(
        providerStarted: CompletableDeferred<Unit>,
        gate: CompletableDeferred<Unit>,
        providerStopped: CompletableDeferred<Unit>? = null,
    ): TestWorld =
        TestWorld.fromSDL(
            schemaSDL = SCHEMA,
            fieldResolvers = { schema ->
                val fast = schema.loweredSchema.requireObjectField("Query", "fast")
                val slow = schema.loweredSchema.requireObjectField("Query", "slow")
                mapOf(
                    fast to fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ -> 1 },
                    slow to
                        fieldResolverOf(
                            schema.fragmentFrom(
                                "fragment Slow on Query { " +
                                    "dependency @include(if: ${'$'}ready) }",
                                variableField = slow,
                            ),
                        ) { _, _ -> 2 }
                            .withVariablesProvider(setOf("ready")) {
                                providerStarted.complete(Unit)
                                try {
                                    gate.await()
                                    mapOf("ready" to false)
                                } finally {
                                    providerStopped?.complete(Unit)
                                }
                            },
                )
            },
        )

    private fun ObjectEngineResult.cell(fieldName: String) =
        getCell(
            ObjectEngineResult.GroundKey.of(
                type.requireField(fieldName),
                emptyMap(),
            ),
        )

    private suspend fun <T> Promise<T>.awaitFailure(): Exception =
        try {
            await()
            error("Promise completed successfully")
        } catch (failure: Exception) {
            failure
        }

    private class InvocationRecordingObserver : ResolutionObserver {
        private val invokedOccurrences = ConcurrentHashMap.newKeySet<ResolverOccurrenceId>()
        private val queryResults = ConcurrentHashMap<ResolverOccurrenceId, ConcurrentLinkedQueue<ObjectEngineResult>>()
        val events = CopyOnWriteArrayList<ResolverInvocationObservation>()

        override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { observation ->
            invokedOccurrences += observation.resolverOccurrenceId
            events += observation
        }

        override val onQueryFragmentPrepared: (ResolverOccurrenceId, ObjectEngineResult, OEROccurrence?) -> Unit = { resolverOccurrenceId, result, _ ->
            queryResults.computeIfAbsent(resolverOccurrenceId) { ConcurrentLinkedQueue() }.add(result)
        }

        fun invokedResolverOccurrences(): Set<ResolverOccurrenceId> = invokedOccurrences.toSet()

        fun queryFragmentResults(resolverOccurrenceId: ResolverOccurrenceId): List<ObjectEngineResult> = queryResults[resolverOccurrenceId]?.toList().orEmpty()

        fun allQueryFragmentResults(): Map<ResolverOccurrenceId, List<ObjectEngineResult>> = queryResults.mapValues { (_, results) -> results.toList() }
    }

    private companion object {
        val SCHEMA =
            """
            type Query {
              fast: Int!
              slow: Int!
              dependent: Int!
              dependency: Int!
            }
            """.trimIndent()
    }
}
