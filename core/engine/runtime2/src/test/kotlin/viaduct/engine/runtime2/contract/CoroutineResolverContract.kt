@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.EngineResultCell
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.UncompletedPromiseException
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.outputValue
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.registry.FieldValueResolver
import viaduct.engine.runtime2.model.registry.ResolverFragmentTemplates
import viaduct.engine.runtime2.model.registry.ResolverRegistry
import viaduct.engine.runtime2.model.registry.VariablesProviderFunction
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.requireField
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.sameCompletedResultAs
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.emptyFragmentOf
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.model.toCanonicalMaterializeSelectionForest
import viaduct.engine.runtime2.resolution.framework.CycleCheckState
import viaduct.engine.runtime2.resolution.framework.CycleSlotKind
import viaduct.engine.runtime2.resolution.framework.CycleTask
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.ResolutionObserver
import viaduct.engine.runtime2.resolution.framework.ResolverInvocationObservation
import viaduct.engine.runtime2.resolution.framework.ResolverReadCycleException
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.schema.querySelectionsFrom
import viaduct.graphql.schema.ViaductSchema

/** Shared subject adapter and request helpers for coroutine resolver contracts. Contains no tests. */
abstract class CoroutineResolverTestSubject {
    open val selectiveResolvers: Boolean
        get() = true
    open val usePrecomputedConstructionDemand: Boolean get() = false
    open val coalescesGroundedKeys: Boolean get() = true
    open val usesSingularQueryOER: Boolean
        get() = false

    val coroutineResolverSubject: CoroutineResolverTestSubject
        get() = this

    fun constructionDemandOperation(operation: SharedOperationContext<*>): SharedOperationContext<*> =
        if (!usePrecomputedConstructionDemand) {
            operation
        } else {
            SharedOperationContext.create(
                world = Assumptions.of(
                    schema = operation.world.schema,
                    resolverRegistry = operation.world.resolverRegistry,
                    usePrecomputedConstructionDemand = true,
                ),
                variableBindings = operation.variableBindings,
                resolutionObserver = operation.resolutionObserver,
                engineExecutionContext = operation.engineExecutionContext,
            )
        }

    /** Starts a request under [requestScope] and exposes its live root for lifecycle assertions. */
    abstract fun startResolution(
        operation: SharedOperationContext<*>,
        requestScope: CoroutineScope,
        selections: SelectionForest,
        cycleChecker: CycleCheckState,
    ): ObjectEngineResult

    fun resolve(
        operation: SharedOperationContext<*>,
        selections: SelectionForest,
        cycleChecker: CycleCheckState = CycleCheckState.create(),
    ): ObjectEngineResult =
        runBlocking {
            withTimeout(5_000) {
                coroutineScope { startResolution(operation, this, selections, cycleChecker) }
            }
        }
}

/** Common promise lifecycle and failure protocol for Resolver21-23 and Resolution. */
interface CoroutineResolverContract {
    val coroutineResolverSubject: CoroutineResolverTestSubject

