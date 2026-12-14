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

    @Test
    fun `selective required selection is resolved independently from client query selection`() {
        val detailsCount = AtomicInteger()
        val detailsSelections = ConcurrentHashMap.newKeySet<String>()

        runSelectiveRequiredSelectionWithClientSelection(detailsCount = detailsCount, detailsSelections = detailsSelections)

        assertEquals(2, detailsCount.get())
        assertEquals(setOf("a", "b"), detailsSelections)
    }

    @Test
    fun `non-selective required selection receives only client selections`() {
        val detailsSelections = ConcurrentHashMap.newKeySet<String>()

        runNonSelectiveRequiredSelectionWithClientSelection(detailsSelections = detailsSelections)

        assertEquals(setOf("a"), detailsSelections)
    }

    @Test
    fun `selective required selection is resolved independently across resolver rss variants`() {
        val detailsCount = AtomicInteger()
        val detailsSelections = ConcurrentHashMap.newKeySet<String>()

        runSelectiveRequiredSelectionAcrossRssVariants(detailsCount = detailsCount, detailsSelections = detailsSelections)

        assertEquals(2, detailsCount.get())
        assertEquals(setOf("a", "b"), detailsSelections)
    }

    @Test
    fun `mergeable requirements resolve the shared field twice`() {
        val barCount = AtomicInteger()

        runMultipleMergeableRequirements(barCount = barCount)

        assertEquals(2, barCount.get())
    }

    @Test
    fun `nested client and rss merges resolve the inner selective field in separate calls`() {
        val innerCount = AtomicInteger()
        val innerSelections = ConcurrentHashMap.newKeySet<String>()

        runRequiredSelectionsThroughNestedMerges(innerCount = innerCount, innerSelections = innerSelections)

        assertEquals(2, innerCount.get())
        assertEquals(setOf("a", "b"), innerSelections)
    }
}
