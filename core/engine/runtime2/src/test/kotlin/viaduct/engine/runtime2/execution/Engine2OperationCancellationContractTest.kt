package viaduct.engine.runtime2.execution

import kotlinx.coroutines.CoroutineScope
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.Engine
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.runtime.execution.OperationCancellationContract
import viaduct.engine.runtime.execution.runIncrementalEngineTest
import viaduct.service.api.spi.FlagManager

class Engine2OperationCancellationContractTest : OperationCancellationContract {
    // ENGINE2_BATCHING is off by default, so each batched field is dispatched alone and at once
    override val queuesBatches = false

    override fun runCancellationTest(
        module: EngineTestModule,
        block: suspend CoroutineScope.(Engine) -> Unit,
    ) = module.runIncrementalEngineTest(engine2Enabled = true, block = block)
}

class Engine2BatchingOperationCancellationContractTest : OperationCancellationContract {
    override fun runCancellationTest(
        module: EngineTestModule,
        block: suspend CoroutineScope.(Engine) -> Unit,
    ) {
        val defaults = EngineConfiguration.default
        val flags = object : FlagManager by defaults.flagManager {
            override fun isEnabled(flag: FlagManager.Flag): Boolean = flag == FlagManager.Flags.ENGINE2_BATCHING || defaults.flagManager.isEnabled(flag)
        }
        module.runIncrementalEngineTest(engine2Enabled = true, config = defaults.copy(flagManager = flags), block = block)
    }
}
