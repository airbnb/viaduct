@file:Suppress("DEPRECATION", "ForbiddenImport")

package viaduct.engine.runtime2.execution

import graphql.ExecutionInput
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import viaduct.engine.airbnb.EngineGraphQLJavaCompat
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockCheckerErrorResult
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.createSchemaWithWiring
import viaduct.engine.runtime.execution.BypassableDenial
import viaduct.engine.runtime.execution.DefaultCoroutineInterop
import viaduct.engine.runtime.execution.FieldPolicyCheckContract
import viaduct.engine.runtime.execution.FixedChecker

/** The original engine bypasses the check in each denial case below. */
class Engine2FieldPolicyCheckContractTest : FieldPolicyCheckContract, Engine2QueryExecutionContract {
    @Test
    fun `bypass directive on the first merged occurrence does not exempt a later one`() {
        assertCountryDenied("{ user { country @bypassPolicyCheck { code } country { code } } }")
    }

    @Test
    fun `checker errors apply to completion by default`() {
        assertCountryDenied(BYPASSED_COUNTRY, FixedChecker { MockCheckerErrorResult(IllegalAccessException("country denied")) })
    }

    @Test
    fun `bypass directive does not exempt a checker that throws`() {
        assertCountryDenied(BYPASSED_COUNTRY, FixedChecker { throw IllegalStateException("checker failed") })
    }

    @Test
    fun `completion gives the checker error coerced directive arguments`() {
        EngineTestModule("directive @bypassPolicyCheck(level: Int = 1) on FIELD extend type Query { value: String }") {
            field("Query" to "value") {
                resolver { fn { _, _, _, _, _ -> "visible" } }
                checkerExecutor { FixedChecker { BypassableDenial("denied") { it["level"] == 1 } } }
            }
        }.runContractTest {
            val result = runQuery(
                """
                query(${'$'}one: Int, ${'$'}two: Int) {
                    default: value @bypassPolicyCheck
                    one: value @bypassPolicyCheck(level: ${'$'}one)
                    two: value @bypassPolicyCheck(level: ${'$'}two)
                }
                """.trimIndent(),
                mapOf("one" to 1, "two" to 2),
            )
            assertEquals(mapOf("default" to "visible", "one" to "visible", "two" to null), result.getData())
            assertEquals(listOf("two"), result.errors.single().path)
        }
    }

    @Test
    fun `nested values and list elements give the checker error the operation local context`() {
        val internalOperation = Any()
        val schema = createSchemaWithWiring("extend type Query { item: Item } type Item { secret: String tags: [Tag] } type Tag { name: String }")

        fun value(
            type: String,
            vararg fields: Pair<String, Any?>,
        ) = createEngineObjectData(schema.schema.getObjectType(type), mapOf(*fields))
        val checker = FixedChecker {
            object : CheckerResult.Error {
                override val error = IllegalAccessException("denied")

                override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = true

                override fun isErrorForCompletion(ctx: CheckerResultContext): Boolean = ctx.operationLocalContext !== internalOperation

                override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = fieldResult
            }
        }
        EngineTestModule(schema) {
            fieldWithValue("Query" to "item", value("Item", "tags" to listOf(value("Tag", "name" to "first"))))
            field("Item" to "secret") {
                resolver { fn { _, _, _, _, _ -> "classified" } }
                checkerExecutor { checker }
            }
            type("Tag") { checkerExecutor { checker } }
        }.runContractTest {
            val graphQL = (engine as EngineGraphQLJavaCompat).getGraphQL()

            fun execute(localContext: Any?) =
                runBlocking {
                    DefaultCoroutineInterop.enterThreadLocalCoroutineContext(coroutineContext) {
                        graphQL.executeAsync(
                            ExecutionInput.newExecutionInput().query("{ item { secret tags { name } } }").localContext(localContext).build()
                        ).await()
                    }.await()
                }

            assertEquals(
                mapOf("item" to mapOf("secret" to "classified", "tags" to listOf(mapOf("name" to "first")))),
                execute(internalOperation).getData(),
            )
            for (other in listOf(null, Any())) {
                assertEquals(mapOf("item" to mapOf("secret" to null, "tags" to listOf(null))), execute(other).getData())
            }
        }
    }

    private companion object {
        const val BYPASSED_COUNTRY = "{ user { country @bypassPolicyCheck { code } } }"
    }
}
