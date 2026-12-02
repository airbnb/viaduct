@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.resolution

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import viaduct.engine.runtime2.bootstrap.fromQueryField
import viaduct.engine.runtime2.contract.selectionValues
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineErrorDataReadException
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.VariableInstanceId
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.emptyFragmentOf
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.resolution.framework.Demand
import viaduct.engine.runtime2.resolution.framework.OEROccurrence
import viaduct.engine.runtime2.resolution.framework.ResolutionObserver
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.schema.operationSelectionsFrom

class QueryFragmentProducerTest : ResolutionDispatcherResource {
    @Test
    fun `independent Query producer preserves a stored dependency error`(): Unit =
        runBlocking {
            val original = EngineErrorData.of(IllegalStateException("dependency failed"))
            val observer = object : ResolutionObserver {
                override val onQueryFragmentPrepared: (ResolverOccurrenceId, ObjectEngineResult, OEROccurrence?) -> Unit = { _, _, _ ->
                    throw EngineErrorDataReadException.of(original)
                }
            }
            val requestJob = Job()
            try {
                val resolution = startQueryFragmentResolution(CoroutineScope(resolverDispatcher + requestJob), observer, useReference = true) {
                    error("Failed Query input must suppress the resolver")
                }
                val result = withTimeout(5_000) { resolution.root.getCell(resolution.key).value.await() }

                assertSame(original, assertIs<ErrorEngineResult>(result).errorData)
                assertTrue(requestJob.isActive)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `Query producer failure publishes a field error and terminates its bindings`(): Unit =
        runBlocking {
            val failure = IllegalStateException("Query producer failed")
            val consumerInvoked = AtomicBoolean()
            var consumerOccurrence: ResolverOccurrenceId? = null
            val observer =
                object : ResolutionObserver {
                    override val onQueryFragmentPrepared: (
                        ResolverOccurrenceId,
                        ObjectEngineResult,
                        OEROccurrence?
                    ) -> Unit = { resolverOccurrenceId, _, _ ->
                        consumerOccurrence = resolverOccurrenceId
                        throw failure
                    }
                }
            val requestJob = Job()
            val requestScope = CoroutineScope(resolverDispatcher + requestJob)

            try {
                val resolution =
                    startQueryFragmentResolution(requestScope, observer, useReference = true) {
                        consumerInvoked.set(true)
                    }
                val fieldValue =
                    assertIs<ErrorEngineResult>(
                        withTimeout(5_000) {
                            resolution.root
                                .getCell(resolution.key)
                                .value
                                .await()
                        },
                    )
                assertSame(
                    VariableBinding.Error,
                    resolution.operation.variableBindings.fetchBinding(
                        resolution.variableId(requireNotNull(consumerOccurrence)),
                    ),
                )

                assertSame(failure, fieldValue.errorData.cause)
                assertFalse(consumerInvoked.get())
                assertTrue(requestJob.isActive)
            } finally {
                requestJob.cancelAndJoin()
            }
        }

    @Test
    fun `cancellation before or during field entry cancels provider bindings`(): Unit =
        runBlocking {
            for (cancelBeforeFieldEntry in listOf(true, false)) {
                val dispatcher = QueuedDispatcher()
                val requestJob = Job()
                val requestScope = CoroutineScope(dispatcher + requestJob)
                try {
                    val resolution =
                        startQueryFragmentResolution(requestScope, ResolutionObserver.NOP) {}

                    // Optionally enter the field task so it launches its provider read.
                    if (!cancelBeforeFieldEntry) dispatcher.runNext()
                    requestJob.cancel(CancellationException("cancelled before coroutine entry"))
                    dispatcher.runNext()
                    dispatcher.runUntilIdle()
                    requestJob.join()

                    kotlin.test.assertFailsWith<CancellationException> {
                        resolution.operation.variableBindings.getBinding(resolution.variableId())
                    }
                } finally {
                    requestJob.cancel()
                    dispatcher.runUntilIdle()
                    requestJob.join()
                }
            }
        }

    @Test
    fun `field task cancellation terminates bindings created by a reference hop`(): Unit =
        runBlocking {
            val dispatcher = QueuedDispatcher()
            val requestJob = Job()
            val requestScope = CoroutineScope(dispatcher + requestJob)
            val queryOccurrences = mutableListOf<ResolverOccurrenceId>()
            val observer = object : ResolutionObserver {
                override val onQueryFragmentPrepared: (
                    ResolverOccurrenceId,
                    ObjectEngineResult,
                    OEROccurrence?
                ) -> Unit = { resolverOccurrenceId, _, _ ->
                    queryOccurrences += resolverOccurrenceId
                    requestJob.cancel(CancellationException("cancelled during reference Query production"))
                }
            }
            try {
                val resolution = startQueryFragmentResolution(
                    requestScope,
                    observer,
                    useReference = true,
                    suspendVariablesProvider = true,
                ) {
                    error("Cancelled reference resolver must not be invoked")
                }
                dispatcher.runUntilIdle()
                requestJob.join()

                for (name in listOf("provided", "local")) {
                    val variableId = resolution.variableId(queryOccurrences.single(), name)
                    kotlin.test.assertFailsWith<CancellationException> {
                        resolution.operation.variableBindings.getBinding(variableId)
                    }
                }
            } finally {
                requestJob.cancel()
                dispatcher.runUntilIdle()
                requestJob.join()
            }
        }

    private fun startQueryFragmentResolution(
        requestScope: CoroutineScope,
        observer: ResolutionObserver,
        useReference: Boolean = false,
        suspendVariablesProvider: Boolean = false,
        onConsumerInvocation: () -> Unit,
    ): StartedQueryFragmentResolution {
        val world =
            TestWorld.fromSDL(
                schemaSDL =
                    """
                    type Query {
                      reference: Int!
                      consumer: Int!
                      dependency: Int!
                      consume(value: Int!, extra: Int! = 0): Int!
                    }
                    """.trimIndent(),
                fieldResolvers = { schema ->
                    val dependency = schema.loweredSchema.requireObjectField("Query", "dependency")
                    val consumer = schema.loweredSchema.requireObjectField("Query", "consumer")
                    mapOf(
                        schema.loweredSchema.requireObjectField("Query", "reference") to
                            fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ ->
                                RootFieldReferenceData.of(listOf(consumer), emptyMap())
                            },
                        dependency to
                            fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ -> 7 },
                        schema.loweredSchema.requireObjectField("Query", "consume") to
                            fieldResolverOf(schema.loweredSchema.emptyFragmentOf("Query")) { _, _ -> 7 },
                        consumer to
                            fieldResolverOf(
                                objectFragment = schema.loweredSchema.emptyFragmentOf("Query"),
                                queryFragment =
                                    schema.fragmentFrom(
                                        "fragment ConsumerQuery on Query { dependency consume(value: ${'$'}provided, extra: " +
                                            (if (suspendVariablesProvider) "${'$'}local" else "0") + ") }",
                                        variableField = consumer,
                                    ),
                            ) { _, queryValue, _ ->
                                onConsumerInvocation()
                                queryValue.selectionValues().getValue("consume")
                            }.let { resolver ->
                                if (suspendVariablesProvider) {
                                    resolver.withVariablesProvider(setOf("local")) { awaitCancellation() }
                                } else {
                                    resolver
                                }
                            },
                    )
                },
                variableProviders = { schema ->
                    val consumer = schema.loweredSchema.requireObjectField("Query", "consumer")
                    mapOf(
                        Arguments.Variable.of(consumer, "provided") to schema.fromQueryField(
                            queryFragmentSource = "fragment ConsumerQuery on Query { dependency }",
                            responsePath = listOf("dependency"),
                            variableField = consumer,
                        ),
                    )
                },
            )
        val selections = world.schemas.operationSelectionsFrom(
            if (useReference) "query { reference }" else "query { consumer }",
        )
        val baseOperation = SharedOperationContext.create(world.assumptions, resolutionObserver = observer)
        val operation =
            OperationContext.create(
                base = baseOperation,
                requestScope = requestScope,
            )
        val source = operation.world.resolverRegistry.createRootQueryInput()
        val root =
            ObjectEngineResult.of(
                type = source.schemaType,
                mutable = true,
            )
        val key = selections.merge(root.type).byKey().keys.single()
        val orchestration =
            operation.passiveValues.closeAndPrepareOrchestration(
                occurrence =
                    OEROccurrence(
                        root = root,
                        path = emptyList(),
                        target = root,
                    ),
                source = source,
                constructionDemand = Demand.checked(selections),
            )
        operation.dispatcher.dispatchOrchestration(orchestration)
        return StartedQueryFragmentResolution(operation, root, key)
    }

    private data class StartedQueryFragmentResolution(
        val operation: OperationContext,
        val root: ObjectEngineResult,
        val key: ObjectEngineResult.ObjectKey,
    ) {
        fun variableId(
            occurrence: ResolverOccurrenceId = ResolverOccurrenceId.at(root, listOf(key)),
            name: String = "provided",
        ): VariableInstanceId =
            VariableInstanceId.of(
                occurrence,
                ResolverTarget.FieldValueResolverTarget(
                    operation.world.schema.requireObjectField("Query", "consumer"),
                ),
                name,
            )
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.addLast(block)
        }

        fun runNext() {
            check(tasks.isNotEmpty()) { "No queued coroutine to run" }
            tasks.removeFirst().run()
        }

        fun runUntilIdle() {
            while (tasks.isNotEmpty()) runNext()
        }
    }
}
