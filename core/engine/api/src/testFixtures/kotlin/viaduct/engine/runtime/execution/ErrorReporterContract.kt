@file:OptIn(viaduct.apiannotations.InternalApi::class)
@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime.execution

import graphql.ExecutionInput
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.EngineConfiguration
import viaduct.engine.airbnb.EngineGraphQLJavaCompat
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.createSchemaWithWiring
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.spi.CheckerExecutor
import viaduct.engine.runtime.context.CompositeLocalContext
import viaduct.engine.runtime.observability.ResolverOutputMissingFieldException
import viaduct.errors.FrameworkException
import viaduct.errors.nullOnDataFailure
import viaduct.service.api.spi.ErrorReporter
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.ResolverErrorBuilder
import viaduct.service.api.spi.mocks.MockFlagManager

private class Reports(private val fail: Boolean = false, private val expectedCount: Int = 1) : ErrorReporter {
    val ready = CompletableDeferred<Unit>()
    val events = ConcurrentLinkedQueue<Pair<Throwable, ErrorReporter.Metadata>>()

    override fun reportResolverError(
        exception: Throwable,
        errorMessage: String,
        metadata: ErrorReporter.Metadata
    ) {
        events += exception to metadata
        if (events.size >= expectedCount) ready.complete(Unit)
        if (fail) error("reporter failed")
    }

    fun assertFailures(vararg expected: Throwable) {
        assertEquals(expected.size, events.size, events.toString())
        for (original in expected) {
            assertTrue(
                events.any { (error, _) ->
                    error === original || (error.javaClass == original.javaClass && error.cause === original)
                },
                events.toString()
            )
        }
    }

    val config = EngineConfiguration.featureTestDefault.copy(
        flagManager = MockFlagManager.create(FlagManager.Flags.ENABLE_RESOLVER_OUTPUT_MISSING_FIELD_ERRORS),
        resolverErrorReporter = this,
        dataFetcherExceptionHandler = ViaductDataFetcherExceptionHandler(this, ResolverErrorBuilder.NOOP),
    )
}

interface ErrorReporterContract : QueryExecutionContract {
    @Test
    fun `a tenant exception is reported at its resolver field`() = verifyResolverFailure(false)

    fun verifyResolverFailure(throwingReporter: Boolean) {
        val reports = Reports(throwingReporter)
        val failure = IllegalStateException("original resolver failure")
        EngineTestModule("extend type Query { broken: String @resolver }") {
            field("Query" to "broken") {
                resolver { fn { _, _, _, _, _ -> throw failure } }
            }
        }.runContractTest(engineConfig = reports.config) {
            val result = runQuery("{ broken }")
            assertEquals(mapOf("broken" to null), result.getData())
            assertEquals(listOf("broken"), result.errors.single().path)
            assertTrue(result.errors.single().message.contains("original resolver failure"))
        }
        val metadata = reports.events.single().second
        reports.assertFailures(failure)
        assertEquals("Query", metadata.parentType)
        assertEquals("broken", metadata.fieldName)
        assertEquals(listOf("broken"), metadata.executionPath)
    }

    @Test
    fun `reports carry the GraphQL request context when the engine context was created without one`() {
        val graphQLRequestContext = Any()
        assertSame(graphQLRequestContext, reportedRequestContext(graphQLRequestContext, engineRequestContext = null))
    }

    @Test
    fun `reports prefer the GraphQL request context over a different engine request context`() {
        val graphQLRequestContext = Any()
        assertSame(graphQLRequestContext, reportedRequestContext(graphQLRequestContext, engineRequestContext = Any()))
    }

    fun reportedRequestContext(
        graphQLRequestContext: Any?,
        engineRequestContext: Any?
    ): Any? {
        val reports = Reports()
        EngineTestModule("extend type Query { broken: String @resolver }") {
            field("Query" to "broken") { resolver { fn { _, _, _, _, _ -> error("resolver failed") } } }
        }.runContractTest(engineConfig = reports.config) {
            val compat = engine as EngineGraphQLJavaCompat
            val input = ExecutionInput.newExecutionInput()
                .query("{ broken }")
                .apply { graphQLRequestContext?.let { context(it) } }
                .localContext(CompositeLocalContext.withContexts(compat.createEngineExecutionContext(engineRequestContext)))
                .build()
            val result = runBlocking {
                DefaultCoroutineInterop.enterThreadLocalCoroutineContext(coroutineContext) {
                    compat.getGraphQL().executeAsync(input).await()
                }.await()
            }
            assertEquals(listOf("broken"), result.errors.single().path)
        }
        return reports.events.single().second.requestContext
    }

