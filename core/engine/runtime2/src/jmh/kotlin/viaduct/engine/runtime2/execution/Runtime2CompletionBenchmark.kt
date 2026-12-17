package viaduct.engine.runtime2.execution

import graphql.ExecutionInput
import graphql.ExecutionResult
import graphql.GraphQL
import graphql.execution.preparsed.PreparsedDocumentEntry
import graphql.schema.idl.SchemaParser
import graphql.schema.idl.UnExecutableSchemaGenerator
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Fork
import org.openjdk.jmh.annotations.Measurement
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import org.openjdk.jmh.annotations.Warmup
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.graphql.schema.ViaductSchema

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(value = 3, jvmArgsAppend = ["-Xms1g", "-Xmx1g", "-XX:+UseG1GC", "-XX:ActiveProcessorCount=4", "-Dkotlinx.coroutines.debug=off"])
open class Runtime2CompletionBenchmark {
    @JvmField
    @Param("128", "1024")
    var size: Int = 128

    private lateinit var graphQL: GraphQL
    private lateinit var queryType: ViaductSchema.Object
    private lateinit var dispatcher: ExecutorCoroutineDispatcher
    private lateinit var listKey: ObjectEngineResult.GroundKey
    private lateinit var elementType: ViaductSchema.TypeExpr<ViaductSchema.OutputTypeDef>
    private lateinit var values: List<String>

    @Setup
    fun setup() {
        require(size >= PENDING_STRIDE)
        val schema = UnExecutableSchemaGenerator.makeUnExecutableSchema(
            SchemaParser().parse("type Query { values: [String] }"),
        )
        val lowered = ViaductAndGJSchema.fromGraphQLSchema(schema).loweredSchema
        queryType = lowered.requireQueryTypeDef()
        val listField = lowered.requireObjectField("Query", "values")
        listKey = ObjectEngineResult.GroundKey.of(listField, emptyMap())
        elementType = requireNotNull(listField.outputType.unwrapList())
        values = List(size) { index -> "value-$index" }
        val documents = mutableMapOf<String, CompletableFuture<PreparsedDocumentEntry>>()
        graphQL = GraphQL.newGraphQL(Runtime2WiringFactory(lowered).wire(schema))
            .preparsedDocumentProvider { input, parse ->
                documents.getOrPut(input.query) { CompletableFuture.completedFuture(parse.apply(input)) }
            }
            .build()
        dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

        val result = executeRequest(verifyPending = true)
        check(result.errors.isEmpty()) { result.errors.toString() }
        check(result.getData<Map<String, Any?>>() == mapOf("values" to values)) { "Unexpected list for size=$size" }
    }

    @TearDown
    fun tearDown() {
        dispatcher.close()
    }

    @Benchmark
    fun complete(): ExecutionResult = executeRequest(verifyPending = false)

    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE") // Keep the request wrapper out of the public API.
    private fun executeRequest(verifyPending: Boolean): ExecutionResult {
        val list = ListEngineResult.ofPendingValues(elementType, size)
        for (index in values.indices) {
            if ((index + 1) % PENDING_STRIDE != 0) list[index].value.set(values[index])
        }
        val root = ObjectEngineResult.of(queryType, mapOf(listKey to list))
        val job = Job()
        val scope = CoroutineScope(job + dispatcher)
        try {
            val result = graphQL.executeAsync(
                ExecutionInput.newExecutionInput("{ values }")
                    .root(Runtime2ExecutionSource(root, scope))
                    .build()
            )
            if (verifyPending) {
                check(!result.isDone) { "List finished before pending elements were published" }
            }
            // FIFO publication follows the fetches and any completion tasks they enqueued.
            CompletableFuture.runAsync({
                for (index in PENDING_STRIDE - 1 until size step PENDING_STRIDE) {
                    list[index].value.set(values[index])
                }
            }, dispatcher.executor).join()
            return result.join()
        } finally {
            job.cancel()
        }
    }

    private companion object {
        const val PENDING_STRIDE = 16
    }
}
