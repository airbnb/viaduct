@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime2.benchmark

import graphql.execution.preparsed.PreparsedDocumentEntry
import graphql.execution.preparsed.PreparsedDocumentProvider
import graphql.parser.InvalidSyntaxException
import graphql.parser.Parser
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockCheckerExecutorFactory
import viaduct.engine.api.mocks.MockExecutorCodeInjector
import viaduct.engine.api.spi.CheckerExecutor
import viaduct.engine.runtime2.arbitrary.FieldCoordinate
import viaduct.engine.runtime2.arbitrary.GeneratedFieldCheckerMode
import viaduct.engine.runtime2.arbitrary.GeneratedTypeCheckerMode
import viaduct.engine.runtime2.arbitrary.GeneratorConfigData
import viaduct.engine.runtime2.arbitrary.PrecomputedResolverOutputs
import viaduct.engine.runtime2.arbitrary.ResolverTestBatch
import viaduct.engine.runtime2.arbitrary.SelectiveNodeResolversEnabled
import viaduct.engine.runtime2.arbitrary.SometimesPassiveFieldWeight
import viaduct.engine.runtime2.propertytest.ResolverTestSuiteDefinition
import viaduct.service.api.ExecutionInput
import viaduct.service.api.SchemaId
import viaduct.service.api.spi.ErrorReporter
import viaduct.service.api.spi.FlagManager
import viaduct.service.runtime.DocumentProviderFactory
import viaduct.service.runtime.SchemaConfiguration
import viaduct.service.runtime.StandardViaduct

/** Whether operations are validated before execution; the property harness never validates stored cases, and some violate FieldsInSetCanMerge. */
enum class Validation { VALIDATE, SKIP }

/** The generation settings of a stored suite that decide how its batches' generated resolvers and checkers behave. */
data class SuiteSettings(
    val selectiveNodeResolvers: Boolean,
    val fieldCheckerMode: GeneratedFieldCheckerMode,
    val typeCheckerMode: GeneratedTypeCheckerMode,
    val suppliedFieldsPossible: Boolean,
) {
    companion object {
        fun of(definition: ResolverTestSuiteDefinition): SuiteSettings =
            SuiteSettings(
                definition.config[SelectiveNodeResolversEnabled],
                definition.fieldCheckerMode,
                definition.typeCheckerMode,
                definition.config[SometimesPassiveFieldWeight] > 0.0,
            )

        fun of(
            generatorConfig: GeneratorConfigData?,
            fieldCheckerMode: GeneratedFieldCheckerMode,
            typeCheckerMode: GeneratedTypeCheckerMode,
        ): SuiteSettings =
            SuiteSettings(
                generatorConfig?.recordedValue(SelectiveNodeResolversEnabled) ?: false,
                fieldCheckerMode,
                typeCheckerMode,
                (generatorConfig?.recordedValue(SometimesPassiveFieldWeight) ?: 0.0) > 0.0,
            )
    }
}