    @Test
    fun `installs every local promise before any local producer starts`() {
        val registeredKeys = linkedSetOf<ObjectEngineResult.GroundKey>()
        var producerStarts = 0
        val invocationObserver = object : ResolutionObserver {
            override val onResolverInvocation: (ResolverInvocationObservation) -> Unit = { _ ->
                producerStarts += 1
                assertEquals(setOf("first", "second"), registeredKeys.map { it.field.name }.toSet())
            }
        }
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query {
                     first: Int! @resolver(script: "1")
                     second: Int! @resolver(script: "2")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val expectedKeys =
            setOf(
                world.schema.groundKey("Query", "first"),
                world.schema.groundKey("Query", "second"),
            )
        val cycleChecker =
            object : CycleCheckState {
                override fun registerWriter(
                    owner: Any,
                    kind: CycleSlotKind,
                    writer: CycleTask,
                ) {
                    registeredKeys += writer.path.last() as ObjectEngineResult.GroundKey
                }

                override fun cycleCheck(
                    reader: CycleTask,
                    owner: Any,
                    kind: CycleSlotKind,
                ) {}
            }
        val selections =
            testWorld.schemas.fragmentFrom("fragment ignored on Query { first second }").subselections

        resolve(SharedOperationContext.create(world, resolutionObserver = invocationObserver), selections, cycleChecker)

        assertEquals(expectedKeys, registeredKeys)
        assertEquals(2, producerStarts)
    }

    @Test
    fun `installs active child promises before publishing their ancestor value`() {
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query { child: Child! @resolver(script: "{:}") }
                    type Child {
                     first: Int! @resolver(script: "1")
                     second: Int! @resolver(script: "2")
                    }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val childKey = world.schema.groundKey("Query", "child")
        val expectedChildKeys =
            setOf(
                world.schema.groundKey("Child", "first"),
                world.schema.groundKey("Child", "second"),
            )
        val expectedChildResultKeys = expectedChildKeys
        var rootCell: EngineResultCell? = null
        val childRegistrations = linkedSetOf<ObjectEngineResult.GroundKey>()
        val cycleChecker =
            object : CycleCheckState {
                override fun registerWriter(
                    owner: Any,
                    kind: CycleSlotKind,
                    writer: CycleTask,
                ) {
                    if (writer.path.size == 1) {
                        rootCell = owner as EngineResultCell
                    } else {
                        assertFailsWith<UncompletedPromiseException> {
                            assertNotNull(rootCell).value.get()
                        }
                        childRegistrations += writer.path.last() as ObjectEngineResult.GroundKey
                    }
                }

                override fun cycleCheck(
                    reader: CycleTask,
                    owner: Any,
                    kind: CycleSlotKind,
                ) {}
            }
        val selections =
            testWorld.schemas.fragmentFrom("fragment ignored on Query { child { first second } }")
                .subselections

        val result = resolve(SharedOperationContext.create(world), selections, cycleChecker)

        assertEquals(expectedChildKeys, childRegistrations)
        val child = assertIs<ObjectEngineResult>(result.getCell(childKey).value.get())
        assertEquals(expectedChildResultKeys, child.keys)
    }

    @Test
    fun `resolver read cycles become field errors before timeout`() {
        val testWorld =
            TestWorld.fromSDL(
                schemaSDL = "type Query { first: Int!, second: Int! }",
                fieldResolvers = { schema ->
                    mapOf(
                        schema.loweredSchema.requireField("Query", "first") to
                            fieldResolverOf(
                                schema.fragmentFrom(
                                    "fragment ignored on Query { second }",
                                ),
                            ) { _, _ -> 1 },
                        schema.loweredSchema.requireField("Query", "second") to
                            fieldResolverOf(
                                schema.loweredSchema.emptyFragmentOf("Query"),
                            ) { _, _ -> 2 },
                    )
                },
            )
        val first = testWorld.schema.requireObjectField("Query", "first")
        val second = testWorld.schema.requireObjectField("Query", "second")
        // Bypass registry cycle validation, while keeping each resolver's field identity valid.
        val cyclicResolver = FieldValueResolver.of(
            field = second,
            fragmentTemplates =
                ResolverFragmentTemplates(
                    objectFragmentTemplate =
                        testWorld.resolverRegistry
                            .resolver(first)
                            .declaredDependencies.objectFragment
                            .toCanonicalMaterializeSelectionForest(),
                    queryFragmentTemplate =
                        testWorld.resolverRegistry
                            .resolver(second)
                            .declaredDependencies.queryFragment
                            .toCanonicalMaterializeSelectionForest(),
                ),
            queryType = testWorld.schema.requireQueryTypeDef(),
            function = { _, _, _, _, _ -> 2 },
            selectionForestFactory = SelectionForestFactory(),
        )
        val malformedRegistry =
            registryOverride(testWorld.resolverRegistry) { field, delegate ->
                when (field) {
                    first -> delegate.resolver(first)
                    second -> cyclicResolver
                    else -> null
                }
            }
        val world =
            Assumptions.of(
                schema = testWorld.schema,
                resolverRegistry = malformedRegistry,
            )
        val selections =
            testWorld.schemas.fragmentFrom("fragment ignored on Query { first }").subselections

        val result = resolve(SharedOperationContext.create(world), selections)
        val error = assertIs<ErrorEngineResult>(result.getCell(second.groundKey()).get())
        val failure = assertIs<ResolverReadCycleException>(error.errorData.cause)

        assertEquals(failure.cycle.first(), failure.cycle.last())
        assertTrue(failure.cycle.flatMap { it.path }.contains(second.groundKey()))
    }

    @Test
    fun `resolver failure becomes an error consumed by waiting siblings`() {
        val failure = IllegalStateException("resolver failed")
        val testWorld =
            TestWorld.fromSDL(
                schemaSDL = "type Query { failed: Int!, waiting: Int! }",
                fieldResolvers = { schema ->
                    mapOf(
                        schema.loweredSchema.requireField("Query", "failed") to
                            fieldResolverOf(
                                schema.loweredSchema.emptyFragmentOf("Query"),
                            ) { _, _ -> throw failure },
                        schema.loweredSchema.requireField("Query", "waiting") to
                            fieldResolverOf(
                                schema.fragmentFrom(
                                    "fragment ignored on Query { failed }",
                                ),
                            ) { input, _ ->
                                input.selectionValues().getValue("failed")
                            },
                    )
                },
            )
        val world = testWorld.assumptions
        val selections =
            testWorld.schemas.fragmentFrom("fragment ignored on Query { waiting }").subselections

        val result = resolve(SharedOperationContext.create(world), selections)
        for (fieldName in listOf("failed", "waiting")) {
            val error = assertIs<ErrorEngineResult>(result.getCell(world.schema.groundKey("Query", fieldName)).get())
            assertPreserved(failure, error.errorData.cause)
        }
        assertCompletedAndWriteOnce(result)
    }

    @Test
    fun `a resolver that cancels its own job publishes a field error and leaves its sibling alone`() {
        val testWorld =
            TestWorld.fromSDL(
                schemaSDL = "type Query { selfCancelling: Int, sibling: Int }",
                fieldResolvers = { schema ->
                    mapOf(
                        schema.loweredSchema.requireField("Query", "selfCancelling") to
                            fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ ->
                                currentCoroutineContext().job.cancel()
                                awaitCancellation()
                            },
                        schema.loweredSchema.requireField("Query", "sibling") to
                            fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ -> 7 },
                    )
                },
            )
        val world = testWorld.assumptions

