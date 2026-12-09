package viaduct.engine.runtime.execution

import graphql.language.Argument as GJArgument
import graphql.language.StringValue as GJStringValue
import java.time.Duration
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.mocks.fetchAs
import viaduct.engine.api.mocks.getAs
import viaduct.graphql.test.assertJson
import viaduct.service.api.spi.FlagManager

/**
 * Test harness for subquery execution via ExecutionHandle.
 *
 * This test suite validates the ctx.query() and ctx.mutation() APIs that enable
 * resolvers to execute subqueries against the same GraphQL schema without rebuilding
 * GraphQL-Java state.
 *
 * ## Architecture
 *
 * The subquery execution flow uses ExecutionHandle to maintain execution context:
 * 1. Resolver calls ctx.query(selections)
 * 2. ExecutionHandle provides access to ExecutionParameters (opaque to tenant code)
 * 3. Engine builds QueryPlan from EngineSelectionSet
 * 4. Engine resolves fields with proper access checks and variable scoping
 * 5. Returns EngineObjectData with resolved fields
 *
 * ## Test Coverage
 *
 * - Basic ctx.query() from nested resolvers
 * - Basic ctx.mutation() from nested resolvers
 * - Variable scoping in subqueries
 * - Error handling and propagation
 * - Access check execution during subqueries
 */
interface SubqueryExecutionContract : QueryExecutionContract {
    val flagManager: FlagManager

    fun EngineTestModule.runSubqueryTest(
        withoutDefaultQueryNodeResolvers: Boolean = false,
        block: QueryRunner.() -> Unit,
    ) {
        runContractTest(
            withoutDefaultQueryNodeResolvers = withoutDefaultQueryNodeResolvers,
            engineConfig = EngineConfiguration.featureTestDefault.copy(flagManager = flagManager),
            block = block,
        )
    }

    @Test
    fun `ctx query executes subquery against Query root`() {
        EngineTestModule(
            """
            extend type Query {
                rootValue: Int
                container: Container
            }

            type Container {
                derivedFromQuery: Int
            }
            """.trimIndent()
        ) {
            fieldWithValue("Query" to "rootValue", 42)

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "derivedFromQuery") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        // Create EngineSelectionSet to fetch from Query root
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "rootValue", emptyMap())

                        // Execute subquery via ctx.query()
                        val queryResult = ctx.query(
                            selectionSet = rss
                        )

