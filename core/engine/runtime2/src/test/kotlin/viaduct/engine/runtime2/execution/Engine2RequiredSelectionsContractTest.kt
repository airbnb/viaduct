package viaduct.engine.runtime2.execution

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.FromObjectFieldVariable
import viaduct.engine.api.RequiredSelectionSet
import viaduct.engine.api.VariablesResolver
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.fetchAs
import viaduct.engine.api.mocks.getAs
import viaduct.engine.api.select.SelectionsParser
import viaduct.engine.api.spi.VariableFromFieldDefinitions
import viaduct.engine.runtime.execution.RequiredSelectionsContract
import viaduct.engine.runtime.tenantloading.InvalidVariableException
import viaduct.engine.runtime2.execution.testing.runRuntime2FeatureTest
import viaduct.graphql.test.assertJson

@ExperimentalCoroutinesApi
class Engine2RequiredSelectionsContractTest : RequiredSelectionsContract, Engine2QueryExecutionContract {
    @Engine2Disabled(
        Engine2DisabledKind.NA,
        "Passes a resolver-argument variable to a field beneath @parent; runtime2 deliberately rejects variables beneath parent selections"
    )
    override fun `parent field with resolver argument variables runs child plan`() {
        super<RequiredSelectionsContract>.`parent field with resolver argument variables runs child plan`()
    }

    @Engine2Disabled(
        Engine2DisabledKind.NA,
        "Requires a child-produced variable beneath @parent to parameterize ancestor work; runtime2 deliberately rejects that dependency direction"
    )
    override fun `parent field with child object field variables runs child plan`() {
        super<RequiredSelectionsContract>.`parent field with child object field variables runs child plan`()
    }

    @Engine2Disabled(
        Engine2DisabledKind.NA,
        "Requires a variable read through @parent to parameterize ancestor work; runtime2 deliberately rejects variables beneath parent selections"
    )
    override fun `parent field in variable resolver required selection is available to variables resolver`() {
        super<RequiredSelectionsContract>.`parent field in variable resolver required selection is available to variables resolver`()
    }

    @Engine2Disabled(
        Engine2DisabledKind.ALT,
        "Uses a callback-owned child variable to condition ancestor demand; runtime2 preserves one-shot execution by lifting the bounded ancestor demand unconditionally"
    )
    override fun `parent field selections honor conditional directives`() {
        super<RequiredSelectionsContract>.`parent field selections honor conditional directives`()
    }

    @Engine2Disabled(Engine2DisabledKind.TODO, "MechAdapt ErrorData")
    override fun `plain OER keys cause required selections to reuse client selection shape`() {
        super<RequiredSelectionsContract>.`plain OER keys cause required selections to reuse client selection shape`()
    }

    @Engine2Disabled(
        Engine2DisabledKind.ALT,
        "Uses a callback-owned Query RSS only to produce a constant gate; runtime2 uses its supported no-RSS function provider while preserving the impossible sibling dependency"
    )
    override fun `required selection with impossible sibling implementation dependency can be resolved`() {
        super<RequiredSelectionsContract>.`required selection with impossible sibling implementation dependency can be resolved`()
    }

    @Engine2Disabled(Engine2DisabledKind.NA, "Inspects old-engine ExecutionParameters and QueryPlan child plans from the execution handle")
    override fun `sibling cyclic required selections keep direct materializations during execution`() {
        super<RequiredSelectionsContract>.`sibling cyclic required selections keep direct materializations during execution`()
    }

    @Engine2Disabled(
        Engine2DisabledKind.ALT,
        "Uses a legacy callback-owned Query RSS; runtime2 expresses the provider as a declarative object-field path and coalesces client and provider demand"
    )
    override fun `variable resolver rss reads through multiple selective fields including abstract hop`() {
        super<RequiredSelectionsContract>.`variable resolver rss reads through multiple selective fields including abstract hop`()
    }

