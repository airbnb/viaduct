package viaduct.engine.runtime2.benchmark

import com.fasterxml.jackson.databind.ObjectMapper
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.SplittableRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln1p
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.delay
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.NodeReference
import viaduct.engine.api.RootFieldReference

class BenchmarkResolverWork private constructor(
    val enabled: Boolean,
    private val seed: Long = 1L,
    private val recorder: ((String, Any, Durations) -> Unit)? = null,
) {
    data class Durations(val initialCpuNanos: Long, val fetchNanos: Long, val finalCpuNanos: Long)

    override fun toString(): String = if (enabled) "simulated" else "none"

    fun forResolver(
        resolverId: String,
        output: Any? = null,
        cpuWork: (Long) -> Unit = ::consumeCpu,
    ): suspend (Any) -> Unit {
        if (!enabled) return { _ -> }
        val resolverSeed = resolverSeed(resolverId, output)
        val durations = ConcurrentHashMap<Any, Durations>()

        fun durationsFor(input: Any): Durations = durations.computeIfAbsent(input) { sample(resolverSeed xor fingerprint(it)) }

        val record = recorder
        if (record != null) return { input -> record(resolverId, input, durationsFor(input)) }
        return { input ->
            perform(durationsFor(input), cpuWork)
        }
    }

    fun sample(
        resolverId: String,
        input: Any?,
        output: Any? = null
    ): Durations = sample(resolverSeed(resolverId, output) xor fingerprint(input))

    private fun resolverSeed(
        resolverId: String,
        output: Any?
    ): Long = fingerprint(listOf(seed, resolverId, output))

    private fun sample(sampleSeed: Long): Durations {
        val random = SplittableRandom(sampleSeed)

        fun sampleNanos(minimumMillis: Long): Long = (minimumMillis * 1_000_000.0 * (1.0 - ln1p(-random.nextDouble()))).toLong()
        return Durations(sampleNanos(2), sampleNanos(10), sampleNanos(2))
    }

    companion object {
        val NONE = BenchmarkResolverWork(enabled = false)
        val SIMULATED = BenchmarkResolverWork(enabled = true)

        fun recording(recorder: (String, Any, Durations) -> Unit): BenchmarkResolverWork = BenchmarkResolverWork(enabled = true, recorder = recorder)

        private val mapper = ObjectMapper()

        private val cpuClock by lazy {
            ManagementFactory.getThreadMXBean().also {
                require(it.isCurrentThreadCpuTimeSupported && it.isThreadCpuTimeEnabled) {
                    "Resolver CPU simulation requires enabled thread CPU accounting"
                }
            }
        }

        @Volatile private var sink = 0L

        private fun fingerprint(value: Any?): Long =
            ByteBuffer.wrap(
                MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(canonicalValue(value))),
            ).long

        private fun canonicalValue(value: Any?): Any? =
            when (value) {
                null, is String, is Boolean, is Number -> value
                is Enum<*> -> listOf("enum", value.declaringJavaClass.name, value.name)
                is NodeReference -> listOf("node", value.type.name, value.id)
                is RootFieldReference -> listOf("root", value.type.name, value.rootFieldPath, canonicalValue(value.args))
                is EngineObjectData.Sync -> listOf(
                    "object",
                    value.type.name,
                    value.getSelections().sorted().map { listOf(it, canonicalValue(value.get(it))) },
                )
                is Map<*, *> -> listOf(
                    "map",
                    value.entries.sortedBy { it.key as String }.map { listOf(it.key, canonicalValue(it.value)) },
                )
                is List<*> -> listOf("list", value.map(::canonicalValue))
                else -> error("Unsupported benchmark fingerprint value: ${value.javaClass.name}")
            }

        fun parse(value: String): BenchmarkResolverWork =
            when (value) {
                "none" -> NONE
                "simulated" -> SIMULATED
                else -> error("Unknown resolver work policy: $value")
            }

        suspend fun perform(
            durations: Durations,
            cpuWork: (Long) -> Unit = ::consumeCpu
        ) {
            cpuWork(durations.initialCpuNanos)
            delay(durations.fetchNanos.nanoseconds)
            cpuWork(durations.finalCpuNanos)
        }

        fun consumeCpu(nanos: Long) {
            val clock = cpuClock
            val started = clock.currentThreadCpuTime
            var value = -7046029254386353131L
            while (clock.currentThreadCpuTime - started < nanos) {
                repeat(1024) { value = (value xor (value ushr 12)) * -7046029254386353131L }
            }
            sink = value
        }
    }
}
