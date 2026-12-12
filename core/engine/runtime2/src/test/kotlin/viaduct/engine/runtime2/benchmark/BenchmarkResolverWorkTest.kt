package viaduct.engine.runtime2.benchmark

import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockExecutorCodeInjector
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.createSchema
import viaduct.service.api.ExecutionInput
import viaduct.service.api.SchemaId
import viaduct.service.api.spi.FlagManager
import viaduct.service.runtime.SchemaConfiguration
import viaduct.service.runtime.StandardViaduct

@OptIn(ExperimentalCoroutinesApi::class)
class BenchmarkResolverWorkTest {
    private val loader = object : ClassLoader(BenchmarkResolverWorkTest::class.java.classLoader) {
        override fun getResourceAsStream(name: String) = super.getResourceAsStream(name) ?: Files.newInputStream(Path.of("src/jmh/resources", name))
    }

    @Test
    fun `CPU fetch CPU phases suspend between CPU bursts`(): Unit =
        runTest {
            val phases = mutableListOf<Long>()
            val work = launch {
                BenchmarkResolverWork.perform(BenchmarkResolverWork.Durations(2_000_000L, 10_000_000L, 3_000_000L)) {
                    phases.add(it)
                }
            }
            runCurrent()
            assertEquals(listOf(2_000_000L), phases)
            assertFalse(work.isCompleted)
            launch { phases.add(0L) }
            runCurrent()
            assertEquals(listOf(2_000_000L, 0L), phases)
            advanceUntilIdle()
            assertEquals(listOf(2_000_000L, 0L, 3_000_000L), phases)
            assertEquals(10L, testScheduler.currentTime)
            assertTrue(work.isCompleted)
        }

    @Test
    fun `samples have the requested floors and exponential tails`() {
        val work = BenchmarkResolverWork.SIMULATED
        val samples = (0L until 20_000L).map { work.sample("Query.value", it) }
        assertTrue(samples.all { it.initialCpuNanos >= 2_000_000L && it.finalCpuNanos >= 2_000_000L && it.fetchNanos >= 10_000_000L })
        assertTrue(samples.map { it.initialCpuNanos }.average() in 3_800_000.0..4_200_000.0)
        assertTrue(samples.map { it.finalCpuNanos }.average() in 3_800_000.0..4_200_000.0)
        assertTrue(samples.map { it.fetchNanos }.average() in 19_000_000.0..21_000_000.0)
        assertTrue(samples.count { it.initialCpuNanos >= 6_000_000L } in 2400..3000)
        assertTrue(samples.count { it.initialCpuNanos >= 10_000_000L } in 250..500)
        assertEquals(samples, (0L until 20_000L).map { work.sample("Query.value", it) })
        assertFalse(samples == (0L until 20_000L).map { work.sample("Query.other", it) })
    }

    @Test
    fun `none performs no work and invalid policies fail`(): Unit =
        runTest {
            val none = BenchmarkResolverWork.parse("none")
            assertFalse(none.enabled)
            none.forResolver("Query.value", Any()) { error("Disabled work consumed CPU") }(Any())
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(BenchmarkResolverWork.SIMULATED, BenchmarkResolverWork.parse("simulated"))
            assertThrows<IllegalStateException> { BenchmarkResolverWork.parse("invalid") }
        }

    @Test
    fun `fingerprints ignore object identity and map insertion order`() {
        val schema = createSchema("extend type Query { left: Int right: Int }")
        val first = ResolvedEngineObjectData(schema.schema.queryType, linkedMapOf("left" to 1, "right" to 2))
        val second = ResolvedEngineObjectData(schema.schema.queryType, linkedMapOf("right" to 2, "left" to 1))
        val firstArgs = linkedMapOf("input" to linkedMapOf("a" to 1, "b" to listOf(2, 3)), "flag" to true)
        val secondArgs = linkedMapOf("flag" to true, "input" to linkedMapOf("b" to listOf(2, 3), "a" to 1))
        val work = BenchmarkResolverWork.SIMULATED
        val expected = work.sample("Query.value", firstArgs, first)
        assertEquals(expected, work.sample("Query.value", secondArgs, second))
        assertFalse(expected == work.sample("Query.value", firstArgs + ("flag" to false), second))
        assertFalse(expected == work.sample("Query.other", firstArgs, second))
        assertFalse(expected == work.sample("Query.value", firstArgs, ResolvedEngineObjectData(schema.schema.queryType, mapOf("left" to 3, "right" to 2))))
    }

