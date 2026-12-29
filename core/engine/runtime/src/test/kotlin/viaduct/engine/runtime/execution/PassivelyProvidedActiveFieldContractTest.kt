package viaduct.engine.runtime.execution

import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import viaduct.engine.runtime.Engine1QueryExecutionContract

private const val MOVING_TO_ENGINE2 =
    "Engine1 ignores a value that a resolver supplies for a field with its own resolver and calls that resolver. Viaduct is moving to the Engine2 behavior, which uses the supplied value"

@ExperimentalCoroutinesApi
class PassivelyProvidedActiveFieldContractTest : PassivelyProvidedActiveFieldContract, Engine1QueryExecutionContract {
    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    @Disabled(MOVING_TO_ENGINE2)
    override fun `a field resolver's value for a scalar field with its own resolver is used`(selective: Boolean) {
        super<PassivelyProvidedActiveFieldContract>.`a field resolver's value for a scalar field with its own resolver is used`(selective)
    }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    @Disabled(MOVING_TO_ENGINE2)
    override fun `a field resolver's value for an object field with its own resolver is used`(selective: Boolean) {
        super<PassivelyProvidedActiveFieldContract>.`a field resolver's value for an object field with its own resolver is used`(selective)
    }

    @ParameterizedTest(name = "selective={0}")
    @ValueSource(booleans = [false, true])
    @Disabled(MOVING_TO_ENGINE2)
    override fun `a node resolver's value for a field with its own resolver is used`(selective: Boolean) {
        super<PassivelyProvidedActiveFieldContract>.`a node resolver's value for a field with its own resolver is used`(selective)
    }
}
