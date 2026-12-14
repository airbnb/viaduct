package viaduct.engine.runtime2.execution

import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import viaduct.engine.runtime.execution.BatchNodeResolverContract

@ExperimentalCoroutinesApi
open class Engine2BatchNodeResolverContractTest : BatchNodeResolverContract, Engine2QueryExecutionContract {
    override val sharesNodeBatches get() = batchingEnabled

    @Test
    override fun `node batch resolver batches`() {
        assumeTrue(batchingEnabled, "With ENGINE2_BATCHING off, Runtime2 resolves each node in its own call")
        super<BatchNodeResolverContract>.`node batch resolver batches`()
    }
}

@ExperimentalCoroutinesApi
class Engine2BatchingBatchNodeResolverContractTest : Engine2BatchNodeResolverContractTest() {
    override val batchingEnabled = true
}