/** Both engines wired through StandardViaduct to one stored batch's generated resolvers and checkers. */
class StoredBatchEngines(
    batch: ResolverTestBatch,
    private val settings: SuiteSettings,
    private val recordCalls: Boolean = true,
    private val resolverLatency: Duration = Duration.ZERO,
    private val validation: Validation = Validation.VALIDATE,
) {
    private val calls = BenchmarkEngine.entries.associateWith { ConcurrentLinkedQueue<String>() }

    internal val modules: Map<BenchmarkEngine, EngineTestModule>
    internal val viaducts: Map<BenchmarkEngine, StandardViaduct>

    init {
        val world =
            batch.registry.world(
                schema = batch.schema,
                selectiveNodeResolvers = settings.selectiveNodeResolvers,
                fieldCheckerMode = settings.fieldCheckerMode,
                typeCheckerMode = settings.typeCheckerMode,
                precomputedResolverOutputs = PrecomputedResolverOutputs(),
                selectiveResolvers = false,
            )
        modules =
            BenchmarkEngine.entries.associateWith { engine ->
                BenchmarkExecutorAdapter(
                    world,
                    batch.registry,
                    checkerDenies = { typeName, fieldName ->
                        if (fieldName != null) {
                            batch.registry.generatedFieldCheckerDenies(FieldCoordinate(typeName, fieldName), settings.fieldCheckerMode)
                        } else {
                            typeCheckerDenies(typeName, settings.typeCheckerMode)
                        }
                    },
                    throwGeneratedErrors = true,
                    resolverLatency = resolverLatency,
                    onResolverCall = if (recordCalls) resolverCallRecorder(calls.getValue(engine)) else null,
                ).module()
            }
        val built = BenchmarkEngine.entries.associateWith { engine -> runCatching { viaduct(engine) } }
        val failed = built.mapNotNull { (engine, result) -> result.exceptionOrNull()?.let { engine to it } }.toMap()
        if (failed.isNotEmpty()) throw EngineSetupFailure(failed, modules)
        viaducts = built.mapValues { (_, result) -> result.getOrThrow() }
    }

    /** Runs [operation] on [engine] and returns its response with the resolver, node and checker calls it made. */
    fun run(
        engine: BenchmarkEngine,
        operation: String,
    ): Pair<Result<Map<String, Any?>>, List<String>> {
        val log = calls.getValue(engine)
        log.clear()
        val result = TimedExecution.execute(viaducts.getValue(engine), operation)
        return result to log.sorted()
    }

    /** Runs [operation] on both engines, classifies how their responses and calls differ and, when both succeed, times [repeats] further runs of each. */
    fun compare(
        operation: String,
        repeats: Int,
    ): QueryComparison {
        val (old, oldCalls) = run(BenchmarkEngine.OLD, operation)
        val (new, newCalls) = run(BenchmarkEngine.NEW, operation)
        var classification = classify(old, new, oldCalls, newCalls, settings.suppliedFieldsPossible)
        val timing = if (old.isSuccess && new.isSuccess && repeats > 0) time(operation, repeats, new.getOrNull()) else null
        if (classification.outcome == Outcome.IDENTICAL && timing?.newResponseChanged == true) {
            classification = Classification(Outcome.NEW_NONDETERMINISTIC, "a repeated new-engine run returned a different response", emptyList())
        }
        return QueryComparison(
            classification.outcome,
            classification.signature,
            classification.differences,
            EngineRun(old.describe(), oldCalls, timing?.oldMicros),
            EngineRun(new.describe(), newCalls, timing?.newMicros),
        )
    }

    private class Timing(
        val oldMicros: Long,
        val newMicros: Long,
        val newResponseChanged: Boolean,
    )

    private fun time(
        operation: String,
        repeats: Int,
        newResponse: Map<String, Any?>?,
    ): Timing {
        val old = viaducts.getValue(BenchmarkEngine.OLD)
        val new = viaducts.getValue(BenchmarkEngine.NEW)
        // The compared run warms each engine's caches for this document; timing starts after one more warm-up run.
        TimedExecution.execute(old, operation)
        TimedExecution.execute(new, operation)
        val oldNanos = mutableListOf<Long>()
        val newNanos = mutableListOf<Long>()
        var newResponseChanged = false
        repeat(repeats) {
            oldNanos += nanosToRun { TimedExecution.execute(old, operation) }.first
            val (nanos, repeated) = nanosToRun { TimedExecution.execute(new, operation) }
            newNanos += nanos
            if (repeated.getOrNull() != newResponse) newResponseChanged = true
        }
        return Timing(median(oldNanos) / 1_000, median(newNanos) / 1_000, newResponseChanged)
    }

    @Suppress("DEPRECATION")
    private fun viaduct(engine: BenchmarkEngine): StandardViaduct {
        val module = modules.getValue(engine)
        return StandardViaduct.Builder()
            .withTenantModuleInjectorFactory(MockExecutorCodeInjector(module.mockExecutorRegistry))
            .withExecutorRegistryConfigSources(listOf(module.toModuleConfigSource()))
            .withCheckerExecutorFactory(
                MockCheckerExecutorFactory(
                    module.checkerExecutors.mapValues { (coordinate, checker) -> recorded(engine, "${coordinate.first}.${coordinate.second}", checker) },
                    module.typeCheckerExecutors.mapValues { (type, checker) -> recorded(engine, type, checker) },
                ),
            )
            .withSchemaConfiguration(SchemaConfiguration.fromSchema(module.fullSchema))
            .withResolverErrorReporter(ResolverFailures.reporter(engine))
            .apply { if (validation == Validation.SKIP) withDocumentProviderFactory(UnvalidatedDocuments) }
            .withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = engine == BenchmarkEngine.NEW && flag == FlagManager.Flags.ENGINE2_ENABLED
            })
            .build()
    }

    private fun recorded(
        engine: BenchmarkEngine,
        key: String,
        checker: CheckerExecutor,
    ): CheckerExecutor {
        if (!recordCalls && resolverLatency.isZero) return checker
        val log = calls.getValue(engine)
        return object : CheckerExecutor by checker {
            override suspend fun execute(
                arguments: Map<String, Any?>,
                objectDataMap: Map<String, EngineObjectData.Sync>,
                context: EngineExecutionContext,
                checkerType: CheckerExecutor.CheckerType,
            ): CheckerResult {
                if (!resolverLatency.isZero) delay(resolverLatency.toMillis())
                val result = checker.execute(arguments, objectDataMap, context, checkerType)
                if (recordCalls) log += "checker:$key ${if (result is CheckerResult.Error) "DENY" else "ALLOW"} args=${fingerprint(arguments)} inputs=${fingerprint(objectDataMap)}"
                return result
            }
        }
    }
}

