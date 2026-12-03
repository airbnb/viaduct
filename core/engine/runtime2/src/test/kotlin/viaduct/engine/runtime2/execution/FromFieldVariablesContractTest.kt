package viaduct.engine.runtime2.execution

import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import viaduct.engine.runtime.execution.FromFieldVariablesContract
import viaduct.engine.runtime.tenantloading.InvalidVariableException
import viaduct.engine.runtime.tenantloading.RequiredSelectionsCycleException

class FromFieldVariablesContractTest : FromFieldVariablesContract, Engine2QueryExecutionContract {
    override fun invalidVariableName(error: Throwable): String = (error as InvalidVariableException).variableName

    override fun isRequiredSelectionsCycle(error: Throwable): Boolean = error is RequiredSelectionsCycleException

    override fun assertIncompatibleVariableError(
        error: Throwable,
        variableName: String,
        providerPath: String
    ) {
        val failure = assertInstanceOf(IllegalArgumentException::class.java, error)
        assertTrue(
            failure.message.orEmpty().contains(
                "Variable $variableName object provider path $providerPath is incompatible with one of its argument locations"
            ),
            failure.message.orEmpty(),
        )
    }

    override fun assertRequiredSelectionsCycleError(error: Throwable) {
        val failure = assertInstanceOf(IllegalArgumentException::class.java, error)
        assertTrue(
            failure.message.orEmpty().contains("Resolver object fragments contain a demand cycle"),
            failure.message.orEmpty(),
        )
    }
}
