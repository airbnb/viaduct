package viaduct.engine.runtime.execution

import kotlinx.coroutines.CoroutineScope
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.api.Engine
import viaduct.engine.api.mocks.EngineTestModule

class OperationCancellationContractTest : OperationCancellationContract {
    override fun runCancellationTest(
        module: EngineTestModule,
        block: suspend CoroutineScope.(Engine) -> Unit,
    ) = module.runIncrementalEngineTest(engine2Enabled = false, block = block)

    // Suspended batch resolvers and resolvers waiting on nested resolution are not cancelled with their operation
    override val sitesNotCancelled =
        setOf(CancellationSite.BATCH_RESOLVER, CancellationSite.NESTED_CALLER, CancellationSite.NESTED_QUERY)

    @Disabled("A resolver waiting on nested resolution is not resumed with cancellation when its operation is cancelled")
    @ParameterizedTest
    @EnumSource(Engine.OperationType::class)
    override fun `cancellation reaches nested resolution and leaves a concurrent operation running`(nested: Engine.OperationType) {
        super.`cancellation reaches nested resolution and leaves a concurrent operation running`(nested)
    }

    // batchResolver and nodeBatchResolver are omitted: a suspended batch resolver is not cancelled when its operation is cancelled
    @ParameterizedTest
    @ValueSource(strings = ["fieldChecker", "typeChecker", "variablesProvider", "checkerVariablesProvider"])
    override fun `cancellation stops checkers variables providers and batch resolvers`(kind: String) {
        super.`cancellation stops checkers variables providers and batch resolvers`(kind)
    }

    // namespaceTypeChecker is omitted: a namespace type checker that fails does not stop the mutations in its namespace
    @ParameterizedTest
    @ValueSource(strings = ["fieldChecker"])
    override fun `a mutation checker that cancels the coroutine it runs on fails its own mutation and later mutations still run`(kind: String) {
        super.`a mutation checker that cancels the coroutine it runs on fails its own mutation and later mutations still run`(kind)
    }

    // batched = true is omitted: a batch resolver is still dispatched when its dependency ends after cancellation
    @ParameterizedTest
    @ValueSource(booleans = [false])
    override fun `work whose dependency ends after cancellation never starts`(batched: Boolean) {
        super.`work whose dependency ends after cancellation never starts`(batched)
    }

    // cancel = true is omitted: a batch not yet dispatched when its operation is cancelled is still dispatched
    @ParameterizedTest
    @ValueSource(booleans = [false])
    override fun `a batch not yet dispatched when its operation is cancelled is never dispatched`(cancel: Boolean) {
        super.`a batch not yet dispatched when its operation is cancelled is never dispatched`(cancel)
    }

    @Disabled("Cancelling the caller of execute does not return until tenant cleanup has finished")
    @Test
    override fun `the canceller does not wait for tenant cleanup`() {
        super.`the canceller does not wait for tenant cleanup`()
    }

    @Disabled("After a resolver cancels its own nested mutation call, the operation never completes")
    @Test
    override fun `a nested mutation stops before its locally cancelled caller can start another`() {
        super.`a nested mutation stops before its locally cancelled caller can start another`()
    }
}
