package viaduct.engine.runtime2.benchmark

import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Fork
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Measurement
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.Warmup
import org.openjdk.jmh.infra.ThreadParams
import viaduct.service.api.ExecutionResult

@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 1, time = 30)
@Measurement(iterations = 3, time = 30)
@Fork(1)
open class StandardViaductParallelBenchmark {
    @JvmField
    @Param("old", "new")
    var engine: String = "new"

    @JvmField
    @Param("enabled")
    var nodeCache: String = "enabled"

    @JvmField
    @Param("deferred")
    var cycleChecker: String = "deferred"

    @JvmField
    @Param("none")
    var resolverWork: String = "none"

    private lateinit var support: StandardViaductBenchmarkSupport
    private val engineExecutor = Dispatchers.Default.asExecutor()

    @Setup(Level.Trial)
    fun prepare() {
        support = StandardViaductBenchmarkSupport(
            BenchmarkEngine.valueOf(engine.uppercase(Locale.ROOT)),
            nodeCache = BenchmarkNodeCache.parse(nodeCache),
            cycleChecker = BenchmarkCycleChecker.parse(cycleChecker),
            resolverWork = BenchmarkResolverWork.parse(resolverWork),
        )
    }

    @Benchmark
    fun execute(client: Client): ExecutionResult.Standard {
        val result = support.executeQueryAsync(client.nextQueryIndex(support.operations.size), engineExecutor).join()
        check(result.errors.isEmpty()) { "Benchmark request failed: ${result.errors}" }
        return result
    }

    @State(Scope.Thread)
    open class Client {
        private var queryIndex = 0

        @Setup(Level.Iteration)
        fun reset(
            thread: ThreadParams,
            benchmark: StandardViaductParallelBenchmark,
        ) {
            queryIndex = (thread.threadIndex.toLong() * benchmark.support.operations.size / thread.threadCount).toInt()
        }

        fun nextQueryIndex(queryCount: Int): Int {
            val current = queryIndex % queryCount
            queryIndex = (current + 1) % queryCount
            return current
        }
    }
}