    @Test
    fun `invocation order and repetitions do not change delays`(): Unit =
        runTest {
            val first = mutableListOf<Long>()
            val second = mutableListOf<Long>()
            val firstResolver = BenchmarkResolverWork.SIMULATED.forResolver("Query.value", mapOf("result" to 7), first::add)
            val secondResolver = BenchmarkResolverWork.SIMULATED.forResolver("Query.value", mapOf("result" to 7), second::add)
            firstResolver(mapOf("id" to "a"))
            firstResolver(mapOf("id" to "b"))
            firstResolver(mapOf("id" to "a"))
            secondResolver(mapOf("id" to "b"))
            secondResolver(mapOf("id" to "a"))
            assertEquals(first.subList(0, 2), first.subList(4, 6))
            assertEquals(first.subList(0, 2), second.subList(2, 4))
            assertEquals(first.subList(2, 4), second.subList(0, 2))
        }

    @Test
    fun `CPU phase consumes CPU time on the calling thread`() {
        val clock = ManagementFactory.getThreadMXBean()
        val started = clock.currentThreadCpuTime
        BenchmarkResolverWork.consumeCpu(2_000_000L)
        assertTrue(clock.currentThreadCpuTime - started >= 2_000_000L)
    }

    @Test
    fun `simulated work preserves both engines responses`() {
        val expected = StandardViaductBenchmarkSupport(BenchmarkEngine.NEW, loader).executeQuery(0)
        assertTrue(expected.errors.isEmpty())
        BenchmarkEngine.entries.forEach { engine ->
            val actual = StandardViaductBenchmarkSupport(engine, loader, resolverWork = BenchmarkResolverWork.SIMULATED).executeQuery(0)
            assertTrue(actual.errors.isEmpty())
            assertEquals(expected.toSpecification(), actual.toSpecification())
        }
    }

    @Test
    fun `recording uses real samples without executing the work`(): Unit =
        runTest {
            val recorded = mutableListOf<BenchmarkResolverWork.Durations>()
            val policy = BenchmarkResolverWork.recording { resolverId, input, durations ->
                assertEquals("Query.value", resolverId)
                assertEquals(mapOf("id" to "a"), input)
                recorded.add(durations)
            }
            policy.forResolver("Query.value", 7) { error("Recording consumed CPU") }(mapOf("id" to "a"))
            assertEquals(listOf(BenchmarkResolverWork.SIMULATED.sample("Query.value", mapOf("id" to "a"), 7)), recorded)
            assertEquals(0L, testScheduler.currentTime)
        }

    @Test
    fun `both engines assign the same durations to matching corpus calls`() {
        fun record(engine: BenchmarkEngine): Map<Pair<String, Any>, BenchmarkResolverWork.Durations> {
            val recorded = ConcurrentHashMap<Pair<String, Any>, BenchmarkResolverWork.Durations>()
            val counts = ConcurrentHashMap<Pair<String, Any>, AtomicInteger>()
            val policy = BenchmarkResolverWork.recording { resolverId, input, durations ->
                val identity = if (resolverId.startsWith("node:")) (input as List<*>).first()!! else input
                val key = resolverId to identity
                counts.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                val previous = recorded.putIfAbsent(key, durations)
                assertTrue(previous == null || previous == durations, "$resolverId changed durations for $identity")
            }
            val support = StandardViaductBenchmarkSupport(engine, loader, resolverWork = policy)
            assertTrue(recorded.isEmpty(), "Preparation must not execute simulated work")
            val indices = support.querySources.indices.toList()
            (if (engine == BenchmarkEngine.OLD) indices.reversed() else indices).forEach { index ->
                val result = support.executeQuery(index)
                assertTrue(result.errors.isEmpty(), "$engine query $index: ${result.errors}")
            }
            assertTrue(recorded.keys.any { it.first.startsWith("field:") })
            assertTrue(recorded.keys.any { it.first.startsWith("node:") })
            assertTrue(recorded.keys.any { it.first.startsWith("field:") && (it.second as Map<*, *>).isNotEmpty() })
            println("$engine simulated work: ${recorded.size} distinct inputs, ${counts.values.sumOf { it.get() }} invocations")
            return recorded
        }

        val old = record(BenchmarkEngine.OLD)
        val new = record(BenchmarkEngine.NEW)
        assertTrue(new.keys.containsAll(old.keys), "Missing matching new-engine inputs: ${(old.keys - new.keys).take(5)}")
        old.forEach { (input, durations) -> assertEquals(durations, new[input], input.toString()) }
        println("Additional new-engine simulated inputs: ${new.keys - old.keys}")
    }

