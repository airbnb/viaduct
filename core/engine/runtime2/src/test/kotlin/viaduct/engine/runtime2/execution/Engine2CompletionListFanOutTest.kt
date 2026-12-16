@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.SimplePerformantInstrumentation
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters
import graphql.schema.DataFetcher
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockExecutorCodeInjector
import viaduct.engine.api.mocks.fetchAs
import viaduct.engine.api.spi.CoroutineInterop
import viaduct.engine.runtime.execution.DefaultCoroutineInterop
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.materializeCheckedValue
import viaduct.engine.runtime2.model.requireField
import viaduct.service.api.ExecutionResult
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.mocks.MockFlagManager
import viaduct.service.runtime.SchemaConfiguration
import viaduct.service.runtime.StandardViaduct

/** Runs a resolver's ready result tree through Engine2 on a thread pool and records which threads complete it. */
class Engine2CompletionListFanOutTest {
    @Test
    fun `a query's large sibling lists of objects complete on the threads that complete their futures`() {
        val largeLists = MONTHS.flatMap { month -> listOf("/calendar/months[$month]/days", "/calendar/months[$month]/ranges") }
        // Holds the first two lists to start until both have, which one thread working through them in turn cannot satisfy.
        val twoListsInProgress = CountDownLatch(2)
        val fetches = FetchThreads { path ->
            if (largeLists.any { list -> path == "$list[0]/index" }) {
                twoListsInProgress.countDown()
                check(twoListsInProgress.await(30, TimeUnit.SECONDS)) { "No second list started while $path was being completed" }
            }
        }

        val result = calendarModule().execute(CALENDAR_QUERY, instrumentation = fetches)

        assertEquals(mapOf("data" to mapOf("calendar" to CALENDAR)), result.toSpecification())
        val listThreads = largeLists.map { list -> fetches.threadsBelow("$list[") }
        listThreads.forEach { threads -> assertEquals(1, threads.size, "Each list's items complete together: $fetches") }
        assertTrue(listThreads.flatten().toSet().size > 1, "Sibling lists use more than one thread: $fetches")
        // The list of months is below the minimum size, so its items stay with the field that returned it.
        assertEquals(setOf(fetches.thread("/calendar/months")), MONTHS.map { month -> fetches.thread("/calendar/months[$month]/name") }.toSet())
    }

    @Test
    fun `a mutation's large response lists can complete in parallel`() {
        val twoListsInProgress = CountDownLatch(2)
        val fetches = FetchThreads { path ->
            if (path == "/first[0]/index" || path == "/second[0]/index") {
                twoListsInProgress.countDown()
                check(twoListsInProgress.await(10, TimeUnit.SECONDS)) { "The other mutation list did not start completing" }
            }
        }
        val module = EngineTestModule(
            """
            extend type Query { unused: Int @resolver }
            extend type Mutation { update: [Day] @resolver }
            type Day { index: Int }
            """.trimIndent(),
        ) {
            fieldWithValue("Query" to "unused", 0)
            fieldWithValue("Mutation" to "update", DAYS.map { day -> createEngineObjectData("Day", "index" to day) })
        }

        val result = module.execute("mutation { first: update { index } second: update { index } }", instrumentation = fetches)

        val days = DAYS.map { day -> mapOf("index" to day) }
        assertEquals(mapOf("data" to mapOf("first" to days, "second" to days)), result.toSpecification())
    }

    @Test
    fun `a field batch below a ready large list on its own task is loaded in one call`() {
        val calls = CopyOnWriteArrayList<List<Int>>()
        val listWasReady = AtomicBoolean()
        val listReturnedFuture = AtomicBoolean()
        val observeListFetch = object : SimplePerformantInstrumentation() {
            override fun instrumentDataFetcher(
                dataFetcher: DataFetcher<*>,
                parameters: InstrumentationFieldFetchParameters,
                state: InstrumentationState?,
            ): DataFetcher<*> {
                if (parameters.field.name != "days") return dataFetcher
                return DataFetcher { environment ->
                    val parent = environment.getSource<Runtime2ExecutionSource>()!!.objectResult
                    val key = ObjectEngineResult.GroundKey.of(parent.type.requireField("days"), emptyMap())
                    val list = parent.getCell(key).materializeCheckedValue { true }
                    listWasReady.set(list is ListEngineResult && list.all { it.materializeCheckedValue { true } is ObjectEngineResult })
                    dataFetcher.get(environment).also { listReturnedFuture.set(it is CompletableFuture<*>) }
                }
            }
        }
        val module = EngineTestModule(
            """
            extend type Query { calendar: Calendar @resolver }
            type Calendar { days: [Day] }
            type Day { index: Int, price: Int @resolver }
            """.trimIndent(),
        ) {
            val calendarDays = DAYS.map { day -> mapOf("index" to day) }
            fieldWithValue("Query" to "calendar", createEngineObjectData("Calendar", "days" to calendarDays))
            field("Day" to "price") {
                resolver {
                    objectSelections("index")
                    fn { selectors, _ ->
                        val days = selectors.map { it.syncObjectValueGetter().fetchAs<Int>("index") }
                        calls.add(days)
                        selectors.zip(days).associate { (selector, day) -> selector to Result.success(day * 100) }
                    }
                }
            }
        }

        val result = module.execute("{ calendar { days { index price } } }", instrumentation = observeListFetch)

        assertTrue(listWasReady.get(), "The days list and its checked items must be ready at fetch time")
        assertTrue(listReturnedFuture.get(), "The ready days list must complete on its own task")
        val days = DAYS.map { day -> mapOf("index" to day, "price" to day * 100) }
        assertEquals(mapOf("data" to mapOf("calendar" to mapOf("days" to days))), result.toSpecification())
        assertEquals(listOf(DAYS), calls.map { it.sorted() })
    }

