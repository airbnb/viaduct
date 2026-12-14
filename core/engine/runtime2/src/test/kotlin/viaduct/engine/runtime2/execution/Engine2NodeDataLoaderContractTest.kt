package viaduct.engine.runtime2.execution

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import viaduct.engine.runtime.execution.NodeDataLoaderContract

open class Engine2NodeDataLoaderContractTest : NodeDataLoaderContract, Engine2QueryExecutionContract {
    @Test
    override fun `batch node resolution clears field scope to prevent cross-field contamination`() {
        assumeTrue(batchingEnabled, "With ENGINE2_BATCHING off, Runtime2 resolves each node in its own call, so the batch:3 assertion cannot hold")
        super<NodeDataLoaderContract>.`batch node resolution clears field scope to prevent cross-field contamination`()
    }

    @Engine2Disabled(Engine2DisabledKind.TODO, "Caller: Runtime2 does not set fieldScope.caller for fields selected under a node resolver")
    override fun `node resolver is the caller for fields selected under the node`() {
        super<NodeDataLoaderContract>.`node resolver is the caller for fields selected under the node`()
    }

    @Engine2Disabled(Engine2DisabledKind.TODO, "Caller: Runtime2 does not set fieldScope.caller for a nested RSS-backed resolver under a node resolver")
    override fun `node resolver is the caller for a nested RSS-backed resolver under the node`() {
        super<NodeDataLoaderContract>.`node resolver is the caller for a nested RSS-backed resolver under the node`()
    }
}

class Engine2BatchingNodeDataLoaderContractTest : Engine2NodeDataLoaderContractTest() {
    override val batchingEnabled = true
}
