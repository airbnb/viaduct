package viaduct.tenant.runtime.execution.subqueryexecution

import java.util.concurrent.CompletionException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.api.testing.TestSchema
import viaduct.api.testing.featureapp.KotlinFeatureAppTestContractBase
import viaduct.errors.TenantUsageException
import viaduct.graphql.test.assertEquals
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.globalid.GlobalIDCodecDefault

/**
 * Contract test for the ctx.query() and ctx.mutation() subquery execution APIs.
 *
 * Defines the SDL and assertions for:
 * - ctx.query() executing a subquery against the Query root from a field resolver
 * - ctx.query() accessing multiple Query fields in one subquery
 * - ctx.query() with inline field arguments
 * - ctx.mutation() executing a nested mutation subquery from a mutation resolver
 * - Mutation resolver using ctx.query() to fetch Query data
 * - queryValueFragment pattern as an alternative to ctx.query() for simple cases
 * - Nested subquery execution at depth (Level1 → Level2)
 * - ctx.query(operation, variables) with a variables map
 * - ctx.mutation() result combined with a field argument
 * - ctx.query(operation, variables) from a mutation context
 *
 * Extend this class and provide resolver implementations to verify that a given
 * runtime correctly supports these patterns.
 */
@TestSchema(
    """
    extend type Query {
        recoverSubquery: String @resolver
        recoverUnboundSubquery: String @resolver
        subqueryItems: [SubqueryItem] @resolver
        "Return 42"
        rootValue: Int @resolver
        "Return \"Alice\""
        firstName: String @resolver
        "Return \"Smith\""
        lastName: String @resolver
        "Return n * 2"
        multiply(n: Int!): Int @resolver
        "Return a Container object"
        container: Container @resolver
        "Return a User object"
        user: User @resolver
        "Return a Calculator object"
        calculator: Calculator @resolver
        "Return a Level1 object"
        level1: Level1 @resolver
        "Return 10"
        baseValue: Int @resolver
        "Return current counter value (mutable state, starts at 0)"
        counterValue: Int @resolver
        "Return \"hello <name><suffix>\""
        greet(name: String = "world", suffix: String): String @resolver
        "Use ctx.query() to call greet(name: name, suffix: suffix), supplying only suffix; return \"hello world!\""
        greetWithoutName: String @resolver
    }

    extend type Mutation {
        recoverSubmutation: String @resolver
        "Increment a mutable counter; return new value (1, 2, 3, ...)"
        incrementCounter: Int @resolver
        "Use ctx.mutation() to call incrementCounter; return the counter value"
        triggerNestedMutation: Int @resolver
        "Use ctx.query() for firstName+lastName; return \"Mutation processed for: Alice Smith\""
        fetchFromQueryDuringMutation: String @resolver
        "Use ctx.mutation() to call incrementCounter (counter=1), return counter * multiplier"
        mutationWithVariables(multiplier: Int!): Int @resolver
        "Use ctx.query() with variables to call multiply(n: n); return n * 2"
        queryWithVariablesFromMutation(n: Int!): Int @resolver
    }

    type SubqueryItem {
        mode: String
        value: String @resolver(isBatching: true)
    }

    type SubqueryNode implements Node @resolver {
        id: ID!
        value: String
    }

    type BatchedSubqueryNode implements Node @resolver(isBatching: true) {
        id: ID!
        value: String
    }

    type Container {
        "Use ctx.query() to fetch rootValue; return rootValue * 2 (=84)"
        derivedFromQuery: Int @resolver
        "Use queryValueFragment to get rootValue; return 42"
        viaQuerySelections: Int @resolver
        "Use ctx.query() to get rootValue; return 42"
        viaCtxQuery: Int @resolver
        "Use ctx.query() with variables to call multiply(n: multiplier); return multiplier * 2"
        queryWithVariables(multiplier: Int!): Int @resolver
        "Use ctx.query() to fetch profile { firstName }; return profile.firstName (\"Jane\")"
        derivedFromNestedQuery: String @resolver
    }

    type User {
        "Use ctx.query() to fetch firstName and lastName; return \"Alice Smith\""
        fullName: String @resolver
    }

    type Calculator {
        "Use ctx.query() with arguments to call multiply(n: input); return input * 2"
        double(input: Int!): Int @resolver
    }

    type Level1 {
        "Return a Level2 object"
        level2: Level2 @resolver
    }

    type Level2 {
        "Use ctx.query() to fetch baseValue; return baseValue * 3 (=30)"
        derivedValue: Int @resolver
    }

    type Profile {
        firstName: String
        lastName: String
    }

    extend type Query {
        "Return a Profile with firstName=\"Jane\", lastName=\"Doe\""
        profile: Profile @resolver
    }
"""
)
abstract class SubqueryExecutionContractTest : KotlinFeatureAppTestContractBase() {
    @ParameterizedTest(name = "Runtime2={0}")
    @ValueSource(booleans = [false, true])
    fun `unbatched field and node resolvers recover a subquery failure`(runtime2: Boolean) {
        selectEngine(runtime2)
        val nodeId = GlobalIDCodecDefault.serialize("SubqueryNode", SubqueryExecutionFixtures.RECOVER)
        execute(
            query = """
                {
                    recoverSubquery
                    rootValue
                    node(id: "$nodeId") { ... on SubqueryNode { value } }
                }
            """
        ).assertEquals {
            "data" to {
                "recoverSubquery" to "recovered"
                "rootValue" to 42
                "node" to { "value" to "recovered" }
            }
        }
    }

