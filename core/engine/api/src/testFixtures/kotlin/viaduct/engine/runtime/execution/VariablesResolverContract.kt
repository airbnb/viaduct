package viaduct.engine.runtime.execution

import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.VariablesResolver
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.MockTenantModuleBootstrapper
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.createRSS
import viaduct.engine.api.mocks.fetchAs
import viaduct.engine.api.mocks.getAs
import viaduct.engine.api.spi.VariableFromFunctionDefinitions

interface VariablesResolverContract : QueryExecutionContract {
    @Test
    fun `constant variable provider`() {
        assertEquals(mapOf("foo" to 30), executeQuery(constantProviderModule(), "{ foo }").toSpecification()["data"])
    }

    @Test
    fun `variable provider uses parent field argument`() {
        assertEquals(mapOf("foo" to 30), executeQuery(parentArgumentModule(), "{ foo(y: 1) }").toSpecification()["data"])
    }

    @Test
    fun `variable provider returns null value`() {
        assertEquals(mapOf("foo" to 10), executeQuery(nullProviderModule(), "{ foo }").toSpecification()["data"])
    }

    @Test
    fun `variable name may match unbound field argument`() {
        // This test defines a variable provider with a name that overlaps with a field argument.
        // The field argument is not bound to a variable, so this is allowed.
        assertEquals(mapOf("foo" to 30), executeQuery(unboundArgumentModule(), "{ foo }").toSpecification()["data"])
    }

    @Test
    fun `variables provider -- returns extra variables`() {
        assertThrows<IllegalStateException> {
            executeQuery(providerModule(mapOf("varx" to 2, "extra" to 3)), "{foo}")
        }
    }

    @Test
    fun `variables provider -- does not return declared variable value`() {
        assertThrows<IllegalStateException> {
            executeQuery(providerModule(emptyMap()), "{foo}")
        }
    }

    @Test
    fun `invalid variable reference`() {
        assertThrows<Exception> {
            EngineTestModule("extend type Query { foo: Int!, bar(x:Int!): Int! }") {
                field("Query" to "foo") {
                    resolver {
                        objectSelections("bar(x:\$invalid)")
                        fn { _, obj, _, _, _ -> obj.fetchAs<Int>("bar") * 5 }
                    }
                }
                field("Query" to "bar") {
                    resolver { fn { args, _, _, _, _ -> args.getAs<Int>("x") * 3 } }
                }
            }
        }
    }

    @Test
    fun `variables are coerced`() {
        assertQuery(coercionModule("varx"), "{ foo }", "{data: {foo: 25}}")
    }

    @Test
    fun `variables resolver rss without a selection reference is missing from query plan index`() {
        val variableResolverCalls = AtomicInteger()
        assertQuery(unusedProviderModule(variableResolverCalls), "{ a }", "{data: {a: 1}}")
        assertEquals(0, variableResolverCalls.get())
    }

    @Test
    fun `variables resolver throwing surfaces as error at resolver field`() {
        // Covers the catch (e: Exception) branch in FieldResolver.launchQueryPlan, which
        // propagates the exception so the resolver's subsequent await on that slot
        // re-throws the variable-resolution error at the resolver's field.
        val result = executeQuery(throwingProviderModule(), "{ foo }")
        assertEquals(mapOf("foo" to null), result.getData<Any?>())
        assertEquals(1, result.errors.size)
        val error = result.errors[0]
        assertEquals(listOf("foo"), error.path)
        assertTrue(error.message.contains("variable resolver boom"))
    }

    @Test
    fun `variable resolver required selection with aliased typename does not hang`() {
        assertQueryWithTimeout(aliasedTypenameModule(), "{ query { flag } }", "{data: {query: {flag: true}}}")
    }

    @Test
    fun `variables provider -- Kotlin Float is coerced to Float`() {
        assertQuery(scalarProviderModule("Float", 2.5f), "{ foo }", "{data: {foo: \"Double:2.5\"}}")
    }

