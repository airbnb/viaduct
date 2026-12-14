@file:Suppress("ForbiddenImport", "DEPRECATION")

package viaduct.engine.runtime.execution

import graphql.analysis.QueryTraverser
import graphql.execution.DataFetcherResult
import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.SimplePerformantInstrumentation
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters
import graphql.language.SelectionSet
import graphql.schema.DataFetcher
import graphql.schema.GraphQLCompositeType
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.arbitrary.common.CheckedArb
import viaduct.arbitrary.common.Config
import viaduct.arbitrary.common.DeepArbSuite
import viaduct.arbitrary.common.withCheck
import viaduct.arbitrary.graphql.BatchingResolverWeight
import viaduct.arbitrary.graphql.CheckerErrorWeight
import viaduct.arbitrary.graphql.CheckerExceptionWeight
import viaduct.arbitrary.graphql.CheckerExecutor
import viaduct.arbitrary.graphql.CheckerExecutorFactory
import viaduct.arbitrary.graphql.DeterministicResolveWeight
import viaduct.arbitrary.graphql.FieldCheckerWeight
import viaduct.arbitrary.graphql.FieldResolver
import viaduct.arbitrary.graphql.FieldResolverExceptionWeight
import viaduct.arbitrary.graphql.FieldResolverFactory
import viaduct.arbitrary.graphql.NodeResolverExceptionWeight
import viaduct.arbitrary.graphql.ResolverFieldRefWeight
import viaduct.arbitrary.graphql.SelectedTypeBias
import viaduct.arbitrary.graphql.SelectiveResolverWeight
import viaduct.arbitrary.graphql.TypeCheckerWeight
import viaduct.arbitrary.graphql.UndeclaredFieldResolverWeight
import viaduct.arbitrary.graphql.VariablesResolverExceptionWeight
import viaduct.arbitrary.graphql.asViaductSchema
import viaduct.arbitrary.graphql.viaduct
import viaduct.arbitrary.graphql.viaductExecutionInput
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSelection
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.ParentManagedValue
import viaduct.engine.api.ParentSuppliedValue
import viaduct.engine.api.ResolutionPolicy
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.StandardResolutionValue
import viaduct.engine.api.instrumentation.transformDataFetcherResult
import viaduct.engine.api.mocks.FeatureTest
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.MockTenantModuleBootstrapper
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.createRSS
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.mocks.fetchAs
import viaduct.engine.api.mocks.getAs
import viaduct.engine.api.mocks.runFeatureTest as runEngineFeatureTest
import viaduct.engine.api.spi.MaterializedFieldValueReader
import viaduct.engine.runtime.Engine1QueryExecutionContract
import viaduct.engine.runtime.dfe.engineExecutionContext
import viaduct.graphql.test.assertMatches
import viaduct.service.api.ExecutionInput
import viaduct.service.api.GraphQLError
import viaduct.service.api.Viaduct
import viaduct.service.api.spi.ErrorReporter
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.ResolverErrorBuilder
import viaduct.service.api.spi.mocks.MockFlagManager

/**
 * # About This Test Suite
 *
 * This suite includes property tests that can be used to discover new regressions.
 * These tests follow a convention of being named 'ArbitraryTests', and are
 * modeled as a [Nested] class that implements [DeepArbSuite].
 *
 * See the docs on [DeepArbSuite] for more information on how to use each of its
 * run modes
 */
class SelectiveFieldExecutionContractTest : SelectiveFieldExecutionContract, Engine1QueryExecutionContract {
    @Test
    fun `selective field read by a child resolver is materialized twice`() {
        val fooResolverCalls = AtomicInteger()

        runSelectiveFieldReadByChildResolver(fooResolverCalls = fooResolverCalls)

        assertEquals(2, fooResolverCalls.get())
    }

    @Test
    fun `selective field denied by its field checker is materialized twice`() {
        val fooResolverCalls = AtomicInteger()

        runSelectiveFieldDeniedByFieldChecker(fooResolverCalls = fooResolverCalls)

        assertEquals(2, fooResolverCalls.get())
    }

    @Test
    fun `selective source read by a type checker is materialized twice`() {
        val fooResolverCalls = AtomicInteger()

        runTypeCheckerReadingSelectiveSource(fooResolverCalls = fooResolverCalls)

        assertEquals(2, fooResolverCalls.get())
    }

    @Test
    fun `selective field read by its field checker is materialized twice`() {
        val fooResolverCalls = AtomicInteger()

        runFieldCheckerReadingSelectiveField(fooResolverCalls = fooResolverCalls)

        assertEquals(2, fooResolverCalls.get())
    }

    @Test
    fun `missing nested rss coverage rematerializes selective source`() {
        val fooCalls = AtomicInteger()

        runNestedRssCoverageOfSelectiveSource(fooCalls = fooCalls)

        assertEquals(2, fooCalls.get())
    }

