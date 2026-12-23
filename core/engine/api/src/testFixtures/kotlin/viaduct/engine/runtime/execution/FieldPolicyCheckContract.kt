@file:OptIn(viaduct.apiannotations.InternalApi::class)

package viaduct.engine.runtime.execution

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockSchema
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.createSchemaWithWiring
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.mocks.getAs
import viaduct.engine.api.spi.CheckerExecutor
import viaduct.engine.api.testing.executors.fromDSL
import viaduct.errors.TenantException
import viaduct.errors.handleAccessorErrors
import viaduct.errors.nullOnDataFailure

interface FieldPolicyCheckContract : QueryExecutionContract {
    val schemaSDL get() =
        """
        extend type Query {
            canAccessTypeByReference(id: String!): CanAccessPerson!
            canNotAccessTypeByReference(id: String!): CanNotAccessPerson!
            canNotAccessType: CanNotAccessPerson!
            canAccessField: String
            canNotAccessField: String
        }

        type CanAccessPerson implements Node {
            id: ID!
            name: String!
            ssn: String!
        }

        type CanNotAccessPerson implements Node {
            id: ID!
            name: String!
            ssn: String!
        }
        """.trimIndent()

    @Test
    fun `type returns if policy check passes on referenced node`() {
        val personType = MockSchema.mk(schemaSDL).schema.getObjectType("CanAccessPerson")
        var checkerCalled = false
        val module = EngineTestModule(schemaSDL) {
            field("Query" to "canAccessTypeByReference") {
                resolver {
                    fn { args, _, _, _, ctx ->
                        ctx.createNodeReference(args.getAs<String>("id"), personType)
                    }
                }
            }
            type("CanAccessPerson") {
                nodeUnbatchedExecutor { id, _, _ ->
                    createEngineObjectData(personType, mapOf("id" to id, "name" to "john", "ssn" to "social security number"))
                }
                checker { fn { _, _ -> checkerCalled = true } }
            }
        }
        assertQuery(
            module,
            """query { canAccessTypeByReference(id: "person1") { id name ssn } }""",
            """{"data":{"canAccessTypeByReference":{"id":"person1","name":"john","ssn":"social security number"}}}""",
        )
        assertTrue(checkerCalled)
    }

    @Test
    fun `throws if type is not accessible on referenced node`() {
        val personType = MockSchema.mk(schemaSDL).schema.getObjectType("CanNotAccessPerson")
        val module = EngineTestModule(schemaSDL) {
            field("Query" to "canNotAccessTypeByReference") {
                resolver {
                    fn { args, _, _, _, ctx ->
                        ctx.createNodeReference(args.getAs<String>("id"), personType)
                    }
                }
            }
            type("CanNotAccessPerson") {
                nodeUnbatchedExecutor { id, _, _ ->
                    createEngineObjectData(personType, mapOf("id" to id, "name" to "should not resolve", "ssn" to "should not resolve"))
                }
                checker { fn { _, _ -> throw RuntimeException("This field is not accessible") } }
            }
        }
        val result = executeQuery(module, """query { canNotAccessTypeByReference(id: "person1") { id name ssn } }""")
        assertNull(result.getData<Any?>())
        assertEquals(1, result.errors.size)
        assertEquals(listOf("canNotAccessTypeByReference"), result.errors.single().path)
        assertTrue(result.errors.single().message.contains("This field is not accessible"))
    }

    @Test
    fun `field should fail even if node passes`() {
        val typeCheckPassed = CompletableDeferred<Unit>()
        val personType = MockSchema.mk(schemaSDL).schema.getObjectType("CanNotAccessPerson")
        val module = EngineTestModule(schemaSDL) {
            field("Query" to "canNotAccessType") {
                resolver { fn { _, _, _, _, ctx -> ctx.createNodeReference("someId", personType) } }
                checker {
                    fn { _, _ ->
                        typeCheckPassed.await()
                        throw RuntimeException("This field is not accessible")
                    }
                }
            }
            type("CanNotAccessPerson") {
                nodeUnbatchedExecutor { id, _, _ ->
                    createEngineObjectData(personType, mapOf("id" to id, "name" to "john", "ssn" to "social security number"))
                }
                checker { fn { _, _ -> typeCheckPassed.complete(Unit) } }
            }
        }
        runQueryTest(module) { runQuery ->
            val result = runQuery.withTimeout("query { canNotAccessType { name ssn } }", timeoutMillis = 5_000)
            assertNull(result.getData<Any?>())
            assertEquals(1, result.errors.size)
            assertEquals(listOf("canNotAccessType"), result.errors.single().path)
            assertTrue(result.errors.single().message.contains("This field is not accessible"))
        }
    }