    @Engine2Disabled(
        Engine2DisabledKind.ALT,
        "Uses one shared callback-owned RSS across two resolvers; runtime2 gives each resolver its own declarative occurrence-local provider path"
    )
    override fun `two resolvers with structurally-equivalent variable-resolver RSSes both resolve correctly`() {
        super<RequiredSelectionsContract>.`two resolvers with structurally-equivalent variable-resolver RSSes both resolve correctly`()
    }

    @Engine2Disabled(
        Engine2DisabledKind.ALT,
        "Uses a callback-owned RSS for an item-local condition; runtime2 expresses the same occurrence-local dependency as a declarative object-field provider"
    )
    override fun `objectSelections conditional directives honor per-item variables`() {
        super<RequiredSelectionsContract>.`objectSelections conditional directives honor per-item variables`()
    }

    @Engine2Alternate(original = "objectSelections conditional directives honor per-item variables")
    fun `ALTERNATIVE objectSelections conditional directives reject per-item from-field variables`() {
        val err = assertThrows<IllegalArgumentException> {
            EngineTestModule(
                """
                extend type Query {
                    items: [Item!]!
                }

                type Item {
                    includeSelectedValue: Boolean!
                    selectedValue: String
                    summary: String
                }
                """.trimIndent()
            ) {
                field("Item" to "summary") {
                    resolverExecutor {
                        val objectSelections = SelectionsParser.parse(
                            "Item",
                            "includeSelectedValue selectedValue @include(if: \$includeSelectedValue)",
                        )
                        val variablesResolvers = VariablesResolver.fromSelectionSetVariables(
                            objectSelections = objectSelections,
                            querySelections = null,
                            variables = listOf(
                                FromObjectFieldVariable(
                                    "includeSelectedValue",
                                    "includeSelectedValue",
                                )
                            ),
                            forChecker = false,
                        )
                        MockFieldUnbatchedResolverExecutor(
                            objectFieldVariables = VariableFromFieldDefinitions(mapOf("includeSelectedValue" to "includeSelectedValue")),
                            objectSelectionSet = RequiredSelectionSet(
                                selections = objectSelections,
                                variablesResolvers = variablesResolvers,
                                forChecker = false,
                            ),
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, _, _, _, _ -> error("should not execute") },
                        )
                    }
                }
            }.runRuntime2FeatureTest { }
        }

