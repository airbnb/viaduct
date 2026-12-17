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
import viaduct.service.api.ExecutionResult

/** Request throughput of the StandardViaduct corpus query with the most resolver calls, the large-query counterpart of [TinyQueryParallelBenchmark]. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 1, time = 30)
@Measurement(iterations = 3, time = 30)
@Fork(1)
open class LargeQueryParallelBenchmark {
    @JvmField
    @Param("old", "new")
    var engine: String = "new"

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
            cycleChecker = BenchmarkCycleChecker.parse(cycleChecker),
            resolverWork = BenchmarkResolverWork.parse(resolverWork),
        )
    }

    @Benchmark
    fun execute(): ExecutionResult.Standard {
        val result = support.executeQueryAsync(LARGE_QUERY_INDEX, engineExecutor).join()
        check(result.errors.isEmpty()) { "Benchmark request failed: ${result.errors}" }
        return result
    }
}