    @Test
    fun `field returns if policy check passes`() {
        var checkerCalled = false
        val module = EngineTestModule(schemaSDL) {
            field("Query" to "canAccessField") {
                resolver { fn { _, _, _, _, _ -> "can see field" } }
                checker { fn { _, _ -> checkerCalled = true } }
            }
        }
        val result = executeQuery(module, "query { canAccessField }")
        assertEquals(mapOf("canAccessField" to "can see field"), result.toSpecification()["data"])
        assertTrue(result.errors.isEmpty())
        assertTrue(checkerCalled)
    }

    @Test
    fun `field does not return if policy check fails`() {
        val module = EngineTestModule(schemaSDL) {
            field("Query" to "canNotAccessField") {
                resolver { fn { _, _, _, _, _ -> "should not resolve" } }
                checker { fn { _, _ -> throw RuntimeException("This field is not accessible") } }
            }
        }
        val result = executeQuery(module, "query { canNotAccessField }")
        assertEquals(mapOf("canNotAccessField" to null), result.toSpecification()["data"])
        assertEquals(1, result.errors.size)
        assertEquals(listOf("canNotAccessField"), result.errors.single().path)
        assertTrue(result.errors.single().message.contains("This field is not accessible"))
    }

    @ParameterizedTest(name = "soft checked-field read allowed={0}")
    @ValueSource(booleans = [true, false])
    fun `soft checked field reads preserve sibling response fields`(allowed: Boolean) {
        val denial = PolicyDetailDeniedException()
        val module = EngineTestModule.fromDSL(
            """
            extend type Query {
                policy: Policy @resolver(script: "{'title': 'House rules'}")
            }
            type Policy {
                title: String
                detail: String @resolver(script: "'lock code'")
                summary: String
            }
            """.trimIndent()
        ) {
            field("Policy" to "detail") {
                checker { fn { _, _ -> if (!allowed) throw denial } }
            }
            field("Policy" to "summary") {
                resolver {
                    objectSelections("title detail")
                    fn { _, obj, _, _, _ ->
                        val detail = nullOnDataFailure { handleAccessorErrors("Policy.detail") { obj.get("detail") as String? } }
                        "${obj.get("title")}: ${detail ?: "unavailable"}"
                    }
                }
            }
        }

        val result = executeQuery(module, "{ policy { title detail summary } }")

        assertEquals(
            mapOf(
                "policy" to mapOf(
                    "title" to "House rules",
                    "detail" to if (allowed) "lock code" else null,
                    "summary" to if (allowed) "House rules: lock code" else "House rules: unavailable"
                )
            ),
            result.toSpecification()["data"]
        )
        if (allowed) {
            assertTrue(result.errors.isEmpty())
        } else {
            assertEquals(1, result.errors.size)
            assertEquals(listOf("policy", "detail"), result.errors.single().path)
            assertTrue(result.errors.single().message.contains("detail denied"))
        }
    }

    @Test
    fun `hard checked field reads preserve denial attribution and sibling results`() {
        val module = EngineTestModule.fromDSL(
            """
            extend type Query {
                policy: Policy @resolver(script: "{'title': 'House rules'}")
            }
            type Policy {
                title: String
                detail: String @resolver(script: "'unreachable'")
                summary: String
            }
            """.trimIndent()
        ) {
            field("Policy" to "detail") {
                checker { fn { _, _ -> throw PolicyDetailDeniedException() } }
            }
            field("Policy" to "summary") {
                resolver {
                    objectSelections("detail")
                    fn { _, obj, _, _, _ -> handleAccessorErrors("Policy.detail") { obj.get("detail") } }
                }
            }
        }

        val result = executeQuery(module, "{ policy { title denied: detail hard: summary } }")

        assertEquals(mapOf("policy" to mapOf("title" to "House rules", "denied" to null, "hard" to null)), result.getData())
        assertEquals(setOf(listOf("policy", "denied"), listOf("policy", "hard")), result.errors.map { it.path }.toSet())
        assertEquals(2, result.errors.size)
        for (error in result.errors) {
            assertTrue(error.message.contains("detail denied"))
            assertFalse(error.message.contains("FrameworkException"))
            assertFalse(error.message.contains("EngineErrorDataReadException"))
            assertFalse(error.extensions?.get("isFrameworkError").toString() == "true")
        }
    }