    @Test
    fun `a resolver recovers when Runtime2 rejects a non-null subquery variable that was not supplied`() {
        selectEngine(runtime2 = true)
        execute("{ recoverUnboundSubquery }").assertEquals {
            "data" to { "recoverUnboundSubquery" to "recovered" }
        }
    }

    @ParameterizedTest(name = "Runtime2={0}")
    @ValueSource(booleans = [false, true])
    fun `ctx query uses the argument default for a variable that was not supplied`(runtime2: Boolean) {
        selectEngine(runtime2)
        execute("{ greetWithoutName }").assertEquals {
            "data" to { "greetWithoutName" to "hello world!" }
        }
    }

    @ParameterizedTest(name = "Runtime2={0}")
    @ValueSource(booleans = [false, true])
    fun `an outer mutation resolver recovers when the inner resolver fails`(runtime2: Boolean) {
        selectEngine(runtime2)
        execute("mutation { recoverSubmutation }").assertEquals {
            "data" to { "recoverSubmutation" to "recovered: inner mutation rejected multiplier -2" }
        }
    }

    @ParameterizedTest(name = "Runtime2={0}")
    @ValueSource(booleans = [false, true])
    fun `batched field subqueries preserve successful and recovered items`(runtime2: Boolean) {
        selectEngine(runtime2)
        val result = execute("{ subqueryItems { value } }")

        assertEquals(
            mapOf(
                "subqueryItems" to listOf(
                    mapOf("value" to "42 from 3 items"),
                    mapOf("value" to "recovered from 3 items"),
                    mapOf("value" to null),
                )
            ),
            result.getData(),
        )
        assertEquals(listOf("subqueryItems", 2, "value"), result.errors.single().path)
    }

    @ParameterizedTest(name = "Runtime2={0}")
    @ValueSource(booleans = [false, true])
    fun `batched node subqueries preserve successful and recovered items`(runtime2: Boolean) {
        selectEngine(runtime2)
        val ids = SubqueryExecutionFixtures.batchModes.map { GlobalIDCodecDefault.serialize("BatchedSubqueryNode", it) }
        val result = execute(
            query = "query(\$ids: [ID!]!) { nodes(ids: \$ids) { ... on BatchedSubqueryNode { value } } }",
            variables = mapOf("ids" to ids),
        )

        // VIADUCT-1209 tracks batching node resolver calls in Runtime2.
        val batchSize = if (runtime2) 1 else 3
        assertEquals(
            mapOf("nodes" to listOf(mapOf("value" to "42 from $batchSize nodes"), mapOf("value" to "recovered from $batchSize nodes"), null)),
            result.getData(),
        )
        assertEquals(1, result.errors.size)
    }

    private fun selectEngine(runtime2: Boolean) {
        withViaductBuilder {
            withFlagManager(object : FlagManager {
                override fun isEnabled(flag: FlagManager.Flag): Boolean = runtime2 && (flag == FlagManager.Flags.ENGINE2_ENABLED || flag == FlagManager.Flags.ENGINE2_BATCHING)
            })
        }
    }

    /**
     * Hook for subclasses to reset mutable counter state before counter-sensitive tests.
     * The default no-op implementation is sufficient for stateless implementations.
     */
    protected open fun resetCounter() {}

    @Test
    fun `ctx query executes subquery against Query root`() {
        execute(
            query = """
                query {
                    container {
                        derivedFromQuery
                    }
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "container" to {
                    "derivedFromQuery" to 84
                }
            }
        }
    }

    @Test
    fun `ctx query accesses multiple Query fields`() {
        execute(
            query = """
                query {
                    user {
                        fullName
                    }
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "user" to {
                    "fullName" to "Alice Smith"
                }
            }
        }
    }