        val result = resolve(SharedOperationContext.create(world), testWorld.schemas.querySelectionsFrom("{ selfCancelling sibling }"))

        val error = assertIs<ErrorEngineResult>(result.getCell(world.schema.groundKey("Query", "selfCancelling")).get())
        assertIs<CancellationException>(error.errorData.cause)
        assertEquals(7, result.getCell(world.schema.groundKey("Query", "sibling")).get())
        assertCompletedAndWriteOnce(result)
    }

    @Test
    fun `field and reference exceptions leave unrelated fields running`() {
        for (failure in listOf(IllegalStateException("resolver failed"), CancellationException("local cancellation"))) {
            val worldFixture = fieldFailureWorld(failure)
            val world = worldFixture.assumptions
            val result = resolve(SharedOperationContext.create(world), worldFixture.schemas.querySelectionsFrom("{ failed reference items healthy }"))
            for (name in listOf("failed", "reference")) {
                assertPreserved(failure, assertIs<ErrorEngineResult>(result.getCell(world.schema.groundKey("Query", name)).get()).errorData.cause)
            }
            val items = assertIs<ListEngineResult>(result.getCell(world.schema.groundKey("Query", "items")).get())
            assertPreserved(failure, assertIs<ErrorEngineResult>(items[0].get()).errorData.cause)
            assertEquals(7, items[1].get())
            assertEquals(42, result.getCell(world.schema.groundKey("Query", "healthy")).get())
            assertCompletedAndWriteOnce(result)
        }
    }

    @Test
    fun `orchestration exceptions fail the request including Query fragment orchestration`(): Unit =
        runBlocking {
            for (failedField in listOf("consumer", "dependency")) {
                val failure = IllegalStateException("Failed to install $failedField")
                var consumerInvoked = false
                val worldFixture = queryFailureWorld { consumerInvoked = true }
                val world = worldFixture.assumptions
                val cycleChecker = object : CycleCheckState {
                    override fun registerWriter(
                        owner: Any,
                        kind: CycleSlotKind,
                        writer: CycleTask
                    ) {
                        if ((writer.path.last() as ObjectEngineResult.ObjectKey).field.name == failedField) throw failure
                    }

                    override fun cycleCheck(
                        reader: CycleTask,
                        owner: Any,
                        kind: CycleSlotKind
                    ) {}
                }
                val observed = CompletableDeferred<Throwable>()
                val requestJob = Job()
                val requestScope = CoroutineScope(
                    coroutineContext + requestJob + CoroutineExceptionHandler { _, cause -> observed.complete(cause) },
                )
                try {
                    startResolution(SharedOperationContext.create(world), requestScope, worldFixture.schemas.querySelectionsFrom("{ consumer }"), cycleChecker)
                    assertSame(failure, withTimeout(5_000) { observed.await() })
                    assertTrue(requestJob.isCancelled)
                    assertFalse(consumerInvoked)
                } finally {
                    requestJob.cancelAndJoin()
                }
            }
        }

    @Test
    fun `a JVM Error from an orchestration with active work fails the request through its exception handler`(): Unit =
        runBlocking {
            val failure = AssertionError("Failed to install consumer")
            var consumerInvoked = false
            val worldFixture = queryFailureWorld { consumerInvoked = true }
            val world = worldFixture.assumptions
            val cycleChecker = object : CycleCheckState {
                override fun registerWriter(
                    owner: Any,
                    kind: CycleSlotKind,
                    writer: CycleTask
                ) {
                    if ((writer.path.last() as ObjectEngineResult.ObjectKey).field.name == "consumer") throw failure
                }

                override fun cycleCheck(
                    reader: CycleTask,
                    owner: Any,
                    kind: CycleSlotKind
                ) {}
            }
            val observed = CompletableDeferred<Throwable>()
            val requestJob = Job()
            val requestScope = CoroutineScope(
                coroutineContext + requestJob + CoroutineExceptionHandler { _, cause -> observed.complete(cause) },
            )
            try {
                startResolution(SharedOperationContext.create(world), requestScope, worldFixture.schemas.querySelectionsFrom("{ consumer }"), cycleChecker)
                assertSame(failure, withTimeout(5_000) { observed.await() })
                assertTrue(requestJob.isCancelled)
                assertFalse(consumerInvoked)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `JVM Error escapes unchanged`(): Unit =
        runBlocking {
            val failure = Error("process-level failure")
            val worldFixture = fieldFailureWorld(failure)
            val world = worldFixture.assumptions
            val observed = CompletableDeferred<Throwable>()
            val requestJob = Job()
            val requestScope = CoroutineScope(
                coroutineContext + requestJob + CoroutineExceptionHandler { _, cause -> observed.complete(cause) },
            )
            try {
                startResolution(SharedOperationContext.create(world), requestScope, worldFixture.schemas.querySelectionsFrom("{ failed }"), CycleCheckState.create())
                assertPreserved(failure, withTimeout(5_000) { observed.await() })
                assertFalse(requestJob.isActive)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `Query producer failures become field errors without stopping unrelated fields`() {
        for (failure in listOf(IllegalStateException("Query producer failed"), CancellationException("local cancellation"))) {
            var consumerInvoked = false
            val worldFixture =
                queryFailureWorld(
                    dependencyFailure = failure.takeIf { usesSingularQueryOER },
                ) { consumerInvoked = true }
            val world = worldFixture.assumptions
            if (usesSingularQueryOER) {
                val result = resolve(
                    SharedOperationContext.create(world),
                    worldFixture.schemas.querySelectionsFrom("{ consumer reference healthy }"),
                )
                for (name in listOf("consumer", "reference")) {
                    assertPreserved(
                        failure,
                        assertIs<ErrorEngineResult>(
                            result.getCell(world.schema.groundKey("Query", name)).get(),
                        ).errorData.cause,
                    )
                }
                assertTrue(consumerInvoked)
                assertEquals(42, result.getCell(world.schema.groundKey("Query", "healthy")).get())
                assertCompletedAndWriteOnce(result)
                continue
            }
            val observer = object : ResolutionObserver {
                override val onQueryFragmentPrepared: (
                    ResolverOccurrenceId,
                    ObjectEngineResult,
                    OEROccurrence?
                ) -> Unit = { _, _, _ -> throw failure }
            }
            val result = resolve(
                SharedOperationContext.create(world, resolutionObserver = observer),
                worldFixture.schemas.querySelectionsFrom("{ consumer reference healthy }"),
            )
            for (name in listOf("consumer", "reference")) {
                assertPreserved(failure, assertIs<ErrorEngineResult>(result.getCell(world.schema.groundKey("Query", name)).get()).errorData.cause)
            }
            assertFalse(consumerInvoked)
            assertEquals(42, result.getCell(world.schema.groundKey("Query", "healthy")).get())
            assertCompletedAndWriteOnce(result)
        }
    }

    @Test
    fun `independent reference Query preparation failures remain field local`() {
        for (
        failure in
        listOf(
            IllegalStateException("preparation failed"),
            CancellationException("local preparation cancellation"),
        )
        ) {
            var targetInvocations = 0
            var dependencyInvocations = 0
            val testWorld =
                TestWorld.fromSDL(
                    schemaSDL =
                        "type Query { first: Int!, second: Int!, target: Int!, dependency: Int!, healthy: Int! }",
                    fieldResolvers = { schema ->
                        val empty = schema.loweredSchema.emptyFragmentOf("Query")
                        val target = schema.loweredSchema.requireObjectField("Query", "target")
                        mapOf(
                            schema.loweredSchema.requireObjectField("Query", "first") to
                                fieldResolverOf(empty) { _, _ ->
                                    RootFieldReferenceData.of(listOf(target), emptyMap())
                                },
                            schema.loweredSchema.requireObjectField("Query", "second") to
                                fieldResolverOf(empty) { _, _ ->
                                    RootFieldReferenceData.of(listOf(target), emptyMap())
                                },
                            target to
                                fieldResolverOf(
                                    empty,
                                    schema.fragmentFrom(
                                        "fragment TargetQuery on Query { dependency }",
                                    ),
                                ) { _, query, _ ->
                                    targetInvocations += 1
                                    query.outputValue("dependency")
                                },
                            schema.loweredSchema.requireObjectField("Query", "dependency") to
                                fieldResolverOf(empty) { _, _ ->
                                    dependencyInvocations += 1
                                    7
                                },
                            schema.loweredSchema.requireObjectField("Query", "healthy") to
                                fieldResolverOf(empty) { _, _ -> 42 },
                        )
                    },
                )
            val world = testWorld.assumptions
            val observer = object : ResolutionObserver {
                override val onQueryFragmentPrepared: (
                    ResolverOccurrenceId,
                    ObjectEngineResult,
                    OEROccurrence?
                ) -> Unit = { _, _, _ -> throw failure }
            }

            val result =
                resolve(
                    SharedOperationContext.create(world, resolutionObserver = observer),
                    testWorld.schemas.querySelectionsFrom("{ first second healthy }"),
                )

            for (name in listOf("first", "second")) {
                assertSame(
                    failure,
                    assertIs<ErrorEngineResult>(
                        result.getCell(world.schema.groundKey("Query", name)).get(),
                    ).errorData.cause,
                )
            }
            assertEquals(0, targetInvocations)
            assertEquals(0, dependencyInvocations)
            assertEquals(42, result.getCell(world.schema.groundKey("Query", "healthy")).get())
        }
    }

    @Test
    fun `request cancellation stops suspended primary and reference providers`(): Unit =
        runBlocking {
            for (fieldName in listOf("consumer", "reference")) {
                val entered = CompletableDeferred<Unit>()
                val exited = CompletableDeferred<Unit>()
                val requestJob = Job()
                val requestScope = CoroutineScope(coroutineContext + requestJob + Dispatchers.Default)
                val fixture = providerCancellationWorld(provider = {
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        exited.complete(Unit)
                    }
                })
                // Reference families run providers synchronously while resolution starts, so startup itself is request work here.
                val reader = requestScope.async {
                    val result = startResolution(
                        SharedOperationContext.create(fixture.assumptions),
                        this,
                        fixture.schemas.querySelectionsFrom("{ $fieldName }"),
                        CycleCheckState.create(),
                    )
                    result.getCell(fixture.schema.groundKey("Query", fieldName)).value.await()
                }
                try {
                    withTimeout(5_000) { entered.await() }
                    requestJob.cancel(CancellationException("request cancelled during provider"))
                    withTimeout(5_000) {
                        exited.await()
                        requestJob.join()
                    }
                    assertTrue(reader.isCancelled)
                } finally {
                    requestJob.cancelAndJoin()
                }
            }
        }

    @Test
    fun `request cancellation stops work before field entry and during Query production`(): Unit =
        runBlocking {
            if (usesSingularQueryOER) {
                assertSharedQueryCancellation()
                return@runBlocking
            }
            for (cancelBeforeEntry in listOf(true, false)) {
                val requestJob = Job()
                val requestScope = CoroutineScope(coroutineContext + requestJob)
                val cancellation = CancellationException("request cancelled")
                var producerEntered = false
                var consumerInvoked = false
                val worldFixture = queryFailureWorld { consumerInvoked = true }
                val world = worldFixture.assumptions
                val observer = object : ResolutionObserver {
                    override val onQueryFragmentPrepared: (
                        ResolverOccurrenceId,
                        ObjectEngineResult,
                        OEROccurrence?
                    ) -> Unit = { _, _, _ ->
                        producerEntered = true
                        requestJob.cancel(cancellation)
                        throw cancellation
                    }
                }
                try {
                    val result = startResolution(
                        SharedOperationContext.create(world, resolutionObserver = observer),
                        requestScope,
                        worldFixture.schemas.querySelectionsFrom("{ consumer }"),
                        CycleCheckState.create(),
                    )
                    if (cancelBeforeEntry) requestJob.cancel(cancellation)
                    withTimeout(5_000) { requestJob.join() }
                    assertFalse(result.getCell(world.schema.groundKey("Query", "consumer")).value.isCompleted)
                    assertEquals(!cancelBeforeEntry, producerEntered)
                    assertFalse(consumerInvoked)
                } finally {
                    requestJob.cancelAndJoin()
                }
            }
        }

    private suspend fun assertSharedQueryCancellation() {
        for (cancelBeforeEntry in listOf(true, false)) {
            val requestJob = Job()
            val requestScope = CoroutineScope(kotlin.coroutines.coroutineContext + requestJob)
            val cancellation = CancellationException("request cancelled")
            val producerEntered = CompletableDeferred<Unit>()
            val producerExited = CompletableDeferred<Unit>()
            var producerInvocations = 0
            var ownerInvocations = 0
            val testWorld =
                TestWorld.fromSDL(
                    schemaSDL =
                        "type Query { dependency: Int!, first: Int!, second: Int! }",
                    fieldResolvers = { schema ->
                        val empty = schema.loweredSchema.emptyFragmentOf("Query")
                        val ownerQuery =
                            schema.fragmentFrom(
                                "fragment OwnerQuery on Query { dependency }",
                            )
                        mapOf(
                            schema.loweredSchema.requireObjectField("Query", "dependency") to
                                fieldResolverOf(empty) { _, _ ->
                                    producerInvocations += 1
                                    producerEntered.complete(Unit)
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        producerExited.complete(Unit)
                                    }
                                },
                            schema.loweredSchema.requireObjectField("Query", "first") to
                                fieldResolverOf(empty, ownerQuery) { _, _, _ ->
                                    ownerInvocations += 1
                                    1
                                },
                            schema.loweredSchema.requireObjectField("Query", "second") to
                                fieldResolverOf(empty, ownerQuery) { _, _, _ ->
                                    ownerInvocations += 1
                                    2
                                },
                        )
                    },
                )
            val world = testWorld.assumptions
            try {
                val result =
                    startResolution(
                        SharedOperationContext.create(world),
                        requestScope,
                        testWorld.schemas.querySelectionsFrom("{ first second }"),
                        CycleCheckState.create(),
                    )
                if (cancelBeforeEntry) {
                    requestJob.cancel(cancellation)
                } else {
                    withTimeout(5_000) { producerEntered.await() }
                    requestJob.cancel(cancellation)
                }
                withTimeout(5_000) { requestJob.join() }
                for (name in listOf("first", "second")) {
                    assertFalse(result.getCell(world.schema.groundKey("Query", name)).value.isCompleted)
                }
                assertEquals(if (cancelBeforeEntry) 0 else 1, producerInvocations)
                assertEquals(0, ownerInvocations)
                if (!cancelBeforeEntry) withTimeout(5_000) { producerExited.await() }
            } finally {
                requestJob.cancelAndJoin()
            }
        }
    }

    @Test
    fun `successful return is quiescent with write-once completed promises`() {
        val testWorld =
            TestWorld.fromDSL(
                schemaSDL =
                    """
                    extend type Query { items: [Item!]! @resolver(script: "[{:}, {:}]") }
                    type Item { value: Int! @resolver(script: "7") }
                    """.trimIndent(),
            )
        val world = testWorld.assumptions
        val selections =
            testWorld.schemas.fragmentFrom("fragment ignored on Query { items { value } }").subselections

        val result = resolve(SharedOperationContext.create(world), selections)

        assertCompletedAndWriteOnce(result)
        assertTrue(result.sameCompletedResultAs(result))
    }
}

private fun assertCompletedAndWriteOnce(result: EngineResult?) {
    when (result) {
        null,
        is ErrorEngineResult,
        -> Unit
        is ListEngineResult ->
            result.indices.forEach { index ->
                assertCompletedAndWriteOnce(result[index].value.get())
            }
        is ObjectEngineResult ->
            result.keys.forEach { key ->
                val promise = result.getCell(key).value
                val value = promise.get()
                assertFalse(promise.complete(value))
                if (key !is ObjectEngineResult.ParentKey) {
                    assertCompletedAndWriteOnce(value)
                }
            }
        else -> Unit
    }
}

private fun registryOverride(
    delegate: ResolverRegistry,
    resolver: (ViaductSchema.ObjectField, ResolverRegistry) -> FieldValueResolver?,
): ResolverRegistry =
    object : ResolverRegistry {
        override val selectionForestFactory get() = delegate.selectionForestFactory

        override fun createRootQueryInput(): EngineObjectData.Sync = delegate.createRootQueryInput()

        override fun contains(field: ViaductSchema.ObjectField): Boolean = resolver(field, delegate) != null

        override fun resolver(field: ViaductSchema.ObjectField): FieldValueResolver =
            resolver(field, delegate)
                ?: error(
                    "Missing overridden resolver: " +
                        "${field.containingDef.name}.${field.name}",
                )
    }

private fun ViaductSchema.groundKey(
    typeName: String,
    fieldName: String,
): ObjectEngineResult.GroundKey =
    ObjectEngineResult.GroundKey.of(
        requireObjectField(typeName, fieldName),
        emptyMap(),
    )

private fun ViaductSchema.ObjectField.groundKey(): ObjectEngineResult.GroundKey = ObjectEngineResult.GroundKey.of(this, emptyMap())

// Throwing fixtures cannot use correctResolution, which re-invokes the resolver relation.
private fun CoroutineResolverContract.resolve(
    operation: SharedOperationContext<*>,
    selections: SelectionForest,
    cycleChecker: CycleCheckState = CycleCheckState.create(),
): ObjectEngineResult = coroutineResolverSubject.resolve(operation, selections, cycleChecker)

private val CoroutineResolverContract.selectiveResolvers: Boolean
    get() = coroutineResolverSubject.selectiveResolvers

private val CoroutineResolverContract.usesSingularQueryOER: Boolean
    get() = coroutineResolverSubject.usesSingularQueryOER

private fun CoroutineResolverContract.startResolution(
    operation: SharedOperationContext<*>,
    requestScope: CoroutineScope,
    selections: SelectionForest,
    cycleChecker: CycleCheckState,
): ObjectEngineResult = coroutineResolverSubject.startResolution(operation, requestScope, selections, cycleChecker)

private fun fieldFailureWorld(failure: Throwable): TestWorld =
    TestWorld.fromSDL(
        schemaSDL = "type Query { failed: Int!, reference: Int!, items: [Int!]!, healthy: Int! }",
        fieldResolvers = { schema ->
            val fragment = schema.loweredSchema.emptyFragmentOf("Query")
            val failed = schema.loweredSchema.requireObjectField("Query", "failed")
            val reference = RootFieldReferenceData.of(listOf(failed), emptyMap())
            mapOf(
                failed to fieldResolverOf(fragment) { _, _ -> throw failure },
                schema.loweredSchema.requireObjectField("Query", "reference") to fieldResolverOf(fragment) { _, _ -> reference },
                schema.loweredSchema.requireObjectField("Query", "items") to fieldResolverOf(fragment) { _, _ -> listOf(reference, 7) },
                schema.loweredSchema.requireObjectField("Query", "healthy") to fieldResolverOf(fragment) { _, _ -> 42 },
            )
        },
    )

private fun queryFailureWorld(
    dependencyFailure: Throwable? = null,
    onConsumer: () -> Unit,
): TestWorld =
    TestWorld.fromSDL(
        schemaSDL = "type Query { consumer: Int!, reference: Int!, dependency: Int!, healthy: Int! }",
        fieldResolvers = { schema ->
            val fragment = schema.loweredSchema.emptyFragmentOf("Query")
            val consumer = schema.loweredSchema.requireObjectField("Query", "consumer")
            mapOf(
                consumer to fieldResolverOf(fragment, schema.fragmentFrom("fragment Input on Query { dependency }")) { _, query, _ ->
                    onConsumer()
                    query.outputValue("dependency")
                },
                schema.loweredSchema.requireObjectField("Query", "reference") to fieldResolverOf(fragment) { _, _ ->
                    RootFieldReferenceData.of(listOf(consumer), emptyMap())
                },
                schema.loweredSchema.requireObjectField("Query", "dependency") to fieldResolverOf(fragment) { _, _ ->
                    dependencyFailure?.let { throw it }
                    7
                },
                schema.loweredSchema.requireObjectField("Query", "healthy") to fieldResolverOf(fragment) { _, _ -> 42 },
            )
        },
    )

private fun providerCancellationWorld(provider: VariablesProviderFunction): TestWorld =
    TestWorld.fromSDL(
        schemaSDL = "type Query { consumer: Int, reference: Int, echo(value: Int): Int, healthy: Int }",
        fieldResolvers = { schemas ->
            val schema = schemas.loweredSchema
            val empty = schema.emptyFragmentOf("Query")
            val consumer = schema.requireObjectField("Query", "consumer")
            mapOf(
                consumer to fieldResolverOf(
                    empty,
                    schemas.fragmentFrom("fragment ProviderInput on Query { echo(value: ${'$'}value) }"),
                ) { _, query, _ -> query.outputValue("echo") }.withVariablesProvider(setOf("value"), provider),
                schema.requireObjectField("Query", "reference") to fieldResolverOf(empty) { _, _ ->
                    RootFieldReferenceData.of(listOf(consumer), emptyMap())
                },
                schema.requireObjectField("Query", "echo") to fieldResolverOf(empty) { _, arguments -> arguments.fieldValues.getValue("value") },
                schema.requireObjectField("Query", "healthy") to fieldResolverOf(empty) { _, _ -> 42 },
            )
        },
    )