    @Test
    fun `missing output is attributed to the omitted field`() {
        val reports = Reports()
        missingOutputModule().runContractTest(engineConfig = reports.config) {
            val result = runQuery("{ result { value } }")
            assertEquals(listOf("result", "value"), result.errors.single().path)
            assertEquals(ResolverOutputMissingFieldException.GRAPHQL_ERROR_CODE, result.errors.single().extensions["code"])
        }
        assertMissingOutput(reports.events.single())
    }

    @Test
    fun `a resolver can recover from reported missing output in a required selection`() {
        val reports = Reports()
        missingOutputModule().runContractTest(engineConfig = reports.config) {
            val result = runQuery("{ result { fallback } }")
            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("result" to mapOf("fallback" to "recovered")), result.getData())
        }
        assertMissingOutput(reports.events.single())
    }

    private fun missingOutputModule(): EngineTestModule {
        val schema = createSchemaWithWiring(
            """
            extend type Query { result: Result @resolver }
            type Result { value: String fallback: String @resolver }
            """.trimIndent(),
        )
        return EngineTestModule(schema) {
            field("Query" to "result") {
                resolver { fn { _, _, _, _, _ -> ResolvedEngineObjectData(schema.schema.getObjectType("Result"), emptyMap()) } }
            }
            field("Result" to "fallback") {
                resolver {
                    objectSelections("value")
                    fn { _, obj, _, _, _ ->
                        runCatching { obj.fetch("value") }.getOrNull() ?: "recovered"
                    }
                }
            }
        }
    }

    private fun assertMissingOutput(event: Pair<Throwable, ErrorReporter.Metadata>) {
        assertTrue(event.first is ResolverOutputMissingFieldException)
        assertEquals("Result", event.second.parentType)
        assertEquals("value", event.second.fieldName)
        assertEquals(false, event.second.isFrameworkError)
    }
}

interface SourceReportingContract : ErrorReporterContract {
    @Test
    fun `a throwing reporter preserves the original response`() = verifyResolverFailure(true)