    @Test
    @Suppress("DEPRECATION")
    fun `coerced defaults nulls and nested inputs receive identical work`(): Unit =
        runTest {
            val expectedInputs = setOf(
                mapOf("input" to mapOf("amount" to 7), "mode" to "FIRST"),
                mapOf("input" to null, "optional" to null, "mode" to "FIRST"),
                mapOf("input" to mapOf("amount" to 7, "ratio" to 1.0, "labels" to listOf("x")), "mode" to "SECOND"),
            )
            val assignments = BenchmarkEngine.entries.map { engine ->
                val recorded = ConcurrentHashMap<Any, BenchmarkResolverWork.Durations>()
                val work = BenchmarkResolverWork.recording { resolverId, input, durations ->
                    assertEquals("Query.value", resolverId)
                    recorded[input] = durations
                }.forResolver("Query.value", 42)
                val schema = createSchema(
                    """
                    input WorkInput { amount: Int = 7 ratio: Float labels: [String] }
                    enum WorkMode { FIRST SECOND }
                    extend type Query { value(input: WorkInput = { amount: 7 }, optional: String, mode: WorkMode = FIRST): Int }
                    """.trimIndent(),
                )
                val module = EngineTestModule(
                    schema,
                    listOf(
                        ("Query" to "value") to MockFieldUnbatchedResolverExecutor(resolverId = "work-coercion") { arguments, _, _, _, _ ->
                            work(arguments)
                            42
                        }
                    ),
                )
                val viaduct = StandardViaduct.Builder()
                    .withTenantModuleInjectorFactory(MockExecutorCodeInjector(module.mockExecutorRegistry))
                    .withExecutorRegistryConfigSources(listOf(module.toModuleConfigSource()))
                    .withSchemaConfiguration(SchemaConfiguration.fromSchema(schema))
                    .withFlagManager(object : FlagManager {
                        override fun isEnabled(flag: FlagManager.Flag): Boolean = engine == BenchmarkEngine.NEW && flag == FlagManager.Flags.ENGINE2_ENABLED
                    })
                    .build()
                val result = viaduct.execute(
                    ExecutionInput.create(operationText = "{ first: value second: value(input: null, optional: null) third: value(input: { ratio: 1, labels: \"x\" }, mode: SECOND) }"),
                    SchemaId.Base,
                )
                assertTrue(result.errors.isEmpty(), "$engine: ${result.errors}")
                assertEquals(mapOf("first" to 42, "second" to 42, "third" to 42), result.getData())
                assertEquals(expectedInputs, recorded.keys, engine.name)
                recorded
            }
            assertEquals(assignments.first(), assignments.last())
        }

    @Test
    fun `sequential batches reject resolver work failures after preparation`() {
        BenchmarkEngine.entries.forEach { engine ->
            val calls = AtomicInteger()
            val policy = BenchmarkResolverWork.recording { _, _, _ ->
                calls.incrementAndGet()
                error("Expected simulated work failure")
            }
            val support = StandardViaductBenchmarkSupport(engine, loader, resolverWork = policy)
            assertEquals(0, calls.get())
            support.prepareInvocation(1)
            val failure = assertThrows<IllegalStateException> { support.executeBatch {} }
            assertTrue(failure.message!!.contains("Expected simulated work failure"), failure.message)
            assertTrue(calls.get() > 0)
        }
    }
}
