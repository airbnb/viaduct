package viaduct.engine.runtime.execution

import viaduct.engine.runtime.Engine1QueryExecutionContract
import viaduct.engine.runtime.tenantloading.InvalidVariableException
import viaduct.engine.runtime.tenantloading.RequiredSelectionsCycleException

class FromFieldVariablesContractTest : FromFieldVariablesContract, Engine1QueryExecutionContract {
    override fun invalidVariableName(error: Throwable): String = (error as InvalidVariableException).variableName

    override fun isRequiredSelectionsCycle(error: Throwable): Boolean = error is RequiredSelectionsCycleException
}