internal class EngineSetupFailure(
    val failures: Map<BenchmarkEngine, Throwable>,
    val modules: Map<BenchmarkEngine, EngineTestModule>,
) : RuntimeException(failures.values.first())

/** Runs operations on their own daemon threads with a hard deadline, because an engine can loop without ever suspending and so ignore coroutine timeouts. */
internal object TimedExecution {
    val QUERY_TIMEOUT = 5.seconds
    private const val HARD_TIMEOUT_GRACE_MILLIS = 2_000L

    private val runner = Executors.newCachedThreadPool { task -> Thread(task, "engine-comparison").apply { isDaemon = true } }

    fun execute(
        viaduct: StandardViaduct,
        operation: String,
    ): Result<Map<String, Any?>> = submit(viaduct, operation).await()

    fun submit(
        viaduct: StandardViaduct,
        operation: String,
    ): Future<Map<String, Any?>> =
        runner.submit<Map<String, Any?>> {
            runBlocking { withTimeout(QUERY_TIMEOUT) { viaduct.execute(ExecutionInput.create(operationText = operation), SchemaId.Base) }.toSpecification() }
        }

    fun Future<Map<String, Any?>>.await(): Result<Map<String, Any?>> =
        try {
            Result.success(get(QUERY_TIMEOUT.inWholeMilliseconds + HARD_TIMEOUT_GRACE_MILLIS, TimeUnit.MILLISECONDS))
        } catch (timeout: TimeoutException) {
            cancel(true)
            Result.failure(timeout)
        } catch (failure: ExecutionException) {
            Result.failure(failure.cause ?: failure)
        }
}

/** Resolver failures each engine reported, by stack signature, with a count and one full stack trace each. */
internal object ResolverFailures {
    private val byEngine = BenchmarkEngine.entries.associateWith { ConcurrentHashMap<String, Pair<Int, String>>() }