                        // Access resolved field and derive value
                        val rootValue = queryResult.fetchAs<Int>("rootValue")
                        rootValue * 2
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ container { derivedFromQuery } }")
                .assertJson("""{"data": {"container": {"derivedFromQuery": 84}}}""")
        }
    }

    @Test
    fun `ctx query accepts resolver selection set`() {
        EngineTestModule(
            """
            extend type Query {
                foo: Foo
            }

            type Foo implements Node {
                id: ID!
                value: Int
            }
            """.trimIndent()
        ) {
            field("Query" to "node") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        ctx.createNodeReference("foo-1", schema.schema.getObjectType("Foo"))
                    }
                }
            }

            field("Query" to "foo") {
                resolver {
                    fn { _, _, _, selections, ctx ->
                        val nodeSelections = selections!!.toNodelikeSelectionSet(
                            "node",
                            listOf(GJArgument("id", GJStringValue("foo-1")))
                        )
                        ctx.query(nodeSelections).fetchAs<EngineObjectData>("node")
                    }
                }
            }

            type("Foo") {
                nodeUnbatchedExecutor(selective = true) { id, _, _ ->
                    createEngineObjectData(
                        objectType,
                        mapOf(
                            "id" to id,
                            "value" to 42
                        )
                    )
                }
            }
        }.runSubqueryTest(withoutDefaultQueryNodeResolvers = true) {
            runQuery("{ foo { id value } }")
                .assertJson("""{"data": {"foo": {"id": "foo-1", "value": 42}}}""")
        }
    }

    @Test
    fun `ctx query accesses multiple Query fields`() {
        EngineTestModule(
            """
            extend type Query {
                firstName: String
                lastName: String
                user: User
            }

            type User {
                fullName: String
            }
            """.trimIndent()
        ) {
            fieldWithValue("Query" to "firstName", "Alice")
            fieldWithValue("Query" to "lastName", "Smith")

            field("Query" to "user") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("User"),
                            mapOf()
                        )
                    }
                }
            }

            field("User" to "fullName") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        // Fetch multiple fields from Query root in one subquery
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "firstName lastName", emptyMap())

                        val queryResult = ctx.query(
                            selectionSet = rss
                        )

                        val first = queryResult.fetchAs<String>("firstName")
                        val last = queryResult.fetchAs<String>("lastName")
                        "$first $last"
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ user { fullName } }")
                .assertJson("""{"data": {"user": {"fullName": "Alice Smith"}}}""")
        }
    }

    @Test
    fun `ctx query with field arguments`() {
        EngineTestModule(
            """
            extend type Query {
                multiply(n: Int!): Int
                calculator: Calculator
            }

            type Calculator {
                double(input: Int!): Int
            }
            """.trimIndent()
        ) {
            field("Query" to "multiply") {
                resolver {
                    fn { args, _, _, _, _ ->
                        args.getAs<Int>("n") * 2
                    }
                }
            }

            field("Query" to "calculator") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Calculator"),
                            mapOf()
                        )
                    }
                }
            }

            field("Calculator" to "double") {
                resolver {
                    fn { args, _, _, _, ctx ->
                        val input = args.getAs<Int>("input")

                        // Execute subquery with field arguments
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "multiply(n: $input)", emptyMap())

                        val queryResult = ctx.query(
                            selectionSet = rss
                        )

                        queryResult.fetchAs<Int>("multiply")
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ calculator { double(input: 21) } }")
                .assertJson("""{"data": {"calculator": {"double": 42}}}""")
        }
    }

    @Test
    fun `ctx query with GraphQL variables`() {
        EngineTestModule(
            """
            extend type Query {
                multiply(n: Int!): Int
                calculator: Calculator
            }

            type Calculator {
                double(input: Int!): Int
            }
            """.trimIndent()
        ) {
            field("Query" to "multiply") {
                resolver {
                    fn { args, _, _, _, _ ->
                        args.getAs<Int>("n") * 2
                    }
                }
            }

            field("Query" to "calculator") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Calculator"),
                            mapOf()
                        )
                    }
                }
            }

            field("Calculator" to "double") {
                resolver {
                    fn { args, _, _, _, ctx ->
                        val input = args.getAs<Int>("input")

                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "multiply(n: \$myVar)", mapOf("myVar" to input))

                        val queryResult = ctx.query(
                            selectionSet = rss
                        )

                        queryResult.fetchAs<Int>("multiply")
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ calculator { double(input: 21) } }")
                .assertJson("""{"data": {"calculator": {"double": 42}}}""")
        }
    }

    @Test
    fun `ctx mutation with GraphQL variables`() {
        EngineTestModule(
            """
            extend type Query {
                container: Container
            }

            extend type Mutation {
                addToCounter(amount: Int!): Int
            }

            type Container {
                addAmount(value: Int!): Int
            }
            """.trimIndent()
        ) {
            var counter = 0

            field("Mutation" to "addToCounter") {
                resolver {
                    fn { args, _, _, _, _ ->
                        val amount = args.getAs<Int>("amount")
                        counter += amount
                        counter
                    }
                }
            }

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "addAmount") {
                resolver {
                    fn { args, _, _, _, ctx ->
                        val value = args.getAs<Int>("value")

                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Mutation", "addToCounter(amount: \$amt)", mapOf("amt" to value))

                        val mutationResult = ctx.mutation(
                            selectionSet = rss
                        )

                        mutationResult.fetchAs<Int>("addToCounter")
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ container { addAmount(value: 10) } }")
                .assertJson("""{"data": {"container": {"addAmount": 10}}}""")

            runQuery("{ container { addAmount(value: 5) } }")
                .assertJson("""{"data": {"container": {"addAmount": 15}}}""")
        }
    }

    @Test
    fun `ctx mutation executes subquery against Mutation root`() {
        EngineTestModule(
            """
            extend type Query {
                container: Container
            }

            extend type Mutation {
                incrementCounter: Int
            }

            type Container {
                triggerMutation: Int
            }
            """.trimIndent()
        ) {
            var counter = 0

            field("Mutation" to "incrementCounter") {
                resolver {
                    fn { _, _, _, _, _ ->
                        ++counter
                    }
                }
            }

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "triggerMutation") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        // Execute mutation subquery via ctx.mutation()
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Mutation", "incrementCounter", emptyMap())

                        val mutationResult = ctx.mutation(
                            selectionSet = rss
                        )

                        mutationResult.fetchAs<Int>("incrementCounter")
                    }
                }
            }
        }.runSubqueryTest {
            // First query: counter should be 1
            runQuery("{ container { triggerMutation } }")
                .assertJson("""{"data": {"container": {"triggerMutation": 1}}}""")

            // Second query: counter should be 2
            runQuery("{ container { triggerMutation } }")
                .assertJson("""{"data": {"container": {"triggerMutation": 2}}}""")
        }
    }

    @Test
    fun `query resolver can execute mutation subquery at engine level`() {
        // This tests an edge case: a Query field resolver calling ctx.mutation().
        // While the generated tenant API prevents this (ctx.mutation() is only
        // available in mutation resolvers), the engine itself supports this.
        // This behavior is not recommended but is documented in subquery-execution.md.

        EngineTestModule(
            """
            extend type Query {
                queryFieldThatMutates: Int
            }

            extend type Mutation {
                incrementCounter: Int
            }
            """.trimIndent()
        ) {
            var counter = 0

            field("Mutation" to "incrementCounter") {
                resolver {
                    fn { _, _, _, _, _ ->
                        ++counter
                    }
                }
            }

            field("Query" to "queryFieldThatMutates") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        // Execute mutation subquery from a query resolver
                        // This is not recommended but the engine supports it
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Mutation", "incrementCounter", emptyMap())

                        val mutationResult = ctx.mutation(
                            selectionSet = rss
                        )

                        mutationResult.fetchAs<Int>("incrementCounter")
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ queryFieldThatMutates }")
                .assertJson("""{"data": {"queryFieldThatMutates": 1}}""")

            // Verify mutation was actually executed
            runQuery("{ queryFieldThatMutates }")
                .assertJson("""{"data": {"queryFieldThatMutates": 2}}""")
        }
    }

    @Test
    fun `querySelections provides alternative to ctx query for simple cases`() {
        // This test documents that querySelections() is the existing pattern for
        // accessing Query root fields. ctx.query() is an alternative that provides
        // more explicit control and works with ExecutionHandle.

        EngineTestModule(
            """
            extend type Query {
                rootValue: Int
                container: Container
            }

            type Container {
                viaQuerySelections: Int
                viaCtxQuery: Int
            }
            """.trimIndent()
        ) {
            fieldWithValue("Query" to "rootValue", 100)

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            // Pattern 1: Using querySelections (existing approach)
            field("Container" to "viaQuerySelections") {
                resolver {
                    querySelections("rootValue")
                    fn { _, _, qry, _, _ ->
                        qry.fetchAs<Int>("rootValue")
                    }
                }
            }

            // Pattern 2: Using ctx.query() (new approach via ExecutionHandle)
            field("Container" to "viaCtxQuery") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "rootValue", emptyMap())

                        val result = ctx.query(
                            selectionSet = rss
                        )

                        result.fetchAs<Int>("rootValue")
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ container { viaQuerySelections viaCtxQuery } }")
                .assertJson("""{"data": {"container": {"viaQuerySelections": 100, "viaCtxQuery": 100}}}""")
        }
    }

    @Test
    fun `nested subquery execution`() {
        // Test that subqueries can themselves trigger additional subqueries
        EngineTestModule(
            """
            extend type Query {
                level1: Level1
                baseValue: Int
            }

            type Level1 {
                level2: Level2
            }

            type Level2 {
                derivedValue: Int
            }
            """.trimIndent()
        ) {
            fieldWithValue("Query" to "baseValue", 10)

            field("Query" to "level1") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Level1"),
                            mapOf()
                        )
                    }
                }
            }

            field("Level1" to "level2") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Level2"),
                            mapOf()
                        )
                    }
                }
            }

            field("Level2" to "derivedValue") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        // Nested resolver executing subquery
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "baseValue", emptyMap())

                        val result = ctx.query(
                            selectionSet = rss
                        )

                        result.fetchAs<Int>("baseValue") * 3
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ level1 { level2 { derivedValue } } }")
                .assertJson("""{"data": {"level1": {"level2": {"derivedValue": 30}}}}""")
        }
    }

    @Test
    fun `nested subqueries with different variables are isolated`() {
        EngineTestModule(
            """
            extend type Query {
                multiply(n: Int!): Int
                container: Container
            }

            type Container {
                first: Int
                second: Int
            }
            """.trimIndent()
        ) {
            field("Query" to "multiply") {
                resolver {
                    fn { args, _, _, _, _ ->
                        args.getAs<Int>("n") * 2
                    }
                }
            }

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "first") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "multiply(n: \$myVar)", mapOf("myVar" to 10))

                        val result = ctx.query(
                            selectionSet = rss
                        )

                        result.fetchAs<Int>("multiply")
                    }
                }
            }

            field("Container" to "second") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "multiply(n: \$myVar)", mapOf("myVar" to 25))

                        val result = ctx.query(
                            selectionSet = rss
                        )

                        result.fetchAs<Int>("multiply")
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ container { first second } }")
                .assertJson("""{"data": {"container": {"first": 20, "second": 50}}}""")
        }
    }

    @Test
    fun `subquery variables do not leak to parent query`() {
        EngineTestModule(
            """
            extend type Query {
                valueFromVar(v: Int!): Int
                container: Container
            }

            type Container {
                useSubqueryVar: Int
            }
            """.trimIndent()
        ) {
            field("Query" to "valueFromVar") {
                resolver {
                    fn { args, _, _, _, _ ->
                        args.getAs<Int>("v")
                    }
                }
            }

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "useSubqueryVar") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "valueFromVar(v: \$subVar)", mapOf("subVar" to 42))

                        val result = ctx.query(
                            selectionSet = rss
                        )

                        result.fetchAs<Int>("valueFromVar")
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ container { useSubqueryVar } }")
                .assertJson("""{"data": {"container": {"useSubqueryVar": 42}}}""")
        }
    }

    @Test
    fun `ctx query with fragment spreads and variables`() {
        EngineTestModule(
            """
            extend type Query {
                user(id: ID!): User
                aggregator: Aggregator
            }

            type User {
                id: ID!
                name: String
                email: String
                age: Int
            }

            type Aggregator {
                fetchUserDetails(userId: ID!): UserSummary
            }

            type UserSummary {
                userId: ID!
                displayName: String
                contactEmail: String
                userAge: Int
            }
            """.trimIndent()
        ) {
            field("Query" to "user") {
                resolver {
                    fn { args, _, _, _, _ ->
                        val id = args.getAs<String>("id")
                        createEngineObjectData(
                            schema.schema.getObjectType("User"),
                            mapOf(
                                "id" to id,
                                "name" to "User$id",
                                "email" to "user$id@example.com",
                                "age" to (20 + id.toInt())
                            )
                        )
                    }
                }
            }

            field("Query" to "aggregator") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Aggregator"),
                            mapOf()
                        )
                    }
                }
            }

            field("Aggregator" to "fetchUserDetails") {
                resolver {
                    fn { args, _, _, _, ctx ->
                        val userId = args.getAs<String>("userId")

                        // Use fragment spreads with variables in subquery selection
                        // Fragment spreads are inlined by toSelectionSet()
                        val rss = ctx.engineSelectionSetFactory.engineSelectionSet(
                            "Query",
                            """
                            fragment UserBasicInfo on User { id name }
                            fragment UserContactInfo on User { email }
                            fragment UserDemographics on User { age }
                            fragment Main on Query {
                                user(id: ${'$'}uid) {
                                    ...UserBasicInfo
                                    ...UserContactInfo
                                    ...UserDemographics
                                }
                            }
                            """,
                            mapOf("uid" to userId)
                        )

                        val queryResult = ctx.query(
                            selectionSet = rss
                        )

                        // Fetch the nested EngineObjectData and extract fields
                        val user = queryResult.fetchAs<EngineObjectData>("user")
                        createEngineObjectData(
                            schema.schema.getObjectType("UserSummary"),
                            mapOf(
                                "userId" to user.fetch("id"),
                                "displayName" to user.fetch("name"),
                                "contactEmail" to user.fetch("email"),
                                "userAge" to user.fetch("age")
                            )
                        )
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ aggregator { fetchUserDetails(userId: \"5\") { userId displayName contactEmail userAge } } }")
                .assertJson(
                    """
                    {
                        "data": {
                            "aggregator": {
                                "fetchUserDetails": {
                                    "userId": "5",
                                    "displayName": "User5",
                                    "contactEmail": "user5@example.com",
                                    "userAge": 25
                                }
                            }
                        }
                    }
                    """
                )
        }
    }

    @Test
    fun `ctx mutation returns error when schema has no mutation type`() {
        EngineTestModule(
            """
            extend type Query {
                container: Container
            }

            extend type Mutation {
                dummyMutation: Int
            }

            type Container {
                tryMutation: Int
            }
            """.trimIndent()
        ) {
            fieldWithValue("Mutation" to "dummyMutation", 0)

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "tryMutation") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Mutation", "nonExistentMutation", emptyMap())

                        ctx.mutation(
                            selectionSet = rss
                        )

                        0
                    }
                }
            }
        }.runSubqueryTest {
            val result = runQuery("{ container { tryMutation } }")

            assertEquals(1, result.errors.size)
            val error = result.errors.first()
            assertTrue(
                error.message.contains("Failed to build QueryPlan") ||
                    error.message.contains("nonExistentMutation"),
                "Expected error about QueryPlan build failure or missing field, got: ${error.message}"
            )
        }
    }

    @Test
    fun `ctx query returns error with fieldResolutionFailed when resolver throws`() {
        EngineTestModule(
            """
            extend type Query {
                failingField: String
                container: Container
            }

            type Container {
                callFailingField: String
            }
            """.trimIndent()
        ) {
            field("Query" to "failingField") {
                resolver {
                    fn { _, _, _, _, _ ->
                        throw RuntimeException("Resolver intentionally failed")
                    }
                }
            }

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "callFailingField") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "failingField", emptyMap())

                        val result = ctx.query(
                            selectionSet = rss
                        )

                        result.fetchAs<String>("failingField")
                    }
                }
            }
        }.runSubqueryTest {
            val result = runQuery("{ container { callFailingField } }")

            assertEquals(1, result.errors.size)
            val error = result.errors.first()
            assertTrue(
                error.message.contains("Failed to resolve fields during subquery execution") ||
                    error.message.contains("Resolver intentionally failed"),
                "Expected error about field resolution failure, got: ${error.message}"
            )
        }
    }

    @Test
    fun `ctx query preserves selective resolver materialization in returned EngineObjectData`() {
        EngineTestModule(
            """
            extend type Query {
                details: Details
                container: Container
            }

            type Details {
                a: Int
                b: Int
            }

            type Container {
                selectiveValue: Int
            }
            """.trimIndent()
        ) {
            field("Query" to "details") {
                resolverExecutor {
                    MockFieldUnbatchedResolverExecutor(
                        isSelective = true,
                        resolverId = resolverId,
                        unbatchedResolveFn = { _, _, _, selections, _ ->
                            val requestedSelections = selections
                                ?.selections()
                                ?.map { it.selectionName }
                                ?.toSet()
                                .orEmpty()
                            createEngineObjectData(
                                schema.schema.getObjectType("Details"),
                                buildMap {
                                    if ("a" in requestedSelections) put("a", 1)
                                    if ("b" in requestedSelections) put("b", 2)
                                }
                            )
                        }
                    )
                }
            }

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "selectiveValue") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "details { a }", emptyMap())

                        val queryResult = ctx.query(selectionSet = rss)

                        withTimeout(1_000) {
                            queryResult
                                .fetchAs<EngineObjectData>("details")
                                .fetchAs<Int>("a")
                        }
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ container { selectiveValue } }")
                .assertJson("""{"data": {"container": {"selectiveValue": 1}}}""")
        }
    }

    @Test
    fun `ctx query preserves selective resolver materialization for merged root selections in returned EngineObjectData`() {
        EngineTestModule(
            """
            extend type Query {
                details: Details
                container: Container
            }

            type Details {
                a: Int
                b: Int
            }

            type Container {
                selectiveValue: Int
            }
            """.trimIndent()
        ) {
            field("Query" to "details") {
                resolverExecutor {
                    MockFieldUnbatchedResolverExecutor(
                        isSelective = true,
                        resolverId = resolverId,
                        unbatchedResolveFn = { _, _, _, selections, _ ->
                            val requestedSelections = selections
                                ?.selections()
                                ?.map { it.selectionName }
                                ?.toSet()
                                .orEmpty()
                            createEngineObjectData(
                                schema.schema.getObjectType("Details"),
                                buildMap {
                                    if ("a" in requestedSelections) put("a", 1)
                                    if ("b" in requestedSelections) put("b", 2)
                                }
                            )
                        }
                    )
                }
            }

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "selectiveValue") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory.engineSelectionSet(
                            "Query",
                            "details { a } details { b }",
                            emptyMap()
                        )

                        val queryResult = ctx.query(selectionSet = rss)

                        withTimeout(1_000) {
                            val details = queryResult.fetchAs<EngineObjectData>("details")
                            details.fetchAs<Int>("a") + details.fetchAs<Int>("b")
                        }
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ container { selectiveValue } }")
                .assertJson("""{"data": {"container": {"selectiveValue": 3}}}""")
        }
    }

    @Test
    fun `ctx query fails when selection type does not match Query root`() {
        EngineTestModule(
            """
            extend type Query {
                container: Container
            }

            type Container {
                tryMismatchedSelection: Int
            }

            type User {
                id: ID
                name: String
            }
            """.trimIndent()
        ) {
            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "tryMismatchedSelection") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        // Create a EngineSelectionSet for User type, but try to execute as Query
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("User", "id name", emptyMap())

                        ctx.query(
                            selectionSet = rss
                        )

                        0
                    }
                }
            }
        }.runSubqueryTest {
            val result = runQuery("{ container { tryMismatchedSelection } }")

            assertEquals(1, result.errors.size)
            assertTrue(
                result.errors.first().message.contains("Cannot execute selections with type User on schema root type Query")
            )
        }
    }

    @Test
    fun `ctx mutation executes fields serially`() {
        val events = Collections.synchronizedList(mutableListOf<String>())

        EngineTestModule(
            """
            extend type Query {
                container: Container
            }

            extend type Mutation {
                field1: Int
                field2: Int
            }

            type Container {
                triggerMutations: MutationResult
            }

            type MutationResult {
                result1: Int
                result2: Int
            }
            """.trimIndent()
        ) {
            field("Mutation" to "field1") {
                resolver {
                    fn { _, _, _, _, _ ->
                        events.add("field1:start")
                        events.add("field1:end")
                        1
                    }
                }
            }

            field("Mutation" to "field2") {
                resolver {
                    fn { _, _, _, _, _ ->
                        events.add("field2:start")
                        events.add("field2:end")
                        2
                    }
                }
            }

            field("Query" to "container") {
                resolver {
                    fn { _, _, _, _, _ ->
                        createEngineObjectData(
                            schema.schema.getObjectType("Container"),
                            mapOf()
                        )
                    }
                }
            }

            field("Container" to "triggerMutations") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Mutation", "field1 field2", emptyMap())

                        val mutationResult = ctx.mutation(
                            selectionSet = rss
                        )

                        val result1 = mutationResult.fetchAs<Int>("field1")
                        val result2 = mutationResult.fetchAs<Int>("field2")

                        createEngineObjectData(
                            schema.schema.getObjectType("MutationResult"),
                            mapOf("result1" to result1, "result2" to result2)
                        )
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ container { triggerMutations { result1 result2 } } }")
                .assertJson("""{"data": {"container": {"triggerMutations": {"result1": 1, "result2": 2}}}}""")

            assertEquals(
                listOf("field1:start", "field1:end", "field2:start", "field2:end"),
                events,
                "Mutation fields should execute serially: field1 must complete before field2 starts"
            )
        }
    }

    @Test
    fun `ctx query from mutation resolver does not serialize namespaced query fields`() {
        val q1Started = CompletableDeferred<Unit>()
        val q2Started = CompletableDeferred<Unit>()
        val q1CanFinish = CompletableDeferred<Unit>()
        val parallelObservations = Collections.synchronizedList(mutableListOf<String>())

        EngineTestModule(
            """
            extend type Query {
                namespace: QueryNamespace
            }

            extend type Mutation {
                triggerQuery: String
            }

            type QueryNamespace @namespaceType {
                q1: Int
                q2: Int
            }
            """.trimIndent()
        ) {
            field("QueryNamespace" to "q1") {
                resolver {
                    fn { _, _, _, _, _ ->
                        q1Started.complete(Unit)
                        q1CanFinish.await()
                        1
                    }
                }
            }

            field("QueryNamespace" to "q2") {
                resolver {
                    fn { _, _, _, _, _ ->
                        if (!q1CanFinish.isCompleted) {
                            parallelObservations.add("q2 started before q1 completed")
                        }
                        q2Started.complete(Unit)
                        2
                    }
                }
            }

            field("Mutation" to "triggerQuery") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "namespace { q1 q2 }", emptyMap())

                        val queryResult = scopedAsync {
                            ctx.query(selectionSet = rss)
                        }

                        withTimeout(1000) { q1Started.await() }
                        withTimeout(1000) { q2Started.await() }
                        q1CanFinish.complete(Unit)

                        val namespace = queryResult.await().fetchAs<EngineObjectData>("namespace")
                        "${namespace.fetchAs<Int>("q1")}:${namespace.fetchAs<Int>("q2")}"
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("mutation { triggerQuery }")
                .assertJson("""{"data": {"triggerQuery": "1:2"}}""")

            assertEquals(
                listOf("q2 started before q1 completed"),
                parallelObservations,
                "Query namespace fields should stay parallel when selected by ctx.query from a mutation resolver"
            )
        }
    }

    @Test
    fun `regression -- ctx query hangs when a resolver reads an aliased object selection`() {
        EngineTestModule(
            """
            extend type Query {
                run: Int
                read: Int
                value: Int
            }
            """.trimIndent()
        ) {
            fieldWithValue("Query" to "value", 1)
            field("Query" to "read") {
                resolver {
                    objectSelections("aliasedValue: value")
                    fn { _, obj, _, _, _ ->
                        obj.fetchAs<Int>("aliasedValue")
                    }
                }
            }
            field("Query" to "run") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        ctx
                            .query(ctx.engineSelectionSetFactory.engineSelectionSet("Query", "read", emptyMap()))
                            .fetchAs<Int>("read")
                    }
                }
            }
        }.runSubqueryTest {
            withTimeout("{ run }").assertJson("{data: {run: 1}}")
        }
    }

    @Test
    fun `regression -- ctx query hangs when a resolver reads an object selection with arguments`() {
        EngineTestModule(
            """
            extend type Query {
                run: Int
                read: Int
                value(n: Int!): Int
            }
            """.trimIndent()
        ) {
            field("Query" to "value") {
                resolver {
                    fn { args, _, _, _, _ ->
                        args.getAs<Int>("n")
                    }
                }
            }

            field("Query" to "read") {
                resolver {
                    objectSelections("value(n: 1)")
                    fn { _, obj, _, _, _ ->
                        obj.fetchAs<Int>("value")
                    }
                }
            }

            field("Query" to "run") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        ctx
                            .query(ctx.engineSelectionSetFactory.engineSelectionSet("Query", "read", emptyMap()))
                            .fetchAs<Int>("read")
                    }
                }
            }
        }.runSubqueryTest {
            withTimeout("{ run }").assertJson("{data: {run: 1}}")
        }
    }

    @Test
    fun `regression -- ctx query hangs when a resolver reads a plain object selection`() {
        EngineTestModule(
            """
            extend type Query {
                run: Int
                read: Int
                value: Int
            }
            """.trimIndent()
        ) {
            fieldWithValue("Query" to "value", 1)
            field("Query" to "read") {
                resolver {
                    objectSelections("value")
                    fn { _, obj, _, _, _ ->
                        obj.fetchAs<Int>("value")
                    }
                }
            }
            field("Query" to "run") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        ctx
                            .query(ctx.engineSelectionSetFactory.engineSelectionSet("Query", "read", emptyMap()))
                            .fetchAs<Int>("read")
                    }
                }
            }
        }.runSubqueryTest {
            withTimeout("{ run }").assertJson("{data: {run: 1}}")
        }
    }

    @Test
    fun `ctx query into selective field with nested composite does not hang`() {
        EngineTestModule(
            """
            extend type Query {
                foo: Foo
                entry: Int
            }

            type Foo { bar: Bar }

            type Bar { baz: Int }
            """.trimIndent()
        ) {
            field("Query" to "foo") {
                resolverExecutor {
                    MockFieldUnbatchedResolverExecutor(
                        isSelective = true,
                        resolverId = resolverId,
                        unbatchedResolveFn = { _, _, _, _, _ ->
                            createEngineObjectData(
                                schema.schema.getObjectType("Foo"),
                                mapOf("bar" to mapOf("baz" to 7))
                            )
                        }
                    )
                }
            }

            field("Query" to "entry") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val rss = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", "foo { bar { baz } }", emptyMap())
                        val queryResult = ctx.query(selectionSet = rss)
                        withTimeout(1_000) {
                            queryResult
                                .fetchAs<EngineObjectData>("foo")
                                .fetchAs<EngineObjectData>("bar")
                                .fetchAs<Int>("baz")
                        }
                    }
                }
            }
        }.runSubqueryTest {
            runQuery("{ entry }")
                .assertJson("""{"data": {"entry": 7}}""")
        }
    }

    @Test
    fun `parallel ctx mutations with disjoint query selections on same node complete`() {
        val queryResolversStarted = AtomicInteger()
        val bothQueryResolversStarted = CompletableDeferred<Unit>()

        EngineTestModule(
            """
            extend type Mutation {
                runBoth: String
                readFoo(kind: String!): String
            }

            type Foo implements Node {
                id: ID!
                a: String
                b: String
            }
            """.trimIndent()
        ) {
            field("Query" to "node") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        ctx.createNodeReference("foo-1", schema.schema.getObjectType("Foo"))
                    }
                }
            }

            type("Foo") {
                nodeUnbatchedExecutor(selective = true) { id, selections, _ ->
                    delay(100)
                    val values = mutableMapOf<String, Any?>("id" to id)
                    if (selections?.containsSelection("Foo", "a") == true) {
                        values["a"] = "a"
                    }
                    if (selections?.containsSelection("Foo", "b") == true) {
                        values["b"] = "b"
                    }
                    createEngineObjectData(
                        objectType,
                        values
                    )
                }
            }

            field("Mutation" to "readFoo") {
                resolver {
                    fn { args, _, _, _, ctx ->
                        if (queryResolversStarted.incrementAndGet() == 2) {
                            bothQueryResolversStarted.complete(Unit)
                        }
                        bothQueryResolversStarted.await()
                        val kind = args.getAs<String>("kind")
                        val selections = ctx.engineSelectionSetFactory.engineSelectionSet(
                            "Query",
                            """
                            node(id: ${'$'}fooId) {
                                ... on Foo {
                                    a @include(if: ${'$'}includeA)
                                    b @include(if: ${'$'}includeB)
                                }
                            }
                            """.trimIndent(),
                            mapOf(
                                "fooId" to "foo-1",
                                "includeA" to (kind == "A"),
                                "includeB" to (kind == "B")
                            )
                        )
                        val node = ctx.query(selections).fetchAs<EngineObjectData>("node")
                        when (kind) {
                            "A" -> node.fetchAs<String>("a")
                            "B" -> node.fetchAs<String>("b")
                            else -> error("Unexpected kind")
                        }
                    }
                }
            }

            field("Mutation" to "runBoth") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val first = scopedAsync {
                            val selectionSet = ctx.engineSelectionSetFactory
                                .engineSelectionSet("Mutation", """readFoo(kind: "A")""", emptyMap())
                            ctx.mutation(selectionSet = selectionSet).fetchAs<String>("readFoo")
                        }
                        val second = scopedAsync {
                            val selectionSet = ctx.engineSelectionSetFactory
                                .engineSelectionSet("Mutation", """readFoo(kind: "B")""", emptyMap())
                            ctx.mutation(selectionSet = selectionSet).fetchAs<String>("readFoo")
                        }
                        "${first.await()}${second.await()}"
                    }
                }
            }
        }.runSubqueryTest(withoutDefaultQueryNodeResolvers = true) {
            assertTimeoutPreemptively(Duration.ofSeconds(5)) {
                runQuery("mutation { runBoth }")
                    .assertJson("""{"data": {"runBoth": "ab"}}""")
            }
        }
    }

    @Test
    fun `ctx query omits a nullable argument whose variable is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(plain: \$omitted, list: \$supplied)",
            subqueryVariables = mapOf("supplied" to listOf("kept")),
            received = "{defaulted: argument default, list: [kept]}",
        )
    }

    @Test
    fun `ctx query passes null for a nullable argument whose variable is supplied as null`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(plain: \$explicitNull)",
            subqueryVariables = mapOf("explicitNull" to null),
            received = "{defaulted: argument default, plain: null}",
        )
    }

    @Test
    fun `ctx query uses the argument default when the argument variable is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(defaulted: \$omitted, plain: \$supplied)",
            subqueryVariables = mapOf("supplied" to "kept"),
            received = "{defaulted: argument default, plain: kept}",
        )
    }

    @Test
    fun `ctx query uses the default of a non-null argument whose variable is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seenRequiredDefault(required: \$omitted)",
            received = "{required: required default}",
        )
    }

    @Test
    fun `ctx query omits an input object argument whose variable is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(filter: \$omitted, plain: \$supplied)",
            subqueryVariables = mapOf("supplied" to "kept"),
            received = "{defaulted: argument default, plain: kept}",
        )
    }

    @Test
    fun `ctx query omits nullable input fields whose variables are not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(filter: {include: \$omittedInclude, exclude: \$omittedExclude})",
            received = "{defaulted: argument default, filter: {defaulted: field default}}",
        )
    }

    @Test
    fun `ctx query keeps supplied input fields beside one whose variable is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(filter: {include: \$supplied, exclude: \$omitted})",
            subqueryVariables = mapOf("supplied" to listOf("A")),
            received = "{defaulted: argument default, filter: {defaulted: field default, include: [A]}}",
        )
    }

    @Test
    fun `ctx query uses the input field default when the field variable is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(filter: {defaulted: \$omitted})",
            received = "{defaulted: argument default, filter: {defaulted: field default}}",
        )
    }

    @Test
    fun `ctx query passes a null list element for an element variable that is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(list: [\"x\", \$omitted])",
            received = "{defaulted: argument default, list: [x, null]}",
        )
    }

    @Test
    fun `ctx query passes a null nested list element for an element variable that is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(nested: [[\$omitted]])",
            received = "{defaulted: argument default, nested: [[null]]}",
        )
    }

    @Test
    fun `ctx query passes a null element in a list of non-null elements for an element variable that is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(strict: [\"x\", \$omitted])",
            received = "{defaulted: argument default, strict: [x, null]}",
        )
    }

    @Test
    fun `ctx query uses the default of a non-null input field whose variable is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "result: seenRequiredDefaultFilter(filter: {required: \$omitted})",
            received = "{filter: {required: required field default}}",
        )
    }

    @Test
    fun `ctx query treats one variable that is not supplied the same way in two positions`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(plain: \$omitted, filter: {defaulted: \$omitted, include: \$supplied})",
            subqueryVariables = mapOf("supplied" to listOf("A")),
            received = "{defaulted: argument default, filter: {defaulted: field default, include: [A]}}",
        )
    }

    @Test
    fun `ctx query omits a nullable argument inside an inline fragment when its variable is not supplied`() {
        assertSubqueryReceives(
            subquerySelection = "... on Query { result: seen(plain: \$omitted, list: \$supplied) }",
            subqueryVariables = mapOf("supplied" to listOf("kept")),
            received = "{defaulted: argument default, list: [kept]}",
        )
    }

    @Test
    fun `ctx mutation omits a nullable argument whose variable is not supplied`() {
        subqueryArgumentEchoModule(
            subquerySelection = "result: record(plain: \$omitted, list: \$supplied)",
            subqueryVariables = mapOf("supplied" to listOf("kept")),
        ).runSubqueryTest {
            val result = runQuery("mutation { probeMutation }")
            assertEquals(emptyList<Any>(), result.errors.map { it.message })
            assertEquals(
                mapOf("probeMutation" to "{defaulted: argument default, list: [kept]}"),
                result.getData<Map<String, Any?>>(),
            )
        }
    }

    @Test
    fun `ctx query fails when a non-null argument variable is not supplied`() {
        assertSubqueryFails("result: seenRequired(required: \$omitted)")
    }

    @Test
    fun `ctx query fails when a non-null input field variable is not supplied`() {
        assertSubqueryFails("result: seenRequiredFilter(filter: {required: \$omitted})")
    }

    @Test
    fun `ctx query fails when an include directive variable is not supplied`() {
        assertSubqueryFails("result: marker @include(if: \$omitted)")
    }

    @Test
    fun `ctx query fails when a skip directive variable is not supplied`() {
        assertSubqueryFails("result: marker @skip(if: \$omitted)")
    }

    @Test
    fun `ctx query fails as a whole when one of its fields needs a variable that is not supplied`() {
        assertSubqueryFails("result: seen(plain: \"ok\") bad: seenRequired(required: \$omitted)")
    }

    @Test
    fun `ctx query ignores a variable that is not supplied on a field skipped by a literal directive`() {
        assertSubqueryReceives(
            subquerySelection = "result: seen(plain: \"ok\") bad: seenRequired(required: \$omitted) @skip(if: true)",
            received = "{defaulted: argument default, plain: ok}",
        )
    }

    private fun assertSubqueryReceives(
        subquerySelection: String,
        subqueryVariables: Map<String, Any?> = emptyMap(),
        received: String,
    ) {
        subqueryArgumentEchoModule(subquerySelection, subqueryVariables).runSubqueryTest {
            val result = runQuery("{ probe }")
            assertEquals(emptyList<Any>(), result.errors.map { it.message })
            assertEquals(mapOf("probe" to received), result.getData<Map<String, Any?>>())
        }
    }

    private fun assertSubqueryFails(subquerySelection: String) {
        subqueryArgumentEchoModule(subquerySelection, emptyMap()).runSubqueryTest {
            val result = runQuery("{ probe }")
            assertEquals(mapOf("probe" to null), result.getData<Map<String, Any?>>())
            assertEquals(1, result.errors.size)
        }
    }

    /**
     * `Query.probe` and `Mutation.probeMutation` run [subquerySelection] through `ctx.query` and `ctx.mutation`;
     * the selected fields report the arguments they received.
     */
    fun subqueryArgumentEchoModule(
        subquerySelection: String,
        subqueryVariables: Map<String, Any?>,
    ): EngineTestModule =
        EngineTestModule(
            """
            extend type Query {
                probe: String
                marker: String
                seen(
                    plain: String
                    defaulted: String = "argument default"
                    list: [String]
                    strict: [String!]
                    nested: [[String]]
                    filter: Filter
                ): String
                seenRequired(required: String!): String
                seenRequiredDefault(required: String! = "required default"): String
                seenRequiredFilter(filter: RequiredFilter): String
                seenRequiredDefaultFilter(filter: RequiredDefaultFilter): String
            }

            extend type Mutation {
                probeMutation: String
                record(plain: String, defaulted: String = "argument default", list: [String]): String
            }

            input Filter {
                include: [String!]
                exclude: [String!]
                defaulted: String = "field default"
            }

            input RequiredFilter {
                required: String!
            }

            input RequiredDefaultFilter {
                required: String! = "required field default"
            }
            """.trimIndent()
        ) {
            fieldWithValue("Query" to "marker", "marker value")
            val echoFields = listOf("seen", "seenRequired", "seenRequiredDefault", "seenRequiredFilter", "seenRequiredDefaultFilter")
            for (echoField in echoFields.map { "Query" to it } + ("Mutation" to "record")) {
                field(echoField) {
                    resolver {
                        fn { arguments, _, _, _, _ -> describeReceivedInput(arguments) }
                    }
                }
            }
            field("Query" to "probe") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val selectionSet = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Query", subquerySelection, subqueryVariables)
                        ctx.query(selectionSet = selectionSet).fetchOrNull("result") ?: "result not selected"
                    }
                }
            }
            field("Mutation" to "probeMutation") {
                resolver {
                    fn { _, _, _, _, ctx ->
                        val selectionSet = ctx.engineSelectionSetFactory
                            .engineSelectionSet("Mutation", subquerySelection, subqueryVariables)
                        ctx.mutation(selectionSet = selectionSet).fetchOrNull("result") ?: "result not selected"
                    }
                }
            }
        }

    private fun describeReceivedInput(value: Any?): String =
        when (value) {
            null -> "null"
            is Map<*, *> ->
                value.entries.sortedBy { it.key.toString() }
                    .joinToString(prefix = "{", postfix = "}") { "${it.key}: ${describeReceivedInput(it.value)}" }
            is Iterable<*> -> value.joinToString(prefix = "[", postfix = "]") { describeReceivedInput(it) }
            else -> value.toString()
        }
}