    @Test
    fun `later selective field failures preserve embedder error classification`() {
        val failure = NullPointerException("resolver failed")
        val calls = AtomicInteger()
        val reported = ConcurrentLinkedQueue<Throwable>()

        MockTenantModuleBootstrapper(
            """
                extend type Query { foo: Foo }
                type Foo { x: Int, y: Int }
            """.trimIndent()
        ) {
            field("Query" to "foo") {
                resolverExecutor {
                    MockFieldUnbatchedResolverExecutor(
                        isSelective = true,
                        resolverId = resolverId,
                        unbatchedResolveFn = { _, _, _, sels, _ ->
                            calls.incrementAndGet()
                            if (sels!!.containsField("Foo", "y")) throw failure
                            createEngineObjectData("Foo", emptyMap())
                        }
                    )
                }
            }
            field("Foo" to "x") {
                resolver {
                    objectSelections("y")
                    fn { _, obj, _, _, _ -> obj.fetchAs<Int>("y") * 3 }
                }
            }
        }.runFeatureTest(
            engineConfig = EngineConfiguration.featureTestDefault.copy(
                dataFetcherExceptionHandler = ViaductDataFetcherExceptionHandler(
                    ErrorReporter { error, _, _ -> reported.add(error) },
                    ResolverErrorBuilder { error, _ ->
                        if (error === failure) {
                            listOf(GraphQLError(message = error.message!!, extensions = mapOf("errorType" to "RESOLVER_FAILURE")))
                        } else {
                            null
                        }
                    },
                ),
            )
        ) {
            val result = runQueryWithTimeout("{ foo { x } }")
            assertEquals(mapOf("foo" to mapOf("x" to null)), result.getData())
            val error = result.errors.single()
            assertEquals(listOf("foo", "x"), error.path)
            assertEquals("RESOLVER_FAILURE", error.extensions["errorType"])
        }

        assertSame(failure, reported.single())
        assertEquals(2, calls.get())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `supplied nested polymorphic values do not rematerialize a selective connection`(parentSupplied: Boolean) {
        val calls = AtomicInteger()
        val suppliedTypes = setOf("Content", "Metadata", "A", "B")
        val reader = object : MaterializedFieldValueReader {
            override suspend fun read(
                source: EngineObjectData,
                fieldName: String,
                responseKey: String
            ) = MaterializedFieldValueReader.Default.read(source, fieldName, responseKey)

            override fun resolutionPolicy(
                source: EngineObjectData,
                inherited: ResolutionPolicy
            ) = if (!parentSupplied && source.type.name in suppliedTypes) ResolutionPolicy.PARENT_MANAGED else inherited
        }
        val instrumentation = object : SimplePerformantInstrumentation() {
            override fun instrumentDataFetcher(
                dataFetcher: DataFetcher<*>,
                parameters: InstrumentationFieldFetchParameters,
                state: InstrumentationState?,
            ): DataFetcher<*> =
                DataFetcher<Any?> { env ->
                    transformDataFetcherResult(dataFetcher.get(env)) { value ->
                        if (!parentSupplied && value is EngineObjectData && value.type.name in suppliedTypes) ParentManagedValue(value) else value
                    }
                }
        }
        MockTenantModuleBootstrapper(
            """
                extend type Query { search: Connection }
                type Connection { edges: [Edge] }
                type Edge { node: Content }
                type Content { id: ID, metadata: Metadata, contentObject: Item }
                type Metadata { id: String, dataAttachment: String, index: String, summary: String }
                union Item = A | B
                type A { id: ID, chunk: String }
                type B { article: String, reference: String }
            """.trimIndent(),
        ) {
            field("Query" to "search") {
                resolverExecutor {
                    MockFieldUnbatchedResolverExecutor(
                        isSelective = true,
                        resolverId = resolverId,
                        unbatchedResolveFn = { _, _, _, _, _ ->
                            calls.incrementAndGet()

                            fun content(
                                type: String,
                                values: Map<String, Any?>
                            ) = createEngineObjectData(
                                "Content",
                                mapOf(
                                    "id" to type,
                                    "metadata" to createEngineObjectData("Metadata", mapOf("id" to type, "index" to "search", "dataAttachment" to "data", "summary" to "summary")),
                                    "contentObject" to createEngineObjectData(type, values),
                                ),
                            )
                            val edges = listOf(
                                createEngineObjectData("Edge", mapOf("node" to content("A", mapOf("id" to "a", "chunk" to "chunk")))),
                                createEngineObjectData("Edge", mapOf("node" to content("B", mapOf("article" to "article", "reference" to "reference")))),
                            )
                            val connection = createEngineObjectData("Connection", mapOf("edges" to if (calls.get() == 1) edges else edges.reversed()))
                            if (parentSupplied) ParentSuppliedValue(connection) { type, _ -> type.name in suppliedTypes } else connection
                        },
                    )
                }
            }
            listOf("id", "metadata", "contentObject").forEach { name ->
                field("Content" to name) {
                    resolver { fn { _, _, _, _, _ -> error("Content.$name resolver must be suppressed") } }
                }
            }
            field("A" to "chunk") {
                checker {
                    objectSelections("required", "id")
                    fn { _, objects -> assertEquals("a", objects.getValue("required").fetchAs<String?>("id")) }
                }
            }
            field("B" to "article") {
                checker {
                    objectSelections("required", "reference")
                    fn { _, objects -> assertEquals("reference", objects.getValue("required").fetchAs<String?>("reference")) }
                }
            }
        }.runFeatureTest(
            EngineConfiguration.featureTestDefault.copy(
                materializedFieldValueReader = reader,
                additionalInstrumentation = instrumentation,
                chainInstrumentationWithDefaults = true,
            )
        ) {
            runQueryWithTimeout("{ search { edges { node { metadata { summary } contentObject { ... on A { chunk } ... on B { article } } } } } }")
                .assertJson(
                    """{data: {search: {edges: [{node: {metadata: {summary: "summary"}, contentObject: {chunk: "chunk"}}}, {node: {metadata: {summary: "summary"}, contentObject: {article: "article"}}}]}}}"""
                )
        }
        assertEquals(1, calls.get())
    }

    override val selectiveFieldConfig: EngineConfiguration =
        EngineConfiguration.featureTestDefault.copy(
            flagManager = MockFlagManager.create(FlagManager.Flags.ENABLE_MAT_RESOLUTION)
        )

    @Nested
    inner class BasicExecutionTests {
        @Test
        fun `field mat killswitch skips the modern field ledger while other fields retain mat`() {
            MockTenantModuleBootstrapper(
                """
                    extend type Query { enabled: Foo, disabled: Foo }
                    type Foo { value: Int }
                """.trimIndent(),
            ) {
                listOf("enabled", "disabled").forEach { fieldName ->
                    field("Query" to fieldName) {
                        resolverExecutor {
                            MockFieldUnbatchedResolverExecutor(
                                isSelective = true,
                                resolverId = resolverId,
                                unbatchedResolveFn = { _, _, _, _, _ -> createEngineObjectData("Foo") },
                            )
                        }
                    }
                }
                field("Foo" to "value") {
                    resolver {
                        fn { _, _, _, _, context ->
                            val parameters = context.executionHandle as ExecutionParameters
                            if (parameters.currentObjectEngineResult.matSource == null) 0 else 1
                        }
                    }
                }
            }.runEngineFeatureTest(
                engineConfig = EngineConfiguration.featureTestDefault.copy(
                    flagManager = object : FlagManager by MockFlagManager.create(FlagManager.Flags.ENABLE_MAT_RESOLUTION) {
                        override fun isFieldMatResolutionDisabled(
                            typeName: String,
                            fieldName: String
                        ): Boolean = typeName == "Query" && fieldName == "disabled"
                    },
                ),
            ) {
                runQueryWithTimeout("{ enabled { value } disabled { value } }")
                    .assertJson("{data: {enabled: {value: 1}, disabled: {value: 0}}}")
            }
        }

        @Test
        fun `selective reruns reuse replacement children while resolving nested data`() {
            val depth = 6
            val providerCalls = AtomicInteger()
            val rerunSelectionSizes = ConcurrentLinkedQueue<Pair<Int, Int>>()
            var selections = "value"
            repeat(depth) { selections = "next { $selections }" }

            MockTenantModuleBootstrapper(
                """
                    extend type Query { foo: Foo }
                    type Foo { next: Foo, value: Int, summary: Int }
                """.trimIndent(),
            ) {
                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, sels, context ->
                                providerCalls.incrementAndGet()
                                if (sels!!.containsField("Foo", "next")) {
                                    val parameters = context.executionHandle as ExecutionParameters
                                    val field = checkNotNull(parameters.field)
                                    rerunSelectionSizes += checkNotNull(field.occurrences.first().field.selectionSet).selections.size to
                                        checkNotNull(field.selectionSet).selections.size
                                    var data = createEngineObjectData("Foo", mapOf("value" to 42))
                                    repeat(depth) { data = createEngineObjectData("Foo", mapOf("next" to data)) }
                                    data
                                } else {
                                    createEngineObjectData("Foo")
                                }
                            },
                        )
                    }
                }
                field("Foo" to "summary") {
                    resolver {
                        objectSelections(selections)
                        fn { _, obj, _, _, _ ->
                            var current: EngineObjectData = obj
                            repeat(depth) { current = current.fetchAs<EngineObjectData>("next") }
                            current.fetchAs<Int>("value")
                        }
                    }
                }
            }.runFeatureTest {
                runQueryWithTimeout("{ foo { summary } foo { summary } }")
                    .assertJson("{data: {foo: {summary: 42}}}")
            }

            assertEquals(2, providerCalls.get())
            assertTrue(rerunSelectionSizes.isNotEmpty())
            rerunSelectionSizes.forEach { (requested, combined) -> assertEquals(requested, combined) }
        }

        @Test
        fun `selective resolver materialization rejects DataFetcherResult`() {
            val fooCalls = AtomicInteger()

            MockTenantModuleBootstrapper(
                """
                    extend type Query { foo: Foo }
                    type Foo { x: Int, y: Int }
                """.trimIndent()
            ) {
                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, sels, _ ->
                                fooCalls.incrementAndGet()
                                if (sels!!.containsField("Foo", "y")) {
                                    DataFetcherResult.newResult<EngineObjectData>()
                                        .data(createEngineObjectData("Foo", mapOf("y" to 2)))
                                        .build()
                                } else {
                                    DataFetcherResult.newResult<EngineObjectData>()
                                        .data(createEngineObjectData("Foo"))
                                        .build()
                                }
                            }
                        )
                    }
                }

                field("Foo" to "x") {
                    resolver {
                        objectSelections("y")
                        fn { _, obj, _, _, _ -> obj.fetchAs<Int>("y") * 3 }
                    }
                }
            }.runFeatureTest {
                runQueryWithTimeout("{ foo { x } }").assertMatches {
                    "data" to {
                        "foo" to {
                            "x" to null
                        }
                    }
                    "errors" to arrayOf(
                        {
                            "message" to
                                ".*DataFetcherResult is not supported during selective field materialization.*"
                            "path" to listOf("foo", "x")
                        }
                    )
                }
            }

            assertEquals(2, fooCalls.get())
        }

        @Nested
        inner class ArbitraryTests :
            SelectiveFieldArbTest(
                """
                    | extend type Query { a:Int, b:Int!, foo:Foo }
                    | type Foo { x:Int, y:Int!, bar:Bar }
                    | type Bar { x:Int, y:Int! }
                """.trimMargin()
            )
    }

    @Nested
    inner class ParentFields {
        @Nested
        inner class ArbitraryTests :
            SelectiveFieldArbTest(
                sdl =
                    """
                        extend type Query {
                          foo: Foo!
                        }
                        type Foo {
                          bar: Bar!
                        }
                        type Bar {
                          x: Int!
                          bazs: [Baz!]!
                        }
                        type Baz {
                          parent: Bar! @parent
                          y: Int!
                        }
                    """.trimIndent(),
            )
    }

    @Nested
    inner class ParentManagedValueTests {
        @Test
        fun `missing descendant of a parent-managed selective result refetches the parent`() {
            assertParentManagedRefetch()
        }

        @Test
        fun `parent-managed refetch crosses a field with a suppressed resolver`() {
            assertParentManagedRefetch(nestedResolverSelective = false)
        }

        @Test
        fun `parent-managed refetch crosses a field with a suppressed selective resolver`() {
            assertParentManagedRefetch(nestedResolverSelective = true)
        }

        private fun assertParentManagedRefetch(nestedResolverSelective: Boolean? = null) {
            val parentSelections = ConcurrentLinkedQueue<Set<String>>()
            val descendantResolverCalls = AtomicInteger()
            val checkerValue = AtomicReference<String?>()

            MockTenantModuleBootstrapper(
                """
                    extend type Query { foo: Foo }
                    type Foo { bar: Bar }
                    type Bar { visible: String, missing: String }
                """.trimIndent()
            ) {
                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, sels, _ ->
                                val selections = sels!!.selectionSetForField("Foo", "bar")
                                val fields = setOf("visible", "missing").filterTo(mutableSetOf()) {
                                    selections.containsField("Bar", it)
                                }
                                parentSelections += fields
                                ParentManagedValue(
                                    createEngineObjectData(
                                        "Foo",
                                        mapOf(
                                            "bar" to createEngineObjectData(
                                                "Bar",
                                                fields.associateWith { "parent-$it" },
                                            )
                                        ),
                                    )
                                )
                            }
                        )
                    }
                }

                if (nestedResolverSelective != null) {
                    field("Foo" to "bar") {
                        resolverExecutor {
                            MockFieldUnbatchedResolverExecutor(
                                isSelective = nestedResolverSelective,
                                resolverId = resolverId,
                                unbatchedResolveFn = { _, _, _, _, _ ->
                                    descendantResolverCalls.incrementAndGet()
                                    error("Foo.bar must be provided by Query.foo")
                                },
                            )
                        }
                    }
                }

                field("Bar" to "visible") {
                    checker {
                        objectSelections("required", "missing")
                        fn { _, objects ->
                            checkerValue.set(objects.getValue("required").fetchAs<String?>("missing"))
                        }
                    }
                }

                field("Bar" to "missing") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            descendantResolverCalls.incrementAndGet()
                            "child-value"
                        }
                    }
                }
            }.runFeatureTest {
                val result = runQueryWithTimeout("{ foo { bar { visible } } }")
                assertAll(
                    { result.assertJson("""{data: {foo: {bar: {visible: "parent-visible"}}}}""") },
                    { assertEquals(listOf(setOf("visible"), setOf("missing")), parentSelections.toList()) },
                    { assertEquals(0, descendantResolverCalls.get()) },
                    { assertEquals("parent-missing", checkerValue.get()) },
                )
            }
        }

        @Test
        fun `missing selections beyond a standard boundary do not refetch the parent`() {
            val parentCalls = AtomicInteger()
            val checkerValue = AtomicReference<String?>()

            MockTenantModuleBootstrapper(
                """
                    extend type Query { foo: Foo }
                    type Foo { visible: String, bar: Bar }
                    type Bar { initial: String, missing: String }
                """.trimIndent()
            ) {
                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, _, _ ->
                                parentCalls.incrementAndGet()
                                ParentManagedValue(
                                    ResolvedEngineObjectData(
                                        createEngineObjectData("Foo", emptyMap()).type,
                                        mapOf(
                                            "visible" to "parent-visible",
                                            "bar" to StandardResolutionValue(createEngineObjectData("Bar", emptyMap())),
                                        ),
                                    )
                                )
                            },
                        )
                    }
                }
                field("Foo" to "visible") {
                    checker {
                        objectSelections("required", "bar { missing }")
                        fn { _, objects ->
                            checkerValue.set(
                                objects.getValue("required").fetchAs<EngineObjectData>("bar").fetchAs<String>("missing")
                            )
                        }
                    }
                }
                field("Bar" to "initial") { resolver { fn { _, _, _, _, _ -> "child-initial" } } }
                field("Bar" to "missing") { resolver { fn { _, _, _, _, _ -> "child-missing" } } }
            }.runFeatureTest {
                runQueryWithTimeout("{ foo { visible bar { initial } } }")
                    .assertJson("""{data: {foo: {visible: "parent-visible", bar: {initial: "child-initial"}}}}""")
            }

            assertEquals(1, parentCalls.get())
            assertEquals("child-missing", checkerValue.get())
        }
    }

    @Nested
    inner class ParentSuppliedValueTests {
        @Test
        fun `missing descendant of a parent-supplied result refetches the parent across resolvers it supplies`() {
            assertParentSuppliedRefetch(nestedResolverSelective = false)
        }

        @Test
        fun `parent-supplied refetch crosses a supplied field with a selective resolver`() {
            assertParentSuppliedRefetch(nestedResolverSelective = true)
        }

        private fun assertParentSuppliedRefetch(nestedResolverSelective: Boolean) {
            val parentSelections = ConcurrentLinkedQueue<Set<String>>()
            val suppliedResolverCalls = AtomicInteger()
            val checkerValue = AtomicReference<String?>()

            MockTenantModuleBootstrapper(
                """
                    extend type Query { foo: Foo }
                    type Foo { bar: Bar, own: String }
                    type Bar { visible: String, missing: String }
                """.trimIndent()
            ) {
                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, sels, _ ->
                                val selections = sels!!.selectionSetForField("Foo", "bar")
                                val fields = setOf("visible", "missing").filterTo(mutableSetOf()) {
                                    selections.containsField("Bar", it)
                                }
                                parentSelections += fields
                                ParentSuppliedValue(
                                    createEngineObjectData(
                                        "Foo",
                                        mapOf("bar" to createEngineObjectData("Bar", fields.associateWith { "parent-$it" })),
                                    )
                                ) { type, fieldName -> !(type.name == "Foo" && fieldName == "own") }
                            }
                        )
                    }
                }
                field("Foo" to "bar") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = nestedResolverSelective,
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, _, _ ->
                                suppliedResolverCalls.incrementAndGet()
                                error("Foo.bar must be supplied by Query.foo")
                            },
                        )
                    }
                }
                field("Foo" to "own") { resolver { fn { _, _, _, _, _ -> "own-resolver" } } }
                field("Bar" to "visible") {
                    checker {
                        objectSelections("required", "missing")
                        fn { _, objects ->
                            checkerValue.set(objects.getValue("required").fetchAs<String?>("missing"))
                        }
                    }
                }
                field("Bar" to "missing") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            suppliedResolverCalls.incrementAndGet()
                            "child-value"
                        }
                    }
                }
            }.runFeatureTest {
                val result = runQueryWithTimeout("{ foo { own bar { visible } } }")
                assertAll(
                    { result.assertJson("""{data: {foo: {own: "own-resolver", bar: {visible: "parent-visible"}}}}""") },
                    { assertEquals(listOf(setOf("visible"), setOf("missing")), parentSelections.toList()) },
                    { assertEquals(0, suppliedResolverCalls.get()) },
                    { assertEquals("parent-missing", checkerValue.get()) },
                )
            }
        }
    }

    @Nested
    inner class CoverageTests {
        @Test
        fun `configured reader supplies returned coverage and path reads`() {
            val fooCalls = AtomicInteger()

            MockTenantModuleBootstrapper(
                """
                    extend type Query { foo:Foo }
                    type Foo { x:Int, bar:Bar }
                    type Bar { y:Int }
                """.trimIndent()
            ) {
                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, _, _ ->
                                fooCalls.incrementAndGet()
                                createEngineObjectData("Foo", mapOf("bar" to emptyMap<String, Any?>()))
                            }
                        )
                    }
                }

                field("Foo" to "x") {
                    resolver {
                        objectSelections("bar { y }")
                        fn { _, obj, _, _, _ ->
                            obj.fetchAs<EngineObjectData>("bar").fetchAs<Int>("y") * 3
                        }
                    }
                }
            }.runFeatureTest(EngineConfiguration.featureTestDefault.copy(materializedFieldValueReader = barWithY)) {
                runQueryWithTimeout("{ foo { x } }")
                    .assertJson("{data: {foo: {x: 15}}}")
            }

            assertEquals(1, fooCalls.get())
        }
    }

    @Nested
    inner class RecursiveTests {
        @Nested
        inner class ArbitraryTests :
            SelectiveFieldArbTest(
                """
                    | extend type Query { foo:Foo }
                    | type Foo { x:Int, next:Foo, bar:Bar }
                    | type Bar { y:Int, foo:Foo }
                """.trimMargin()
            )
    }

    @Nested
    inner class ListTests {
        @Nested
        inner class ArbitraryTests :
            SelectiveFieldArbTest(
                """
                    | extend type Query { foos:[Foo] }
                    | type Foo { x:Int, bars:[Bar] }
                    | type Bar { y:Int }
                """.trimMargin()
            )
    }

    @Nested
    inner class AbstractTypeTests {
        @Nested
        inner class ArbitraryTests :
            SelectiveFieldArbTest(
                """
                    | interface Item { x:Int }
                    | type Foo implements Item { x:Int, y:Int }
                    | type Bar implements Item { x:Int, z:Int }
                    | union Result = Foo | Bar
                    | extend type Query { item:Item, results:[Result!]! }
                """.trimMargin()
            )
    }

    @Nested
    inner class VariablesTests {
        @Test
        fun `field AST arguments resolve with Mat enabled`() {
            assertFieldAstArguments(matEnabled = true)
        }

        @Test
        fun `field AST arguments resolve with Mat disabled`() {
            assertFieldAstArguments(matEnabled = false)
        }

        /**
         * Mat changes the variables available during a rerun. The original field arguments must still
         * resolve to the same values when a consumer, such as delegation, reads the GraphQL AST.
         */
        private fun assertFieldAstArguments(matEnabled: Boolean) {
            val instrumentation = RecordingInstrumentation()
            val expectedId = "listing-1"

            MockTenantModuleBootstrapper(
                """
                    extend type Query { foo(id: ID!): Foo }
                    type Foo { x: String, label(locale: String): String }
                """.trimIndent()
            ) {
                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = resolverId,
                            unbatchedResolveFn = { arguments, _, _, _, _ ->
                                assertEquals(expectedId, arguments["id"])
                                createEngineObjectData(
                                    "Foo",
                                    mapOf("label" to "Listing 1"),
                                )
                            },
                        )
                    }
                }
                field("Foo" to "x") {
                    resolver {
                        // Argument-specific coverage requires a Mat rerun even when label is populated.
                        objectSelections("label(locale: \"en\")")
                        fn { _, obj, _, _, _ -> obj.fetchAs<String>("label") }
                    }
                }
            }.runEngineFeatureTest(
                engineConfig = EngineConfiguration.featureTestDefault.copy(
                    additionalInstrumentation = instrumentation,
                    flagManager = if (matEnabled) {
                        MockFlagManager.create(FlagManager.Flags.ENABLE_MAT_RESOLUTION)
                    } else {
                        MockFlagManager.create()
                    },
                ),
            ) {
                runQueryWithTimeout(
                    "query(\$id: ID!) { foo(id: \$id) { x } }",
                    variables = mapOf("id" to "listing-1"),
                ).assertJson("{data: {foo: {x: \"Listing 1\"}}}")
            }

            val environments = instrumentation.dataFetchingEnvironments.filter {
                it.executionStepInfo.path.toString() == "/foo"
            }
            assertEquals(if (matEnabled) 2 else 1, environments.size)
            environments.forEach { env ->
                val context = env.engineExecutionContext
                val arguments = QueryTraverser.newQueryTraverser()
                    .schema(context.fullSchema.schema)
                    .root(SelectionSet(env.mergedField.fields))
                    .rootParentType(env.parentType as GraphQLCompositeType)
                    .fragmentsByName(context.fieldScope.fragments)
                    .variables(context.fieldScope.variables)
                    .build()
                    .reducePreOrder<Map<String, Any?>>(
                        { field, acc -> if (field.field.name == "foo") field.arguments else acc },
                        emptyMap(),
                    )
                assertEquals(expectedId, arguments["id"])
            }
        }

        @Test
        fun `selective field inputs survive rematerialization`() {
            var initialRequestContext: Any? = null

            MockTenantModuleBootstrapper(
                """
                    extend type Query { x: Int, foo(y: Int!): Foo }
                    type Foo { x: Int, y: Int }
                """.trimIndent()
            ) {
                fieldWithValue("Query" to "x", 2)

                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            objectSelectionSet = createRSS("Query", "x"),
                            resolverId = resolverId,
                            unbatchedResolveFn = { arguments, obj, _, sels, context ->
                                val isMaterialization = sels!!.containsField("Foo", "y")
                                if (isMaterialization) {
                                    check(context.requestContext === initialRequestContext)
                                } else {
                                    initialRequestContext = context.requestContext
                                }
                                createEngineObjectData(
                                    "Foo",
                                    buildMap {
                                        if (isMaterialization) {
                                            put(
                                                "y",
                                                obj.fetchAs<Int>("x") * arguments.getAs<Int>("y"),
                                            )
                                        }
                                    },
                                )
                            }
                        )
                    }
                }

                field("Foo" to "x") {
                    resolver {
                        objectSelections("y")
                        fn { _, obj, _, _, _ -> obj.fetchAs<Int>("y") * 5 }
                    }
                }
            }.runFeatureTest {
                runQueryWithTimeout(
                    "query(\$y: Int!) { foo(y: \$y) { x } }",
                    variables = mapOf("y" to 3),
                ).assertJson("{data: {foo: {x: 30}}}")
            }
        }

        @Nested
        inner class ArbitraryTests :
            SelectiveFieldArbTest(
                """
                    | extend type Query { foo(x:Int!):Foo }
                    | enum E { A, B }
                    | input Inp { a:Int, b:String, c:[[Int]], d:Inp, e:E }
                    | type Foo { x:Int, y(a:Int!):Int, bar(inp:Inp = {a: 2}):Bar }
                    | type Bar { x:Int, y:Int }
                """.trimMargin()
            )
    }

    @Nested
    inner class BatchedTests {
        @Nested
        inner class ArbitraryTests :
            SelectiveFieldArbTest(
                """
                    | extend type Query { foo(z:Int!):Foo, foos(z:Int!):[Foo!]!, bars:[Bar!]! }
                    | type Foo { x:Int, y(z:Int!):Int, bar(z:Int!):Bar, bars:[Bar!]! }
                    | type Bar { x:Int, y(z:Int!):Int }
                """.trimMargin(),
                cfg = defaultCfg + (BatchingResolverWeight to .8)
            )
    }

    @Nested
    inner class CheckerTests {
        @Nested
        inner class ArbitraryTests :
            SelectiveFieldArbTest(
                """
                    | extend type Query { foo:Foo, bars:[Bar] }
                    | type Foo { x:Int, y:Int, bar:Bar }
                    | type Bar { x:Int, y:Int }
                """.trimMargin(),
                cfg = defaultCfg + (FieldCheckerWeight to .8) + (TypeCheckerWeight to .8),
            )
    }

    @Nested
    inner class SelectionSetTests {
        @Test
        fun `materialization output selections preserve path-specific concrete ownership`() {
            var materializationSelections: EngineSelectionSet? = null

            MockTenantModuleBootstrapper(
                """
                    extend type Query { foo: Foo }
                    type Foo { x: Int @resolver, bar: Qux, baz: Qux }
                    interface Qux { x: Int, y: Int }
                    type QuxA implements Qux { x: Int, y: Int @resolver }
                    type QuxB implements Qux { x: Int @resolver, y: Int }
                """.trimIndent()
            ) {
                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, sels, _ ->
                                val values = buildMap {
                                    if (sels!!.containsField("Foo", "bar")) {
                                        put(
                                            "bar",
                                            createEngineObjectData("QuxA", mapOf("x" to 2))
                                        )
                                    }

                                    if (sels.containsField("Foo", "baz")) {
                                        put(
                                            "baz",
                                            createEngineObjectData("QuxB", mapOf("y" to 3))
                                        )
                                    }
                                }
                                if (values.isNotEmpty()) {
                                    materializationSelections = sels
                                }
                                createEngineObjectData("Foo", values)
                            }
                        )
                    }
                }

                field("Foo" to "x") {
                    resolver {
                        objectSelections(
                            """
                                bar { x }
                                baz { y }
                            """.trimIndent()
                        )
                        fn { _, obj, _, _, _ ->
                            val bar = obj.fetchAs<EngineObjectData>("bar")
                            val baz = obj.fetchAs<EngineObjectData>("baz")
                            bar.fetchAs<Int>("x") * baz.fetchAs<Int>("y")
                        }
                    }
                }

                fieldWithValue("QuxA" to "y", 5)

                fieldWithValue("QuxB" to "x", 7)
            }.runFeatureTest {
                runQueryWithTimeout("{ foo { x } }")
                    .assertJson("{data: {foo: {x: 6}}}")
            }

            val selections = checkNotNull(materializationSelections)

            assertEquals(
                mapOf(
                    "bar" to setOf(EngineSelection("QuxA", "x", "x")),
                    "baz" to setOf(EngineSelection("QuxB", "y", "y")),
                ),
                mapOf(
                    "bar" to
                        selections
                            .selectionSetForField("Foo", "bar")
                            .selections().toSet(),
                    "baz" to
                        selections
                            .selectionSetForField("Foo", "baz")
                            .selections().toSet(),
                ),
            )
        }

        @Test
        fun `resolver hydrates unselected fields outside its output selection set`() {
            MockTenantModuleBootstrapper(
                """
                    extend type Query { foo: Foo }
                    type Foo { x: Int }
                """.trimIndent()
            ) {
                field("Query" to "foo") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, _, _ ->
                                createEngineObjectData("Foo", mapOf("x" to 2))
                            }
                        )
                    }
                }

                fieldWithValue("Foo" to "x", 3)
            }.runFeatureTest {
                runQueryWithTimeout("{ foo { x } }")
                    .assertJson("{data: {foo: {x: 3}}}")
            }
        }
    }

    private val barWithY = MaterializedFieldValueReader { source, fieldName, responseKey ->
        val read = MaterializedFieldValueReader.Default.read(source, fieldName, responseKey)
        val bar = read.value
        if (source.type.name == "Foo" && fieldName == "bar" && bar is EngineObjectData) {
            read.copy(value = ResolvedEngineObjectData(bar.type, mapOf("y" to 5)))
        } else {
            read
        }
    }

    private val matOnlyFlags =
        MockFlagManager.create(FlagManager.Flags.ENABLE_MAT_RESOLUTION)

    private fun MockTenantModuleBootstrapper.runFeatureTest(
        engineConfig: EngineConfiguration = EngineConfiguration.featureTestDefault,
        block: FeatureTest.() -> Unit,
    ) {
        runEngineFeatureTest(
            engineConfig = engineConfig.copy(flagManager = matOnlyFlags),
            block = block,
        )
    }

    /** Helper class for managing deep Arb tests */
    abstract class SelectiveFieldArbTest(
        val sdl: String,
        val cfg: Config = defaultCfg,
        seed: Long = Random.nextLong(),
        iterations: Int = 100
    ) : DeepArbSuite<Pair<Viaduct, ExecutionInput>>(seed, iterations) {
        override val comparator = ViaductAndInputComparator

        override val checkedArb: CheckedArb<Pair<Viaduct, ExecutionInput>>
            get() {
                val schema = sdl.asViaductSchema

                return arbitrary {
                    val viaduct = Arb.viaduct(schema, cfg).bind()
                    val input = Arb.viaductExecutionInput(schema, cfg).bind()
                    viaduct to input
                }.withCheck { (viaduct, input) ->
                    val result = runCatching { viaduct.runQueryWithTimeout(input) }
                    assertTrue(result.getOrNull()?.errors?.isEmpty() == true) {
                        dump(viaduct, input, result)
                    }
                }
            }

        companion object {
            val defaultCfg: Config = Config.default +
                (UndeclaredFieldResolverWeight to .25) +
                (SelectiveResolverWeight to .5) +
                (DeterministicResolveWeight to 1.0) +
                // SelectedTypeBias can override the behavior of DeterministicResolveWeight, causing
                //  re-executing fields to return different values when called with different selections.
                //  Disabling this feature allows for true deterministic resolver behavior
                (SelectedTypeBias to 0.0) +
                (ResolverFieldRefWeight to 0.0) +
                (VariablesResolverExceptionWeight to 0.0) +
                (CheckerErrorWeight to 0.0) +
                (CheckerExceptionWeight to 0.0) +
                (FieldCheckerWeight to 0.0) +
                (TypeCheckerWeight to 0.0) +
                (NodeResolverExceptionWeight to 0.0) +
                (FieldResolverExceptionWeight to 0.0) +
                (FieldResolverFactory to FieldResolver.Factory.Instrumented()) +
                (CheckerExecutorFactory to CheckerExecutor.Factory.Instrumented())
        }
    }
}