    @Test
    fun `bypass directive in a derived field fragment does not exempt other selections of the field`() {
        bypassModule().runContractTest(engineConfig = bypassConfig) {
            val result = runQuery(
                """
                query DerivedFieldProvider_Query {
                    derivedFieldProviderRoot: user { ...DerivedFieldProvider }
                    other: user { country { code } }
                }
                fragment DerivedFieldProvider on User {
                    id
                    country @bypassPolicyCheck { code }
                    checkedCountry: country { code }
                }
                """.trimIndent()
            )

            assertEquals(
                mapOf(
                    "derivedFieldProviderRoot" to mapOf("id" to "u1", "country" to mapOf("code" to "US"), "checkedCountry" to null),
                    "other" to mapOf("country" to null),
                ),
                result.getData(),
            )
            assertEquals(
                setOf(listOf("derivedFieldProviderRoot", "checkedCountry"), listOf("other", "country")),
                result.errors.map { it.path }.toSet(),
            )
        }
    }

    @Test
    fun `bypass directive covers type checks on the selected value but not checks on its fields`() {
        bypassModule().runContractTest(engineConfig = bypassConfig) {
            val result = runQuery(
                """
                {
                    user {
                        role @bypassPolicyCheck { name secret }
                        roles @bypassPolicyCheck { name secret }
                        checkedRoles: roles { name }
                    }
                }
                """.trimIndent()
            )

            val role = mapOf("name" to "COHOST", "secret" to null)
            assertEquals(
                mapOf("user" to mapOf("role" to role, "roles" to listOf(role, role), "checkedRoles" to listOf(null, null))),
                result.getData(),
            )
            assertEquals(
                setOf(
                    listOf("user", "role", "secret"),
                    listOf("user", "roles", 0, "secret"),
                    listOf("user", "roles", 1, "secret"),
                    listOf("user", "checkedRoles", 0),
                    listOf("user", "checkedRoles", 1),
                ),
                result.errors.map { it.path }.toSet(),
            )
        }
    }

    @Test
    fun `bypass directive on a later merged occurrence does not exempt the first`() {
        assertCountryDenied("{ user { country { code } ...Bypassed } } fragment Bypassed on User { country @bypassPolicyCheck { code } }")
    }

    @ParameterizedTest(name = "value waits for the field check={0}")
    @ValueSource(booleans = [false, true])
    fun `a type error whose combine throws withholds the value`(valueWaits: Boolean) {
        assertItemWithheld(
            valueWaits,
            fieldCheck = { ExemptDenial("field denied") },
            typeCheck = { ExemptDenial("type denied") { throw IllegalStateException("combine failed") } },
            message = "combine failed",
        )
    }

    @ParameterizedTest(name = "field check={0}, type check={1}, value waits for the field check={2}")
    @CsvSource(
        "THROWS, THROWS, false",
        "THROWS, THROWS, true",
        "THROWS, SUCCEEDS, false",
        "THROWS, SUCCEEDS, true",
        "THROWS, ALLOWS, false",
        "THROWS, ALLOWS, true",
        "SUCCEEDS, THROWS, false",
        "SUCCEEDS, THROWS, true",
        "ALLOWS, THROWS, false",
        "ALLOWS, THROWS, true",
    )
    fun `a checker that throws withholds the value without calling combine`(
        fieldOutcome: CheckOutcome,
        typeOutcome: CheckOutcome,
        valueWaits: Boolean,
    ) {
        val combineCalls = AtomicInteger()

        fun check(outcome: CheckOutcome): CheckerResult =
            when (outcome) {
                CheckOutcome.THROWS -> throw IllegalStateException("checker failed")
                CheckOutcome.SUCCEEDS -> CheckerResult.Success
                CheckOutcome.ALLOWS ->
                    ExemptDenial("exempt") {
                        combineCalls.incrementAndGet()
                        ExemptDenial("combined")
                    }
            }
        assertItemWithheld(valueWaits, fieldCheck = { check(fieldOutcome) }, typeCheck = { check(typeOutcome) })
        assertEquals(0, combineCalls.get())
    }

    /** Reads an object from the response and from a resolver, with the value ready before or after its field check. */
    private fun assertItemWithheld(
        valueWaits: Boolean,
        fieldCheck: () -> CheckerResult,
        typeCheck: () -> CheckerResult,
        message: String = "",
    ) {
        for ((field, selection) in listOf("item" to "item { name }", "itemName" to "itemName")) {
            val fieldChecked = CompletableDeferred<Unit>()
            val typeChecked = CompletableDeferred<Unit>()
            val schema = createSchemaWithWiring("extend type Query { item: Item itemName: String } type Item { name: String }")
            val item = createEngineObjectData(schema.schema.getObjectType("Item"), mapOf("name" to "classified"))
            EngineTestModule(schema) {
                field("Query" to "item") {
                    resolver {
                        fn { _, _, _, _, _ ->
                            if (valueWaits) fieldChecked.await()
                            item
                        }
                    }
                    checkerExecutor {
                        FixedChecker {
                            if (!valueWaits) typeChecked.await()
                            fieldChecked.complete(Unit)
                            fieldCheck()
                        }
                    }
                }
                field("Query" to "itemName") {
                    resolver {
                        querySelections("item { name }")
                        fn { _, _, query, _, _ -> (query.get("item") as EngineObjectData.Sync).get("name") }
                    }
                }
                type("Item") {
                    checkerExecutor {
                        FixedChecker {
                            typeChecked.complete(Unit)
                            typeCheck()
                        }
                    }
                }
            }.runContractTest {
                val result = withTimeout("{ $selection }", timeoutMillis = 5_000)
                assertEquals(mapOf(field to null), result.getData())
                assertEquals(listOf(field), result.errors.single().path)
                assertTrue(result.errors.single().message.contains(message))
            }
        }
    }