    @ParameterizedTest
    @CsvSource("Float, Float!", "Float!, Float")
    fun `variables provider -- shared Float is coerced across object and Query nullability requirements`(
        objectType: String,
        queryType: String,
    ) {
        assertSharedProviderCoercion(objectType, queryType, 2.5f, 2.5)
    }

    @Test
    fun `variables provider -- shared list is coerced across object and Query nullability requirements`() {
        assertSharedProviderCoercion("[Float]", "[Float!]!", listOf(2.5f, 3.5f), listOf(2.5, 3.5))
    }

    @Test
    fun `variables provider -- shared nested list is coerced across object and Query nullability requirements`() {
        assertSharedProviderCoercion(
            "[[Float]!]",
            "[[Float!]!]!",
            listOf(listOf(2.5f), listOf(3.5f, 4.5f)),
            listOf(listOf(2.5), listOf(3.5, 4.5)),
        )
    }

    @Test
    fun `variables provider -- Int is coerced to Long`() {
        assertQuery(scalarProviderModule("Long", 3), "{ foo }", "{data: {foo: \"Long:3\"}}")
    }

    @Test
    fun `variables provider -- Int is coerced to Float`() {
        assertQuery(scalarProviderModule("Float", 3), "{ foo }", "{data: {foo: \"Double:3.0\"}}")
    }

    @Test
    fun `variables provider -- ISO string is coerced to Date`() {
        assertQuery(scalarProviderModule("Date", "2026-11-19"), "{ foo }", "{data: {foo: \"LocalDate:2026-11-19\"}}")
    }

    @Test
    fun `variables provider -- scalar values inside input objects and lists are coerced`() {
        val received = AtomicReference<Any?>()
        val request = mapOf("radius" to 16093.44f, "priceMin" to 50, "checkIn" to "2026-11-19")
        val result = executeQuery(scalarProviderModule("[Request!]", request, received), "{ foo }")
        assertEquals(emptyList<Any>(), result.errors)
        assertEquals(listOf(mapOf("radius" to 16093.44, "priceMin" to 50L, "checkIn" to LocalDate.of(2026, 11, 19))), received.get())
    }

    @Test
    fun `variables provider -- canonical values pass through unchanged`() {
        val date = LocalDate.of(2026, 11, 19)
        val received = AtomicReference<Any?>()
        assertQuery(scalarProviderModule("Date", date, received), "{ foo }", "{data: {foo: \"LocalDate:2026-11-19\"}}")
        assertSame(date, received.get())
    }

    @Test
    fun `variables provider -- invalid scalar value fails at the resolver field`() {
        val result = executeQuery(scalarProviderModule("Date", "not-a-date"), "{ foo }")
        assertEquals(mapOf("foo" to null), result.getData<Any?>())
        assertEquals(listOf("foo"), result.errors.single().path)
        assertTrue(result.errors.single().message.contains("not-a-date"), result.errors.single().message)
    }