    fun reporter(engine: BenchmarkEngine): ErrorReporter =
        ErrorReporter { exception, _, _ ->
            val firstLine = exception.message?.lineSequence()?.firstOrNull()
            val frames = exception.stackTrace.filter { it.className.startsWith("viaduct.") }.take(4).joinToString("\n") { "  at $it" }
            byEngine.getValue(engine).merge("${exception.javaClass.name}: $firstLine\n$frames", 1 to exception.stackTraceToString()) { old, _ -> (old.first + 1) to old.second }
        }

    fun drain(engine: BenchmarkEngine): String {
        val signatures = byEngine.getValue(engine)
        val report = signatures.entries.sortedByDescending { it.value.first }.joinToString("\n\n") { (signature, value) -> "[${value.first}x] $signature\n${value.second}" }
        signatures.clear()
        return report
    }
}

private object UnvalidatedDocuments : DocumentProviderFactory {
    override fun create(
        schemaId: SchemaId,
        schema: EngineSchema,
    ): PreparsedDocumentProvider =
        PreparsedDocumentProvider { input, _ ->
            CompletableFuture.completedFuture(
                try {
                    PreparsedDocumentEntry(Parser.parse(input.query))
                } catch (syntax: InvalidSyntaxException) {
                    PreparsedDocumentEntry(syntax.toInvalidSyntaxError())
                },
            )
        }
}

private fun resolverCallRecorder(log: MutableCollection<String>): (String, Map<String, Any?>, EngineObjectData.Sync?, EngineObjectData.Sync?) -> Unit =
    { key, arguments, objectValue, queryValue ->
        log += "$key args=${fingerprint(arguments)} object=${fingerprint(objectValue)} query=${fingerprint(queryValue)}"
        // Like a tenant resolver, a generated one reads every input it declared, so an error in one fails the resolver on both engines.
        (firstReadError(objectValue) ?: firstReadError(queryValue))?.let { throw IllegalStateException("Generated resolver $key read a failed input", it) }
    }

// A stable rendering of everything a resolver or checker can read from its inputs.
private fun fingerprint(value: Any?): String =
    when (value) {
        null -> "null"
        is EngineObjectData.Sync ->
            value.getSelections().sorted().joinToString(",", "{", "}") { selection ->
                // The engines wrap a failed read in different exception types; either is the same error to a resolver.
                "$selection:" + runCatching { fingerprint(value.get(selection)) }.getOrElse { "!error" }
            }
        is EngineObjectData -> "<lazy>"
        is List<*> -> value.joinToString(",", "[", "]", transform = ::fingerprint)
        is Map<*, *> -> value.entries.sortedBy { it.key.toString() }.joinToString(",", "{", "}") { "${it.key}:${fingerprint(it.value)}" }
        is Throwable -> "!error"
        else -> value.toString()
    }

private fun firstReadError(value: Any?): Throwable? =
    when (value) {
        is EngineObjectData.Sync -> value.getSelections().sorted().firstNotNullOfOrNull { selection -> runCatching { firstReadError(value.get(selection)) }.getOrElse { it } }
        is List<*> -> value.firstNotNullOfOrNull(::firstReadError)
        else -> null
    }

// Mirrors GeneratedTypeCheckerMode's generated checker results.
private fun typeCheckerDenies(
    typeName: String,
    mode: GeneratedTypeCheckerMode,
): Boolean =
    when (mode) {
        GeneratedTypeCheckerMode.NONE, GeneratedTypeCheckerMode.SUCCESS, GeneratedTypeCheckerMode.RUNTIME_SUCCESS -> false
        GeneratedTypeCheckerMode.DENIAL, GeneratedTypeCheckerMode.RUNTIME_DENIAL -> true
        GeneratedTypeCheckerMode.MIXED, GeneratedTypeCheckerMode.RUNTIME_MIXED -> typeName.hashCode() % 2 != 0
    }

private inline fun <T> nanosToRun(block: () -> T): Pair<Long, T> {
    val start = System.nanoTime()
    val result = block()
    return (System.nanoTime() - start) to result
}

private fun median(values: List<Long>): Long = values.sorted()[values.size / 2]
