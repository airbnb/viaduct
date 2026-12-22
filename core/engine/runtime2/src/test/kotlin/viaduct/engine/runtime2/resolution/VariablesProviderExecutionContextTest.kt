package viaduct.engine.runtime2.resolution

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.registry.FieldCheckerResolver
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.testing.TestWorld
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.resolution.framework.FailedCheck
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.errors.TenantResolverException

class VariablesProviderExecutionContextTest : ResolutionDispatcherResource {
    @Test
    fun `provider dependency reads preserve the original stored error`() {
        verifyDependencyFailure(inChecker = false)
    }

    @Test
    fun `checker dependency reads preserve the original failure and deny consumers`() {
        verifyDependencyFailure(inChecker = true)
    }

    private fun verifyDependencyFailure(inChecker: Boolean) {
        val original = EngineErrorData.of(TenantResolverException(IllegalStateException("denied dependency"), "Query.source"))
        val world = TestWorld.fromSDL(
            "type Query { source: String result: String dependency(value: String): String healthy: Int }",
            fieldResolvers = { schemas ->
                val schema = schemas.loweredSchema
                val field = schema.requireObjectField("Query", "result")
                val source = engineObjectDataOf(schema.requireQueryTypeDef(), mapOf("source" to original))
                val selection = if (inChecker) "dependency" else "dependency(value: ${'$'}provided)"
                val resolver = fieldResolverOf(schemas.fragmentFrom("fragment Input on Query { $selection }", variableField = field)) { input, _ -> input.get("dependency") }
                mapOf(
                    field to if (inChecker) {
                        resolver
                    } else {
                        resolver.withVariablesProvider(setOf("provided")) {
                            mapOf("provided" to source.get("source"))
                        }
                    },
                    schema.requireObjectField("Query", "dependency") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> "value" },
                    schema.requireObjectField("Query", "healthy") to fieldResolverOf(schema.emptyFragmentOf("Query")) { _, _ -> 7 },
                )
            },
            fieldCheckers = { schemas ->
                val schema = schemas.loweredSchema
                if (!inChecker) {
                    emptyMap()
                } else {
                    mapOf(
                        schema.requireObjectField("Query", "dependency") to FieldCheckerResolver.of(
                            schema.requireObjectField("Query", "dependency"),
                            schema.requireQueryTypeDef(),
                        ) { _, _, _ ->
                            engineObjectDataOf(schema.requireQueryTypeDef(), mapOf("source" to original)).get("source")
                            error("Dependency read must fail")
                        },
                    )
                }
            },
        )
        val result = SharedOperationContext.create(world.assumptions).resolveWithTestDispatcher(
            world.schemas.fragmentFrom("fragment Test on Query { result healthy }").subselections,
        )
        val failure = result.getCell(ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Query", "result"), emptyMap())).value.get()

        val error = assertInstanceOf(ErrorEngineResult::class.java, failure).errorData
        if (inChecker) {
            val key = ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Query", "dependency"), emptyMap())
            val check = assertInstanceOf(FailedCheck::class.java, result.getCell(key).fieldCheckerResult.get())
            assertSame(original, EngineErrorData.of(check.failure))
            assertSame(check.error, error.cause)
        } else {
            assertSame(original, error)
        }
        assertEquals(7, result.getCell(ObjectEngineResult.GroundKey.of(world.schema.requireObjectField("Query", "healthy"), emptyMap())).value.get())
    }

    @Test
    fun `provider context is scoped to the invocation and survives suspension`(): Unit =
        runTest {
            val invocationJob = currentCoroutineContext()[Job]

            withVariablesProviderResolutionContext(resolutionContext) {
                assertSame(invocationJob, currentCoroutineContext()[Job])
                assertSame(resolutionContext, currentVariablesProviderResolutionContext())
                yield()
                withContext(Dispatchers.Default) {
                    assertSame(resolutionContext, currentVariablesProviderResolutionContext())
                }
            }

            val failure = runCatching { currentVariablesProviderResolutionContext() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
        }

    @Test
    fun `provider context preserves failure and cancellation identity`(): Unit =
        runTest {
            val failure = IllegalStateException("failure")
            val caughtFailure =
                runCatching {
                    withVariablesProviderResolutionContext(resolutionContext) {
                        throw failure
                    }
                }.exceptionOrNull()
            assertSame(failure, caughtFailure)

            val cancellation = CancellationException("cancelled")
            val caughtCancellation =
                runCatching {
                    withVariablesProviderResolutionContext(resolutionContext) {
                        throw cancellation
                    }
                }.exceptionOrNull()
            assertSame(cancellation, caughtCancellation)
        }

    private val resolutionContext =
        object : ResolutionExecutionContext {
            override suspend fun resolveSelectionSet(selections: MaterializeSelectionForest): EngineObjectData.Sync = error("Selection execution is not used by this test")
        }
}
