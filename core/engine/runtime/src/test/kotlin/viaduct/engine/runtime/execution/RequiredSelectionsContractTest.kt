package viaduct.engine.runtime.execution

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.runFeatureTest
import viaduct.engine.runtime.Engine1QueryExecutionContract
import viaduct.engine.runtime.tenantloading.RequiredSelectionsAreInvalid

@ExperimentalCoroutinesApi
class RequiredSelectionsContractTest : RequiredSelectionsContract, Engine1QueryExecutionContract {
    @Test
    fun `unknown queryValueFragment field raises Engine1 validation exception`() {
        assertThrows<RequiredSelectionsAreInvalid> {
            EngineTestModule("extend type Query { existingField: String, result: String }") {
                fieldWithValue("Query" to "existingField", "value")
                field("Query" to "result") {
                    resolver {
                        querySelections("nonExistentField")
                        fn { _, _, _, _, _ -> "should not execute" }
                    }
                }
            }.runFeatureTest { }
        }
    }

    @Test
    fun `wrong queryValueFragment type raises Engine1 validation exception`() {
        assertThrows<RequiredSelectionsAreInvalid> {
            EngineTestModule("extend type Query { field: String, result: String } extend type Mutation { dummy: String }") {
                fieldWithValue("Query" to "field", "value")
                field("Query" to "result") {
                    resolver {
                        querySelections("... on Mutation { field }")
                        fn { _, _, _, _, _ -> "should not execute" }
                    }
                }
            }.runFeatureTest { }
        }
    }

    @Test
    fun `selective query field resolves operation and required selections in separate calls`() {
        val detailsCount = AtomicInteger()
        val detailsSelections = ConcurrentHashMap.newKeySet<String>()

        runSelectiveQueryFieldWithResolverAndCheckerSelections(detailsCount = detailsCount, detailsSelections = detailsSelections)

        assertEquals(2, detailsCount.get())
        assertEquals(setOf("a", "b"), detailsSelections)
    }

    @Test
    fun `selective required selection resolves operation and required selections in separate calls`() {
        val detailsCount = AtomicInteger()
        val detailsSelections = ConcurrentHashMap.newKeySet<String>()

        runSelectiveRequiredSelectionWithResolverAndTypeCheckerSelections(detailsCount = detailsCount, detailsSelections = detailsSelections)

        assertEquals(2, detailsCount.get())
        assertEquals(setOf("a", "b"), detailsSelections)
    }
}