        val cause = generateSequence<Throwable>(err) { it.cause }.filterIsInstance<InvalidVariableException>().first()
        assertEquals("includeSelectedValue", cause.variableName)
    }

    @Engine2Disabled(
        Engine2DisabledKind.ALT,
        "Uses a callback-owned RSS for a runtime directive; runtime2 uses its supported no-RSS function provider and coalesces the repeated fragment demand"
    )
    override fun `query rss variable resolver is planned when repeated fragment spread has runtime directive`() {
        super<RequiredSelectionsContract>.`query rss variable resolver is planned when repeated fragment spread has runtime directive`()
    }

    @Test
    fun `selective required selection and client query selection merge into one call`() {
        val detailsCount = AtomicInteger()
        val detailsSelections = ConcurrentHashMap.newKeySet<String>()

        runSelectiveRequiredSelectionWithClientSelection(detailsCount = detailsCount, detailsSelections = detailsSelections)

        assertEquals(1, detailsCount.get())
        assertEquals(setOf("a b"), detailsSelections)
    }

    @Engine2Alternate(original = "parent field selections honor conditional directives")
    fun `ALTERNATIVE parent field selections honor conditional directives`() {
        val companyNameCount = AtomicInteger()

        runQueryTest(
            EngineTestModule(
                """
            extend type Query { company: Company }
            type Company { companyName: String, users: [User] }
            type User { includeParentName: Boolean!, parent: Company @parent, parentCompanyName: String }
                """.trimIndent()
            ) {
                field("Query" to "company") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            createEngineObjectData(requireNotNull(schema.schema.getObjectType("Company")), emptyMap())
                        }
                    }
                }
                field("Company" to "companyName") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            companyNameCount.incrementAndGet()
                            "Airbnb"
                        }
                    }
                }
                field("Company" to "users") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            listOf(
                                createEngineObjectData(
                                    requireNotNull(schema.schema.getObjectType("User")),
                                    mapOf("includeParentName" to true)
                                ),
                                createEngineObjectData(
                                    requireNotNull(schema.schema.getObjectType("User")),
                                    mapOf("includeParentName" to false)
                                )
                            )
                        }
                    }
                }
                field("User" to "parentCompanyName") {
                    resolver {
                        objectSelections("includeParentName parent { companyName }")
                        fn { _, obj, _, _, _ ->
                            val parent = obj.fetchAs<EngineObjectData>("parent")
                            if (obj.fetchAs<Boolean>("includeParentName")) {
                                parent.fetchAs<String>("companyName")
                            } else {
                                "skipped"
                            }
                        }
                    }
                }
            }
        ) { runQuery ->
            runQuery("{ company { users { parentCompanyName } } }")
                .assertJson("""{"data": {"company": {"users": [{"parentCompanyName": "Airbnb"}, {"parentCompanyName": "skipped"}]}}}""")
        }

        assertEquals(1, companyNameCount.get())
    }

    @Test
    fun `non-selective required selection receives merged client and dependency selections`() {
        val detailsSelections = ConcurrentHashMap.newKeySet<String>()

        runNonSelectiveRequiredSelectionWithClientSelection(detailsSelections = detailsSelections)

        assertEquals(setOf("a b"), detailsSelections)
    }

    @Test
    fun `resolver rss variants merge into one selective call`() {
        val detailsCount = AtomicInteger()
        val detailsSelections = ConcurrentHashMap.newKeySet<String>()

        runSelectiveRequiredSelectionAcrossRssVariants(detailsCount = detailsCount, detailsSelections = detailsSelections)

        assertEquals(1, detailsCount.get())
        assertEquals(setOf("a b"), detailsSelections)
    }

    @Engine2Alternate(original = "required selection with impossible sibling implementation dependency can be resolved")
    fun `ALTERNATIVE required selection with impossible sibling implementation dependency can be resolved`() {
        // Foo.x has an object RSS rooted at Foo. The outer `... on Node` branch can match Foo,
        // but after that refinement the nested `... on Bar` branch is impossible because Foo and Bar
        // are sibling implementations of Node.
        runQueryTest(
            EngineTestModule(
                """
                extend type Query {
                  trigger: Int
                  bar1: Node
                }

                extend interface Node {
                  x: Int
                }

                type Foo implements Node {
                  id: ID!
                  x: Int
                }

                type Bar implements Node {
                  id: ID!
                  x: Int
                  y: Int
                  foo: Foo
                }
                """.trimIndent()
            ) {
                field("Query" to "trigger") {
                    resolver {
                        querySelections("bar1 {x, ... on Bar { y } }")
                        fn { _, _, query, _, _ ->
                            query.fetchAs<EngineObjectData>("bar1").fetchAs<Int>("y")
                        }
                    }
                }

                field("Query" to "bar1") {
                    valueFromContext { ctx ->
                        ctx.createNodeReference(
                            ctx.globalIDCodec.serialize("Bar", "1"),
                            schema.schema.getObjectType("Bar")!!
                        )
                    }
                }

                field("Foo" to "x") {
                    resolver {
                        objectSelections(
                            """
                            ... on Node @include(if: ${'$'}gate) {
                              ... on Bar {
                                y
                              }
                            }
                            """.trimIndent()
                        ) {
                            variables("gate") { _, _ -> mapOf("gate" to true) }
                        }
                        fn { _, _, _, _, _ -> 1 }
                    }
                }

                field("Bar" to "y") {
                    resolver {
                        objectSelections("foo { x }")
                        fn { _, obj, _, _, _ ->
                            obj.fetchAs<EngineObjectData>("foo")
                                .fetchAs<Int>("x")
                        }
                    }
                }

                field("Bar" to "foo") {
                    valueFromContext {
                        createEngineObjectData(schema.schema.getObjectType("Foo")!!, emptyMap())
                    }
                }

                type("Bar") {
                    nodeUnbatchedExecutor { _, _, _ ->
                        createEngineObjectData(objectType, emptyMap())
                    }
                }
            },
            withoutDefaultQueryNodeResolvers = true
        ) { runQuery ->
            runQuery.withTimeout("{ trigger }")
                .assertJson("{data: {trigger: 1}}")
        }
    }

    @Test
    fun `mergeable requirements resolve the shared field once`() {
        val barCount = AtomicInteger()

        runMultipleMergeableRequirements(barCount = barCount)

        assertEquals(1, barCount.get())
    }

    @Test
    fun `nested client and rss merges resolve the inner selective field in one call`() {
        val innerCount = AtomicInteger()
        val innerSelections = ConcurrentHashMap.newKeySet<String>()

        runRequiredSelectionsThroughNestedMerges(innerCount = innerCount, innerSelections = innerSelections)

        assertEquals(1, innerCount.get())
        assertEquals(setOf("a b"), innerSelections)
    }

    @Engine2Alternate(original = "variable resolver rss reads through multiple selective fields including abstract hop")
    fun `ALTERNATIVE variable resolver rss reads through multiple selective fields including abstract hop`() {
        val middleCount = AtomicInteger()
        val nodeCount = AtomicInteger()

        runQueryTest(
            EngineTestModule(
                """
            extend type Query { outer: Outer, compute(x: Int): Int!, result: Int! }
            type Outer { middle: Middle }
            type Middle { node: AbstractNode }
            interface AbstractNode { id: ID!, value: Int! }
            type ConcreteNode implements AbstractNode { id: ID!, value: Int! }
                """.trimIndent()
            ) {
                field("Query" to "outer") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            createEngineObjectData(
                                requireNotNull(schema.schema.getObjectType("Outer")),
                                emptyMap(),
                            )
                        }
                    }
                }
                field("Outer" to "middle") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = "Outer.middle",
                            unbatchedResolveFn = { _, _, _, _, _ ->
                                middleCount.incrementAndGet()
                                createEngineObjectData(
                                    requireNotNull(schema.schema.getObjectType("Middle")),
                                    emptyMap(),
                                )
                            }
                        )
                    }
                }
                field("Middle" to "node") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            isSelective = true,
                            resolverId = "Middle.node",
                            unbatchedResolveFn = { _, _, _, selections, _ ->
                                val requestedSelections = selections
                                    ?.selectionSetForType("ConcreteNode")
                                    ?.selections()
                                    ?.map { it.selectionName }
                                    ?.toSet()
                                    .orEmpty()
                                nodeCount.incrementAndGet()
                                createEngineObjectData(
                                    requireNotNull(schema.schema.getObjectType("ConcreteNode")),
                                    buildMap {
                                        if ("id" in requestedSelections) put("id", "n1")
                                        if ("value" in requestedSelections) put("value", 7)
                                    },
                                )
                            }
                        )
                    }
                }
                field("Query" to "compute") {
                    resolver {
                        fn { args, _, _, _, _ -> args.getAs<Int>("x") + 1 }
                    }
                }
                field("Query" to "result") {
                    resolverExecutor {
                        val objectSelections = SelectionsParser.parse(
                            "Query",
                            """
                        compute(x: ${'$'}value)
                        outer { middle { node { value } } }
                            """.trimIndent(),
                        )
                        val variablesResolvers = VariablesResolver.fromSelectionSetVariables(
                            objectSelections = objectSelections,
                            querySelections = null,
                            variables = listOf(
                                FromObjectFieldVariable("value", "outer.middle.node.value"),
                            ),
                            forChecker = false,
                        )
                        MockFieldUnbatchedResolverExecutor(
                            objectFieldVariables = VariableFromFieldDefinitions(mapOf("value" to "outer.middle.node.value")),
                            objectSelectionSet = RequiredSelectionSet(
                                selections = objectSelections,
                                variablesResolvers = variablesResolvers,
                                forChecker = false,
                            ),
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, obj, _, _, _ -> obj.fetchAs<Int>("compute") },
                        )
                    }
                }
            }
        ) { runQuery ->
            runQuery(
                """
                query {
                  outer {
                    middle {
                        node {
                        ... on ConcreteNode {
                          id
                        }
                      }
                    }
                  }
                  result
                }
                """.trimIndent()
            ).assertJson(
                """
                {"data": {
                  "outer": {"middle": {"node": {"id": "n1"}}},
                  "result": 8
                }}
                """.trimIndent()
            )
        }

        assertEquals(1, middleCount.get())
        assertEquals(1, nodeCount.get())
    }

    @Engine2Alternate(original = "two resolvers with structurally-equivalent variable-resolver RSSes both resolve correctly")
    fun `ALTERNATIVE two resolvers with structurally-equivalent variable-resolver RSSes both resolve correctly`() {
        runQueryTest(
            EngineTestModule(
                "extend type Query { foo1: Int, foo2: Int, y(a:Int): Int, z: Int }"
            ) {
                fun declarativeObjectSelections(): RequiredSelectionSet {
                    val selections = SelectionsParser.parse("Query", "y(a:\$vara), z")
                    val variablesResolvers = VariablesResolver.fromSelectionSetVariables(
                        objectSelections = selections,
                        querySelections = null,
                        variables = listOf(FromObjectFieldVariable("vara", "z")),
                        forChecker = false,
                    )
                    return RequiredSelectionSet(
                        selections = selections,
                        variablesResolvers = variablesResolvers,
                        forChecker = false,
                    )
                }

                fieldWithValue("Query" to "z", 7)
                field("Query" to "y") {
                    resolver {
                        fn { args, _, _, _, _ -> args.getAs<Int>("a") }
                    }
                }
                field("Query" to "foo1") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            objectSelectionSet = declarativeObjectSelections(),
                            objectFieldVariables = VariableFromFieldDefinitions(mapOf("vara" to "z")),
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, obj, _, _, _ -> obj.fetchAs<Int>("y") },
                        )
                    }
                }
                field("Query" to "foo2") {
                    resolverExecutor {
                        MockFieldUnbatchedResolverExecutor(
                            objectSelectionSet = declarativeObjectSelections(),
                            objectFieldVariables = VariableFromFieldDefinitions(mapOf("vara" to "z")),
                            resolverId = resolverId,
                            unbatchedResolveFn = { _, obj, _, _, _ -> obj.fetchAs<Int>("y") },
                        )
                    }
                }
            }
        ) { runQuery ->
            runQuery("{ foo1 foo2 }")
                .assertJson("""{"data": {"foo1": 7, "foo2": 7}}""")
        }
    }

    @Engine2Alternate(original = "query rss variable resolver is planned when repeated fragment spread has runtime directive")
    fun `ALTERNATIVE query rss variable resolver is planned when repeated fragment spread has runtime directive`() {
        runQueryTest(
            EngineTestModule(
                "extend type Query { a: Int, b: Int }"
            ) {
                field("Query" to "a") {
                    resolver {
                        querySelections(
                            """
                            fragment Main on Query {
                              ...Fragment_B @skip(if: ${"$"}skipB)
                              ...Fragment_B
                            }

                            fragment Fragment_B on Query {
                              b
                            }
                            """.trimIndent()
                        ) {
                            variables("skipB") { _, _ ->
                                mapOf("skipB" to false)
                            }
                        }
                        fn { _, _, _, _, _ -> 1 }
                    }
                }
            }
        ) { runQuery ->
            runQuery("{ a }").assertJson("{data: {a: 1}}")
        }
    }
}
