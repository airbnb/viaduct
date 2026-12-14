@file:OptIn(viaduct.apiannotations.InternalApi::class)

package viaduct.engine.runtime.execution

import kotlinx.coroutines.CompletableDeferred
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.MockSchema
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.getAs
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
}

private class PolicyDetailDeniedException : RuntimeException("detail denied"), TenantException