    @Test
    fun `checker variables provider -- scalar values are coerced`() {
        val received = AtomicReference<Any?>()
        assertQuery(
            EngineTestModule("extend type Query { foo: String, bar(x: Float): String }") {
                field("Query" to "foo") {
                    value("ok")
                    checker {
                        objectSelections("key", "fragment _ on Query { bar(x: \$varx) }") {
                            variables("varx") { _, _ -> mapOf("varx" to 2.5f) }
                        }
                        fn { _, objectDataMap -> received.set(objectDataMap["key"]?.fetch("bar")) }
                    }
                }
                field("Query" to "bar") {
                    resolver { fn { args, _, _, _, _ -> args["x"].let { "${it?.javaClass?.simpleName}:$it" } } }
                }
            },
            "{ foo }",
            "{data: {foo: \"ok\"}}",
        )
        assertEquals("Double:2.5", received.get())
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "echo(value: {a: [{b: \$v}], c: \"lit\"}) | {a: [{b: {x: [1, 2]}}], c: \"lit\"}",
            "echoInput(input: {meta: {a: \$v}}) | {meta: {a: {x: [1, 2]}}}",
            "echoList(values: [{a: \$v}, \$v]) | [{a: {x: [1, 2]}}, {x: [1, 2]}]",
        ],
    )
    fun `variables provider -- variables nested in JSON literals are bound`(
        selection: String,
        expected: String,
    ) {
        assertQuery(jsonLiteralProviderModule(selection), "{ foo }", "{data: {foo: $expected}}")
    }

    @Test
    fun `variables provider -- a null value nested in a JSON literal stays null`() {
        assertQuery(
            jsonLiteralProviderModule("echo(value: {a: \$v, b: \"lit\"})", provided = null),
            "{ foo }",
            "{data: {foo: {a: null, b: \"lit\"}}}",
        )
    }

    @Test
    fun `checker variables provider -- variables nested in JSON literals are bound`() {
        val received = AtomicReference<Any?>()
        assertQuery(
            EngineTestModule("extend type Query { foo: String, echo(value: JSON): JSON }") {
                field("Query" to "foo") {
                    value("ok")
                    checker {
                        objectSelections("key", "fragment _ on Query { echo(value: {a: \$v}) }") {
                            variables("v") { _, _ -> mapOf("v" to 42) }
                        }
                        fn { _, objectDataMap -> received.set(objectDataMap["key"]?.fetch("echo")) }
                    }
                }
                field("Query" to "echo") {
                    resolver { fn { args, _, _, _, _ -> args["value"] } }
                }
            },
            "{ foo }",
            "{data: {foo: \"ok\"}}",
        )
        assertEquals(mapOf("a" to 42), received.get())
    }

    fun assertSharedProviderCoercion(
        objectType: String,
        queryType: String,
        providedValue: Any,
        expectedValue: Any,
    ) {
        val objectValue = AtomicReference<Any?>()
        val queryValue = AtomicReference<Any?>()
        val provider = object : VariableFromFunctionDefinitions, VariablesResolver {
            override val variableNames = setOf("v")

            override suspend fun provideVariables(
                objectData: EngineObjectData.Sync,
                arguments: Map<String, Any?>,
                context: EngineExecutionContext,
            ): Map<String, Any?> = mapOf("v" to providedValue)

            override suspend fun resolve(
                ctx: VariablesResolver.ResolveCtx,
                context: EngineExecutionContext,
            ): Map<String, Any?> = provideVariables(ctx.objectData, ctx.arguments, context)
        }
        val module = EngineTestModule(
            """
            extend type Query { item: Item echo(value: $queryType): String }
            type Item { summary: String echo(value: $objectType): String }
            """.trimIndent(),
        ) {
            field("Query" to "item") {
                resolver { fn { _, _, _, _, _ -> createEngineObjectData(schema.schema.getObjectType("Item"), emptyMap()) } }
            }
            field("Item" to "summary") {
                resolverExecutor {
                    MockFieldUnbatchedResolverExecutor(
                        resolverId = resolverId,
                        objectSelectionSet = createRSS("Item", "echo(value: \$v)", listOf(provider)),
                        querySelectionSet = createRSS("Query", "echo(value: \$v)", listOf(provider)),
                        variablesFromFunctionProvider = provider,
                        unbatchedResolveFn = { _, obj, query, _, _ -> "${obj.fetchAs<String>("echo")}|${query.fetchAs<String>("echo")}" },
                    )
                }
            }
            field("Item" to "echo") {
                resolver {
                    fn { args, _, _, _, _ ->
                        objectValue.set(args["value"])
                        "object"
                    }
                }
            }
            field("Query" to "echo") {
                resolver {
                    fn { args, _, _, _, _ ->
                        queryValue.set(args["value"])
                        "query"
                    }
                }
            }
        }

        val result = executeQuery(module, "{ item { summary } }")
        assertEquals(emptyList<Any>(), result.errors)
        assertEquals(mapOf("item" to mapOf("summary" to "object|query")), result.getData<Any?>())
        assertEquals(expectedValue, objectValue.get())
        assertEquals(expectedValue, queryValue.get())
    }

    fun scalarProviderModule(
        type: String,
        value: Any?,
        received: AtomicReference<Any?> = AtomicReference(),
    ) = EngineTestModule(
        """
        extend type Query { foo: String, bar(x: $type): String }
        input Request { radius: Float priceMin: Long checkIn: Date }
        """.trimIndent(),
    ) {
        field("Query" to "foo") {
            resolver {
                objectSelections("bar(x:\$varx)") {
                    variables("varx") { _, _ -> mapOf("varx" to value) }
                }
                fn { _, obj, _, _, _ -> obj.fetchAs<String>("bar") }
            }
        }
        field("Query" to "bar") {
            resolver {
                fn { args, _, _, _, _ ->
                    received.set(args["x"])
                    args["x"].let { "${it?.javaClass?.simpleName}:$it" }
                }
            }
        }
    }

    fun jsonLiteralProviderModule(
        selection: String,
        provided: Any? = mapOf("x" to listOf(1, 2)),
    ) = EngineTestModule(
        """
            extend type Query { foo: JSON, echo(value: JSON): JSON, echoInput(input: JsonHolder): JSON, echoList(values: [JSON]): JSON }
            input JsonHolder { meta: JSON }
        """.trimIndent(),
    ) {
        field("Query" to "foo") {
            resolver {
                objectSelections(selection) {
                    variables("v") { _, _ -> mapOf("v" to provided) }
                }
                fn { _, obj, _, _, _ -> obj.fetch(selection.substringBefore("(")) }
            }
        }
        listOf("echo", "echoInput", "echoList").forEach { name ->
            field("Query" to name) {
                resolver { fn { args, _, _, _, _ -> args.values.single() } }
            }
        }
    }

    fun constantProviderModule() =
        EngineTestModule("extend type Query { foo: Int, bar(x: Int!): Int! }") {
            field("Query" to "foo") {
                resolver {
                    objectSelections("bar(x:\$varx)") {
                        variables("varx") { _, _ -> mapOf("varx" to 3) }
                    }
                    fn { _, obj, _, _, _ -> obj.fetchAs<Int>("bar") * 2 }
                }
            }
            field("Query" to "bar") {
                resolver { fn { args, _, _, _, _ -> args.getAs<Int>("x") * 5 } }
            }
        }

    fun parentArgumentModule() =
        EngineTestModule("extend type Query { foo(y: Int!): Int!, bar(x:Int!): Int! }") {
            field("Query" to "foo") {
                resolver {
                    objectSelections("bar(x:\$varx)") {
                        variables("varx") { ctx, _ -> mapOf("varx" to ctx.arguments.getAs<Int>("y") * 2) }
                    }
                    fn { _, obj, _, _, _ -> obj.fetchAs<Int>("bar") * 5 }
                }
            }
            field("Query" to "bar") {
                resolver { fn { args, _, _, _, _ -> args.getAs<Int>("x") * 3 } }
            }
        }

    fun nullProviderModule() =
        EngineTestModule("extend type Query { foo: Int!, bar(x:Int): Int! }") {
            field("Query" to "foo") {
                resolver {
                    objectSelections("bar(x:\$varx)") {
                        variables("varx") { _, _ -> mapOf("varx" to null) }
                    }
                    fn { _, obj, _, _, _ -> obj.fetchAs<Int>("bar") * 5 }
                }
            }
            field("Query" to "bar") {
                resolver { fn { args, _, _, _, _ -> args.getAs<Int?>("x")?.let { 1 } ?: 2 } }
            }
        }

    fun unboundArgumentModule() =
        EngineTestModule("extend type Query { foo: Int!, bar(x:Int!): Int! }") {
            field("Query" to "foo") {
                resolver {
                    objectSelections("bar(x:\$x)") {
                        variables("x") { _, _ -> mapOf("x" to 2) }
                    }
                    fn { _, obj, _, _, _ -> obj.fetchAs<Int>("bar") * 5 }
                }
            }
            field("Query" to "bar") {
                resolver { fn { args, _, _, _, _ -> args.getAs<Int>("x") * 3 } }
            }
        }

    fun providerModule(values: Map<String, Any?>) =
        EngineTestModule("extend type Query { foo: Int!, bar(x:Int!): Int! }") {
            field("Query" to "foo") {
                resolver {
                    objectSelections("bar(x:\$varx)") {
                        variables("varx") { _, _ -> values }
                    }
                    fn { _, obj, _, _, _ -> obj.fetchAs<Int>("bar") * 5 }
                }
            }
            field("Query" to "bar") {
                resolver { fn { args, _, _, _, _ -> args.getAs<Int>("x") * 3 } }
            }
        }

    fun coercionModule(queryVariableName: String) =
        EngineTestModule("extend type Query { foo: Int, bar(x: [Int!]): Int! }") {
            field("Query" to "foo") {
                resolver {
                    objectSelections("bar(x:\$varx)") {
                        variables("varx") { _, _ -> mapOf("varx" to 2) }
                    }
                    querySelections("bar(x:\$$queryVariableName)") {
                        variables(queryVariableName) { _, _ -> mapOf(queryVariableName to 3) }
                    }
                    fn { _, obj, q, _, _ -> obj.fetchAs<Int>("bar") + q.fetchAs<Int>("bar") }
                }
            }
            field("Query" to "bar") {
                resolver { fn { args, _, _, _, _ -> args.getAs<List<Int>>("x").sum() * 5 } }
            }
        }

    fun unusedProviderModule(variableResolverCalls: AtomicInteger) =
        EngineTestModule("extend type Query { a: Int, b: Int }") {
            field("Query" to "a") {
                resolver {
                    objectSelections("b @include(if: false) @skip(if: \$skipB)") {
                        variables("skipB", rss = createRSS("Query", "b")) { _, _ ->
                            variableResolverCalls.incrementAndGet()
                            mapOf("skipB" to false)
                        }
                    }
                    fn { _, _, _, _, _ -> 1 }
                }
            }
        }

    fun throwingProviderModule() =
        EngineTestModule("extend type Query { foo: Int, bar(x: Int!): Int! }") {
            field("Query" to "foo") {
                resolver {
                    objectSelections("bar(x:\$varx)") {
                        variables("varx") { _, _ -> throw RuntimeException("variable resolver boom") }
                    }
                    fn { _, obj, _, _, _ -> obj.fetchAs<Int>("bar") }
                }
            }
            field("Query" to "bar") {
                resolver { fn { args, _, _, _, _ -> args.getAs<Int>("x") } }
            }
        }

    fun aliasedTypenameModule() =
        MockTenantModuleBootstrapper("extend type Query { flag:Boolean, query:Query, skipNested:Boolean }") {
            field("Query" to "query") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(schema.schema.getObjectType("Query")!!, emptyMap())
                    }
                }
            }
            fieldWithValue("Query" to "skipNested", true)
            field("Query" to "flag") {
                resolver {
                    objectSelections("query @skip(if: \$skipNested) { __typename }") {
                        variables(
                            "skipNested",
                            rss = createRSS("Query", "query { ignored: __typename, skipNested }")
                        ) { ctx, _ ->
                            val skipNested = ctx.objectData
                                .getAs<EngineObjectData.Sync>("query")
                                .getAs<Boolean>("skipNested")
                            mapOf("skipNested" to skipNested)
                        }
                    }
                    fn { _, _, _, _, _ -> true }
                }
            }
        }.toEngineTestModule()

    fun aliasedTypenameAlternativeModule() =
        MockTenantModuleBootstrapper("extend type Query { flag:Boolean, query:Query }") {
            field("Query" to "query") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(schema.schema.getObjectType("Query")!!, emptyMap())
                    }
                }
            }
            field("Query" to "flag") {
                resolver {
                    objectSelections(
                        """
                        query { ignored: __typename }
                        query @skip(if: ${'$'}skipNested) { __typename }
                        """.trimIndent()
                    ) {
                        variables("skipNested") { _, _ -> mapOf("skipNested" to true) }
                    }
                    fn { _, _, _, _, _ -> true }
                }
            }
        }.toEngineTestModule()
}