    @Test
    fun `ctx query with field arguments`() {
        execute(
            query = """
                query {
                    calculator {
                        double(input: 21)
                    }
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "calculator" to {
                    "double" to 42
                }
            }
        }
    }

    @Test
    fun `ctx mutation executes nested mutation subquery from mutation resolver`() {
        resetCounter()
        execute(
            query = """
                mutation {
                    triggerNestedMutation
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "triggerNestedMutation" to 1
            }
        }

        execute(
            query = """
                mutation {
                    triggerNestedMutation
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "triggerNestedMutation" to 2
            }
        }
    }

    @Test
    fun `mutation resolver uses ctx query to fetch Query data`() {
        execute(
            query = """
                mutation {
                    fetchFromQueryDuringMutation
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "fetchFromQueryDuringMutation" to "Mutation processed for: Alice Smith"
            }
        }
    }

    @Test
    fun `querySelections provides alternative to ctx query for simple cases`() {
        execute(
            query = """
                query {
                    container {
                        viaQuerySelections
                        viaCtxQuery
                    }
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "container" to {
                    "viaQuerySelections" to 42
                    "viaCtxQuery" to 42
                }
            }
        }
    }

    @Test
    fun `nested subquery execution`() {
        execute(
            query = """
                query {
                    level1 {
                        level2 {
                            derivedValue
                        }
                    }
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "level1" to {
                    "level2" to {
                        "derivedValue" to 30
                    }
                }
            }
        }
    }

    @Test
    fun `ctx query with nested object dereferences nested getters`() {
        execute(
            query = """
                query {
                    container {
                        derivedFromNestedQuery
                    }
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "container" to {
                    "derivedFromNestedQuery" to "Jane"
                }
            }
        }
    }

    @Test
    fun `ctx query with variables map`() {
        execute(
            query = """
                query {
                    container {
                        queryWithVariables(multiplier: 5)
                    }
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                "container" to {
                    // multiply(n: 5) returns 5 * 2 = 10
                    "queryWithVariables" to 10
                }
            }
        }
    }

    @Test
    fun `ctx mutation result combined with argument`() {
        resetCounter()
        execute(
            query = """
                mutation {
                    mutationWithVariables(multiplier: 10)
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                // counter becomes 1, then 1 * 10 = 10
                "mutationWithVariables" to 10
            }
        }
    }

    @Test
    fun `ctx query with variables map from mutation context`() {
        execute(
            query = """
                mutation {
                    queryWithVariablesFromMutation(n: 7)
                }
            """.trimIndent()
        ).assertEquals {
            "data" to {
                // multiply(n: 7) returns 7 * 2 = 14
                "queryWithVariablesFromMutation" to 14
            }
        }
    }
}

object SubqueryExecutionFixtures {
    const val RECOVER = "recover"
    private const val SUCCESS = "success"

    @JvmStatic
    val batchModes = listOf(SUCCESS, RECOVER, "fail")

    @JvmStatic
    val failingMutationVariables: Map<String, Any> = mapOf("n" to -2)

    @JvmStatic
    fun queryVariables(
        mode: String,
        unsupportedVariable: Any
    ): Map<String, Any> = mapOf("n" to if (mode == SUCCESS) 21 else unsupportedVariable)

    @JvmStatic
    fun queryValue(
        mode: String,
        value: Int?,
        failure: Throwable?
    ): String {
        if (failure == null) return value.toString()
        if (mode == RECOVER && failure.unwrapCompletionFailure() is TenantUsageException) return "recovered"
        throw failure
    }

    @JvmStatic
    fun batchItemFailure(failure: Throwable): Exception = failure.unwrapCompletionFailure() as? TenantUsageException ?: throw failure

    @JvmStatic
    fun fieldBatchValue(
        value: String,
        batchSize: Int
    ): String = "$value from $batchSize items"

    @JvmStatic
    fun nodeBatchValue(
        value: String,
        batchSize: Int
    ): String = "$value from $batchSize nodes"

    @JvmStatic
    fun validateMutationMultiplier(multiplier: Int) {
        if (multiplier < 0) throw NestedMutationFailure(multiplier)
    }

    @JvmStatic
    fun recoverUnboundVariable(failure: Throwable?): String {
        checkNotNull(failure) { "Expected Runtime2 to reject the subquery variable that was not supplied" }
        val rejectedByEngine = generateSequence(failure) { it.cause }.any {
            it is IllegalArgumentException &&
                it.message == "Subquery variable \$n was not supplied, but argument 'n' of type Int! requires a value"
        }
        if (!rejectedByEngine) throw failure
        return "recovered"
    }

    @JvmStatic
    fun recoverMutationFailure(failure: Throwable?): String {
        checkNotNull(failure) { "Expected the inner mutation resolver to fail" }
        val nestedFailure = generateSequence(failure) { it.cause }.filterIsInstance<NestedMutationFailure>().firstOrNull()
            ?: throw failure
        return "recovered: ${nestedFailure.message}"
    }

    private fun Throwable.unwrapCompletionFailure(): Throwable = generateSequence(this) { (it as? CompletionException)?.cause }.last()

    private class NestedMutationFailure(multiplier: Int) : RuntimeException("inner mutation rejected multiplier $multiplier")
}