    @Test
    fun `strict and soft reads of missing output share one report`() {
        val reports = Reports()
        val schema = createSchemaWithWiring(
            "extend type Query { result: Result @resolver } type Result { value: String read: String @resolver }",
        )
        EngineTestModule(schema) {
            field("Query" to "result") {
                resolver { fn { _, _, _, _, _ -> ResolvedEngineObjectData(schema.schema.getObjectType("Result"), emptyMap()) } }
            }
            field("Result" to "read") {
                resolver {
                    objectSelections("value")
                    fn { _, obj, _, _, _ ->
                        val strict = runCatching { obj.fetch("value") }.exceptionOrNull()
                        val soft = nullOnDataFailure { obj.get("value") }
                        if (strict?.cause is ResolverOutputMissingFieldException && soft == null) "handled" else "unexpected"
                    }
                }
            }
        }.runContractTest(engineConfig = reports.config) {
            val result = runQuery("{ result { read } }")
            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("result" to mapOf("read" to "handled")), result.getData())
        }
        assertEquals(listOf("result", "value"), reports.events.single().second.executionPath)
    }

    @Test
    fun `invalid argument-bearing output is reported without replacing the active value`() {
        val reports = Reports()
        val schema = createSchemaWithWiring(
            "extend type Query { result: Result @resolver } type Result { value(n: Int): Int @resolver }",
        )
        EngineTestModule(schema) {
            field("Query" to "result") {
                resolver { fn { _, _, _, _, _ -> ResolvedEngineObjectData(schema.schema.getObjectType("Result"), mapOf("value" to 7)) } }
            }
            field("Result" to "value") {
                resolver { fn { args, _, _, _, _ -> args["n"] } }
            }
        }.runContractTest(engineConfig = reports.config) {
            val result = runQuery("{ result { value(n: 3) } }")
            assertTrue(result.errors.isEmpty(), result.errors.toString())
            assertEquals(mapOf("result" to mapOf("value" to 3)), result.getData())
        }
        val (error, metadata) = reports.events.single()
        assertTrue(error is FrameworkException)
        assertEquals(true, metadata.isFrameworkError)
        assertEquals(listOf("result", "value"), metadata.executionPath)
    }

    @Test
    fun `independent checker and child failures survive denial and repeated reads`() {
        val reports = Reports(expectedCount = 3)
        val schema = createSchemaWithWiring(
            "extend type Query { result: Result @resolver wait: Boolean @resolver } type Result { value: String @resolver }",
        )
        val fieldFailure = SecurityException("field denied")
        val typeFailure = SecurityException("type denied")
        val resolverFailure = IllegalStateException("private value failure")
        EngineTestModule(schema) {
            field("Query" to "result") {
                resolver { fn { _, _, _, _, _ -> ResolvedEngineObjectData(schema.schema.getObjectType("Result"), emptyMap()) } }
                checker { fn { _, _ -> throw fieldFailure } }
            }
            // Keep the request alive when the first denial completes both aliases early.
            field("Query" to "wait") {
                resolver {
                    fn { _, _, _, _, _ ->
                        reports.ready.await()
                        true
                    }
                }
            }
            type("Result") { checker { fn { _, _ -> throw typeFailure } } }
            field("Result" to "value") { resolver { fn { _, _, _, _, _ -> throw resolverFailure } } }
        }.runContractTest(engineConfig = reports.config) {
            val result = runQuery("{ a: result { value } b: result { value } wait }")
            assertEquals(mapOf("a" to null, "b" to null, "wait" to true), result.getData())
            assertEquals(setOf(listOf("a"), listOf("b")), result.errors.map { it.path }.toSet())
            assertTrue(result.errors.all { it.message.contains("denied") })
        }
        reports.assertFailures(fieldFailure, typeFailure, resolverFailure)
        assertEquals(listOf("result", "result", "value"), reports.events.map { it.second.fieldName.orEmpty() }.sorted())
    }

    @Test
    fun `checked readers see only a denial when a checker throws`() {
        for (fails in listOf(false, true)) {
            val reports = Reports(expectedCount = if (fails) 2 else 1)
            val failure = IllegalStateException("private checker failure")
            val raw = IllegalStateException("private raw failure")
            EngineTestModule("extend type Query { secret: String @resolver copy: String @resolver soft: String @resolver }") {
                field("Query" to "secret") {
                    resolver { fn { _, _, _, _, _ -> if (fails) throw raw else "secret" } }
                    checkerExecutor {
                        object : CheckerExecutor {
                            override suspend fun execute(
                                arguments: Map<String, Any?>,
                                objectDataMap: Map<String, EngineObjectData.Sync>,
                                context: EngineExecutionContext,
                                checkerType: CheckerExecutor.CheckerType,
                            ): CheckerResult = throw failure
                        }
                    }
                }
                field("Query" to "copy") {
                    resolver {
                        objectSelections("secret")
                        fn { _, obj, _, _, _ ->
                            reports.ready.await()
                            obj.fetch("secret")
                        }
                    }
                }
                field("Query" to "soft") {
                    resolver {
                        objectSelections("secret")
                        fn { _, obj, _, _, _ -> if (nullOnDataFailure { obj.get("secret") } == null) "recovered" else "unexpected" }
                    }
                }
            }.runContractTest(engineConfig = reports.config) {
                val result = runQuery("{ secret copy soft }")
                assertEquals(mapOf("secret" to null, "copy" to null, "soft" to "recovered"), result.getData())
                assertEquals(setOf(listOf("secret"), listOf("copy")), result.errors.map { it.path }.toSet())
                assertTrue(result.errors.all { it.message.contains("Access denied") }, result.errors.toString())
                assertFalse(result.errors.any { it.message.contains("private") })
                assertTrue(result.errors.all { it.extensions["isFrameworkError"] == "false" }, result.errors.toString())
            }
            if (fails) reports.assertFailures(failure, raw) else reports.assertFailures(failure)
        }
    }
}