    private fun calendarModule() =
        EngineTestModule(
            """
            extend type Query { calendar: Calendar @resolver }
            type Calendar { months: [Month] }
            type Month { name: String, days: [Day], ranges: [Day] }
            type Day { index: Int }
            """.trimIndent(),
        ) {
            fieldWithValue("Query" to "calendar", createEngineObjectData("Calendar", CALENDAR))
        }

    private fun EngineTestModule.execute(
        operation: String,
        instrumentation: SimplePerformantInstrumentation? = null,
    ): ExecutionResult.Standard {
        val pool = Executors.newFixedThreadPool(POOL_SIZE)
        try {
            val executor = StartAfterSubmitterExecutor(pool)
            val interop = object : CoroutineInterop by DefaultCoroutineInterop {
                override fun <T> enterThreadLocalCoroutineContext(
                    callerContext: CoroutineContext,
                    block: suspend CoroutineScope.() -> T,
                ): CompletableFuture<T> = DefaultCoroutineInterop.enterThreadLocalCoroutineContext(executor, callerContext, block)
            }
            val service = StandardViaduct.Builder()
                .withSchemaConfiguration(SchemaConfiguration.fromSchema(fullSchema))
                .withTenantModuleInjectorFactory(MockExecutorCodeInjector(mockExecutorRegistry))
                .withExecutorRegistryConfigSources(listOf(toModuleConfigSource()))
                .withCoroutineInterop(interop)
                .withInstrumentation(instrumentation)
                .withFlagManager(MockFlagManager.create(FlagManager.Flags.ENGINE2_ENABLED))
                .build()
            return runBlocking { withTimeout(60_000) { service.executeQuery(operation) } }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Records the thread that fetches each response path, which is the thread completing that path's parent. */
    private class FetchThreads(
        private val onFetch: (path: String) -> Unit = {},
    ) : SimplePerformantInstrumentation() {
        private val threads = ConcurrentHashMap<String, Thread>()

        override fun instrumentDataFetcher(
            dataFetcher: DataFetcher<*>,
            parameters: InstrumentationFieldFetchParameters,
            state: InstrumentationState?,
        ): DataFetcher<*> =
            DataFetcher { environment ->
                val path = environment.executionStepInfo.path.toString()
                threads[path] = Thread.currentThread()
                onFetch(path)
                dataFetcher.get(environment)
            }

        fun thread(path: String): Thread = threads.getValue(path)

        fun threadsBelow(prefix: String): Set<Thread> = threads.filterKeys { it.startsWith(prefix) }.values.toSet()

        override fun toString(): String = threads.toSortedMap().entries.joinToString("\n") { (path, thread) -> "$path on ${thread.name}" }
    }

    /**
     * Starts work submitted by a pool task only after that task ends.
     * GraphQL-Java has then always attached its completion to a returned future before the future completes.
     */
    private class StartAfterSubmitterExecutor(
        private val pool: Executor,
    ) : Executor {
        private val submittedByCurrentTask = ThreadLocal<MutableList<Runnable>>()

        override fun execute(task: Runnable) {
            submittedByCurrentTask.get()?.add(task) ?: pool.execute { run(task) }
        }

        private fun run(task: Runnable) {
            val submitted = mutableListOf<Runnable>()
            submittedByCurrentTask.set(submitted)
            try {
                task.run()
            } finally {
                submittedByCurrentTask.remove()
                submitted.forEach { pool.execute { run(it) } }
            }
        }
    }

    private companion object {
        const val POOL_SIZE = 8
        const val CALENDAR_QUERY = "{ calendar { months { name days { index } ranges { index } } } }"
        val MONTHS = 0 until COMPLETION_LIST_FAN_OUT_MIN_SIZE / 2
        val DAYS = (0 until 3 * COMPLETION_LIST_FAN_OUT_MIN_SIZE).toList()
        val CALENDAR = mapOf(
            "months" to MONTHS.map { month ->
                mapOf(
                    "name" to "month-$month",
                    "days" to DAYS.map { day -> mapOf("index" to day) },
                    "ranges" to DAYS.map { day -> mapOf("index" to month * 100 + day) },
                )
            },
        )
    }
}
