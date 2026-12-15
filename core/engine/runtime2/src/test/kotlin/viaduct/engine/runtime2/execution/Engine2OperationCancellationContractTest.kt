package viaduct.engine.runtime2.execution

import kotlinx.coroutines.CoroutineScope
import viaduct.engine.api.Engine
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.runtime.execution.OperationCancellationContract
import viaduct.engine.runtime.execution.runIncrementalEngineTest

class Engine2OperationCancellationContractTest : OperationCancellationContract {
    override fun runCancellationTest(
        module: EngineTestModule,
        block: suspend CoroutineScope.(Engine) -> Unit,
    ) = module.runIncrementalEngineTest(engine2Enabled = true, block = block)
}