    fun assertCountryDenied(
        query: String,
        countryChecker: CheckerExecutor = FixedChecker { BypassableDenial("country denied") },
    ) {
        bypassModule(countryChecker).runContractTest(engineConfig = bypassConfig) {
            val result = runQuery(query)
            assertEquals(mapOf("user" to mapOf("country" to null)), result.getData())
            assertEquals(listOf("user", "country"), result.errors.single().path)
        }
    }

    private fun bypassModule(countryChecker: CheckerExecutor = FixedChecker { BypassableDenial("country denied") }): EngineTestModule {
        val schema = createSchemaWithWiring(
            """
            directive @bypassPolicyCheck on FIELD
            extend type Query { user: User }
            type User { id: ID country: Country role: Role roles: [Role] }
            type Country { code: String }
            type Role { name: String secret: String }
            """.trimIndent()
        )

        fun value(
            type: String,
            vararg fields: Pair<String, Any?>,
        ) = createEngineObjectData(schema.schema.getObjectType(type), mapOf(*fields))

        val role = value("Role", "name" to "COHOST")
        return EngineTestModule(schema) {
            fieldWithValue("Query" to "user", value("User", "id" to "u1", "roles" to listOf(role, role)))
            field("User" to "country") {
                resolver { fn { _, _, _, _, _ -> value("Country", "code" to "US") } }
                checkerExecutor { countryChecker }
            }
            field("User" to "role") {
                resolver { fn { _, _, _, _, _ -> role } }
                checkerExecutor { FixedChecker { BypassableDenial("role field denied") } }
            }
            field("Role" to "secret") {
                resolver { fn { _, _, _, _, _ -> "classified" } }
                checkerExecutor { FixedChecker { BypassableDenial("secret denied") } }
            }
            type("Role") {
                checkerExecutor { FixedChecker { BypassableDenial("role denied") } }
            }
        }
    }

    // The original engine bypasses through this setting; runtime2 asks the checker error instead.
    private val bypassConfig: EngineConfiguration
        get() = EngineConfiguration.featureTestDefault.copy(airbnbBypassPolicyCheckDuringCompletion = true)
}

private class PolicyDetailDeniedException : RuntimeException("detail denied"), TenantException

/** How a check ends. [ALLOWS] returns an error that lets every consumer read the value. */
enum class CheckOutcome { THROWS, SUCCEEDS, ALLOWS }

/** A checker whose result, or thrown failure, comes from [result]. */
class FixedChecker(private val result: suspend () -> CheckerResult) : CheckerExecutor {
    override suspend fun execute(
        arguments: Map<String, Any?>,
        objectDataMap: Map<String, EngineObjectData.Sync>,
        context: EngineExecutionContext,
        checkerType: CheckerExecutor.CheckerType,
    ): CheckerResult = result()
}

/** A denial that a service lets trusted selections bypass with a directive. */
class BypassableDenial(
    message: String,
    private val bypassArguments: ((Map<String, Any?>) -> Boolean)? = null,
) : CheckerResult.Error {
    override val error = IllegalAccessException(message)

    override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = ctx.fieldDirectives?.hasDirective("bypassPolicyCheck", bypassArguments) != true

    override fun isErrorForCompletion(ctx: CheckerResultContext): Boolean = isErrorForResolver(ctx)

    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = fieldResult
}

/** A denial that applies to no consumer. It combines by default unless given [combineWith]. */
class ExemptDenial(
    message: String,
    private val combineWith: ((CheckerResult.Error) -> CheckerResult.Error)? = null,
) : CheckerResult.Error {
    override val error = IllegalAccessException(message)

    override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = false

    override fun isErrorForCompletion(ctx: CheckerResultContext): Boolean = false

    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = combineWith?.invoke(fieldResult) ?: super.combine(fieldResult)
}
