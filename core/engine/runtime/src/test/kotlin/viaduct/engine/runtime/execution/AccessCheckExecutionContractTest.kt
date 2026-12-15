package viaduct.engine.runtime.execution

import graphql.execution.ExecutionStepInfo
import graphql.execution.ResultPath
import graphql.schema.GraphQLObjectType
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.ParentSuppliedValue
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.createEngineObjectData
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.api.mocks.getAs
import viaduct.engine.api.mocks.runFeatureTest
import viaduct.engine.runtime.Engine1QueryExecutionContract
import viaduct.engine.runtime.FieldResolutionResult
import viaduct.engine.runtime.MatSource
import viaduct.engine.runtime.ObjectEngineResultImpl
import viaduct.engine.runtime.mat.Mat
import viaduct.engine.runtime.mat.MatResult
import viaduct.engine.runtime.result.ObjectEngineResult

@ExperimentalCoroutinesApi
class AccessCheckExecutionContractTest : AccessCheckExecutionContract, Engine1QueryExecutionContract {
    enum class CheckerInputSource { REQUIRED_SELECTION, SUBQUERY }

    @Test
    fun `late child plan resolves an uncovered mat object after root completion`() {
        // Capture parameters on another field so status stays ledger-owned.
        val original = mkExecutionParameters("extend type Query { marker: Int, status: Int }", "Query" to "marker", "{ marker status }")
        val type = original.engineExecutionContext.activeSchema.schema.queryType
        ExecutionTestHelpers.runExecutionTest {
            withTimeout(5_000) {
                RequestScope { factory ->
                    val started = CompletableDeferred<Unit>()
                    val finish = CompletableDeferred<Unit>()
                    @Suppress("DEPRECATION")
                    val ledger = MatLedgerImpl(
                        Mat { tree, _ ->
                            started.complete(Unit)
                            finish.await()
                            MatResult(tree, Result.success(ResolvedEngineObjectData(type, mapOf("status" to 7))))
                        },
                        viaduct.engine.api.spi.MaterializedFieldValueReader.Default,
                    )
                    val objectResult = ObjectEngineResultImpl.newForType(type, MatSource.Ledger(ledger))
                    val parameters = original.copy(
                        currentObjectEngineResult = objectResult,
                        queryEngineResult = objectResult,
                        field = null,
                        executionStepInfo = ExecutionStepInfo.newExecutionStepInfo().type(type).path(ResultPath.rootPath()).build(),
                        selectionSet = original.queryPlan.selectionSet,
                        isChildPlan = true,
                        constants = original.constants.copy(
                            rootEngineResult = objectResult,
                            rootCoroutineContext = coroutineContext + Job().apply { complete() },
                            supervisorScopeFactory = factory,
                        ),
                    )
                    val work = FieldResolver(AccessCheckRunner(DefaultCoroutineInterop), DefaultCoroutineInterop).fetchObject(type, parameters)
                    started.await()
                    finish.complete(Unit)
                    work.await()

                    assertTrue(objectResult.fieldResolutionState.isCompleted)
                    val result = objectResult.fetch(ObjectEngineResult.Key("status"), ObjectEngineResultImpl.RAW_VALUE_SLOT) as FieldResolutionResult
                    assertEquals(7, result.engineResult)
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(CheckerInputSource::class)
    fun `parent denial does not strand a late checker read of a selective object`(inputSource: CheckerInputSource) {
        val checkerRead = AtomicReference<Int>()
        val parentRelease = CompletableDeferred<Unit>()
        EngineTestModule(
            """
            extend type Query { parent: Parent, releaseParent: Boolean, lookup: Details }
            type Parent { label: String, details: Details }
            type Details { status: Int }
            """.trimIndent(),
        ) {
            val detailsType = schema.schema.getObjectType("Details")
            val parentType = schema.schema.getObjectType("Parent")
            field("Query" to "parent") {
                // Resolving only after a later sibling starts keeps Parent.label's checker out of the query job, which the details resolver joins.
                resolver {
                    fn { _, _, _, _, _ ->
                        parentRelease.await()
                        createEngineObjectData(parentType, mapOf("label" to "value"))
                    }
                }
                checker { fn { _, _ -> noAccess("parent denied") } }
            }
            field("Query" to "releaseParent") {
                resolver { fn { _, _, _, _, _ -> parentRelease.complete(Unit) } }
            }
            field("Parent" to "label") {
                checker {
                    objectSelections("input", "details { status }")
                    fn { _, inputs ->
                        val details = inputs.getValue("input").getAs<EngineObjectData.Sync>("details")
                        checkerRead.set(details.getAs<Int>("status"))
                    }
                }
            }
            field("Parent" to "details") {
                resolver {
                    fn { _, _, _, _, context ->
                        val parameters = checkNotNull(context.executionHandle).asExecutionParameters()
                        val queryJob = checkNotNull(parameters.constants.rootCoroutineContext[Job])
                        queryJob.join()
                        check(!queryJob.isCancelled)
                        val status = when (inputSource) {
                            CheckerInputSource.REQUIRED_SELECTION -> 7
                            CheckerInputSource.SUBQUERY -> {
                                val selections = context.engineSelectionSetFactory.engineSelectionSet("Query", "lookup { status }", emptyMap())
                                context.resolveSelectionSet(selections).getAs<EngineObjectData.Sync>("lookup").getAs<Int>("status")
                            }
                        }
                        suppliedDetails(detailsType, status)
                    }
                }
            }
            fieldWithValue("Query" to "lookup", suppliedDetails(detailsType, 7))
        }.runFeatureTest(
            engineConfig = EngineConfiguration.featureTestDefault.copy(
                fieldSelectivityProvider = { it == ("Parent" to "details") || it == ("Query" to "lookup") },
            ),
        ) {
            val result = runQueryWithin("{ parent { label } releaseParent }", timeoutMillis = 5_000)

            assertEquals(mapOf("parent" to null, "releaseParent" to true), result.toSpecification()["data"])
            val error = result.errors.single()
            assertEquals(listOf("parent"), error.path)
            assertTrue(error.message.contains("parent denied"))
            val observedStatus: Int? = checkerRead.get()
            assertEquals(7, observedStatus, "The child checker must read the selective field")
        }
    }

    private fun suppliedDetails(
        type: GraphQLObjectType,
        status: Int,
    ): ParentSuppliedValue =
        ParentSuppliedValue(createEngineObjectData(type, mapOf("status" to status))) { objectType, field ->
            objectType == type && field == "status"
        }
}
